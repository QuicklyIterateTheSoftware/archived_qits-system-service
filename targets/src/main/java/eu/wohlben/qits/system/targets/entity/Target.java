package eu.wohlben.qits.system.targets.entity;

import eu.wohlben.qits.eventstream.CausationStamp;
import eu.wohlben.qits.eventstream.CausedRow;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** An execution target: one machine, one qits-system-runner, a number of typed slots. */
@Entity
@Table(name = "target")
@EntityListeners(CausationStamp.class)
public class Target extends PanacheEntityBase implements CausedRow {

  @Id public UUID id;

  @Column(nullable = false)
  public String name;

  public String description;

  /**
   * The target's effective total (qits-2940), what placement, the ack and every view read: the
   * smaller of {@link #slotsSetting} and {@link #slotsByMemory} where either is known, else {@link
   * #slotsReported} (else 0). Written only by {@code control.Targets}' recalculation.
   */
  @Column(name = "slots_total", nullable = false)
  public int slotsTotal;

  /** What the runner said in its last {@code hello} ({@code QITS_SYSTEM_RUNNER_SLOTS}); null before one. */
  @Column(name = "slots_reported")
  public Integer slotsReported;

  /** The ceiling an operator set (PATCH {@code slots}, qits-2940); null is none. */
  @Column(name = "slots_setting")
  public Integer slotsSetting;

  /**
   * The most leases of one type the target's memory holds, as last derived ({@code
   * SlotAllocator.slotsByMemory}, qits-2940); null when it could not be: no memory reported, or no
   * price for any type it may take.
   */
  @Column(name = "slots_by_memory")
  public Integer slotsByMemory;

  @Column(name = "reserved_ci", nullable = false)
  public int reservedCi;

  @Column(name = "reserved_workspace", nullable = false)
  public int reservedWorkspace;

  @Column(name = "reserved_desk", nullable = false)
  public int reservedDesk;

  @Column(name = "reserved_agent", nullable = false)
  public int reservedAgent;

  /** The most CI leases this target runs at once; null is no ceiling (qits-1813). */
  @Column(name = "max_ci")
  public Integer maxCi;

  /** The most WORKSPACE leases this target runs at once; null is no ceiling. */
  @Column(name = "max_workspace")
  public Integer maxWorkspace;

  /** The most DESK leases this target runs at once; null is no ceiling. */
  @Column(name = "max_desk")
  public Integer maxDesk;

  /** The most AGENT leases this target runs at once; null is no ceiling. */
  @Column(name = "max_agent")
  public Integer maxAgent;

  /**
   * The release memory this target offers, in MB (qits-3371); null offers none. RELEASE leases take
   * it by the MB, and placement holds it back from the memory of every other lease.
   */
  @Column(name = "max_release_memory")
  public Integer maxReleaseMemory;

  /** {@link #maxReleaseMemory} in bytes; 0 when none is offered. */
  public long releaseMemoryBytes() {
    return maxReleaseMemory == null ? 0L : Math.max(0, maxReleaseMemory) * Lease.MB;
  }

  /** The {@code hello} capabilities extension as the runner sent it. */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(columnDefinition = "jsonb")
  public String capabilities;

  /** The credential volume the runner actually mounts, from its {@code loginState}. */
  @Column(name = "credential_volume")
  public String credentialVolume;

  @Enumerated(EnumType.STRING)
  @Column(name = "login_claude")
  public LoginValue loginClaude;

  @Enumerated(EnumType.STRING)
  @Column(name = "login_kimi")
  public LoginValue loginKimi;

  @Column(name = "login_checked_at")
  public Instant loginCheckedAt;

  @Column(name = "registration_token_id")
  public String registrationTokenId;

  @Column(name = "registration_token_subject")
  public String registrationTokenSubject;

  @Column(name = "client_id")
  public String clientId;

  @Column(name = "quarantined_at")
  public Instant quarantinedAt;

  @Column(name = "quarantine_reason")
  public String quarantineReason;

  @Column(name = "last_health_check_at")
  public Instant lastHealthCheckAt;

  @Column(name = "last_health_check_ok")
  public Boolean lastHealthCheckOk;

  /** The newest settled health report, {@code {at, ok, detail, requestId, checks[]}}. */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(columnDefinition = "jsonb")
  public String health;

  /**
   * How many RUNNING CI leases in a row their owner ended as {@code never-dialled-back}: the ci
   * daemon never registered (qits-1809). Any other end of a RUNNING CI lease, and a greenlight,
   * reset it to 0.
   */
  @Column(name = "dialback_failures", nullable = false)
  public int dialbackFailures;

  /** When the newest of those ended; the {@code dialback} check's cool-off counts from it. */
  @Column(name = "dialback_failed_at")
  public Instant dialbackFailedAt;

  /**
   * The newest lease its runner did not start within {@code qits.system.leases.granted-deadline}
   * and the grace after the nudge, settled with the target quarantined (qits-3565); null when none
   * was. The {@code starts} check names it.
   */
  @Column(name = "unstarted_lease_id")
  public UUID unstartedLeaseId;

  /** When that lease was granted. */
  @Column(name = "unstarted_lease_granted_at")
  public Instant unstartedLeaseGrantedAt;

  /** When that lease was settled; the {@code starts} check's cool-off counts from it. */
  @Column(name = "unstarted_lease_at")
  public Instant unstartedLeaseAt;

  /**
   * The node's OOM kills as its runner last reported them (qits-1818): its cgroup tree's root
   * {@code memory.events} {@code oom_kill}; null on a bare host, whose root has none.
   */
  @Column(name = "node_oom_kills")
  public Long nodeOomKills;

  /** The kernel's own count ({@code /proc/vmstat} {@code oom_kill}): the whole physical host's. */
  @Column(name = "kernel_oom_kills")
  public Long kernelOomKills;

  /** The node's memory limit (its root {@code memory.max}); null when none or unreadable. */
  @Column(name = "memory_max_bytes")
  public Long memoryMaxBytes;

  /**
   * The node's physical memory as its runner last reported it (qits-2362): {@code /proc/meminfo}
   * {@code MemTotal}; null when unreadable or before a runner reported it. Placement sizes the node
   * by the smaller of this and {@link #memoryMaxBytes}, so a root without a limit is still sized.
   */
  @Column(name = "memory_total_bytes")
  public Long memoryTotalBytes;

  /**
   * The memory cap of the target's shared buildkitd as its runner last reported it (qits-2503):
   * {@code BUILDER_CONCURRENT_BUILDS × 8 GiB}. Image builds a CI lease sends there run in the
   * builder's cgroup, outside the lease's own limit, so placement charges this on a target that
   * takes CI. Null before a runner reported it, or from a runner too old to.
   */
  @Column(name = "builder_memory_bytes")
  public Long builderMemoryBytes;

  /**
   * How many image builds the target's builder gate lets onto its buildkitd at once, as its runner
   * last reported it (qits-2568, {@code node.builderConcurrentBuilds}). Placement grants a CI lease
   * that builds only while fewer than this plus one such leases occupy the target. Null before a
   * runner reported it, or from a runner too old to: then nothing is capped.
   */
  @Column(name = "builder_concurrent_builds")
  public Integer builderConcurrentBuilds;

  /**
   * The host's available memory ({@code /proc/meminfo} {@code MemAvailable}) as the runner last
   * reported it (qits-2844). The runner's container reads the host's {@code /proc/meminfo}, so this
   * is the physical host's figure, not the node's cgroup's. Shown only; placement does not read it.
   * Null before a runner reported it, or from a runner too old to.
   */
  @Column(name = "memory_available_bytes")
  public Long memoryAvailableBytes;

  /** The host's swap ({@code /proc/meminfo} {@code SwapTotal}), as {@link #memoryAvailableBytes}. */
  @Column(name = "swap_total_bytes")
  public Long swapTotalBytes;

  /** The host's free swap ({@code /proc/meminfo} {@code SwapFree}), as {@link #memoryAvailableBytes}. */
  @Column(name = "swap_free_bytes")
  public Long swapFreeBytes;

  /**
   * The host's memory pressure ({@code /proc/pressure/memory} {@code full avg300}, 0–100: the share
   * of the last five minutes every non-idle task stalled on memory), as {@link #memoryAvailableBytes}.
   */
  @Column(name = "memory_pressure_full_avg300")
  public Double memoryPressureFullAvg300;

  /** The node's online CPUs ({@code node.cpuCount}, qits-3958); null when not reported. */
  @Column(name = "cpu_count")
  public Integer cpuCount;

  /**
   * The node's 1-minute load average ({@code node.cpuLoad1}, qits-3958); null when not reported.
   * Release work waits while it is at least {@link #cpuCount}.
   */
  @Column(name = "cpu_load")
  public Double cpuLoad;

  /**
   * The memory placement holds back on this target for the node's own processes, in bytes, set by
   * an operator (qits-2844); null is {@code qits.system.targets.node-memory-reserve}. The platform
   * host runs the platform's own services beside its leases, which the global reserve does not
   * cover.
   */
  @Column(name = "node_memory_reserve_bytes")
  public Long nodeMemoryReserveBytes;

  /** When those last arrived; null before a runner reported any. */
  @Column(name = "memory_reported_at")
  public Instant memoryReportedAt;

  /**
   * Whether the target keeps a node mirror (qits-3003): its runner runs a read-only git mirror and
   * routes its leases' git reads through it. Set by an operator (PATCH {@code gitMirror}); the
   * runner learns it from every {@code ack}. On only while {@link #nodeMirrorClientId} is set.
   */
  @Column(name = "git_mirror", nullable = false)
  public boolean gitMirror;

  /**
   * Whether the target's node mirror caches artifacts (qits-3004): the same mirror container keeps
   * a read-through cache of qits-artifacts' registry and qits-mirror, and the runner routes its
   * leases' maven, npm and go reads through it. Set by an operator (PATCH {@code
   * artifactsMirror}); the runner learns it from every {@code ack}. On only while {@link
   * #nodeMirrorClientId} is set.
   */
  @Column(name = "artifacts_mirror", nullable = false)
  public boolean artifactsMirror;

  /**
   * Whether the target's node mirror caches container images (qits-3005): the same mirror container
   * keeps a pull-through cache of qits-artifacts' registry and qits-mirror's image mirror, and the
   * node's builder lists it first among its registry mirrors (reads only; pushes still go to the
   * registry). Set by an operator (PATCH {@code imageMirror}); the runner learns it from every
   * {@code ack}. On only while {@link #nodeMirrorClientId} is set.
   */
  @Column(name = "image_mirror", nullable = false)
  public boolean imageMirror;

  /**
   * The qits-idp client commissioned for the mirror (kind {@code node-mirror}), held while {@link
   * #gitMirror}, {@link #artifactsMirror} or {@link #imageMirror} is on; null while all are off.
   */
  @Column(name = "node_mirror_client_id")
  public String nodeMirrorClientId;

  /**
   * That client's secret, which qits-idp answers once and every {@code ack} hands the runner again.
   * Read only to build the ack: never a view, a log line or an event.
   */
  @Column(name = "node_mirror_client_secret")
  public String nodeMirrorClientSecret;

  /**
   * The git mirror's reset generation (qits-3021): raised by each {@code POST
   * /system/api/targets/{id}/node-mirror/reset}, carried by every {@code ack} as {@code
   * nodeMirrorResets.git} (left out while 0), applied by the runner when newer than the one it last
   * applied. Asked whether the option is on or off.
   */
  @Column(name = "node_mirror_git_reset_generation", nullable = false)
  public long nodeMirrorGitResetGeneration;

  /** When {@link #nodeMirrorGitResetGeneration} was last raised; null while never. */
  @Column(name = "node_mirror_git_reset_at")
  public Instant nodeMirrorGitResetAt;

  /**
   * The artifacts cache's reset generation (qits-3004), as {@link #nodeMirrorGitResetGeneration} is
   * the git mirror's: carried by every {@code ack} as {@code nodeMirrorResets.artifacts} while above
   * 0.
   */
  @Column(name = "node_mirror_artifacts_reset_generation", nullable = false)
  public long nodeMirrorArtifactsResetGeneration;

  /** When {@link #nodeMirrorArtifactsResetGeneration} was last raised; null while never. */
  @Column(name = "node_mirror_artifacts_reset_at")
  public Instant nodeMirrorArtifactsResetAt;

  /**
   * The image cache's reset generation (qits-3005), as {@link #nodeMirrorGitResetGeneration} is the
   * git mirror's: carried by every {@code ack} as {@code nodeMirrorResets.images} while above 0.
   */
  @Column(name = "node_mirror_images_reset_generation", nullable = false)
  public long nodeMirrorImagesResetGeneration;

  /** When {@link #nodeMirrorImagesResetGeneration} was last raised; null while never. */
  @Column(name = "node_mirror_images_reset_at")
  public Instant nodeMirrorImagesResetAt;

  @Column(name = "runner_version")
  public String runnerVersion;

  @Column(name = "registered_at")
  public Instant registeredAt;

  @Column(name = "last_seen_at")
  public Instant lastSeenAt;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;

  @Column(name = "causation_id")
  public UUID causationId;

  @Override
  public UUID causationId() {
    return causationId;
  }

  @Override
  public void causationId(UUID id) {
    this.causationId = id;
  }

  public boolean registered() {
    return clientId != null;
  }

  public boolean quarantined() {
    return quarantinedAt != null;
  }

  /** Either harness is signed in: the sign-in gate for WORKSPACE, DESK and AGENT leases. */
  public boolean signedIn() {
    return loginClaude == LoginValue.PRESENT || loginKimi == LoginValue.PRESENT;
  }

  public Map<SlotType, Integer> reservations() {
    Map<SlotType, Integer> reservations = new EnumMap<>(SlotType.class);
    reservations.put(SlotType.CI, reservedCi);
    reservations.put(SlotType.WORKSPACE, reservedWorkspace);
    reservations.put(SlotType.DESK, reservedDesk);
    reservations.put(SlotType.AGENT, reservedAgent);
    return reservations;
  }

  /** The ceilings per type; a null value (the type is always present as a key) is no ceiling. */
  public Map<SlotType, Integer> maximums() {
    Map<SlotType, Integer> maximums = new EnumMap<>(SlotType.class);
    maximums.put(SlotType.CI, maxCi);
    maximums.put(SlotType.WORKSPACE, maxWorkspace);
    maximums.put(SlotType.DESK, maxDesk);
    maximums.put(SlotType.AGENT, maxAgent);
    return maximums;
  }

  /** Where the effective total comes from: the setting, the memory, or the runner's hello. */
  public enum SlotsSource {
    SETTING,
    MEMORY,
    REPORTED
  }

  /**
   * The effective total of {@code setting}, {@code byMemory} and {@code reported} (qits-2940): the
   * smaller of the first two that are known, else {@code reported}, else 0; never below 0.
   */
  public static int effectiveSlots(Integer setting, Integer byMemory, Integer reported) {
    Integer chosen;
    if (setting != null && byMemory != null) {
      chosen = Math.min(setting, byMemory);
    } else if (setting != null) {
      chosen = setting;
    } else if (byMemory != null) {
      chosen = byMemory;
    } else {
      chosen = reported;
    }
    return chosen == null ? 0 : Math.max(0, chosen);
  }

  /**
   * Which figure {@link #effectiveSlots} chose: {@code SETTING} when the setting is at or below the
   * memory's (or the memory derived none), {@code MEMORY} when the memory's is below the setting (or
   * there is no setting), {@code REPORTED} when there is neither.
   */
  public static SlotsSource slotsSource(Integer setting, Integer byMemory) {
    if (setting != null && (byMemory == null || setting <= byMemory)) {
      return SlotsSource.SETTING;
    }
    return byMemory != null ? SlotsSource.MEMORY : SlotsSource.REPORTED;
  }

  /** {@link #slotsSource(Integer, Integer)} of this row. */
  public SlotsSource slotsSource() {
    return slotsSource(slotsSetting, slotsByMemory);
  }

  public int reservationsSum() {
    return reservedCi + reservedWorkspace + reservedDesk + reservedAgent;
  }
}
