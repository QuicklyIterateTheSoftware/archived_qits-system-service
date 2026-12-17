package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The lease rows: an owner's requests, and the runner's reports of what became of them. Every
 * method is its own {@code requiringNew} transaction; every state change is announced ({@link
 * TargetEvents#leaseChanged}) after it committed, and every change that can move a grant asks
 * {@link TargetAllocation} for a pass.
 *
 * <p><b>One writer at a time per lease row.</b> Every transaction here that changes a lease reads
 * it {@code SELECT … FOR UPDATE} first — an owner's end or roll by id, a runner's inventory every
 * lease of its target in id order — and {@link TargetAllocation} locks the queue the same way, so two
 * writers never both read a row and the later commit silently undo the earlier's transition: the
 * second waits, then decides on what the first wrote (the rows carry no version column, so without
 * the lock the last writer would win). A row a concurrent writer moved out of the query's states is
 * skipped once the lock is granted, which is postgres' read-committed re-check.
 *
 * <p><b>The owner is the caller's application</b>, resolved by {@link OwnerIdentity} before any of
 * this is reached; a lease of another owner is 403 {@link TargetRefusal#NOT_YOUR_LEASE} to every
 * write. The one door past it is an operator's end ({@link #endByOperator}), which the controller
 * takes for a caller holding an operator role, and which leaves a {@code target_audit} row.
 */
@ApplicationScoped
public class Leases {

  private static final Logger LOG = Logger.getLogger(Leases.class);

  /**
   * A work key: it becomes part of a docker volume name. {@code ws-<rowId>}, {@code desk-<id>},
   * {@code agent-<id>}.
   */
  public static final Pattern WORK_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");

  /** A docker container or volume name, as an {@code adopt} member may carry it. */
  static final Pattern DOCKER_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,254}");

  public static final int OWNER_REF_MAX = 255;

  @Inject TargetsConfig config;

  @Inject TargetEvents events;

  @Inject TargetAllocation allocation;

  @Inject TargetAuditLog audit;

  @Inject Targets targets;

  @Inject TargetPresence presence;

  /**
   * What an owner asks for. {@code spec} is checked by {@link LeaseSpecs#require}; {@code
   * avoidTargetId} is a soft preference the allocator honours for an unpinned lease (qits-2382);
   * {@code builds} says the lease sends image builds to the target's builder (qits-2568), and is
   * kept only on a CI lease; {@code releaseMemory} is the MB of release memory a RELEASE lease takes
   * (qits-3371), 0 for a checkout or dependency step, and null on every other type.
   */
  public record NewLease(
      SlotType slotType,
      String ownerRef,
      UUID projectId,
      String workKey,
      int priority,
      JsonNode spec,
      UUID pinTargetId,
      Map<String, String> adopt,
      UUID avoidTargetId,
      boolean builds,
      Integer releaseMemory,
      Repository repository,
      JsonNode imageBuild) {

    /** A lease without an imageBuild: the shape before qits-3379. */
    public NewLease(
        SlotType slotType,
        String ownerRef,
        UUID projectId,
        String workKey,
        int priority,
        JsonNode spec,
        UUID pinTargetId,
        Map<String, String> adopt,
        UUID avoidTargetId,
        boolean builds,
        Integer releaseMemory,
        Repository repository) {
      this(
          slotType, ownerRef, projectId, workKey, priority, spec, pinTargetId, adopt, avoidTargetId,
          builds, releaseMemory, repository, null);
    }

    /** A lease that names no repository: the shape before qits-3545. */
    public NewLease(
        SlotType slotType,
        String ownerRef,
        UUID projectId,
        String workKey,
        int priority,
        JsonNode spec,
        UUID pinTargetId,
        Map<String, String> adopt,
        UUID avoidTargetId,
        boolean builds,
        Integer releaseMemory) {
      this(
          slotType, ownerRef, projectId, workKey, priority, spec, pinTargetId, adopt, avoidTargetId,
          builds, releaseMemory, null);
    }

    /** A lease that takes no release memory. */
    public NewLease(
        SlotType slotType,
        String ownerRef,
        UUID projectId,
        String workKey,
        int priority,
        JsonNode spec,
        UUID pinTargetId,
        Map<String, String> adopt,
        UUID avoidTargetId,
        boolean builds) {
      this(
          slotType, ownerRef, projectId, workKey, priority, spec, pinTargetId, adopt, avoidTargetId,
          builds, null);
    }

    /** A lease that builds no image. */
    public NewLease(
        SlotType slotType,
        String ownerRef,
        UUID projectId,
        String workKey,
        int priority,
        JsonNode spec,
        UUID pinTargetId,
        Map<String, String> adopt,
        UUID avoidTargetId) {
      this(
          slotType, ownerRef, projectId, workKey, priority, spec, pinTargetId, adopt, avoidTargetId,
          false);
    }
  }

  /**
   * The repository a RELEASE lease is for (qits-3545): its project and its name. The runner mounts
   * that repository's objects from the node git mirror into the lease, read-only, when the mirror
   * holds it.
   */
  public record Repository(UUID projectId, String name) {}

  /**
   * One path segment, as the node git mirror keeps a repository ({@code <projectId>/<name>.git}):
   * letters, digits, {@code . _ -}, never leading with a dot. The runner protocol's {@code
   * LeaseRepository.SEGMENT}.
   */
  static final java.util.regex.Pattern REPOSITORY_NAME =
      java.util.regex.Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,199}");

  /**
   * A RELEASE lease's repository, checked (qits-3545): absent is none. Only a RELEASE lease names
   * one (400), or an IMAGE_BUILD lease that builds from git ({@link #requireGitBuild}, qits-3952), with a name the mirror can hold (400), and only of the lease's own project: 403
   * {@link TargetRefusal#REPOSITORY_NOT_IN_PROJECT} when the lease names no project or another
   * one. Repository code is trusted (owner ruling 2026-12-09), so this is the only wall: a lease
   * never reads another project's repositories.
   */
  static void requireRepository(NewLease request) {
    Repository repository = request.repository();
    if (repository == null) {
      return;
    }
    if (request.slotType() == SlotType.IMAGE_BUILD) {
      requireGitBuild(request);
    } else if (request.slotType() != SlotType.RELEASE) {
      throw TargetRefusal.badRequest("Only a RELEASE or IMAGE_BUILD lease names a repository");
    }
    String name = repository.name();
    if (name == null || !REPOSITORY_NAME.matcher(name).matches() || name.endsWith(".git")) {
      throw TargetRefusal.badRequest(
          "A repository name is a letter, digit, '_' or '-', then up to 199 letters, digits, '.',"
              + " '_' or '-', and does not end in .git; not "
              + name);
    }
    if (request.projectId() == null
        || repository.projectId() == null
        || !request.projectId().equals(repository.projectId())) {
      throw TargetRefusal.forbidden(
          TargetRefusal.REPOSITORY_NOT_IN_PROJECT,
          "A lease names only a repository of its own project: the lease's project is "
              + request.projectId()
              + ", the repository's "
              + repository.projectId());
    }
  }

  /** qits-3952: the spec variables that say where a git-context image build fetches from. */
  static final String GIT_URL = "QITS_IMAGE_BUILD_GIT_URL";

  static final String GIT_SHA = "QITS_IMAGE_BUILD_GIT_SHA";
  static final String GIT_TOKEN = "QITS_IMAGE_BUILD_GIT_TOKEN";

  private static final java.util.regex.Pattern COMMIT = java.util.regex.Pattern.compile("[0-9a-f]{40}");

  /**
   * An IMAGE_BUILD lease that names a repository builds from the git host (qits-3952), not from its
   * work volume, so it is placed on any release target. 400 unless its build names no worktree and
   * no output directory (no volume holds either) and its spec names the https address, the commit
   * and the token. The runner checks them again.
   */
  static void requireGitBuild(NewLease request) {
    JsonNode build = request.imageBuild();
    if (build != null && (hasText(build, "worktree") || hasText(build, "outputDir"))) {
      throw TargetRefusal.badRequest(
          "An image build from the git host names no worktree and no outputDir: no volume holds"
              + " them");
    }
    JsonNode env = request.spec() == null ? null : request.spec().get("env");
    String url = env == null || !env.hasNonNull(GIT_URL) ? "" : env.get(GIT_URL).asText();
    String sha = env == null || !env.hasNonNull(GIT_SHA) ? "" : env.get(GIT_SHA).asText();
    if (!url.startsWith("https://")
        || !COMMIT.matcher(sha).matches()
        || env == null
        || !env.hasNonNull(GIT_TOKEN)
        || env.get(GIT_TOKEN).asText().isBlank()) {
      throw TargetRefusal.badRequest(
          "An image build from the git host names an https address, a commit and a token in "
              + GIT_URL
              + ", "
              + GIT_SHA
              + " and "
              + GIT_TOKEN);
    }
  }

  private static boolean hasText(JsonNode node, String field) {
    return node.hasNonNull(field) && !node.get(field).asText().isBlank();
  }

  /**
   * 409 {@link TargetRefusal#RELEASE_ISOLATION_UNSUPPORTED} when {@code spec} names a mount policy
   * (qits-3510) and the target its lease runs on is known — {@code placedOn}, else its work
   * volume's, else its pin — and that target's runner does not report {@code releaseIsolation}. A
   * target not known yet is the allocation pass's to judge, which leaves the lease QUEUED until its
   * target can honour it ({@link TargetAllocation}).
   */
  static void requireIsolationWhereKnown(
      JsonNode spec, String ownerApp, String workKey, UUID pinTargetId, UUID placedOn) {
    if (ReleaseIsolation.mountPolicy(spec) == null) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              UUID targetId = placedOn;
              if (targetId == null && workKey != null) {
                var volume =
                    eu.wohlben.qits.system.targets.entity.WorkVolume
                        .<eu.wohlben.qits.system.targets.entity.WorkVolume>findById(
                            new eu.wohlben.qits.system.targets.entity.WorkVolume.Key(
                                ownerApp, workKey));
                targetId = volume == null ? null : volume.targetId;
              }
              if (targetId == null) {
                targetId = pinTargetId;
              }
              eu.wohlben.qits.system.targets.entity.Target target =
                  targetId == null
                      ? null
                      : eu.wohlben.qits.system.targets.entity.Target
                          .<eu.wohlben.qits.system.targets.entity.Target>findById(targetId);
              if (target != null) {
                ReleaseIsolation.require(target, "A lease with spec.mountPolicy");
              }
            });
  }

  /**
   * A listing's filter; null members filter nothing, except {@code state}: null is every state but
   * ENDED (qits-3035). An ENDED lease is listed only when the caller names that state. {@code
   * ownerApp} null is every owner.
   */
  public record Filter(LeaseState state, SlotType slotType, UUID targetId, String ownerApp) {}

  // --- the owner's doors ------------------------------------------------------------------------

  /**
   * A QUEUED lease for {@code ownerApp}.
   *
   * @throws TargetRefusal 400 for a malformed request, 409 {@link TargetRefusal#LEASE_EXISTS} while
   *     the owner holds a live lease for the same {@code ownerRef}
   */
  public Lease create(String ownerApp, NewLease request) {
    if (request.slotType() == null) {
      throw TargetRefusal.badRequest("A lease needs a slotType: CI, WORKSPACE, DESK or AGENT");
    }
    if (request.ownerRef() == null
        || request.ownerRef().isBlank()
        || request.ownerRef().length() > OWNER_REF_MAX) {
      throw TargetRefusal.badRequest(
          "A lease needs an ownerRef of at most " + OWNER_REF_MAX + " characters");
    }
    if (request.workKey() != null && !WORK_KEY.matcher(request.workKey()).matches()) {
      throw TargetRefusal.badRequest(
          "A work key is a letter or digit, then up to 127 letters, digits, '.', '_' or '-'");
    }
    if (request.slotType() == SlotType.CI && request.workKey() != null) {
      throw TargetRefusal.badRequest("A CI lease keeps no work volume, so it takes no workKey");
    }
    requireReleaseMemory(request);
    // qits-3886: an IMAGE_BUILD lease always reserves builder memory; none or 0 is the default.
    Integer releaseMemory = releaseMemoryOf(request, config.release().imageBuildMemory());
    requireRepository(request);
    JsonNode imageBuild = requireImageBuild(request);
    Map<String, String> adopt = requireAdopt(request.adopt(), request.workKey());
    ObjectNode spec =
        releaseLimit(
            LeaseSpecs.require(request.spec(), request.slotType(), config.slotImages()),
            request.slotType(),
            releaseMemory);
    requireIsolationWhereKnown(spec, ownerApp, request.workKey(), request.pinTargetId(), null);
    Lease created;
    try {
      created =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    if (Lease.count(
                            "ownerApp = ?1 and ownerRef = ?2 and state <> ?3",
                            ownerApp,
                            request.ownerRef(),
                            LeaseState.ENDED)
                        > 0) {
                      throw leaseExists(ownerApp, request.ownerRef());
                    }
                    requireVolumeNotLost(ownerApp, request.workKey());
                    requireVolumeTargetTakesIt(ownerApp, request.slotType(), request.workKey());
                    Lease lease = new Lease();
                    lease.id = Ids.newId();
                    lease.slotType = request.slotType();
                    lease.ownerApp = ownerApp;
                    lease.ownerRef = request.ownerRef();
                    lease.projectId = request.projectId();
                    lease.workKey = request.workKey();
                    lease.repository =
                        request.repository() == null ? null : request.repository().name();
                    lease.imageBuild =
                        imageBuild == null ? null : LeaseSpecs.text(LeaseSpecs.canonical(imageBuild));
                    lease.pinTargetId = request.pinTargetId();
                    lease.avoidTargetId = request.avoidTargetId();
                    // qits-2568: only CI sends image builds; on any other type the flag is dropped.
                    lease.builds = request.builds() && request.slotType() == SlotType.CI;
                    lease.releaseMemory = releaseMemory;
                    lease.priority = request.priority();
                    lease.state = LeaseState.QUEUED;
                    lease.spec = LeaseSpecs.text(spec);
                    lease.specHash = LeaseSpecs.hash(spec);
                    lease.adopt = adopt == null ? null : adoptText(adopt);
                    lease.requestedAt = Instant.now();
                    lease.persistAndFlush();
                    return lease;
                  });
    } catch (PersistenceException raced) {
      throw leaseExists(ownerApp, request.ownerRef());
    }
    LOG.infof(
        "%s asked for a %s lease %s (%s)",
        ownerApp, created.slotType, created.id, created.ownerRef);
    events.leaseChanged(created);
    allocation.requestPass();
    return created;
  }

  /**
   * Refuses a lease of a piece of work whose volume was lost (qits-3962): it would be pinned to a
   * target that is offline. The owner purges the volume and holds a new one first.
   */
  private static void requireVolumeNotLost(String ownerApp, String workKey) {
    if (workKey == null) {
      return;
    }
    WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(ownerApp, workKey));
    if (volume != null && volume.lost()) {
      throw TargetRefusal.conflict(
          TargetRefusal.WORK_VOLUME_LOST,
          "Work volume "
              + workKey
              + " was lost ("
              + volume.lostDetail
              + "); purge it and hold it again before asking for its leases");
    }
  }

  /**
   * Refuses a RELEASE lease of a request that counts on no target now (it waited at a gate, its
   * container ended) when the target that holds its volume already holds as many requests as it
   * builds at once (qits-4037). The owner moves the request, or purges the volume and holds it
   * again to wait in the queue.
   */
  private void requireVolumeTargetTakesIt(String ownerApp, SlotType slotType, String workKey) {
    if (slotType != SlotType.RELEASE
        || workKey == null
        || !workKey.startsWith(RELEASE_WORK_KEY_PREFIX)
        || allocation.takesItsRequestInTransaction(ownerApp, workKey)) {
      return;
    }
    WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(ownerApp, workKey));
    throw TargetRefusal.conflict(
        TargetRefusal.RELEASE_TARGET_UNAVAILABLE,
        "Target "
            + volume.targetId
            + " holds as many release requests as it builds at once, and the request of work volume "
            + workKey
            + " counts on it no longer; move it, or purge the volume and hold it again to wait for"
            + " the next free place");
  }

  public List<Lease> list(Filter filter) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              StringBuilder query = new StringBuilder("1 = 1");
              Map<String, Object> params = new HashMap<>();
              if (filter.state() != null) {
                query.append(" and state = :state");
                params.put("state", filter.state());
              } else {
                // Ended leases only when asked for (qits-3035): qits-ci's reconcile read every one
                // it ever had, 23,855 rows and 193 MB, every 30 s, and filled this heap.
                query.append(" and state <> :ended");
                params.put("ended", LeaseState.ENDED);
              }
              if (filter.slotType() != null) {
                query.append(" and slotType = :slotType");
                params.put("slotType", filter.slotType());
              }
              if (filter.targetId() != null) {
                query.append(" and targetId = :targetId");
                params.put("targetId", filter.targetId());
              }
              if (filter.ownerApp() != null) {
                query.append(" and ownerApp = :ownerApp");
                params.put("ownerApp", filter.ownerApp());
              }
              query.append(" order by requestedAt, id");
              return Lease.<Lease>find(query.toString(), params).list();
            });
  }

  /** The lease, or null. */
  public Lease find(UUID id) {
    return id == null ? null : QuarkusTransaction.requiringNew().call(() -> Lease.findById(id));
  }

  /** @throws TargetRefusal 404 */
  public Lease get(UUID id) {
    Lease lease = id == null ? null : QuarkusTransaction.requiringNew().call(() -> Lease.findById(id));
    if (lease == null) {
      throw TargetRefusal.notFound("No lease " + id);
    }
    return lease;
  }

  /**
   * 400 unless {@code request} names release memory exactly when it is a RELEASE lease (qits-3371):
   * a RELEASE lease names its MB (0 or more) and its work key, the volume of its request; any other
   * names none.
   */
  static void requireReleaseMemory(NewLease request) {
    if (!request.slotType().usesReleaseMemory()) {
      if (request.releaseMemory() != null) {
        throw TargetRefusal.badRequest("Only a RELEASE or IMAGE_BUILD lease takes releaseMemory");
      }
      return;
    }
    boolean defaulted = request.slotType() == SlotType.IMAGE_BUILD;
    if ((request.releaseMemory() == null && !defaulted)
        || (request.releaseMemory() != null && request.releaseMemory() < 0)) {
      throw TargetRefusal.badRequest(
          "A " + request.slotType().name() + " lease needs releaseMemory: the MB it takes, or 0");
    }
    if (request.workKey() == null) {
      throw TargetRefusal.badRequest(
          "A " + request.slotType().name() + " lease needs a workKey: the work volume of its release request");
    }
    requireReleaseWorkKey(request.workKey());
  }

  /**
   * The release memory {@code request} takes (qits-3886): what it names, except that an IMAGE_BUILD
   * lease that names none or 0 takes {@code imageBuildDefault}. Its build runs in the target's shared
   * builder, outside its own container, so a lease that reserves nothing lets builds pile up there
   * until the kernel kills one; a client from before this sent no figure, or 0.
   */
  static Integer releaseMemoryOf(NewLease request, int imageBuildDefault) {
    if (request.slotType() == SlotType.IMAGE_BUILD
        && (request.releaseMemory() == null || request.releaseMemory() <= 0)) {
      return Math.max(1, imageBuildDefault);
    }
    return request.releaseMemory();
  }

  static JsonNode requireImageBuild(NewLease request) {
    if (request.slotType() != SlotType.IMAGE_BUILD) {
      if (request.imageBuild() != null && !request.imageBuild().isNull()) {
        throw TargetRefusal.badRequest("Only an IMAGE_BUILD lease takes imageBuild");
      }
      return null;
    }
    if (request.imageBuild() == null || !request.imageBuild().isObject()) {
      throw TargetRefusal.badRequest("An IMAGE_BUILD lease needs an imageBuild object");
    }
    try {
      eu.wohlben.qits.system.targets.runner.TargetFrames.parseImageBuild(request.imageBuild());
    } catch (IllegalArgumentException invalid) {
      throw TargetRefusal.badRequest(invalid.getMessage());
    }
    return request.imageBuild();
  }

  /** The prefix of every RELEASE work key (qits-3408): {@code rel-<request>}. */
  public static final String RELEASE_WORK_KEY_PREFIX = "rel-";

  /**
   * 400 {@link TargetRefusal#NOT_A_RELEASE_WORK_KEY} unless {@code workKey} starts with {@value
   * #RELEASE_WORK_KEY_PREFIX} and names something after it (qits-3408): the work key of a RELEASE
   * lease and of a volume held with no lease.
   */
  public static void requireReleaseWorkKey(String workKey) {
    if (workKey == null
        || !workKey.startsWith(RELEASE_WORK_KEY_PREFIX)
        || workKey.length() == RELEASE_WORK_KEY_PREFIX.length()) {
      throw TargetRefusal.badRequest(
          TargetRefusal.NOT_A_RELEASE_WORK_KEY,
          "A release work key is "
              + RELEASE_WORK_KEY_PREFIX
              + "<request>, such as rel-qits-ci-rr-1; not "
              + workKey);
    }
  }

  /**
   * Sets {@code spec.limits.memory} of a RELEASE lease (qits-3371): {@code <MB>m} for one that takes
   * release memory, so the container's limit is what it takes; {@code
   * qits.system.targets.release.idle-memory} for one of 0 MB (qits-3950). Whatever the owner sent
   * there is replaced. Any other type's spec ({@code releaseMemory} null) as it is. Answers the
   * canonical spec.
   */
  ObjectNode releaseLimit(ObjectNode spec, SlotType type, Integer releaseMemory) {
    if (releaseMemory == null) {
      return spec;
    }
    // An IMAGE_BUILD lease container runs only the lightweight buildctl client; its releaseMemory
    // accounts for buildkitd in the release pool, while the client container gets checkout-memory.
    String memory =
        type == SlotType.RELEASE
            ? (releaseMemory > 0 ? releaseMemory + "m" : config.release().idleMemory())
            : config.release().checkoutMemory();
    ObjectNode limited = spec.deepCopy();
    JsonNode limits = limited.get("limits");
    ObjectNode bounds =
        limits instanceof ObjectNode object ? object : limited.putObject("limits");
    bounds.put("memory", memory);
    return (ObjectNode) LeaseSpecs.canonical(limited);
  }

  /**
   * <b>A RELEASE lease's memory, resized in place</b> (qits-3601), a request container's and a
   * preparer's alike (qits-3950): its owner grows it before each command and gives it back after,
   * so a lease holds release memory only while a command runs in it. QUEUED: it is simply asked
   * for {@code memoryMb} instead. GRANTED or RUNNING: a size that holds no more of the pool than the
   * lease holds now ({@link TargetAllocation#poolHoldAt}, {@link TargetAllocation#poolHoldOf}: its
   * MB or its limit, whichever is more, qits-3950) is applied at once, and any growth still waiting
   * is dropped; a larger size waits for room in its target's release memory, in the queue with the
   * QUEUED RELEASE leases at the time it was asked, while the lease keeps RUNNING with what it holds
   * ({@code releaseMemoryRequested} says what it waits for). A growth asked again while it waits
   * keeps its place. A growth its target's whole release memory cannot hold is refused: it would
   * never run there. The runner applies the new limit to the running container ({@code docker
   * update}), never recreating it. Its owner alone.
   *
   * @throws TargetRefusal 400 for a negative size; 403 NOT_YOUR_LEASE; 404; 409
   *     NOT_A_RELEASE_LEASE, RELEASE_MEMORY_NEVER_FITS, or LEASE_NOT_RUNNING once it is past running
   */
  public Lease resize(UUID id, String ownerApp, Integer memoryMb) {
    if (memoryMb == null || memoryMb < 0) {
      throw TargetRefusal.badRequest("memoryMb is the MB of release memory the lease takes, 0 or more");
    }
    owned(id, ownerApp);
    boolean[] applied = {false};
    Lease resized =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null) {
                    throw TargetRefusal.notFound("No lease " + id);
                  }
                  if (lease.slotType != SlotType.RELEASE) {
                    throw TargetRefusal.conflict(
                        TargetRefusal.NOT_A_RELEASE_LEASE,
                        "Lease " + id + " is " + lease.slotType + "; only RELEASE memory is resized");
                  }
                  switch (lease.state) {
                    case QUEUED -> {
                      lease.releaseMemory = memoryMb;
                      ObjectNode spec =
                          releaseLimit(
                              (ObjectNode) LeaseSpecs.parse(lease.spec), lease.slotType, memoryMb);
                      lease.spec = LeaseSpecs.text(spec);
                      lease.specHash = LeaseSpecs.hash(spec);
                    }
                    case GRANTED, RUNNING -> {
                      // qits-3950: a size that holds no more of the pool than the lease holds now,
                      // its limit included, needs no room. Any other waits for the MB it lacks
                      // (TargetAllocation.growthOf): 0 MB under the 128m idle limit holds 128,
                      // so 100 MB resized to 0 grows.
                      int wanted = allocation.poolHoldAt(memoryMb);
                      if (wanted > allocation.poolHoldOf(lease)) {
                        requireFits(lease, wanted);
                      }
                      if (wanted <= allocation.poolHoldOf(lease)) {
                        applied[0] = lease.releaseUnits() != memoryMb;
                        lease.releaseMemory = memoryMb;
                        lease.releaseMemoryRequested = null;
                        lease.releaseMemoryRequestedAt = null;
                        if (lease.detail != null && lease.detail.startsWith("waits to grow")) {
                          lease.detail = null;
                        }
                      } else if (!Objects.equals(lease.releaseMemoryRequested, memoryMb)) {
                        if (lease.releaseMemoryRequested == null) {
                          lease.releaseMemoryRequestedAt = Instant.now();
                        }
                        lease.releaseMemoryRequested = memoryMb;
                      }
                    }
                    default ->
                        throw TargetRefusal.conflict(
                            TargetRefusal.LEASE_NOT_RUNNING,
                            "Lease " + id + " is " + lease.state + "; its memory is not resized");
                  }
                  return lease;
                });
    LOG.infof(
        "%s resized lease %s (%s) to %d MB: holds %d, waits for %s",
        ownerApp,
        id,
        resized.ownerRef,
        memoryMb,
        resized.releaseUnits(),
        resized.releaseMemoryRequested == null ? "nothing" : resized.releaseMemoryRequested + " MB");
    events.leaseChanged(resized);
    if (applied[0]) {
      allocation.estateChanged(resized.targetId);
    }
    allocation.requestPass();
    return resized;
  }

  /**
   * Refuses a growth to {@code wanted} MB its target's release memory can never hold (qits-3950):
   * it would wait for ever. That is a setting to raise, not a wait. A request container also needs
   * room beside the idle floor of its target's standing preparer, which never goes.
   */
  private void requireFits(Lease lease, int wanted) {
    Target target = lease.targetId == null ? null : Target.findById(lease.targetId);
    if (target == null) {
      return;
    }
    int offered = target.maxReleaseMemory == null ? 0 : Math.max(0, target.maxReleaseMemory);
    int floor = lease.preparer() ? 0 : allocation.poolHoldAt(0);
    if (wanted + floor > offered) {
      throw TargetRefusal.conflict(
          TargetRefusal.RELEASE_MEMORY_NEVER_FITS,
          "target "
              + target.name
              + " offers "
              + offered
              + " MB of release memory, less than the "
              + wanted
              + " MB asked"
              + (floor > 0 ? " beside the " + floor + " MB its idle preparer holds" : "")
              + ": it never runs there; raise the target's release memory");
    }
  }

  /**
   * A target's standing release preparer (qits-3601), QUEUED and pinned there: a RELEASE lease of
   * {@code ownerApp} with role PREPARER, owner ref {@code preparer-<target id>}, no work key, 0 MB
   * of release memory (it runs under the idle limit until its owner grows it for a command,
   * qits-3950) and {@code spec} as given. {@link ReleasePreparers} alone makes them.
   *
   * @throws TargetRefusal 409 LEASE_EXISTS while that target still has one that has not ENDED
   */
  Lease createPreparer(String ownerApp, UUID targetId, ObjectNode spec) {
    String ownerRef = ReleasePreparers.OWNER_REF_PREFIX + targetId;
    Lease created;
    try {
      created =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    if (Lease.count(
                            "ownerApp = ?1 and ownerRef = ?2 and state <> ?3",
                            ownerApp,
                            ownerRef,
                            LeaseState.ENDED)
                        > 0) {
                      throw leaseExists(ownerApp, ownerRef);
                    }
                    Lease lease = new Lease();
                    lease.id = Ids.newId();
                    lease.slotType = SlotType.RELEASE;
                    lease.ownerApp = ownerApp;
                    lease.ownerRef = ownerRef;
                    lease.pinTargetId = targetId;
                    lease.releaseMemory = 0;
                    lease.role = Lease.PREPARER;
                    lease.state = LeaseState.QUEUED;
                    lease.spec = LeaseSpecs.text(spec);
                    lease.specHash = LeaseSpecs.hash(spec);
                    lease.requestedAt = Instant.now();
                    lease.persistAndFlush();
                    return lease;
                  });
    } catch (PersistenceException raced) {
      throw leaseExists(ownerApp, ownerRef);
    }
    LOG.infof("%s's release preparer %s asked for target %s", ownerApp, created.id, targetId);
    events.leaseChanged(created);
    allocation.requestPass();
    return created;
  }

  /** An end by the system itself (qits-3601): a release preparer no longer wanted. */
  Lease endBySystem(UUID id, String detail) {
    return endOne(id, false, detail).lease();
  }

  /** A roll: the new spec, a new hash, and the runner recreates the container. */
  public Lease replaceSpec(UUID id, String ownerApp, JsonNode given) {
    Lease current = owned(id, ownerApp);
    if (current.preparer()) {
      throw TargetRefusal.conflict(
          TargetRefusal.LEASE_IS_PREPARER,
          "Lease " + id + " is a release preparer; its spec is PUT /release-preparer's");
    }
    ObjectNode spec =
        releaseLimit(
            LeaseSpecs.require(given, current.slotType, config.slotImages()),
            current.slotType,
            current.releaseMemory);
    requireIsolationWhereKnown(
        spec, ownerApp, current.workKey, current.pinTargetId, current.targetId);
    Lease rolled =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null) {
                    throw TargetRefusal.notFound("No lease " + id);
                  }
                  if (lease.state == LeaseState.ENDING || lease.state == LeaseState.ENDED) {
                    throw TargetRefusal.conflict(
                        "LEASE_ENDING", "Lease " + id + " is " + lease.state + "; it takes no spec");
                  }
                  lease.spec = LeaseSpecs.text(spec);
                  lease.specHash = LeaseSpecs.hash(spec);
                  return lease;
                });
    allocation.estateChanged(rolled.targetId);
    // A rolled image may be the newest WORKSPACE, DESK or AGENT one, which is the login probe's.
    allocation.requestPass();
    return rolled;
  }

  /** {@link #end(UUID, String, String)} without a reason. */
  public Lease end(UUID id, String ownerApp) {
    return end(id, ownerApp, null).lease();
  }

  /**
   * The reason qits-ci ends a lease with when its run's step was {@code NEVER_STARTED}: the lease
   * ran and its ci daemon never dialled back within qits-ci's register window (qits-1809).
   */
  public static final String NEVER_DIALLED_BACK = "never-dialled-back";

  /**
   * An owner's end, and the quarantine its dial-back streak began or renewed (null when it touched
   * none).
   */
  public record OwnerEnd(Lease lease, Targets.Quarantine quarantine) {}

  /**
   * The owner is done with it: a QUEUED lease (or one with no target) is ENDED at once, and so is an
   * EXITED or FAILED one, whose container has stopped and whose slot is free already — the estate no
   * longer lists it, so the runner removes the container. A GRANTED or RUNNING lease is ENDING until
   * the runner reports its container gone — unless its target holds no connection, when no runner
   * is there to report it and it is ENDED at once (qits-2227). Ending an ENDING or ENDED lease is a
   * no-op. A {@code reason} lands in the detail of a lease it moves.
   *
   * <p><b>The dial-back streak</b> (qits-1809). The end of a CI lease that was RUNNING tells whether
   * its ci daemon dialled back: {@link #NEVER_DIALLED_BACK} counts one more failure on its target,
   * any other reason or none resets the count, since a daemon that registered proves the link
   * works. An EXITED CI lease that ran first ({@code started_at} set) counts the same with {@link
   * #NEVER_DIALLED_BACK} (qits-2382): its ci daemon gave up dialling and exited before its owner
   * ended it, which is the same broken link; without the reason it leaves the count alone, since an
   * exit says nothing of whether the daemon registered. At {@code
   * qits.system.targets.dialback.threshold} in a row the target is quarantined ({@link
   * Targets#quarantineFor}, which only renews the reason of a standing one); the {@code dialback}
   * health check then holds it there for the cool-off. Every other end leaves the count alone: a
   * lease that never ran (GRANTED, or EXITED without {@code started_at}) says nothing about the
   * link, and a FAILED one was counted, if at all, when it failed.
   *
   * <p>The streak has a second cause (qits-525): a GRANTED CI lease its runner reports FAILED — it
   * could not start it at all, an image it could not pull, a container docker refused — counts one
   * more failure too, from {@link #applyInventory}. A target whose runner cannot start CI leases is
   * as broken for CI as one whose ci daemons never dial back, and was otherwise granted run after
   * run to fail every one. Both causes share one count, so they add up, and an end here of a RUNNING
   * lease that did dial back resets it for both.
   */
  public OwnerEnd end(UUID id, String ownerApp, String reason) {
    owned(id, ownerApp);
    String why = reason == null || reason.isBlank() ? null : reason.strip();
    Ended ended = endOne(id, false, why);
    Lease lease = ended.lease();
    if (lease.slotType != SlotType.CI
        || lease.state == ended.before()
        || lease.targetId == null) {
      return new OwnerEnd(lease, null);
    }
    boolean neverDialled = NEVER_DIALLED_BACK.equals(why);
    boolean ranThenExited = ended.before() == LeaseState.EXITED && lease.startedAt != null;
    if (ended.before() != LeaseState.RUNNING && !(ranThenExited && neverDialled)) {
      return new OwnerEnd(lease, null);
    }
    Integer failures = targets.recordDialback(lease.targetId, neverDialled, Instant.now());
    if (!neverDialled || failures == null) {
      return new OwnerEnd(lease, null);
    }
    String detail =
        "dial-back: "
            + failures
            + " CI leases in a row never dialled back their ci daemon; last lease "
            + lease.id
            + " ("
            + lease.ownerRef
            + ")";
    return new OwnerEnd(lease, streakCounted(lease, failures, "never dialled back", detail));
  }

  /**
   * The tail both causes of the dial-back streak share, once {@link Targets#recordDialback} counted
   * one more failure: below {@code qits.system.targets.dialback.threshold} an info line naming the
   * lease and the count ({@code what} says what the lease did), at it the target is quarantined with
   * {@code detail} ({@link Targets#quarantineFor}, which only renews the reason of a standing
   * quarantine) and a warn line says so. Answers that quarantine, or null below the threshold.
   */
  private Targets.Quarantine streakCounted(Lease lease, int failures, String what, String detail) {
    if (failures < config.dialback().threshold()) {
      LOG.infof(
          "CI lease %s (%s) on target %s %s; %d in a row",
          lease.id, lease.ownerRef, lease.targetId, what, failures);
      return null;
    }
    Targets.Quarantine quarantine = targets.quarantineFor(lease.targetId, detail);
    LOG.warnf(
        "Target %s is quarantined%s: %s",
        lease.targetId, quarantine.began() ? "" : " (already, reason renewed)", detail);
    return quarantine;
  }

  /** Who ends a lease as an operator, for its detail and its audit row. */
  public record Operator(String actor, String roles) {}

  /**
   * An operator ends any lease, whoever owns it — the stuck-lease door. QUEUED (or targetless),
   * EXITED or FAILED is ENDED and GRANTED or RUNNING is ENDING, or ENDED on a target without a
   * connection (qits-2227), as for its owner; an ENDING lease is ENDED at once, without the runner's
   * word. A lease it moves gets {@code detail = "ended by
   * <actor>[: <reason>]"}. Every call writes a {@link TargetAuditLog#LEASE_END} row, a refused one
   * too: outcome ENDED, ENDING, NOOP (already ENDED) or NOT_FOUND.
   *
   * @param id null for an id that is not one, which is NOT_FOUND
   * @param asWritten the id as the caller wrote it, recorded as the row's resource when it is no
   *     lease's
   */
  public Lease endByOperator(UUID id, String asWritten, Operator operator, String reason) {
    String why = reason == null || reason.isBlank() ? null : reason.strip();
    String detail = "ended by " + operator.actor() + (why == null ? "" : ": " + why);
    ObjectNode args = null;
    if (why != null) {
      args = JsonNodeFactory.instance.objectNode();
      args.put("reason", why);
    }
    Ended ended;
    try {
      if (id == null) {
        throw TargetRefusal.notFound("No lease " + asWritten);
      }
      ended = endOne(id, true, detail);
    } catch (TargetRefusal refused) {
      audit.record(
          new TargetAuditLog.Entry(
              operator.actor(),
              operator.roles(),
              null,
              id,
              TargetAuditLog.LEASE_END,
              id == null ? asWritten : null,
              args,
              refused.status() == 404 ? "NOT_FOUND" : refused.code(),
              refused.getMessage()));
      throw refused;
    }
    Lease lease = ended.lease();
    boolean moved = lease.state != ended.before();
    LOG.infof(
        "%s ended lease %s (%s %s of %s): %s",
        operator.actor(),
        lease.id,
        lease.slotType,
        lease.ownerRef,
        lease.ownerApp,
        moved ? ended.before() + " -> " + lease.state : "already " + lease.state);
    audit.record(
        new TargetAuditLog.Entry(
            operator.actor(),
            operator.roles(),
            lease.targetId,
            lease.id,
            TargetAuditLog.LEASE_END,
            null,
            args,
            moved ? lease.state.name() : "NOOP",
            moved ? detail : "already " + lease.state));
    return lease;
  }

  // --- the refresh (qits-2091) -------------------------------------------------------------------

  /**
   * The owner's refresh: its RUNNING lease's {@code generation} raised by one and its target's
   * estate pushed, so the runner recreates the container — keeping its work volume — and decides
   * again what it decides only at create (its resolvers). Nothing else of the lease moves.
   *
   * @throws TargetRefusal 404, 403 {@link TargetRefusal#NOT_YOUR_LEASE}, 409 {@link
   *     TargetRefusal#LEASE_NOT_RUNNING}
   */
  public Lease refresh(UUID id, String ownerApp) {
    owned(id, ownerApp);
    Lease lease = refreshOne(id);
    LOG.infof(
        "%s refreshed lease %s (%s %s); generation %d",
        ownerApp, lease.id, lease.slotType, lease.ownerRef, lease.generation);
    return lease;
  }

  /**
   * An operator's refresh of any RUNNING lease, whoever owns it; {@link #refresh} otherwise. Every
   * call writes a {@link TargetAuditLog#LEASE_REFRESH} row, a refused one too: outcome REFRESHED,
   * NOT_FOUND or the refusal's code.
   *
   * @param id null for an id that is not one, which is NOT_FOUND
   * @param asWritten the id as the caller wrote it, recorded as the row's resource when it is no
   *     lease's
   */
  public Lease refreshByOperator(UUID id, String asWritten, Operator operator) {
    Lease lease;
    try {
      if (id == null) {
        throw TargetRefusal.notFound("No lease " + asWritten);
      }
      lease = refreshOne(id);
    } catch (TargetRefusal refused) {
      audit.record(
          new TargetAuditLog.Entry(
              operator.actor(),
              operator.roles(),
              null,
              id,
              TargetAuditLog.LEASE_REFRESH,
              id == null ? asWritten : null,
              null,
              refused.status() == 404 ? "NOT_FOUND" : refused.code(),
              refused.getMessage()));
      throw refused;
    }
    LOG.infof(
        "%s refreshed lease %s (%s %s of %s); generation %d",
        operator.actor(), lease.id, lease.slotType, lease.ownerRef, lease.ownerApp, lease.generation);
    audit.record(
        new TargetAuditLog.Entry(
            operator.actor(),
            operator.roles(),
            lease.targetId,
            lease.id,
            TargetAuditLog.LEASE_REFRESH,
            null,
            null,
            "REFRESHED",
            "generation " + lease.generation));
    return lease;
  }

  /** The one refresh: a RUNNING lease's generation raised by one, then its target's estate. */
  private Lease refreshOne(UUID id) {
    Lease refreshed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null) {
                    throw TargetRefusal.notFound("No lease " + id);
                  }
                  if (lease.state != LeaseState.RUNNING) {
                    throw TargetRefusal.conflict(
                        TargetRefusal.LEASE_NOT_RUNNING,
                        "Lease " + id + " is " + lease.state + "; only a RUNNING lease is refreshed");
                  }
                  lease.generation = lease.generation + 1;
                  return lease;
                });
    allocation.estateChanged(refreshed.targetId);
    return refreshed;
  }

  /** A lease after an end, and the state it was in before. */
  private record Ended(Lease lease, LeaseState before) {}

  /**
   * The one end transition. An owner's end ({@code byOperator} false) leaves an ENDING lease alone;
   * an operator's also ends an ENDING lease. A non-null {@code detail} is left on any lease it
   * moves. Every entry into ENDING stamps {@code ending_since}.
   *
   * <p><b>ENDING waits for a runner, so it needs one</b> (qits-2227). ENDING becomes ENDED when the
   * target's runner reports the container gone; a GRANTED or RUNNING lease whose target holds no
   * open connection ({@link TargetPresence#absentSince} is set) has no runner to say so, and ENDING
   * would only hold its slot until the ENDING deadline (an operator once had to end the same lease
   * twice for it). So it is ENDED at once, by its owner and an operator alike. Nothing is lost when
   * the runner comes back: the estate it is sent no longer lists the lease, and it removes the
   * container. A target that holds a connection keeps the path through ENDING; one that dropped
   * moments ago, inside its reconnect grace, does not — until it is back, nothing reports for it,
   * and when it is back its estate settles the container either way.
   */
  private Ended endOne(UUID id, boolean byOperator, String detail) {
    LeaseState[] before = {null};
    Lease ended =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null) {
                    throw TargetRefusal.notFound("No lease " + id);
                  }
                  before[0] = lease.state;
                  Instant now = Instant.now();
                  if (lease.state == LeaseState.ENDED
                      || (lease.state == LeaseState.ENDING && !byOperator)) {
                    return lease;
                  }
                  // EXITED and FAILED occupy nothing: their slot was freed when the runner
                  // reported them and may already be granted again, so ENDING (which occupies)
                  // would count it twice (qits-1813). ENDED drops them from the estate, and the
                  // runner stops and removes a lease container its estate no longer lists.
                  if (lease.state == LeaseState.ENDING
                      || lease.state == LeaseState.QUEUED
                      || lease.state == LeaseState.EXITED
                      || lease.state == LeaseState.FAILED
                      || lease.targetId == null
                      || presence.absentSince(lease.targetId).isPresent()) {
                    lease.state = LeaseState.ENDED;
                    lease.endedAt = now;
                  } else {
                    lease.state = LeaseState.ENDING;
                    lease.endingSince = now;
                    lease.endingNudgedAt = null;
                  }
                  if (detail != null) {
                    lease.detail = detail;
                  }
                  return lease;
                });
    if (ended.state != before[0]) {
      events.leaseChanged(ended);
      allocation.estateChanged(ended.targetId);
      allocation.requestPass();
    }
    return new Ended(ended, before[0]);
  }

  // --- the ENDING deadline (LeaseEndingDeadline) -----------------------------------------------

  /** An ENDING lease as the deadline reads it. */
  public record Ending(UUID id, UUID targetId, Instant endingSince, Instant endingNudgedAt) {}

  /**
   * Every ENDING lease. One whose {@code ending_since} is missing (it went ENDING before that was
   * recorded and after the migration's backfill) is given {@code now}, so its deadline starts.
   */
  public List<Ending> ending(Instant now) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Lease.<Lease>find("state = ?1 order by id", LeaseState.ENDING)
                    .withLock(LockModeType.PESSIMISTIC_WRITE)
                    .list()
                    .stream()
                    .map(
                        lease -> {
                          if (lease.endingSince == null) {
                            lease.endingSince = now;
                          }
                          return new Ending(
                              lease.id, lease.targetId, lease.endingSince, lease.endingNudgedAt);
                        })
                    .toList());
  }

  /** Records the nudge of a lease that is still ENDING and not yet nudged; true when it did. */
  public boolean nudged(UUID id, Instant now) {
    return nudged(id, null, now);
  }

  /**
   * Records the nudge of a lease that is still ENDING and was last nudged at {@code previous} (null:
   * never) — a nudge again, when its target dialled since the last one (qits-2944); true when it
   * did.
   */
  public boolean nudged(UUID id, Instant previous, Instant now) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
              if (lease == null
                  || lease.state != LeaseState.ENDING
                  || (previous == null
                      ? lease.endingNudgedAt != null
                      : lease.endingNudgedAt == null
                          || lease.endingNudgedAt.truncatedTo(ChronoUnit.MILLIS)
                              .compareTo(previous.truncatedTo(ChronoUnit.MILLIS)) != 0)) {
                return false;
              }
              lease.endingNudgedAt = now;
              return true;
            });
  }

  /**
   * ENDED without the runner's word, with {@code detail}, when it is still ENDING; announced. Answers
   * the lease as ENDED, or null when something else ended it first.
   */
  public Lease endPastDeadline(UUID id, Instant now, String detail) {
    Lease ended =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null || lease.state != LeaseState.ENDING) {
                    return null;
                  }
                  lease.state = LeaseState.ENDED;
                  lease.endedAt = now;
                  lease.detail = detail;
                  return lease;
                });
    if (ended != null) {
      LOG.warnf(
          "Lease %s (%s %s of %s) is ENDED: %s",
          ended.id, ended.slotType, ended.ownerRef, ended.ownerApp, detail);
      events.leaseChanged(ended);
      allocation.estateChanged(ended.targetId);
      allocation.requestPass();
    }
    return ended;
  }

  // --- the requeue (LeaseEndingDeadline) -------------------------------------------------------

  /**
   * A GRANTED lease as the requeue and the GRANTED deadline read it: its work key (null: none) and
   * type say how it is settled (qits-3565).
   */
  public record Granted(
      UUID id, UUID targetId, Instant grantedAt, String workKey, SlotType slotType) {}

  /**
   * Every GRANTED lease without a work key, in id order: the ones a requeue may move. A lease with a
   * work key is left out, since its work volume's row pins it to its target ({@link
   * TargetAllocation}) and queuing it again would change nothing but its detail.
   */
  public List<Granted> grantedWithoutWorkKey() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Lease.<Lease>find(
                        "state = ?1 and workKey is null and targetId is not null order by id",
                        LeaseState.GRANTED)
                    .stream()
                    .map(Leases::granted)
                    .toList());
  }

  private static Granted granted(Lease lease) {
    return new Granted(lease.id, lease.targetId, lease.grantedAt, lease.workKey, lease.slotType);
  }

  /**
   * Every GRANTED lease on a target whose runner has said nothing about it since the grant, in id
   * order: the ones the GRANTED deadline judges (qits-3565). {@code detail} is null at the grant
   * ({@link TargetAllocation}) and a STARTING report with a detail sets it, so a lease whose runner
   * says what it is doing ({@code pulling …}) is left out: it is making progress.
   */
  public List<Granted> grantedUnreported() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Lease.<Lease>find(
                        "state = ?1 and targetId is not null and detail is null order by id",
                        LeaseState.GRANTED)
                    .stream()
                    .map(Leases::granted)
                    .toList());
  }

  /**
   * QUEUED again, with {@code detail}, when it is still the GRANTED lease {@code granted} read — on
   * the same target, granted at the same instant, without a work key: its target never started it
   * and never will. {@code target_id} and {@code granted_at} are cleared and {@code requested_at}
   * kept, so it takes its old place in the queue. Announced; its old target's estate is pushed (it no
   * longer lists the lease, so a runner that had begun on it removes what it made) and a pass is
   * asked for. Answers the lease as QUEUED, or null when something else moved it first.
   */
  public Lease requeue(Granted granted, String detail) {
    return requeue(granted, detail, false);
  }

  /**
   * {@link #requeue(Granted, String)}; with {@code unstarted}, the GRANTED deadline's requeue
   * (qits-3565): only while the lease is still unreported ({@code detail} null), and with {@code
   * avoid_target_id} set to the target it leaves in the same write, so the pass places it elsewhere
   * first (qits-2382) — that target's runner did not start it.
   */
  public Lease requeue(Granted granted, String detail, boolean unstarted) {
    Lease queued =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(granted.id(), LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null
                      || lease.state != LeaseState.GRANTED
                      || lease.workKey != null
                      || (unstarted && lease.detail != null)
                      || !Objects.equals(lease.targetId, granted.targetId())
                      || !Objects.equals(lease.grantedAt, granted.grantedAt())) {
                    return null;
                  }
                  lease.state = LeaseState.QUEUED;
                  if (unstarted) {
                    lease.avoidTargetId = lease.targetId;
                  }
                  lease.targetId = null;
                  lease.grantedAt = null;
                  lease.detail = detail;
                  return lease;
                });
    if (queued != null) {
      LOG.warnf(
          "Lease %s (%s %s of %s) is QUEUED again: %s",
          queued.id, queued.slotType, queued.ownerRef, queued.ownerApp, detail);
      events.leaseChanged(queued);
      allocation.estateChanged(granted.targetId());
      allocation.requestPass();
    }
    return queued;
  }

  /**
   * FAILED, with {@code ended_at = now} and {@code detail}, when it is still the GRANTED lease {@code
   * granted} read — on the same target, granted at the same instant, and still unreported: its
   * runner did not start it within the GRANTED deadline (qits-3565). A lease with a work key is
   * never queued again, since its work volume's row would pin it straight back to that target; its
   * owner sees FAILED and the reason, and treats it as a step that did not finish. Announced like
   * {@link #abandon}: the target's estate is pushed (FAILED is {@code desired: ENDED}, so a runner
   * that did begin on it removes what it made) and a pass is asked for, since the slot is free.
   * Answers the lease as FAILED, or null when something else moved it first.
   */
  public Lease failUnstarted(Granted granted, Instant now, String detail) {
    Lease failed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(granted.id(), LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null
                      || lease.state != LeaseState.GRANTED
                      || lease.detail != null
                      || !Objects.equals(lease.targetId, granted.targetId())
                      || !Objects.equals(lease.grantedAt, granted.grantedAt())) {
                    return null;
                  }
                  lease.state = LeaseState.FAILED;
                  lease.endedAt = now;
                  lease.detail = detail;
                  return lease;
                });
    if (failed != null) {
      LOG.warnf(
          "Lease %s (%s %s of %s) is FAILED: %s",
          failed.id, failed.slotType, failed.ownerRef, failed.ownerApp, detail);
      events.leaseChanged(failed);
      allocation.estateChanged(failed.targetId);
      allocation.requestPass();
    }
    return failed;
  }

  // --- the absent target (LeaseEndingDeadline, qits-2227) ---------------------------------------

  /** A lease on a target as the absent pass reads it. */
  public record OnTarget(UUID id, UUID targetId, LeaseState state) {}

  /**
   * The leases {@link #abandon} may settle, in id order: every RUNNING CI or RELEASE lease (qits-3371)
   * but a release preparer (qits-3601: it stands; its runner brings it back), every GRANTED lease
   * with a work key (qits-3565), and every ENDING one, whatever its type. A RUNNING WORKSPACE, DESK
   * or AGENT lease is left out: its container holds an agent session that outlives an edge outage,
   * and settling it would have the returning runner remove it. A GRANTED lease without a work key is
   * left out too: {@link #requeue} has it back in the queue after the reconnect grace, long before
   * the absent deadline. One with a work key never goes back to the queue (its work volume's row
   * pins it to its target), so nothing else would ever settle it.
   */
  public List<OnTarget> onTargets() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Lease.<Lease>find(
                        "targetId is not null and (state = ?1 or (state = ?2 and slotType in ?3"
                            + " and role is null) or (state = ?4 and workKey is not null))"
                            + " order by id",
                        LeaseState.ENDING,
                        LeaseState.RUNNING,
                        List.of(SlotType.CI, SlotType.RELEASE, SlotType.IMAGE_BUILD),
                        LeaseState.GRANTED)
                    .stream()
                    .map(lease -> new OnTarget(lease.id, lease.targetId, lease.state))
                    .toList());
  }

  /** A lease the absent pass settled, and the state it was in before. */
  public record Abandoned(Lease lease, LeaseState before) {}

  /**
   * Settled without the runner's word, because its target has been gone past {@code
   * qits.system.leases.absent-deadline} (qits-2227): a RUNNING CI or RELEASE lease is FAILED — its
   * owner learns its step did not finish, and ends it as it ends any FAILED one — and so is a GRANTED
   * lease with a work key, which was never started and can go nowhere else (qits-3565); an ENDING
   * one of any type is ENDED; each with {@code ended_at = now} and {@code detail}. Only while it is
   * still on {@code onTarget}'s target in one of those states, re-read under the row lock: a RUNNING
   * WORKSPACE, DESK or AGENT lease is never FAILED here. Announced; the target's estate is pushed (FAILED and ENDED are both {@code desired: ENDED}, so a runner that comes back
   * removes the container) and a pass is asked for, since the slot is free. Answers the lease and
   * what it was, or null when something else moved it first.
   */
  public Abandoned abandon(OnTarget onTarget, Instant now, String detail) {
    LeaseState[] before = {null};
    Lease settled =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(onTarget.id(), LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null || !Objects.equals(lease.targetId, onTarget.targetId())) {
                    return null;
                  }
                  before[0] = lease.state;
                  switch (lease.state) {
                    case RUNNING -> {
                      // qits-3371: a release step is a run like a CI step; its volume stays.
                      if ((lease.slotType != SlotType.CI
                              && lease.slotType != SlotType.RELEASE
                              && lease.slotType != SlotType.IMAGE_BUILD)
                          || lease.preparer()) {
                        return null;
                      }
                      lease.state = LeaseState.FAILED;
                    }
                    case GRANTED -> {
                      // qits-3565: never started, and its work volume pins it here.
                      if (lease.workKey == null) {
                        return null;
                      }
                      lease.state = LeaseState.FAILED;
                    }
                    case ENDING -> lease.state = LeaseState.ENDED;
                    default -> {
                      return null;
                    }
                  }
                  lease.endedAt = now;
                  lease.detail = detail;
                  return lease;
                });
    if (settled == null) {
      return null;
    }
    LOG.warnf(
        "Lease %s (%s %s of %s) is %s: %s",
        settled.id, settled.slotType, settled.ownerRef, settled.ownerApp, settled.state, detail);
    events.leaseChanged(settled);
    allocation.estateChanged(settled.targetId);
    allocation.requestPass();
    return new Abandoned(settled, before[0]);
  }

  /**
   * The leases the loss of {@code targetId} ends (qits-3962), in id order: every live lease of the
   * work of a volume {@code lost} there, QUEUED ones too (the volume pins them to the offline target),
   * and every live RELEASE or IMAGE_BUILD lease on the target but its standing preparer, which its
   * runner brings back.
   */
  public List<UUID> lostWith(UUID targetId, List<WorkVolumes.Lost> lost) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              java.util.TreeSet<UUID> ids = new java.util.TreeSet<>();
              for (WorkVolumes.Lost volume : lost) {
                Lease.<Lease>find(
                        "ownerApp = ?1 and workKey = ?2 and state <> ?3",
                        volume.ownerApp(),
                        volume.workKey(),
                        LeaseState.ENDED)
                    .list()
                    .forEach(lease -> ids.add(lease.id));
              }
              Lease.<Lease>find(
                      "targetId = ?1 and state <> ?2 and slotType in ?3 and role is null",
                      targetId,
                      LeaseState.ENDED,
                      List.of(SlotType.RELEASE, SlotType.IMAGE_BUILD))
                  .list()
                  .forEach(lease -> ids.add(lease.id));
              return List.copyOf(ids);
            });
  }

  /** A lease a target's loss ended (qits-3962), and the state it was in before. */
  public record LostLease(Lease lease, LeaseState before) {}

  /**
   * Ends a lease of a target that is offline past the grace (qits-3962): ENDED in the books, with
   * {@code ended_at = now} and {@code detail}, a growth it waited for dropped. Its runner removes the
   * container when it returns, since no estate lists it. Announced; null when it had ENDED already.
   */
  public LostLease endLost(UUID id, Instant now, String detail) {
    LeaseState[] before = {null};
    Lease ended =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease lease = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (lease == null || lease.state == LeaseState.ENDED) {
                    return null;
                  }
                  before[0] = lease.state;
                  lease.state = LeaseState.ENDED;
                  lease.endedAt = now;
                  lease.detail = detail;
                  lease.releaseMemoryRequested = null;
                  lease.releaseMemoryRequestedAt = null;
                  return lease;
                });
    if (ended == null) {
      return null;
    }
    LOG.warnf(
        "Lease %s (%s %s of %s) is ENDED: %s",
        ended.id, ended.slotType, ended.ownerRef, ended.ownerApp, detail);
    events.leaseChanged(ended);
    return new LostLease(ended, before[0]);
  }

  /**
   * The image of the newest lease of {@code type} that has not ENDED — QUEUED included, since a
   * queued lease already carries the owner's real, pinned image — or empty.
   */
  public java.util.Optional<String> newestImage(SlotType type) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Lease.<Lease>find(
                        "slotType = ?1 and state <> ?2 order by requestedAt desc, id desc",
                        type,
                        LeaseState.ENDED)
                    .stream()
                    .map(lease -> LeaseSpecs.parse(lease.spec))
                    .filter(spec -> spec != null && spec.hasNonNull("image"))
                    .map(spec -> spec.get("image").asText())
                    .findFirst());
  }

  // --- the runner's reports ---------------------------------------------------------------------

  /**
   * One held lease as a runner's {@code inventory} names it, with its memory facts (qits-1818) —
   * each null when the runner read none, and from a runner before them.
   */
  public record Held(
      UUID leaseId,
      String state,
      String specHash,
      Integer exitCode,
      String detail,
      Long oomKills,
      Long oomEvents,
      Long memoryPeakBytes,
      Boolean oomKilled,
      List<String> resolvers,
      Boolean resolversStale,
      Long memoryLimitBytes,
      String digest) {

    /** A report without a digest: the shape before qits-3379. */
    public Held(
        UUID leaseId,
        String state,
        String specHash,
        Integer exitCode,
        String detail,
        Long oomKills,
        Long oomEvents,
        Long memoryPeakBytes,
        Boolean oomKilled,
        List<String> resolvers,
        Boolean resolversStale,
        Long memoryLimitBytes) {
      this(
          leaseId,
          state,
          specHash,
          exitCode,
          detail,
          oomKills,
          oomEvents,
          memoryPeakBytes,
          oomKilled,
          resolvers,
          resolversStale,
          memoryLimitBytes,
          null);
    }

    /** A report without the container's memory limit: the shape before qits-3601. */
    public Held(
        UUID leaseId,
        String state,
        String specHash,
        Integer exitCode,
        String detail,
        Long oomKills,
        Long oomEvents,
        Long memoryPeakBytes,
        Boolean oomKilled,
        List<String> resolvers,
        Boolean resolversStale) {
      this(
          leaseId,
          state,
          specHash,
          exitCode,
          detail,
          oomKills,
          oomEvents,
          memoryPeakBytes,
          oomKilled,
          resolvers,
          resolversStale,
          null);
    }

    /**
     * A report without the resolvers (qits-2091): both null, which leaves the stored ones as they
     * were.
     */
    public Held(
        UUID leaseId,
        String state,
        String specHash,
        Integer exitCode,
        String detail,
        Long oomKills,
        Long oomEvents,
        Long memoryPeakBytes,
        Boolean oomKilled) {
      this(
          leaseId,
          state,
          specHash,
          exitCode,
          detail,
          oomKills,
          oomEvents,
          memoryPeakBytes,
          oomKilled,
          null,
          null,
          null);
    }

    /** A report without the memory facts: the shape before qits-1818. */
    public Held(UUID leaseId, String state, String specHash, Integer exitCode, String detail) {
      this(leaseId, state, specHash, exitCode, detail, null, null, null, null);
    }
  }

  /**
   * A runner's {@code inventory}: every lease it holds. Its reports move the leases of this target
   * — RUNNING, EXITED, FAILED, and ENDED for one that is ENDING — and an ENDING lease it no longer
   * holds is ENDED. STARTING on a GRANTED lease never moves its state, only its {@code detail} (the
   * image it is pulling); STARTING on a RUNNING lease (docker restarting its container) changes
   * nothing. A report about a lease that is not this target's is ignored: the estate omits it, and
   * the runner removes it. Answers the leases that changed.
   *
   * <p>Each report's memory facts (qits-1818) are written to its row by {@link #recordMemory}: on
   * their own they are not a change and publish nothing, except an {@code oomKills} that rose — a
   * process of the lease was just killed — which is announced like a state change, on a lease whose
   * state held too.
   *
   * <p>Each report's resolvers (qits-2091) are written to its row by {@link #recordResolvers}, on
   * every report and whatever its state did — RUNNING on a RUNNING lease included — and are never a
   * change: they publish nothing.
   *
   * <p>A CI lease that goes from GRANTED to FAILED — its runner could not start it — counts one
   * more failure in its target's dial-back streak (qits-525), which {@link #end(UUID, String,
   * String)} otherwise counts for a RUNNING lease that never dialled back (qits-1809); at the
   * threshold the target is quarantined the same way, with a {@code start: } reason naming the
   * last lease and its runner's detail. Nothing else here touches the count: a RUNNING lease that
   * failed or exited ran, so its target can start leases, and a GRANTED one that EXITED is no
   * start failure. Whether a RUNNING lease that EXITED dialled back is its owner's to say: its end
   * with {@link #NEVER_DIALLED_BACK} counts it there (qits-2382). The state before is kept per
   * lease inside the transaction, no column.
   *
   * <p>The leases alone, for a caller with no runner to tell; {@link #apply} also answers the
   * quarantine.
   */
  public List<Lease> applyInventory(UUID targetId, List<Held> held) {
    return apply(targetId, held).changed();
  }

  /**
   * An inventory's outcome: the leases that changed, the quarantine a start failure among them
   * began or renewed (null when none touched one; the last of several wins), and the ids of the
   * leases this call credited with an OOM kill (qits-2502) — a {@link #recordMemory} that returned
   * true, whether or not the lease's state itself moved.
   */
  public record Applied(List<Lease> changed, Targets.Quarantine quarantine, List<UUID> credited) {}

  /**
   * {@link #applyInventory}, answering the quarantine too: a quarantine its start failures began is
   * the target's runner's to hear (its {@code quarantined} frame and an ack of 0 slots), as an
   * owner's end hands its own to its door. That is the runner socket's to send — it holds the
   * session this inventory came on — so the quarantine is handed back rather than sent from here.
   */
  public Applied apply(UUID targetId, List<Held> held) {
    Map<UUID, Held> reported = new LinkedHashMap<>();
    for (Held report : held) {
      if (report.leaseId() != null) {
        reported.put(report.leaseId(), report);
      }
    }
    Map<UUID, LeaseState> before = new HashMap<>();
    List<UUID> credited = new ArrayList<>();
    List<Lease> changed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<Lease> moved = new ArrayList<>();
                  List<Lease> mine =
                      Lease.<Lease>find(
                              "targetId = ?1 and state in ?2 order by id",
                              targetId,
                              Set.of(
                                  LeaseState.GRANTED,
                                  LeaseState.RUNNING,
                                  LeaseState.ENDING))
                          .withLock(LockModeType.PESSIMISTIC_WRITE)
                          .list();
                  Instant now = Instant.now();
                  for (Lease lease : mine) {
                    Held report = reported.get(lease.id);
                    boolean killed = recordMemory(lease, report);
                    if (killed) {
                      credited.add(lease.id);
                    }
                    recordResolvers(lease, report);
                    recordMemoryLimit(lease, report);
                    before.put(lease.id, lease.state);
                    if (transition(lease, report, now) | killed) {
                      moved.add(lease);
                    }
                  }
                  return moved;
                });
    for (Lease lease : changed) {
      LOG.infof(
          "Lease %s (%s %s of %s) is %s%s%s",
          lease.id,
          lease.slotType,
          lease.ownerRef,
          lease.ownerApp,
          lease.state,
          lease.detail == null ? "" : ": " + lease.detail,
          lease.oomScope() == null
              ? ""
              : " (" + lease.oomKills + " OOM kill(s), " + lease.oomScope() + ")");
      events.leaseChanged(lease);
    }
    Targets.Quarantine quarantine = null;
    for (Lease lease : changed) {
      if (lease.slotType == SlotType.CI
          && lease.targetId != null
          && before.get(lease.id) == LeaseState.GRANTED
          && lease.state == LeaseState.FAILED) {
        Targets.Quarantine began = startFailed(lease);
        if (began != null) {
          quarantine = began;
        }
      }
    }
    if (changed.stream().anyMatch(l -> !LeaseState.OCCUPYING.contains(l.state))) {
      allocation.requestPass();
    }
    return new Applied(changed, quarantine, List.copyOf(credited));
  }

  /**
   * A GRANTED CI lease its runner reported FAILED: one more failure in its target's dial-back
   * streak (qits-525), and the quarantine at the threshold — answered, null below it.
   */
  private Targets.Quarantine startFailed(Lease lease) {
    Integer failures = targets.recordDialback(lease.targetId, true, Instant.now());
    if (failures == null) {
      return null;
    }
    String detail =
        "start: "
            + failures
            + " CI leases in a row failed to start on this target; last lease "
            + lease.id
            + " ("
            + lease.ownerRef
            + "): "
            + lease.detail;
    return streakCounted(lease, failures, "failed to start", detail);
  }

  /**
   * One lease against one report (null: the runner does not hold it). True when it moved — a
   * state change, or (STARTING, GRANTED) a changed {@code detail} with the state held.
   */
  static boolean transition(Lease lease, Held report, Instant now) {
    if (report == null) {
      if (lease.state == LeaseState.ENDING) {
        lease.state = LeaseState.ENDED;
        lease.endedAt = now;
        return true;
      }
      return false;
    }
    String said = report.state() == null ? "" : report.state().trim().toUpperCase();
    switch (lease.state) {
      case ENDING -> {
        if (said.equals("ENDED")) {
          lease.state = LeaseState.ENDED;
          lease.endedAt = now;
          return true;
        }
        return false;
      }
      case GRANTED, RUNNING -> {
        switch (said) {
          case "RUNNING" -> {
            if (lease.state == LeaseState.RUNNING) {
              return false;
            }
            lease.state = LeaseState.RUNNING;
            lease.startedAt = now;
            lease.detail = null;
            return true;
          }
          case "STARTING" -> {
            if (lease.state != LeaseState.GRANTED) {
              return false;
            }
            String detail = blankToNull(report.detail());
            if (Objects.equals(detail, lease.detail)) {
              return false;
            }
            lease.detail = detail;
            return true;
          }
          case "EXITED" -> {
            lease.state = LeaseState.EXITED;
            lease.exitCode = report.exitCode();
            lease.detail = report.detail();
            if (report.digest() != null && !report.digest().isBlank()) {
              lease.digest = report.digest();
            }
            lease.endedAt = now;
            return true;
          }
          case "FAILED" -> {
            lease.state = LeaseState.FAILED;
            lease.exitCode = report.exitCode();
            lease.detail = report.detail() == null ? "the runner could not start it" : report.detail();
            lease.endedAt = now;
            return true;
          }
          case "ENDED" -> {
            lease.state = LeaseState.EXITED;
            lease.exitCode = report.exitCode();
            lease.detail = report.detail() == null ? "the runner removed its container" : report.detail();
            lease.endedAt = now;
            return true;
          }
          default -> {
            return false;
          }
        }
      }
      default -> {
        return false;
      }
    }
  }

  /**
   * A report's memory facts onto its lease's row (qits-1818). A null leaves the stored value — an
   * EXITED lease keeps the last sample its container gave — and the counters and the peak never
   * move down: a lower value is a stale or coarser read, not a new truth. A report whose {@code
   * oomKilled} is true credits the lease with at least one kill (qits-2502): its container's cgroup
   * can have vanished before a sample caught the kill, which would otherwise leave {@code oomKills}
   * at 0 under docker's own {@code State.OOMKilled} true. True when {@code oomKills} rose, a first
   * report above 0 — from either source — included.
   */
  static boolean recordMemory(Lease lease, Held report) {
    if (report == null) {
      return false;
    }
    Long before = lease.oomKills;
    lease.oomKills = highest(lease.oomKills, report.oomKills());
    if (Boolean.TRUE.equals(report.oomKilled())) {
      lease.oomKills = highest(lease.oomKills, 1L);
    }
    lease.oomEvents = highest(lease.oomEvents, report.oomEvents());
    lease.memoryPeakBytes = highest(lease.memoryPeakBytes, report.memoryPeakBytes());
    if (report.oomKilled() != null) {
      lease.oomKilled = report.oomKilled();
    }
    return lease.oomKills != null && lease.oomKills > (before == null ? 0 : before);
  }

  /**
   * A report's resolvers onto its lease's row (qits-2091), written only when they differ from the
   * stored ones; a null (a runner before qits-2091) leaves the stored value. True when it wrote.
   */
  static boolean recordResolvers(Lease lease, Held report) {
    if (report == null) {
      return false;
    }
    boolean wrote = false;
    if (report.resolvers() != null) {
      List<String> reported = List.copyOf(report.resolvers());
      if (!reported.equals(resolvers(lease.resolvers))) {
        lease.resolvers = resolversText(reported);
        wrote = true;
      }
    }
    if (report.resolversStale() != null && report.resolversStale() != lease.resolversStale) {
      lease.resolversStale = report.resolversStale();
      wrote = true;
    }
    return wrote;
  }

  /**
   * A report's container memory limit onto its lease's row (qits-3601): what the runner applied, so
   * a resize can be seen to have landed. Null (an exited container, a runner before qits-3601)
   * leaves the stored one. Never a change: it publishes nothing. True when it wrote.
   */
  static boolean recordMemoryLimit(Lease lease, Held report) {
    if (report == null
        || report.memoryLimitBytes() == null
        || report.memoryLimitBytes().equals(lease.memoryLimitBytes)) {
      return false;
    }
    lease.memoryLimitBytes = report.memoryLimitBytes();
    return true;
  }

  /** A stored resolvers column as a list; empty for null or anything that is not a JSON array. */
  public static List<String> resolvers(String stored) {
    JsonNode node = LeaseSpecs.parse(stored);
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    node.forEach(member -> out.add(member.asText()));
    return List.copyOf(out);
  }

  static String resolversText(List<String> resolvers) {
    var array = JsonNodeFactory.instance.arrayNode();
    resolvers.forEach(array::add);
    return LeaseSpecs.text(array);
  }

  private static Long highest(Long stored, Long reported) {
    if (reported == null) {
      return stored;
    }
    return stored == null ? reported : Math.max(stored, reported);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  // --- internals --------------------------------------------------------------------------------

  private Lease owned(UUID id, String ownerApp) {
    Lease lease = get(id);
    if (ownerApp == null || !ownerApp.equals(lease.ownerApp)) {
      throw TargetRefusal.forbidden(
          TargetRefusal.NOT_YOUR_LEASE, "Lease " + id + " is " + lease.ownerApp + "'s");
    }
    return lease;
  }

  private static Map<String, String> requireAdopt(Map<String, String> adopt, String workKey) {
    if (adopt == null || adopt.isEmpty()) {
      return null;
    }
    String container = adopt.get("container");
    String volume = adopt.get("volume");
    if (container == null
        || volume == null
        || !DOCKER_NAME.matcher(container).matches()
        || !DOCKER_NAME.matcher(volume).matches()) {
      throw TargetRefusal.badRequest("adopt names a container and a volume, both docker names");
    }
    if (workKey == null) {
      throw TargetRefusal.badRequest("An adopted volume becomes the work volume: adopt needs a workKey");
    }
    Map<String, String> kept = new LinkedHashMap<>();
    kept.put("container", container);
    kept.put("volume", volume);
    return kept;
  }

  private static String adoptText(Map<String, String> adopt) {
    ObjectNode node = JsonNodeFactory.instance.objectNode();
    adopt.forEach(node::put);
    return LeaseSpecs.text(node);
  }

  /**
   * Moves a live lease of a release type to {@code priority}, and with it every live lease of its
   * release run: its owner's leases of the same {@code rel-} work key (qits-3950). A preparer moves
   * alone. So the owner re-ranks a request's queued work and its growths at once, as its priority
   * changes. It never makes a lease. Its owner alone.
   *
   * @throws TargetRefusal 400 without a priority; 403 NOT_YOUR_LEASE; 404 for no lease, or one
   *     past running; 409 NOT_A_RELEASE_LEASE
   */
  public Lease reprioritize(UUID id, String ownerApp, Integer priority) {
    if (priority == null) {
      throw TargetRefusal.badRequest("priority is the lease's priority, higher first");
    }
    owned(id, ownerApp);
    boolean[] moved = {false};
    Lease lease =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Lease live = Lease.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  // Only work that waits or runs is ranked; one past running has nothing to move.
                  if (live == null
                      || !java.util.EnumSet.of(LeaseState.QUEUED, LeaseState.GRANTED, LeaseState.RUNNING)
                          .contains(live.state)) {
                    throw TargetRefusal.notFound("No lease " + id + " that waits or runs");
                  }
                  if (live.slotType == null || !live.slotType.usesReleaseMemory()) {
                    throw TargetRefusal.conflict(
                        TargetRefusal.NOT_A_RELEASE_LEASE,
                        "Lease " + id + " is " + live.slotType + "; only release work is re-ranked");
                  }
                  if (live.workKey != null
                      && live.workKey.startsWith(RELEASE_WORK_KEY_PREFIX)
                      && !live.preparer()) {
                    moved[0] =
                        Lease.update(
                                "priority = ?1 where ownerApp = ?2 and workKey = ?3 and state <> ?4"
                                    + " and slotType in ?5 and priority <> ?1",
                                priority,
                                ownerApp,
                                live.workKey,
                                LeaseState.ENDED,
                                TargetAllocation.RELEASE_TYPES)
                            > 0;
                  } else if (live.priority != priority) {
                    live.priority = priority;
                    moved[0] = true;
                  }
                  if (moved[0]) {
                    LOG.infof(
                        "%s moved %s to priority %d",
                        ownerApp, live.workKey == null ? live.ownerRef : live.workKey, priority);
                  }
                  return live;
                });
    if (moved[0]) {
      allocation.requestPass();
    }
    return get(lease.id);
  }

  private static TargetRefusal leaseExists(String ownerApp, String ownerRef) {
    return TargetRefusal.conflict(
        TargetRefusal.LEASE_EXISTS, ownerApp + " holds a live lease for " + ownerRef + " already");
  }
}
