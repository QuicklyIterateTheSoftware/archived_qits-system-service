package eu.wohlben.qits.system.targets.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.system.targets.control.LeaseSpecs;
import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.WarmImage;
import eu.wohlben.qits.system.targets.runner.TargetLoginCommand;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import eu.wohlben.qits.system.targets.runner.TargetSignIns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/** The wire shapes of the targets doors, and how a row becomes one. */
@ApplicationScoped
public class TargetViews {

  @Inject TargetRegistry registry;

  @Inject TargetLoginCommand loginCommand;

  @Inject Targets targets;

  @Inject TargetAllocation allocation;

  /** Slots per type. */
  @Schema(name = "SlotCounts")
  public record SlotCounts(Integer ci, Integer workspace, Integer desk, Integer agent) {
    static SlotCounts of(Map<SlotType, Integer> counts) {
      return new SlotCounts(
          counts.getOrDefault(SlotType.CI, 0),
          counts.getOrDefault(SlotType.WORKSPACE, 0),
          counts.getOrDefault(SlotType.DESK, 0),
          counts.getOrDefault(SlotType.AGENT, 0));
    }

    /** Every type as it is, a null kept null: the maximums, where null is no ceiling. */
    static SlotCounts ofNullable(Map<SlotType, Integer> counts) {
      return new SlotCounts(
          counts.get(SlotType.CI),
          counts.get(SlotType.WORKSPACE),
          counts.get(SlotType.DESK),
          counts.get(SlotType.AGENT));
    }

    Targets.Reservations reservations() {
      return new Targets.Reservations(ci, workspace, desk, agent);
    }
  }

  @Schema(name = "TargetLogin")
  public record Login(String claude, String kimi, Instant checkedAt) {}

  /**
   * The node's memory as its runner last reported it (qits-1818). Always present; every reported
   * member null until a runner that reports them did. {@code nodeMemoryReserveBytes} is this
   * service's own figure, never null (qits-2844).
   */
  @Schema(name = "TargetMemory")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Memory(
      @Schema(
              description =
                  "Processes the OOM killer took in the node's cgroup tree (its root memory.events"
                      + " oom_kill); null on a bare host, whose root has none")
          Long nodeOomKills,
      @Schema(
              description =
                  "The kernel's own count (/proc/vmstat oom_kill): every OOM kill on the physical"
                      + " host, not only this node's")
          Long kernelOomKills,
      @Schema(description = "The node's memory limit (its root memory.max); null when none")
          Long memoryMaxBytes,
      @Schema(
              description =
                  "The node's physical memory (/proc/meminfo MemTotal); null when unreadable."
                      + " Placement sizes the node by the smaller of this and memoryMaxBytes")
          Long memoryTotalBytes,
      @Schema(
              description =
                  "The memory cap of the target's shared buildkitd (qits-2503); null from an older"
                      + " runner. Image builds run there, outside a CI lease's own limit, so"
                      + " placement charges it on a target that takes CI")
          Long builderMemoryBytes,
      @Schema(
              description =
                  "How many image builds the target's builder gate lets onto its buildkitd at once"
                      + " (qits-2568); null from an older runner. Placement grants a CI lease that"
                      + " builds only while fewer than this plus one such leases occupy the target")
          Integer builderConcurrentBuilds,
      @Schema(
              description =
                  "The host's available memory (/proc/meminfo MemAvailable, qits-2844): the"
                      + " runner's container reads the host's /proc/meminfo, so this is the physical"
                      + " host's figure; null from an older runner. Shown only, placement does not"
                      + " read it")
          Long memoryAvailableBytes,
      @Schema(
              description =
                  "The host's swap (/proc/meminfo SwapTotal, qits-2844); null from an older"
                      + " runner")
          Long swapTotalBytes,
      @Schema(
              description =
                  "The host's free swap (/proc/meminfo SwapFree, qits-2844); null from an older"
                      + " runner")
          Long swapFreeBytes,
      @Schema(
              description =
                  "The host's memory pressure (/proc/pressure/memory full avg300, qits-2844): the"
                      + " percentage, 0 to 100, of the last five minutes in which every non-idle"
                      + " task stalled on memory; the runner's container reads the host's"
                      + " /proc/pressure. Null from an older runner")
          Double memoryPressureFullAvg300,
      @Schema(
              description =
                  "The memory placement holds back on this node for its own processes, in bytes:"
                      + " the target's own reserve when an operator set one (qits-2844), else the"
                      + " global qits.system.targets.node-memory-reserve. Placement sizes the node"
                      + " by the smaller of memoryMaxBytes and memoryTotalBytes less this")
          long nodeMemoryReserveBytes,
      @Schema(
              description =
                  "Where nodeMemoryReserveBytes comes from (qits-2939): TARGET when it is the"
                      + " target's own reserve an operator set, GLOBAL when it is the global"
                      + " qits.system.targets.node-memory-reserve",
              enumeration = {"TARGET", "GLOBAL"})
          String nodeMemoryReserveSource,
      @Schema(description = "When the runner last reported these") Instant reportedAt) {}

  /**
   * The three figures a target's slots total is chosen from (qits-2940), and which one it is. Always
   * present; a figure nobody gave is null.
   */
  @Schema(name = "TargetSlots")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Slots(
      @Schema(
              description =
                  "The operator's ceiling on the total (PATCH slots, or the slots a create or a"
                      + " registration token rotation named), 0..1024; null is none")
          Integer setting,
      @Schema(
              description =
                  "The most leases of one type the target's memory holds at the last"
                      + " recalculation: its capacity less its node memory reserve (and its builder"
                      + " for CI, or for every type once CI is reserved) over each type's last"
                      + " charge there, else the estate's newest; null when it reported no memory"
                      + " or no type has a price")
          Integer byMemory,
      @Schema(
              description =
                  "What the runner said in its last hello (QITS_SYSTEM_RUNNER_SLOTS); null before"
                      + " one")
          Integer reported,
      @Schema(
              description =
                  "Which figure slotsTotal is: SETTING when the setting is at or below byMemory"
                      + " (or byMemory is null), MEMORY when byMemory is below the setting (or there"
                      + " is no setting), REPORTED when both are null",
              enumeration = {"SETTING", "MEMORY", "REPORTED"})
          String source) {}

  @Schema(name = "Target")
  public record TargetDto(
      UUID id,
      String name,
      String description,
      @Schema(
              description =
                  "The effective slots total placement grants against (qits-2940): the smaller of"
                      + " slots.setting and slots.byMemory where either is known, else"
                      + " slots.reported, else 0")
          int slotsTotal,
      @Schema(description = "The figures slotsTotal is chosen from, and which one it is")
          Slots slots,
      @Schema(
              description =
                  "Slots reserved per type. Not a limit: a type may use more while shared"
                      + " (unreserved) slots are free")
          SlotCounts reservations,
      @Schema(
              description =
                  "The most leases per type the target runs at once; null is no ceiling. The"
                      + " limit a reservation is not: a type at its maximum waits however many"
                      + " shared slots are free")
          SlotCounts maximums,
      @Schema(description = "GRANTED, RUNNING and ENDING leases per type") SlotCounts used,
      Login login,
      String credentialVolume,
      @Schema(
              description =
                  "The manual fallback, run on the target's node: the sign-in doors need no shell."
                      + " Null until a loginState arrived on the current connection")
          String loginCommand,
      String kimiLoginCommand,
      @Schema(
              description =
                  "Whether a connection serves the target: it takes new leases. False while it"
                      + " upgrades (connectionState UPGRADING)")
          boolean connected,
      @Schema(
              description =
                  "Since when the target has held a socket without a break; null while it holds"
                      + " none. An upgrading runner holds one, so this keeps running through an"
                      + " upgrade")
          Instant connectedSince,
      @Schema(
              description =
                  "How the target's connection reads (qits-3630): CONNECTED when a connection"
                      + " serves it (connected true); UPGRADING when none does and an open"
                      + " connection was told to upgrade and drains: its runner is online, runs its"
                      + " leases to their end and takes no new ones until its successor says hello"
                      + " at the pin; DISCONNECTED otherwise",
              enumeration = {"CONNECTED", "UPGRADING", "DISCONNECTED"})
          String connectionState,
      @Schema(
              description =
                  "The runner version the upgrading connection said; null unless connectionState"
                      + " is UPGRADING")
          String upgradingFrom,
      @Schema(
              description =
                  "The pinned runner version the upgrading connection was told to upgrade to; null"
                      + " unless connectionState is UPGRADING")
          String upgradingTo,
      @Schema(
              description =
                  "When the upgrading connection was told to upgrade; null unless connectionState"
                      + " is UPGRADING")
          Instant upgradingSince,
      boolean quarantined,
      String quarantineReason,
      Instant quarantinedAt,
      String runnerVersion,
      @Schema(description = "The runner's hostname, from its hello; null before one") String hostname,
      @Schema(description = "docker info's engine ID, from the runner's hello; null before one")
          String engineId,
      boolean registered,
      Instant registeredAt,
      Instant lastSeenAt,
      Instant lastHealthCheckAt,
      Boolean lastHealthCheckOk,
      Instant createdAt,
      @Schema(description = "The node's memory and OOM kills, as its runner last reported them")
          Memory memory,
      @Schema(
              description =
                  "Whether the target keeps a node mirror (qits-3003): its runner runs a read-only"
                      + " git mirror and routes its leases' git reads through it while it is"
                      + " healthy. Set by PATCH gitMirror")
          boolean gitMirror,
      @Schema(
              description =
                  "Whether the target's node mirror caches artifacts (qits-3004): the same mirror"
                      + " keeps a read-through cache of qits-artifacts' registry and qits-mirror,"
                      + " and the runner routes its leases' maven, npm and go reads through it"
                      + " while it is healthy. Set by PATCH artifactsMirror")
          boolean artifactsMirror,
      @Schema(
              description =
                  "Whether the target's node mirror caches container images (qits-3005): the same"
                      + " mirror keeps a pull-through cache of qits-artifacts' registry and"
                      + " qits-mirror's image mirror, and the node's builder pulls through it first"
                      + " (reads only; pushes still go to the registry). Set by PATCH imageMirror")
          boolean imageMirror,
      @Schema(
              description =
                  "Each node mirror option's reset (qits-3021), by option: git, artifacts, images."
                      + " Asked by POST"
                      + " /system/api/targets/{id}/node-mirror/reset, applied by the runner at its"
                      + " next ack; the runner's nodeMirror health check reports the generation it"
                      + " applied")
          Map<String, MirrorReset> mirrorResets,
      @Schema(
              description =
                  "The release memory the target offers to RELEASE leases, in MB (qits-3371); null"
                      + " when it offers none. Set by PATCH releaseMemory")
          ReleaseMemory releaseMemory,
      @Schema(
              description =
                  "The newest lease the target's runner did not start within the granted deadline"
                      + " and was quarantined for (qits-3565); the gating starts health check fails"
                      + " until its cool-off has passed. Null when there was none")
          UnstartedLease unstartedLease) {}

  /**
   * The newest lease a target's runner did not start (qits-3565): which, when it was granted, and
   * when it was settled — the {@code starts} health check's cool-off counts from that.
   */
  @Schema(name = "TargetUnstartedLease")
  public record UnstartedLease(
      UUID leaseId,
      Instant grantedAt,
      @Schema(description = "When it was settled; the starts check's cool-off counts from it")
          Instant settledAt) {

    static UnstartedLease of(Target target) {
      return target.unstartedLeaseId == null
          ? null
          : new UnstartedLease(
              target.unstartedLeaseId, target.unstartedLeaseGrantedAt, target.unstartedLeaseAt);
    }
  }

  /**
   * A target's release memory (qits-3371): what it offers and what its RELEASE and IMAGE_BUILD
   * leases hold, in MB: the same figures placement reads (qits-3950).
   */
  @Schema(name = "TargetReleaseMemory")
  public record ReleaseMemory(
      @Schema(description = "The MB it offers; held back from the memory of every other lease")
          int total,
      @Schema(
              description =
                  "The MB its GRANTED, RUNNING and ENDING RELEASE and IMAGE_BUILD leases hold: each"
                      + " the larger of its MB and its container's memory limit (qits-3950)")
          int used,
      @Schema(description = "total less used, never below 0") int free,
      @Schema(
              description =
                  "How many release requests the target is given at once (qits-4005): as many as"
                      + " it builds at once, its total over the request estimate (qits-4016: the"
                      + " 75th percentile of the peaks of the newest 20 ended release requests, each"
                      + " missing one at release.image-build-memory), at most its CPU cores over"
                      + " release.cores-per-build, at least 1")
          int requestsAtOnce,
      @Schema(
              description =
                  "How many release requests the target holds provisioned now (qits-3950,"
                      + " qits-4019): the count requestsAtOnce bounds")
          int provisioned,
      @Schema(
              description =
                  "How many more release requests placement gives the target now (qits-4019):"
                      + " the same check that admits a request to it, asked once more for each, so"
                      + " never more than requestsAtOnce less provisioned, and fewer while its"
                      + " memory or its CPUs say no")
          int requestsFree) {

    /** {@code target}'s release memory as placement reads it; null when it offers none. */
    static ReleaseMemory of(Target target, TargetAllocation allocation) {
      if (target.maxReleaseMemory == null) {
        return null;
      }
      int total = target.maxReleaseMemory;
      int used = allocation.releaseUsed(target.id);
      return new ReleaseMemory(
          total,
          used,
          Math.max(0, total - used),
          allocation.requestsAtOnce(target),
          allocation.provisioned(target.id),
          allocation.requestsFree(target));
    }
  }

  /**
   * One node mirror option's reset (qits-3021): the generation the latest ask raised it to (0:
   * never asked) and when.
   */
  @Schema(name = "TargetMirrorReset")
  public record MirrorReset(
      @Schema(description = "Raised by each reset; 0 while none was asked") long generation,
      @Schema(description = "When the latest reset was asked; null while never") Instant requestedAt) {}

  @Schema(name = "TargetRegistration")
  public record TargetRegistrationDto(
      TargetDto target,
      @Schema(description = "The runner's one-use registration token. Returned once")
          String registrationToken,
      @Schema(
              description =
                  "The one line that installs the target's runner: it fetches install.sh with the"
                      + " registration token and pipes it into sudo sh. Returned once")
          String installLine) {
    @Override
    public String toString() {
      return "TargetRegistrationDto[target=" + (target == null ? null : target.id()) + "]";
    }
  }

  @Schema(name = "TargetRegistered")
  public record RegisteredTarget(
      String clientId, String secret, String tokenUrl, String audience, String socketUrl) {
    @Override
    public String toString() {
      return "RegisteredTarget[clientId=" + clientId + ", socketUrl=" + socketUrl + "]";
    }
  }

  @Schema(name = "TargetHealthCheckRequested")
  public record HealthCheckRequested(String requestId) {}

  /** qits-2022: never carries the stored subject, only that it matched. */
  @Schema(name = "TargetRegistrationCheck")
  public record RegistrationCheck(UUID targetId, String targetName) {}

  @Schema(name = "TargetSignIn")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record SignInView(
      UUID signInId,
      UUID targetId,
      @Schema(description = "claude or kimi") String harness,
      @Schema(
              description =
                  "STARTING, AWAITING_CODE (claude: open url, post the code it shows),"
                      + " AWAITING_BROWSER (kimi: open url, approve userCode), or the terminal"
                      + " SUCCEEDED, FAILED, EXPIRED, CANCELLED")
          String state,
      @Schema(description = "The browser url the CLI printed; null until it did") String url,
      @Schema(description = "Kimi Code's device code; null for claude") String userCode,
      @Schema(description = "Why, on a terminal state; else null") String detail,
      Instant startedAt,
      Instant updatedAt) {}

  @Schema(name = "Lease")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record LeaseDto(
      UUID id,
      SlotType slotType,
      String ownerApp,
      String ownerRef,
      UUID projectId,
      String workKey,
      UUID pinTargetId,
      UUID avoidTargetId,
      @Schema(
              description =
                  "The lease sends image builds to the target's shared builder (qits-2568);"
                      + " placement caps such leases per target at the builder gate's width plus"
                      + " one")
          boolean builds,
      UUID targetId,
      int priority,
      String state,
      @Schema(
              description =
                  "LeaseSpec{image, env, user, limits}; every env value reads \"<redacted>\","
                      + " the keys are kept. specHash is the stored spec's, unredacted")
          JsonNode spec,
      String specHash,
      JsonNode adopt,
      Integer exitCode,
      String detail,
      Instant requestedAt,
      Instant grantedAt,
      Instant startedAt,
      Instant endedAt,
      @Schema(
              description =
                  "Processes of this lease killed by any OOM killer (its container's cgroup"
                      + " memory.events oom_kill); the last sample is kept after it exits. Null"
                      + " until a runner reported one. docker reporting the container OOM-killed"
                      + " counts as at least one kill even when its last cgroup sample showed none"
                      + " (qits-2502)")
          Long oomKills,
      @Schema(
              description =
                  "LEASE (the lease hit its own memory limit) or NODE (the node or kernel ran out"
                      + " and the killer picked a process in this lease); null when oomKills is"
                      + " null or 0",
              enumeration = {"LEASE", "NODE"})
          String oomScope,
      @Schema(description = "The lease container's peak memory (memory.peak); null when unread")
          Long memoryPeakBytes,
      @Schema(description = "docker's State.OOMKilled of the lease's exited container; else null")
          Boolean oomKilled,
      @Schema(
              description =
                  "The lease container's --dns servers in order, as its runner last reported them;"
                      + " empty is the node's own resolvers, or no container (qits-2091)")
          List<String> resolvers,
      @Schema(
              description =
                  "The runner says the node now has a resolver (its tunnel's or the private"
                      + " edge's) this container lacks first; POST /leases/{id}/refresh recreates"
                      + " it")
          boolean resolversStale,
      @Schema(
              description =
                  "The refresh counter: each refresh raises it by one and the runner recreates the"
                      + " container, keeping its work volume; 0 is never refreshed")
          long generation,
      @Schema(
              description =
                  "The MB of release memory a RELEASE lease takes (qits-3371); 0 is a checkout or"
                      + " dependency step, which takes none. Null on every other type. Since"
                      + " qits-3601 what it holds now: a growth waiting for room is"
                      + " releaseMemoryRequested")
          Integer releaseMemory,
      @Schema(
              description =
                  "A growth of a RUNNING RELEASE lease still waiting for room in its target's"
                      + " release memory, in MB (qits-3601); null when none. The lease keeps"
                      + " RUNNING with releaseMemory meanwhile")
          Integer releaseMemoryRequested,
      @Schema(
              description =
                  "The container's memory limit in bytes, as its runner last applied and reported"
                      + " it (qits-3601); null until a runner reported one")
          Long memoryLimitBytes,
      @Schema(
              description =
                  "PREPARER for a target's standing release preparer (qits-3601); else null",
              enumeration = {"PREPARER"})
          String role,
      @Schema(
              description =
                  "The name of the repository a RELEASE lease is for, in its own project"
                      + " (qits-3545); else null")
          String repository,
      @Schema(
              description =
                  "Structured build specification of an IMAGE_BUILD lease (qits-3379); else null")
          JsonNode imageBuild,
      @Schema(
              description =
                  "Image digest built or pushed by an IMAGE_BUILD lease (qits-3379); else null")
          String digest) {}

  @Schema(name = "LeaseExec")
  public record ExecDto(
      @Schema(description = "The command's id", required = true) UUID id,
      @Schema(required = true) UUID leaseId,
      @Schema(
              description =
                  "The request it works for, rel-<request>: in a preparer the one it named, else"
                      + " null; in a request's lease that lease's")
          String workKey,
      @Schema(description = "What runs; a script is run as /bin/sh -c <wrapper> qits-step <script>")
          List<String> argv,
      @Schema(description = "The keys of its environment; the values are never stored or shown")
          List<String> envKeys,
      @Schema(description = "Where it runs; null is the default for the lease") String workdir,
      @Schema(description = "The caller's key for its start; null for none") String key,
      @Schema(
              description =
                  "RUNNING, EXITED (exitCode says how), FAILED (its shell died, its container was"
                      + " recreated, its lease stopped running, or it never started) or CANCELLED",
              enumeration = {"RUNNING", "EXITED", "FAILED", "CANCELLED"},
              required = true)
          String state,
      Integer exitCode,
      @Schema(
              description =
                  "The kernel's OOM killer ended it: exit 137 while the lease's OOM kill count"
                      + " rose. Null while it runs")
          Boolean oomKilled,
      String detail,
      @Schema(required = true) Instant createdAt,
      @Schema(description = "When its runner started it; null while it is being started")
          Instant startedAt,
      Instant endedAt) {}

  @Schema(name = "LeaseExecLogPage")
  public record ExecLogPageDto(
      @Schema(required = true) UUID execId,
      @Schema(
              description =
                  "The page: at most 256 KiB, whole lines while more follows, stdout and stderr"
                      + " joined. Every secret value of the command's and the lease's environment"
                      + " reads ***",
              required = true)
          String text,
      @Schema(
              description = "The byte offset after this page: pass it back as `cursor`",
              required = true)
          long cursor,
      @Schema(
              description =
                  "More of the log is there now. False: the page reaches its end so far; a running"
                      + " command may write more",
              required = true)
          boolean truncated) {}

  @Schema(name = "ReleasePreparer")
  public record ReleasePreparerDto(
      @Schema(description = "The application that owns the preparers; null when none was put")
          String ownerApp,
      @Schema(description = "LeaseSpec{image, env, user, limits}; env values read <redacted>")
          JsonNode spec,
      String specHash,
      Instant updatedAt,
      @Schema(description = "The preparer leases that have not ENDED, one per target at most")
          List<LeaseDto> leases) {}

  @Schema(name = "WorkVolume")
  public record WorkVolumeDto(
      String ownerApp,
      String workKey,
      UUID targetId,
      String volumeName,
      Instant purgeRequestedAt,
      @Schema(
              description =
                  "When the volume was lost with its target, offline past the grace (qits-3962);"
                      + " purge it and hold it again")
          Instant lostAt,
      @Schema(description = "Why it was lost: the target and since when it is offline")
          String lostDetail) {}

  /**
   * The image one slot type keeps warm (qits-1692): the newest released version of its slot image,
   * which every target that can run the type pulls ahead of its first lease.
   */
  @Schema(name = "WarmImage")
  public record WarmImageDto(
      SlotType slotType,
      @Schema(description = "The released package, as qits-ci names it: qits/workspace")
          String packageName,
      @Schema(description = "Its version, YYYY.MMDD.HHMMSS") String version,
      @Schema(description = "The full reference the estate carries: <configured image>:<version>")
          String image,
      @Schema(description = "When the newest release moved it here") Instant updatedAt) {}

  /**
   * How many leases of one slot type the targets can still grant (qits-2573): {@code GET
   * /system/api/targets/capacity}. The allocator's own rule, run over the queue as a pass would.
   */
  @Schema(name = "TargetCapacity")
  public record CapacityDto(
      SlotType slotType,
      @Schema(description = "Its GRANTED, RUNNING and ENDING leases on every target") int held,
      @Schema(description = "Its QUEUED leases") int queued,
      @Schema(
              description =
                  "How many more the targets would grant now, once the queue is placed: the sum of"
                      + " targets[].grantable")
          int grantable,
      @Schema(description = "One per target, by name") List<TargetCapacityDto> targets) {}

  /** One target's part of {@link CapacityDto}. */
  @Schema(name = "TargetCapacityEntry")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record TargetCapacityDto(
      UUID id,
      String name,
      @Schema(description = "Its GRANTED, RUNNING and ENDING leases of the type") int held,
      @Schema(description = "How many more of the type it would grant now") int grantable,
      @Schema(
              description =
                  "Why it grants no more: the allocator's refusal, as a queued lease's detail"
                      + " reads, such as 'target ws-proof runs its maximum of 3 WORKSPACE"
                      + " lease(s)'")
          String detail) {}

  // --- mapping ----------------------------------------------------------------------------------

  public TargetDto view(Target target, Map<SlotType, Integer> used) {
    TargetRegistry.Connection connection = registry.connection(target.id);
    return new TargetDto(
        target.id,
        target.name,
        target.description,
        target.slotsTotal,
        new Slots(
            target.slotsSetting,
            target.slotsByMemory,
            target.slotsReported,
            target.slotsSource().name()),
        SlotCounts.of(target.reservations()),
        SlotCounts.ofNullable(target.maximums()),
        SlotCounts.of(used == null ? Map.of() : used),
        new Login(
            target.loginClaude == null ? null : target.loginClaude.name(),
            target.loginKimi == null ? null : target.loginKimi.name(),
            target.loginCheckedAt),
        target.credentialVolume,
        loginCommand.claude(target),
        loginCommand.kimi(target),
        connection.state() == TargetRegistry.ConnectionState.CONNECTED,
        registry.connectedSince(target.id),
        connection.state().name(),
        connection.upgradingFrom(),
        connection.upgradingTo(),
        connection.upgradingSince(),
        target.quarantined(),
        target.quarantineReason,
        target.quarantinedAt,
        target.runnerVersion,
        capability(target, "hostname"),
        capability(target, "engineId"),
        target.registered(),
        target.registeredAt,
        target.lastSeenAt,
        target.lastHealthCheckAt,
        target.lastHealthCheckOk,
        target.createdAt,
        new Memory(
            target.nodeOomKills,
            target.kernelOomKills,
            target.memoryMaxBytes,
            target.memoryTotalBytes,
            target.builderMemoryBytes,
            target.builderConcurrentBuilds,
            target.memoryAvailableBytes,
            target.swapTotalBytes,
            target.swapFreeBytes,
            target.memoryPressureFullAvg300,
            allocation.nodeMemoryReserve(target),
            target.nodeMemoryReserveBytes != null ? "TARGET" : "GLOBAL",
            target.memoryReportedAt),
        target.gitMirror,
        target.artifactsMirror,
        target.imageMirror,
        mirrorResets(target),
        ReleaseMemory.of(target, allocation),
        UnstartedLease.of(target));
  }

  /**
   * The view's {@code mirrorResets}: git, then artifacts (qits-3004), then images (qits-3005), in
   * that order.
   */
  private static Map<String, MirrorReset> mirrorResets(Target target) {
    Map<String, MirrorReset> resets = new LinkedHashMap<>();
    resets.put(
        Targets.NODE_MIRROR_GIT,
        new MirrorReset(target.nodeMirrorGitResetGeneration, target.nodeMirrorGitResetAt));
    resets.put(
        Targets.NODE_MIRROR_ARTIFACTS,
        new MirrorReset(
            target.nodeMirrorArtifactsResetGeneration, target.nodeMirrorArtifactsResetAt));
    resets.put(
        Targets.NODE_MIRROR_IMAGES,
        new MirrorReset(target.nodeMirrorImagesResetGeneration, target.nodeMirrorImagesResetAt));
    return resets;
  }

  /** One text member of the target's recorded {@code hello} capabilities, or null. */
  static String capability(Target target, String name) {
    JsonNode capabilities = LeaseSpecs.parse(target.capabilities);
    JsonNode value = capabilities == null ? null : capabilities.get(name);
    return value == null || value.isNull() || !value.isValueNode() ? null : value.asText();
  }

  public TargetDto view(Target target) {
    return view(target, targets.used().getOrDefault(target.id, Map.of()));
  }

  public static SignInView view(TargetSignIns.View signIn) {
    return new SignInView(
        signIn.signInId(),
        signIn.targetId(),
        signIn.harness(),
        signIn.state().name(),
        signIn.url(),
        signIn.userCode(),
        signIn.detail(),
        signIn.startedAt(),
        signIn.updatedAt());
  }

  public static LeaseDto view(Lease lease) {
    return new LeaseDto(
        lease.id,
        lease.slotType,
        lease.ownerApp,
        lease.ownerRef,
        lease.projectId,
        lease.workKey,
        lease.pinTargetId,
        lease.avoidTargetId,
        lease.builds,
        lease.targetId,
        lease.priority,
        lease.state.name(),
        LeaseSpecs.redacted(LeaseSpecs.parse(lease.spec)),
        lease.specHash,
        LeaseSpecs.parse(lease.adopt),
        lease.exitCode,
        lease.detail,
        lease.requestedAt,
        lease.grantedAt,
        lease.startedAt,
        lease.endedAt,
        lease.oomKills,
        lease.oomScope(),
        lease.memoryPeakBytes,
        lease.oomKilled,
        Leases.resolvers(lease.resolvers),
        lease.resolversStale,
        lease.generation,
        lease.releaseMemory,
        lease.releaseMemoryRequested,
        lease.memoryLimitBytes,
        lease.role,
        lease.repository,
        LeaseSpecs.parse(lease.imageBuild),
        lease.digest);
  }

  public static ExecDto view(eu.wohlben.qits.system.targets.entity.LeaseExec row) {
    return new ExecDto(
        row.id,
        row.leaseId,
        row.workKey,
        eu.wohlben.qits.system.targets.runner.LeaseCommands.strings(row.argv),
        eu.wohlben.qits.system.targets.runner.LeaseCommands.strings(row.envKeys),
        row.workdir,
        row.startKey,
        row.state,
        row.exitCode,
        row.oomKilled,
        row.detail,
        row.createdAt,
        row.startedAt,
        row.endedAt);
  }

  public static ReleasePreparerDto view(
      eu.wohlben.qits.system.targets.control.ReleasePreparers.View view) {
    var row = view.row();
    return new ReleasePreparerDto(
        row == null ? null : row.ownerApp,
        row == null ? null : LeaseSpecs.redacted(LeaseSpecs.parse(row.spec)),
        row == null ? null : row.specHash,
        row == null ? null : row.updatedAt,
        view.leases().stream().map(TargetViews::view).toList());
  }

  public static WarmImageDto view(WarmImage row) {
    return new WarmImageDto(row.slotType, row.packageName, row.version, row.image, row.updatedAt);
  }
}
