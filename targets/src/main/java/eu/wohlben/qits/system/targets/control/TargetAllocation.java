package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.control.SlotAllocator.Decision;
import eu.wohlben.qits.system.targets.control.SlotAllocator.Memory;
import eu.wohlben.qits.system.targets.control.SlotAllocator.Request;
import eu.wohlben.qits.system.targets.control.SlotAllocator.TargetSlots;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.ReleaseRequestPeak;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jboss.logging.Logger;

/**
 * <b>Runs {@link SlotAllocator} against the rows</b>, and writes what it decides: a grant (GRANTED,
 * {@code target_id}, the work volume's row on first use), or a queued lease's {@code detail}. Every
 * grant pushes its target's {@code estate}.
 *
 * <p><b>When.</b> On every lease change and every inventory ({@link #requestPass}, coalesced onto
 * one thread so a burst is one pass), and every {@code qits.system.targets.estate-interval}, when
 * every connected target is also sent its whole estate again ({@link #tick}). A pass is serialised:
 * two never interleave, so a target is never granted past its total by a race between them.
 *
 * <p><b>The work volume pins.</b> A lease whose work key already has a volume is considered on that
 * volume's target only; one whose volume is marked for purging waits until the purge is done.
 *
 * <p><b>The memory</b> (qits-2362). Each target's {@link Memory}: its capacity from the smaller of
 * {@code memory_max_bytes} and {@code memory_total_bytes} less its reserve — its own {@code
 * node_memory_reserve_bytes} when an operator set one (qits-2844), else {@code
 * qits.system.targets.node-memory-reserve} (what the node's own processes keep: the kernel, docker,
 * the runner) — the charges of its occupying leases, the charge of the newest grant of each type, and
 * its {@code builder_memory_bytes} — the cap of the shared buildkitd, which {@link SlotAllocator}
 * charges only on a target that takes CI (qits-2503; null from an older runner, charged nothing);
 * each request's charge is its spec's {@code limits.memory} ({@link DockerSizes#charge}).
 *
 * <p><b>The builder</b> (qits-2568). Each target's {@link SlotAllocator.Builder}: its {@code
 * builder_concurrent_builds} (null from an older runner, nothing capped) and how many of its
 * occupying leases carry {@code builds}; each request carries its lease's {@code builds}.
 */
@ApplicationScoped
public class TargetAllocation {

  private static final Logger LOG = Logger.getLogger(TargetAllocation.class);

  /** The queued detail of a lease whose work volume is being purged. */
  static final String VOLUME_PURGING = "its work volume is being purged";

  /** The detail of a QUEUED lease whose work volume was lost with its offline target (qits-3962). */
  static final String VOLUME_LOST = "its work volume was lost with its offline target";

  @Inject TargetPresence presence;

  @Inject TargetEvents events;

  @Inject WorkVolumes workVolumes;

  @Inject TargetsConfig config;

  /** The default {@code node-memory-reserve}, used when the configured one does not parse. */
  static final long DEFAULT_NODE_MEMORY_RESERVE = 2L * 1024 * 1024 * 1024;

  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "system-targets-allocator");
            t.setDaemon(true);
            return t;
          });

  private final AtomicBoolean queued = new AtomicBoolean();

  /** A pass soon, on the allocator's thread; requests made before it starts are one pass. */
  public void requestPass() {
    if (!queued.compareAndSet(false, true)) {
      return;
    }
    try {
      worker.execute(
          () -> {
            queued.set(false);
            try {
              pass();
            } catch (RuntimeException e) {
              LOG.warnf("An allocation pass did not complete: %s", e.toString());
            }
          });
    } catch (RejectedExecutionException stopping) {
      queued.set(false);
    }
  }

  /** {@link TargetPresence#estateChanged} for a target that may be null. */
  public void estateChanged(UUID targetId) {
    if (targetId != null) {
      presence.estateChanged(targetId);
    }
  }

  /** Every estate interval: one pass, then every connected target's estate again. */
  @Scheduled(
      every = "{qits.system.targets.estate-interval}",
      delayed = "{qits.system.targets.estate-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    try {
      pass();
      List<UUID> ids =
          QuarkusTransaction.requiringNew()
              .call(() -> Target.<Target>listAll().stream().map(t -> t.id).toList());
      for (UUID id : ids) {
        if (presence.connected(id)) {
          presence.estateChanged(id);
        }
      }
    } catch (RuntimeException e) {
      if (LaunchMode.current() != LaunchMode.TEST) {
        LOG.warnf("The estate tick did not complete: %s", e.toString());
      }
    }
  }

  /** One pass; answers its decisions, the number the tests read. */
  public synchronized List<Decision> pass() {
    Outcome outcome = QuarkusTransaction.requiringNew().call(this::decideIsolatedAndWrite);
    for (Lease lease : outcome.changed()) {
      events.leaseChanged(lease);
    }
    for (UUID target : outcome.granted()) {
      presence.estateChanged(target);
    }
    presence.probeImageMayHaveChanged();
    return outcome.decisions();
  }

  record Outcome(List<Decision> decisions, List<Lease> changed, Set<UUID> granted) {}

  /** {@link #decideAndWrite}, and the leases it held for release isolation among the changed. */
  private Outcome decideIsolatedAndWrite() {
    List<Lease> held = new ArrayList<>();
    Outcome outcome = decideAndWrite(held);
    if (held.isEmpty()) {
      return outcome;
    }
    List<Lease> changed = new ArrayList<>(outcome.changed());
    changed.addAll(held);
    return new Outcome(outcome.decisions(), changed, outcome.granted());
  }

  /**
   * Whether a QUEUED {@code lease} waits for release isolation (qits-3510), its detail {@link
   * ReleaseIsolation#WAITS_FOR_ISOLATION} (added to {@code held} when that changed it): it names a
   * {@code spec.mountPolicy}, and the target it would run on — its work volume's, else its pin —
   * has a runner that does not report {@code releaseIsolation}; or, placed by the allocator, some
   * connected target that offers release memory has such a runner. Never sent to a runner that
   * would ignore the policy: it waits until the runner is upgraded (the pin brings every runner to
   * a version that reports it) rather than fail a step that will run minutes later. A volume being
   * purged is the pass's own detail, not this.
   */
  boolean heldForIsolation(Lease lease, List<Lease> held) {
    if (lease.slotType != SlotType.RELEASE
        || ReleaseIsolation.mountPolicy(lease.spec) == null) {
      return false;
    }
    UUID targetId = null;
    if (lease.workKey != null) {
      WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(lease.ownerApp, lease.workKey));
      if (volume != null && volume.purgeRequestedAt != null) {
        return false;
      }
      targetId = volume == null ? null : volume.targetId;
    }
    if (targetId == null) {
      targetId = lease.pinTargetId;
    }
    String waits = null;
    if (targetId != null) {
      Target target = Target.findById(targetId);
      if (target != null && !ReleaseIsolation.supported(target)) {
        waits = "target " + target.name + ": " + ReleaseIsolation.WAITS_FOR_ISOLATION;
      }
    } else {
      for (Target target : Target.<Target>listAll()) {
        if (target.maxReleaseMemory != null
            && target.maxReleaseMemory > 0
            && presence.connected(target.id)
            && !ReleaseIsolation.supported(target)) {
          waits = "target " + target.name + ": " + ReleaseIsolation.WAITS_FOR_ISOLATION;
          break;
        }
      }
    }
    if (waits == null) {
      return false;
    }
    if (setDetail(lease, waits)) {
      held.add(lease);
    }
    return true;
  }

  private Outcome decideAndWrite(List<Lease> held) {
    // FOR UPDATE, in id order: an owner's end or an inventory of the same lease waits for this pass
    // (or this pass for it, and a lease it ended is then no longer QUEUED and skipped), so a grant
    // can never overwrite an ENDED, nor an ENDED be lost under a grant. See Leases.
    List<Lease> queue =
        new ArrayList<>(
            Lease.<Lease>find("state = ?1 order by id", LeaseState.QUEUED)
                .withLock(LockModeType.PESSIMISTIC_WRITE)
                .list());
    // qits-3510: a lease whose mount policy its target's runner cannot honour is not placed
    queue.removeIf(lease -> heldForIsolation(lease, held));
    // qits-3601: a placed RELEASE lease's growth waits in the same queue, on its own target
    List<Lease> growing =
        Lease.<Lease>find(
                "state in ?1 and releaseMemoryRequested is not null and targetId is not null"
                    + " order by id",
                Set.of(LeaseState.GRANTED, LeaseState.RUNNING))
            .withLock(LockModeType.PESSIMISTIC_WRITE)
            .list();
    if (queue.isEmpty() && growing.isEmpty()) {
      return new Outcome(List.of(), List.of(), Set.of());
    }
    List<Target> rows = Target.<Target>listAll();
    List<TargetSlots> slots = slotsInTransaction(rows);
    Map<UUID, Target> byId = new HashMap<>();
    for (Target target : rows) {
      byId.put(target.id, target);
    }
    Map<UUID, Lease> leases = new HashMap<>();
    Map<UUID, WorkVolume> volumes = new HashMap<>();
    List<Request> requests = new ArrayList<>();
    List<Lease> changed = new ArrayList<>();
    // qits-3950: the release runs, their order keys and what each running one keeps.
    Runs runs = runsInTransaction();
    for (Lease lease : queue) {
      leases.put(lease.id, lease);
      UUID pinned = lease.pinTargetId;
      // qits-3952: an image build from git reads no volume, so its volume does not pin it.
      if (lease.volumeKey() != null) {
        WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(lease.ownerApp, lease.workKey));
        if (volume != null) {
          if (volume.purgeRequestedAt != null) {
            if (setDetail(lease, VOLUME_PURGING)) {
              changed.add(lease);
            }
            continue;
          }
          if (volume.lost()) {
            if (setDetail(lease, VOLUME_LOST)) {
              changed.add(lease);
            }
            continue;
          }
          volumes.put(lease.id, volume);
          pinned = volume.targetId;
        }
      }
      requests.add(runs.order(lease, requestOf(lease, pinned)));
    }
    Map<UUID, Lease> grows = new HashMap<>();
    for (Lease lease : growing) {
      int wanted = poolHoldAt(lease.releaseMemoryRequested);
      Target on = byId.get(lease.targetId);
      int offered = on == null || on.maxReleaseMemory == null ? 0 : Math.max(0, on.maxReleaseMemory);
      int floor = lease.preparer() ? 0 : poolHoldAt(0);
      if (on != null && wanted + floor > offered) {
        // qits-3950: its target's release memory was lowered under it. It never fits there, so it
        // is not queued, where it would hold back every ask behind it.
        if (setDetail(
            lease,
            waitsToGrow(
                wanted,
                "target "
                    + on.name
                    + " offers "
                    + offered
                    + " MB of release memory: it never fits there; raise the target's release"
                    + " memory"))) {
          changed.add(lease);
        }
        continue;
      }
      grows.put(lease.id, lease);
      requests.add(runs.order(lease, growthOf(lease, poolHoldOf(lease), wanted)));
    }
    List<Decision> decisions = SlotAllocator.allocate(slots, requests, runs.keeps());
    Set<UUID> granted = new LinkedHashSet<>();
    Instant now = Instant.now();
    for (Decision decision : decisions) {
      Lease grown = grows.get(decision.leaseId());
      if (grown != null) {
        if (decision.granted()) {
          runs.peak(grown, poolHoldAt(grown.releaseMemoryRequested));
        }
        if (grew(grown, decision, poolHoldAt(grown.releaseMemoryRequested))) {
          changed.add(grown);
          if (decision.granted()) {
            granted.add(grown.targetId);
          }
        }
        continue;
      }
      Lease lease = leases.get(decision.leaseId());
      if (!decision.granted()) {
        if (setDetail(lease, decision.detail())) {
          changed.add(lease);
        }
        continue;
      }
      Target target = byId.get(decision.targetId());
      runs.peak(lease, requestOf(lease, target.id).poolHold());
      lease.state = LeaseState.GRANTED;
      lease.targetId = target.id;
      lease.grantedAt = now;
      lease.detail = null;
      if (lease.volumeKey() != null && !volumes.containsKey(lease.id)) {
        WorkVolume volume = new WorkVolume();
        volume.ownerApp = lease.ownerApp;
        volume.workKey = lease.workKey;
        volume.targetId = target.id;
        volume.volumeName = volumeName(lease, target.id);
        volume.createdAt = now;
        volume.persist();
      }
      LOG.infof(
          "Granted %s lease %s (%s of %s) on target %s",
          lease.slotType, lease.id, lease.ownerRef, lease.ownerApp, target.name);
      changed.add(lease);
      granted.add(target.id);
    }
    return new Outcome(decisions, changed, granted);
  }

  /**
   * The release runs as a pass sees them (qits-3950). A run is one release request: the work of a
   * {@code rel-} work key with a volume. Its order key is when its volume was held — the request's
   * start, as a target admits only as many requests as it runs at once ({@link
   * #volumeTargetInTransaction}). A run that runs, one with a live lease, keeps on its volume's
   * target what its next step may need: the most one of its leases held there so far ({@link
   * WorkVolume#peakReleaseMemory}; qits-3958: no fixed floor), less what it holds
   * there now. {@code oldest} is, per target, the start of the oldest run that runs there: the key
   * of the preparer's growths, whose commands are every run's checkouts.
   */
  final class Runs {
    private final Map<String, WorkVolume> volumes;
    private final List<SlotAllocator.RunKeep> keeps;
    private final Map<UUID, SlotAllocator.RunKeep> oldest;
    private final Map<String, Integer> priorities;

    Runs(
        Map<String, WorkVolume> volumes,
        List<SlotAllocator.RunKeep> keeps,
        Map<UUID, SlotAllocator.RunKeep> oldest,
        Map<String, Integer> priorities) {
      this.volumes = volumes;
      this.keeps = keeps;
      this.oldest = oldest;
      this.priorities = priorities;
    }

    List<SlotAllocator.RunKeep> keeps() {
      return keeps;
    }

    /** {@code request} of {@code lease} with its order key. */
    Request order(Lease lease, Request request) {
      if (lease.preparer()) {
        SlotAllocator.RunKeep first = lease.targetId == null ? null : oldest.get(lease.targetId);
        return first == null
            ? request
            : request.forRun(null, first.startedAt(), Math.max(request.priority(), first.priority()));
      }
      WorkVolume volume = volumeOf(lease);
      String run = runOf(lease);
      return volume == null
          ? request
          : request.forRun(
              run, volume.createdAt, priorities.getOrDefault(run, request.priority()));
    }

    /** Records that one lease of {@code lease}'s run holds {@code mb} now. */
    void peak(Lease lease, int mb) {
      WorkVolume volume = volumeOf(lease);
      if (volume != null && mb > volume.peakReleaseMemory) {
        volume.peakReleaseMemory = mb;
      }
    }

    private WorkVolume volumeOf(Lease lease) {
      String run = runOf(lease);
      return run == null ? null : volumes.get(run);
    }
  }

  /** The run of {@code lease}: its owner and {@code rel-} work key, else null. */
  static String runOf(Lease lease) {
    if (lease.slotType == null
        || !lease.slotType.usesReleaseMemory()
        || lease.preparer()
        || lease.workKey == null
        || !lease.workKey.startsWith(Leases.RELEASE_WORK_KEY_PREFIX)) {
      return null;
    }
    return lease.ownerApp + "/" + lease.workKey;
  }

  /**
   * The release runs that proceed now (qits-3977): a command runs in one of their leases or ended
   * there less than {@code release.keep-grace} ago, an image build of theirs is placed, or one of
   * their leases asks to grow. Only these keep memory for their next step ({@link Runs}).
   */
  Set<String> proceedingInTransaction() {
    Set<String> proceeding = new java.util.HashSet<>();
    Instant since = Instant.now().minus(config.release().keepGrace());
    List<Object[]> execs =
        Lease.getEntityManager()
            .createQuery(
                "select l.ownerApp, e.workKey, l.workKey from LeaseExec e, Lease l"
                    + " where e.leaseId = l.id and l.state in :occupying"
                    + " and (e.endedAt is null or e.endedAt > :since)",
                Object[].class)
            .setParameter("occupying", LeaseState.OCCUPYING)
            .setParameter("since", since)
            .getResultList();
    for (Object[] row : execs) {
      String key = row[1] != null ? (String) row[1] : (String) row[2];
      if (key != null && key.startsWith(Leases.RELEASE_WORK_KEY_PREFIX)) {
        proceeding.add(row[0] + "/" + key);
      }
    }
    for (Lease lease :
        Lease.<Lease>list(
            "targetId is not null and state in ?1 and slotType in ?2",
            LeaseState.OCCUPYING,
            RELEASE_TYPES)) {
      String run = runOf(lease);
      if (run != null
          && (lease.slotType == SlotType.IMAGE_BUILD || lease.releaseMemoryRequested != null)) {
        proceeding.add(run);
      }
    }
    return proceeding;
  }

  /** {@link Runs} now, inside the caller's transaction. */
  Runs runsInTransaction() {
    Map<String, WorkVolume> volumes = new HashMap<>();
    for (WorkVolume volume : WorkVolume.<WorkVolume>list(
        "purgeRequestedAt is null and lostAt is null")) {
      if (volume.workKey != null && volume.workKey.startsWith(Leases.RELEASE_WORK_KEY_PREFIX)) {
        volumes.put(volume.ownerApp + "/" + volume.workKey, volume);
      }
    }
    Map<String, Integer> held = new HashMap<>();
    Set<String> running = new java.util.HashSet<>();
    // A run's priority: the highest of its leases that have not ended (its owner moves them all).
    Map<String, Integer> priorities = new HashMap<>();
    for (Lease lease :
        Lease.<Lease>list("state <> ?1 and slotType in ?2", LeaseState.ENDED, RELEASE_TYPES)) {
      String run = runOf(lease);
      if (run != null) {
        priorities.merge(run, lease.priority, Math::max);
      }
    }
    for (Lease lease :
        Lease.<Lease>list(
            "targetId is not null and state in ?1 and slotType in ?2",
            LeaseState.OCCUPYING,
            RELEASE_TYPES)) {
      String run = runOf(lease);
      WorkVolume volume = run == null ? null : volumes.get(run);
      if (volume == null) {
        continue;
      }
      running.add(run);
      if (lease.targetId.equals(volume.targetId)) {
        held.merge(run, poolHoldOf(lease), Integer::sum);
      }
    }
    Set<String> proceeding = proceedingInTransaction();
    List<SlotAllocator.RunKeep> keeps = new ArrayList<>();
    Map<UUID, SlotAllocator.RunKeep> oldest = new HashMap<>();
    for (String run : running) {
      WorkVolume volume = volumes.get(run);
      // qits-3958: what it used at most, never a fixed floor: steps hold what they learned.
      // qits-3977: only a run that proceeds keeps it. One whose container idles at a gate, for an
      // approval, or after it was rejected keeps nothing: 2026-12-16 five such runs kept 22792 MB of
      // qits-laptop's 13000 and its steps waited with 11488 MB free.
      int keep =
          proceeding.contains(run)
              ? Math.max(0, volume.peakReleaseMemory - held.getOrDefault(run, 0))
              : 0;
      SlotAllocator.RunKeep entry =
          new SlotAllocator.RunKeep(
              volume.targetId, run, volume.createdAt, keep, priorities.getOrDefault(run, 0));
      keeps.add(entry);
      // The first run in the queue's order there: highest priority, then started first.
      oldest.merge(
          volume.targetId,
          entry,
          (a, b) ->
              a.priority() != b.priority()
                  ? (a.priority() > b.priority() ? a : b)
                  : (a.startedAt().isBefore(b.startedAt()) ? a : b));
    }
    return new Runs(volumes, keeps, oldest, priorities);
  }

  /**
   * Every target as {@link SlotAllocator} sees it now, inside the caller's transaction: its slots,
   * maximums and used counts, its connection, quarantine and sign-in, its {@link Memory} and its
   * {@link SlotAllocator.Builder}. The one reading of the rows a pass ({@link #pass}) and the
   * capacity read ({@link #capacity}, qits-2573) both place against.
   */
  List<TargetSlots> slotsInTransaction(List<Target> rows) {
    Map<UUID, Map<SlotType, Integer>> used = Targets.usedInTransaction();
    Map<UUID, Long> committed = committedInTransaction();
    Map<UUID, Map<SlotType, Long>> lastCharges = lastChargesInTransaction();
    long reserve = nodeMemoryReserve();
    // qits-2568: each target's occupying leases that build, counted against its builder's width.
    Map<UUID, Integer> building = buildingInTransaction();
    // qits-3371, qits-3950: the release memory each target's RELEASE and IMAGE_BUILD leases hold.
    Map<UUID, Integer> release = releaseUsedInTransaction();
    // qits-3886: the MB each target's IMAGE_BUILD leases take of its shared builder.
    Map<UUID, Integer> imageBuilding = imageBuildingInTransaction();
    List<TargetSlots> slots = new ArrayList<>();
    for (Target target : rows) {
      slots.add(
          new TargetSlots(
                  target.id,
                  target.name,
                  target.slotsTotal,
                  target.reservations(),
                  target.maximums(),
                  used.getOrDefault(target.id, Map.of()),
                  presence.connected(target.id),
                  target.quarantined(),
                  target.signedIn(),
                  new Memory(
                      capacityOf(target, reserve),
                      committed.getOrDefault(target.id, 0L),
                      lastCharges.get(target.id),
                      builderChargeOf(target)))
              .withBuilder(
                  new SlotAllocator.Builder(
                      target.builderConcurrentBuilds, building.getOrDefault(target.id, 0)))
              .withRelease(
                  SlotAllocator.ReleasePool.of(
                          target.maxReleaseMemory, release.getOrDefault(target.id, 0))
                      .withBuilder(
                          target.builderMemoryBytes, imageBuilding.getOrDefault(target.id, 0))
                      .withCpu(SlotAllocator.Cpu.of(target.cpuCount, target.cpuLoad))));
    }
    return slots;
  }

  /**
   * A waiting growth (qits-3601) as {@link SlotAllocator} places it: a RELEASE request on the
   * lease's own target for the MB it lacks, in the queue at the time it was asked. It holds {@code
   * held} MB now ({@link #poolHoldOf}) and will hold {@code wanted} ({@link #poolHoldAt}); only the
   * difference is asked (qits-3950). A 0 MB lease under the 128m idle limit already holds 128, so a
   * growth to 3000 lacks 2872, not 3000.
   */
  static Request growthOf(Lease lease, int held, int wanted) {
    return Request.release(
        lease.id,
        lease.priority,
        lease.releaseMemoryRequestedAt,
        lease.targetId,
        0,
        Math.max(0, wanted - held));
  }

  /** The detail of a RUNNING lease whose growth waits: why, and to how much it would hold. */
  static String waitsToGrow(int wanted, String why) {
    return "waits to grow to " + wanted + " MB of release memory: " + why;
  }

  /**
   * The MB a RELEASE lease, a request container or a preparer, holds of the pool at {@code memoryMb}
   * (qits-3950): {@code memoryMb} itself, or the {@code release.idle-memory} limit it runs under at
   * 0. What {@link #poolHoldOf} answers for such a lease at that size; the resize door and a growth
   * compare it with what the lease holds now.
   */
  int poolHoldAt(int memoryMb) {
    return SlotAllocator.ReleasePool.hold(
        memoryMb, memoryMb > 0 ? memoryMb * Lease.MB : idleBytes());
  }

  /** {@code release.idle-memory} in bytes; 0 when it does not parse. */
  long idleBytes() {
    return DockerSizes.parse(config.release().idleMemory()).orElse(0);
  }

  /** {@code release.checkout-memory} in MB, rounded up; 0 when it does not parse. */
  int checkoutMb() {
    return SlotAllocator.ReleasePool.hold(
        0, DockerSizes.parse(config.release().checkoutMemory()).orElse(0));
  }

  /**
   * A growth's decision onto its lease: granted, the MB are its own and the wait is over; else the
   * detail says why it waits, and to how much it would hold ({@code wanted}). True when the row
   * changed.
   */
  static boolean grew(Lease lease, Decision decision, int wanted) {
    if (decision.granted()) {
      LOG.infof(
          "Lease %s (%s of %s) grows from %d to %d MB of release memory",
          lease.id, lease.ownerRef, lease.ownerApp, lease.releaseUnits(), lease.releaseMemoryRequested);
      lease.releaseMemory = lease.releaseMemoryRequested;
      lease.releaseMemoryRequested = null;
      lease.releaseMemoryRequestedAt = null;
      lease.detail = null;
      return true;
    }
    return setDetail(lease, waitsToGrow(wanted, decision.detail()));
  }

  /** A queued lease as {@link SlotAllocator} places it, pinned to {@code pinned} (or nothing). */
  static Request requestOf(Lease lease, UUID pinned) {
    return new Request(
        lease.id,
        lease.slotType,
        lease.priority,
        lease.requestedAt,
        pinned,
        DockerSizes.charge(lease.spec),
        lease.avoidTargetId,
        lease.builds,
        lease.releaseUnits());
  }

  /**
   * What the targets could still grant of {@code type} now (qits-2573), and how many leases of it
   * wait: {@link SlotAllocator#grantable} over the rows a pass reads, with the queue as a pass would
   * place it, priced as {@link SlotAllocator#grantable} says ({@link #newestChargeInTransaction}) — a lease pinned by its work volume on that volume's target, one whose volume is being
   * purged left out. A read: no lock, no write, no event, so it never holds a pass.
   */
  public Capacity capacity(SlotType type) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              List<Target> rows = Target.<Target>list("order by name");
              List<TargetSlots> slots = slotsInTransaction(rows);
              List<Request> requests = new ArrayList<>();
              // qits-3977: ordered and kept as a pass orders and keeps them, growths included, so
              // a target whose steps wait reads no room (qits-3964 moves them by this answer).
              Runs runs = runsInTransaction();
              int queued = 0;
              for (Lease lease : Lease.<Lease>list("state = ?1 order by id", LeaseState.QUEUED)) {
                if (lease.slotType == type) {
                  queued++;
                }
                UUID pinned = lease.pinTargetId;
                if (lease.volumeKey() != null) {
                  WorkVolume volume =
                      WorkVolume.findById(new WorkVolume.Key(lease.ownerApp, lease.workKey));
                  if (volume != null) {
                    if (volume.purgeRequestedAt != null || volume.lost()) {
                      continue;
                    }
                    pinned = volume.targetId;
                  }
                }
                requests.add(runs.order(lease, requestOf(lease, pinned)));
              }
              Map<UUID, Integer> offered = new HashMap<>();
              rows.forEach(
                  t -> offered.put(t.id, t.maxReleaseMemory == null ? 0 : t.maxReleaseMemory));
              for (Lease lease :
                  Lease.<Lease>list(
                      "state in ?1 and releaseMemoryRequested is not null and targetId is not null"
                          + " order by id",
                      Set.of(LeaseState.GRANTED, LeaseState.RUNNING))) {
                int wanted = poolHoldAt(lease.releaseMemoryRequested);
                int floor = lease.preparer() ? 0 : poolHoldAt(0);
                if (wanted + floor <= offered.getOrDefault(lease.targetId, 0)) {
                  requests.add(runs.order(lease, growthOf(lease, poolHoldOf(lease), wanted)));
                }
              }
              return new Capacity(
                  type,
                  queued,
                  SlotAllocator.grantable(
                      slots, requests, type, newestChargeInTransaction(type), runs.keeps()));
            });
  }

  /**
   * The charge of the newest lease of {@code type} granted on any target (0 if none): what {@link
   * #capacity} prices a new lease at on a target that never ran that type (qits-2573). Of two
   * granted in the same instant the larger id wins, as {@link #lastChargesInTransaction} keeps it.
   */
  static long newestChargeInTransaction(SlotType type) {
    List<?> rows =
        Lease.getEntityManager()
            .createNativeQuery(
                "select spec -> 'limits' ->> 'memory' from lease"
                    + " where slot_type = ?1 and target_id is not null and granted_at is not null"
                    + " order by granted_at desc, id desc limit 1")
            .setParameter(1, type.name())
            .getResultList();
    if (rows.isEmpty()) {
      return 0L;
    }
    return DockerSizes.parse((String) rows.get(0)).orElse(0);
  }

  /**
   * {@link #capacity}'s answer: {@code queued}, the leases of {@code type} that wait; {@code
   * targets}, each target's {@link SlotAllocator.Grantable}, by name.
   */
  public record Capacity(SlotType type, int queued, List<SlotAllocator.Grantable> targets) {

    /** The leases of {@code type} the targets hold now. */
    public int held() {
      return targets.stream().mapToInt(SlotAllocator.Grantable::held).sum();
    }

    /** How many more the targets can grant now, summed. */
    public int grantable() {
      return targets.stream().mapToInt(SlotAllocator.Grantable::grantable).sum();
    }
  }

  /**
   * {@code qits.system.targets.node-memory-reserve} in bytes, the reserve of every target that sets
   * none of its own ({@link #nodeMemoryReserve(Target, long)}); 2g when it does not parse. The one
   * reading of the key: placement and the patch door's memory check ({@link Targets#patch}) both
   * take it from here.
   */
  long nodeMemoryReserve() {
    return nodeMemoryReserve(config);
  }

  /**
   * The reserve placement holds back on {@code target} (qits-2844): its own {@code
   * node_memory_reserve_bytes} when an operator set one, else {@code globalReserveBytes} ({@link
   * #nodeMemoryReserve()}). The platform host runs the platform's own services beside its leases,
   * which the one global figure does not cover.
   */
  static long nodeMemoryReserve(Target target, long globalReserveBytes) {
    return target.nodeMemoryReserveBytes != null
        ? Math.max(0L, target.nodeMemoryReserveBytes)
        : globalReserveBytes;
  }

  /** {@link #nodeMemoryReserve(Target, long)} with the configured global: what a view reports. */
  public long nodeMemoryReserve(Target target) {
    return target.nodeMemoryReserveBytes != null
        ? Math.max(0L, target.nodeMemoryReserveBytes)
        : nodeMemoryReserve();
  }

  /**
   * {@code target}'s lease capacity: the smaller of its reported {@code memory_max_bytes} and
   * {@code memory_total_bytes} less its reserve ({@link #nodeMemoryReserve(Target, long)}) and less
   * the release memory it offers (qits-3371, {@link Target#releaseMemoryBytes}); null when it
   * reported neither. The one place placement and the patch door's memory check size a target. The
   * release memory is held back like the reserve: every RELEASE and IMAGE_BUILD lease is held in it
   * alone (qits-3950), so the other leases never use it and nothing is charged twice.
   */
  static Long capacityOf(Target target, long globalReserveBytes) {
    return Memory.capacity(
        nodeMemoryReserve(target, globalReserveBytes) + target.releaseMemoryBytes(),
        target.memoryMaxBytes,
        target.memoryTotalBytes);
  }

  /**
   * What {@code target}'s builder is charged to its other leases' memory (qits-2503, qits-3957):
   * its reported cap less the release memory it offers. The runner runs the builder under that
   * release memory ({@code Ack.builderMemory}): it is one budget, already held back from the
   * capacity ({@link #capacityOf}) and charged by the MB to each image build, so charging it again
   * would count it twice. A builder beyond it — a target that offers none — is charged as before.
   */
  static long builderChargeOf(Target target) {
    return Math.max(0L, Memory.builderOf(target.builderMemoryBytes) - target.releaseMemoryBytes());
  }

  /**
   * {@code target}'s capacity before its release memory is held back (qits-3371): what the release
   * memory an operator sets may not exceed. Null when it reported no memory.
   */
  static Long capacityBeforeReleaseOf(Target target, long globalReserveBytes) {
    return Memory.capacity(
        nodeMemoryReserve(target, globalReserveBytes),
        target.memoryMaxBytes,
        target.memoryTotalBytes);
  }

  /** {@link #nodeMemoryReserve()} for a caller holding only the config ({@link Targets#patch}). */
  static long nodeMemoryReserve(TargetsConfig config) {
    var parsed = DockerSizes.parse(config.nodeMemoryReserve());
    if (parsed.isEmpty()) {
      LOG.warnf(
          "qits.system.targets.node-memory-reserve=%s is not a docker size; reserving 2g",
          config.nodeMemoryReserve());
      return DEFAULT_NODE_MEMORY_RESERVE;
    }
    return parsed.getAsLong();
  }

  /** The slot types whose leases are held in a target's release memory (qits-3371, qits-3886). */
  static final List<SlotType> RELEASE_TYPES =
      java.util.Arrays.stream(SlotType.values()).filter(SlotType::usesReleaseMemory).toList();

  /**
   * The charges of each target's GRANTED, RUNNING and ENDING leases, summed. Every lease of a
   * release type is left out, whatever MB it asked (qits-3950): it is held in the pool ({@link
   * #releaseUsedInTransaction}), which the capacity already holds back. Before qits-3950 a 0 MB one
   * was charged here, so release work filled the memory kept for every other lease.
   */
  static Map<UUID, Long> committedInTransaction() {
    Map<UUID, Long> committed = new HashMap<>();
    List<Object[]> rows =
        Lease.getEntityManager()
            .createQuery(
                "select l.targetId, l.spec from Lease l where l.targetId is not null"
                    + " and l.state in :occupying and l.slotType not in :release",
                Object[].class)
            .setParameter("occupying", LeaseState.OCCUPYING)
            .setParameter("release", RELEASE_TYPES)
            .getResultList();
    for (Object[] row : rows) {
      committed.merge((UUID) row[0], DockerSizes.charge((String) row[1]), Long::sum);
    }
    return committed;
  }

  /**
   * The release memory each target's GRANTED, RUNNING and ENDING RELEASE and IMAGE_BUILD leases
   * hold, in MB (qits-3371, qits-3950): each at {@link #poolHoldOf}. What {@link
   * SlotAllocator.ReleasePool#used()} counts, for placement and for the view alike.
   */
  Map<UUID, Integer> releaseUsedInTransaction() {
    Map<UUID, Integer> used = new HashMap<>();
    for (Lease lease :
        Lease.<Lease>list(
            "targetId is not null and state in ?1 and slotType in ?2",
            LeaseState.OCCUPYING,
            RELEASE_TYPES)) {
      used.merge(lease.targetId, poolHoldOf(lease), Integer::sum);
    }
    return used;
  }

  /**
   * The MB {@code lease}, of a release type, holds of its target's release memory (qits-3950):
   * {@link SlotAllocator.ReleasePool#hold} of its MB and the memory limit its container runs under
   * ({@link #limitBytesOf}). 0 for any other type.
   */
  int poolHoldOf(Lease lease) {
    if (lease.slotType == null || !lease.slotType.usesReleaseMemory()) {
      return 0;
    }
    return SlotAllocator.ReleasePool.hold(lease.releaseUnits(), limitBytesOf(lease));
  }

  /**
   * The memory limit {@code lease}'s container runs under, in bytes: the estate's per-lease memory
   * ({@link #memoryOf}) where it carries one, which a resize changes without a new spec, else the
   * spec's {@code limits.memory}.
   */
  long limitBytesOf(Lease lease) {
    String memory = memoryOf(lease);
    return memory != null ? DockerSizes.parse(memory).orElse(0) : DockerSizes.charge(lease.spec);
  }

  /**
   * The release memory each target's GRANTED, RUNNING and ENDING IMAGE_BUILD leases take, in MB
   * (qits-3886): what {@link SlotAllocator.ReleasePool#building()} counts against the builder.
   */
  static Map<UUID, Integer> imageBuildingInTransaction() {
    Map<UUID, Integer> used = new HashMap<>();
    List<Object[]> rows =
        Lease.getEntityManager()
            .createQuery(
                "select l.targetId, sum(l.releaseMemory) from Lease l where l.targetId is not null"
                    + " and l.slotType = :imageBuild and l.releaseMemory > 0"
                    + " and l.state in :occupying group by l.targetId",
                Object[].class)
            .setParameter("imageBuild", SlotType.IMAGE_BUILD)
            .setParameter("occupying", LeaseState.OCCUPYING)
            .getResultList();
    for (Object[] row : rows) {
      used.put((UUID) row[0], ((Number) row[1]).intValue());
    }
    return used;
  }

  /**
   * {@link #releaseUsedInTransaction()} for one target, in its own transaction: the view's {@code
   * releaseMemory.used}, the same figure placement reads.
   */
  public int releaseUsed(UUID targetId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> releaseUsedInTransaction().getOrDefault(targetId, 0));
  }

  /**
   * The target a held work volume is commissioned on (qits-3371), inside the caller's transaction:
   * {@link SlotAllocator#volumeTarget} over the rows a pass reads, less what is already bound for
   * each pool ({@link #pendingReleaseInTransaction}); null when no available target offers release
   * memory.
   */
  UUID volumeTargetInTransaction() {
    return volumeTargetInTransaction(Set.of());
  }

  /**
   * {@link #volumeTargetInTransaction()} on every target but {@code excluded}: the targets that
   * still hold the request's lost volume under the same name (qits-3962), until their runner purged
   * it.
   */
  UUID volumeTargetInTransaction(Set<UUID> excluded) {
    List<Target> rows =
        Target.<Target>listAll().stream().filter(t -> !excluded.contains(t.id)).toList();
    Map<UUID, List<WorkVolume>> volumes = provisionedVolumesInTransaction();
    int idle = poolHoldAt(0);
    int estimate = requestEstimateInTransaction();
    // qits-3958: a target that has no room for one more request is bounded at what it holds; the
    // others are not bounded.
    Map<UUID, Integer> provisioned = new HashMap<>();
    Map<UUID, Integer> concurrency = new HashMap<>();
    for (Target row : rows) {
      List<Integer> held = heldOf(volumes.getOrDefault(row.id, List.of()), idle, estimate);
      provisioned.put(row.id, held.size());
      if (!takesAnotherRequest(row, held, estimate)) {
        concurrency.put(row.id, held.size());
      }
    }
    return SlotAllocator.volumeTarget(
        slotsInTransaction(rows), pendingReleaseInTransaction(), provisioned, concurrency);
  }

  /**
   * What a release request is expected to hold at its biggest step (qits-3958, qits-4005,
   * qits-4016): the {@code release.estimate-percentile} of the peaks of the newest {@code
   * release.estimate-requests} release requests that ended, fleet-wide ({@link
   * ReleaseRequestPeak}); a request missing from that count, as too few have ended yet, counts at
   * {@code release.image-build-memory}. Not the live volumes: one heavy request that runs does not
   * move how many requests every target is given. Inside the caller's transaction.
   */
  int requestEstimateInTransaction() {
    int count = Math.max(1, config.release().estimateRequests());
    int idle = poolHoldAt(0);
    List<Integer> peaks =
        ReleaseRequestPeak.<ReleaseRequestPeak>find(
                "peakReleaseMemory > ?1 order by purgedAt desc, workKey", idle)
            .page(0, count)
            .list()
            .stream()
            .map(r -> r.peakReleaseMemory)
            .toList();
    return SlotAllocator.requestEstimate(
        peaks,
        idle,
        config.release().imageBuildMemory(),
        count,
        config.release().estimatePercentile());
  }

  /**
   * How many release requests {@code target} is given at once (qits-4005, {@link
   * SlotAllocator#buildsAtOnce}): its release memory over {@code estimate}, at most its cores over
   * {@code release.cores-per-build}, at least 1; 0 when it offers no release memory.
   */
  int requestsAtOnce(Target target, int estimate) {
    return SlotAllocator.buildsAtOnce(
        target.maxReleaseMemory == null ? 0 : target.maxReleaseMemory,
        target.cpuCount,
        estimate,
        config.release().coresPerBuild());
  }

  /**
   * {@link #requestsAtOnce(Target, int)} now, in its own transaction: the target view's {@code
   * releaseMemory.requestsAtOnce}, the same figure placement bounds a target by.
   */
  public int requestsAtOnce(Target target) {
    return QuarkusTransaction.requiringNew()
        .call(() -> requestsAtOnce(target, requestEstimateInTransaction()));
  }

  /**
   * Whether {@code row} takes one more release request, holding {@code held} (qits-3977, qits-4005):
   * never more requests than it builds at once, and fewer while its memory or its CPUs say no. The
   * one check every placement of a request on a target passes, a move's too (qits-4022).
   */
  private boolean takesAnotherRequest(Target row, List<Integer> held, int estimate) {
    return SlotAllocator.takesAnotherRequest(
        row.maxReleaseMemory == null ? 0 : row.maxReleaseMemory,
        SlotAllocator.Cpu.of(row.cpuCount, row.cpuLoad),
        held,
        estimate,
        requestsAtOnce(row, estimate));
  }

  /**
   * Whether the request of {@code ownerApp}'s work volume {@code workKey} may run on the target that
   * holds the volume (qits-4037): yes while it counts there already (a live lease mounts the volume,
   * or it was held less than {@code release.provision-grace} ago), else only when that target takes
   * one more request ({@link #takesAnotherRequestInTransaction}). A request that waited at a gate
   * counts nowhere, so one that resumes onto a target that is full again is refused: it moves, or
   * gives its volume back and waits in the queue. True for a key with no volume.
   */
  boolean takesItsRequestInTransaction(String ownerApp, String workKey) {
    eu.wohlben.qits.system.targets.entity.WorkVolume volume =
        eu.wohlben.qits.system.targets.entity.WorkVolume.findById(
            new eu.wohlben.qits.system.targets.entity.WorkVolume.Key(ownerApp, workKey));
    if (volume == null || volume.targetId == null) {
      return true;
    }
    for (eu.wohlben.qits.system.targets.entity.WorkVolume counted :
        provisionedVolumesInTransaction().getOrDefault(volume.targetId, List.of())) {
      if (ownerApp.equals(counted.ownerApp) && workKey.equals(counted.workKey)) {
        return true;
      }
    }
    return takesAnotherRequestInTransaction(volume.targetId);
  }

  /**
   * Whether {@code targetId} takes one more release request now (qits-4022), inside the caller's
   * transaction: the check {@link #volumeTargetInTransaction} places a request by, over the same
   * provisioned volumes and estimate. A hold that names the target is bounded by it, so a request
   * that moves never lands on a target that holds as many requests as it builds at once.
   */
  boolean takesAnotherRequestInTransaction(UUID targetId) {
    Target row = Target.findById(targetId);
    if (row == null) {
      return false;
    }
    int estimate = requestEstimateInTransaction();
    List<Integer> held =
        heldOf(
            provisionedVolumesInTransaction().getOrDefault(targetId, List.of()),
            poolHoldAt(0),
            estimate);
    return takesAnotherRequest(row, held, estimate);
  }

  /**
   * What each of {@code volumes} is expected to hold (qits-3958): its learned peak, else {@code
   * estimate}. Placement and {@link #requestsFree} read it alike.
   */
  private static List<Integer> heldOf(List<WorkVolume> volumes, int idle, int estimate) {
    List<Integer> held = new ArrayList<>();
    for (WorkVolume volume : volumes) {
      held.add(volume.peakReleaseMemory > idle ? volume.peakReleaseMemory : estimate);
    }
    return held;
  }

  /**
   * How many more release requests placement gives {@code target} now, in its own transaction
   * (qits-4019): {@link SlotAllocator#requestsTaken}, the check {@link #volumeTargetInTransaction}
   * admits a request by, over the same provisioned volumes, estimate and {@code requestsAtOnce}. The
   * target view's {@code releaseMemory.requestsFree}, so a reader never re-derives it.
   */
  public int requestsFree(Target target) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              int estimate = requestEstimateInTransaction();
              List<Integer> held =
                  heldOf(
                      provisionedVolumesInTransaction().getOrDefault(target.id, List.of()),
                      poolHoldAt(0),
                      estimate);
              return SlotAllocator.requestsTaken(
                  target.maxReleaseMemory == null ? 0 : target.maxReleaseMemory,
                  SlotAllocator.Cpu.of(target.cpuCount, target.cpuLoad),
                  held,
                  estimate,
                  requestsAtOnce(target, estimate));
            });
  }

  /**
   * How many release requests {@code targetId} holds provisioned now, in its own transaction
   * (qits-4019): {@link #provisionedInTransaction()} for one target, the target view's {@code
   * releaseMemory.provisioned}, the count {@code requestsAtOnce} bounds.
   */
  public int provisioned(UUID targetId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> provisionedInTransaction().getOrDefault(targetId, 0));
  }

  /**
   * The release requests each target holds provisioned (qits-3950): its release volumes, not being
   * purged, that a live lease mounts, or that no lease ever mounted and were held less than {@code
   * release.provision-grace} ago (its container on the way). A request whose container ended at a
   * gate holds its volume but no longer counts: it runs nothing until it moves on. A volume held
   * and then abandoned stops counting after the grace, and one being purged (its request closed)
   * never counts, so no such volume holds a target's place for ever.
   */
  Map<UUID, Integer> provisionedInTransaction() {
    Map<UUID, Integer> provisioned = new HashMap<>();
    provisionedVolumesInTransaction().forEach((target, on) -> provisioned.put(target, on.size()));
    return provisioned;
  }

  /** {@link #provisionedInTransaction()}'s volumes, by target. */
  Map<UUID, List<WorkVolume>> provisionedVolumesInTransaction() {
    Set<String> live = new java.util.HashSet<>();
    Set<String> ever = new java.util.HashSet<>();
    Set<LeaseState> running = java.util.EnumSet.of(LeaseState.QUEUED);
    running.addAll(LeaseState.OCCUPYING);
    List<Object[]> rows =
        Lease.getEntityManager()
            .createQuery(
                "select l.ownerApp, l.workKey, l.state from Lease l where l.workKey like 'rel-%'"
                    + " and l.slotType = :release",
                Object[].class)
            .setParameter("release", SlotType.RELEASE)
            .getResultList();
    for (Object[] row : rows) {
      String key = row[0] + "/" + row[1];
      ever.add(key);
      if (running.contains((LeaseState) row[2])) {
        live.add(key);
      }
    }
    Map<UUID, List<WorkVolume>> provisioned = new HashMap<>();
    for (WorkVolume volume :
        WorkVolume.<WorkVolume>list("purgeRequestedAt is null and lostAt is null")) {
      if (volume.workKey == null || !volume.workKey.startsWith(Leases.RELEASE_WORK_KEY_PREFIX)) {
        continue;
      }
      String key = volume.ownerApp + "/" + volume.workKey;
      boolean fresh =
          !ever.contains(key)
              && volume.createdAt != null
              && volume.createdAt.isAfter(Instant.now().minus(config.release().provisionGrace()));
      if (live.contains(key) || fresh) {
        provisioned.computeIfAbsent(volume.targetId, t -> new ArrayList<>()).add(volume);
      }
    }
    return provisioned;
  }

  /**
   * Whether {@code targetId} is available and offers release memory now (qits-3964): a hold may
   * name it. What it already runs bounds a named hold apart ({@link
   * #takesAnotherRequestInTransaction}, qits-4022), unless the owner forces it.
   */
  boolean releaseTargetAvailableInTransaction(UUID targetId) {
    Target row = Target.findById(targetId);
    return row != null && SlotAllocator.volumeTarget(slotsInTransaction(List.of(row))) != null;
  }

  /** Whether any available target offers release memory now. */
  boolean anyReleaseTargetInTransaction() {
    return SlotAllocator.volumeTarget(slotsInTransaction(Target.<Target>listAll())) != null;
  }

  /**
   * The MB bound for each target's release memory but not held yet (qits-3950): its QUEUED leases of
   * a release type pinned there (by pin or by work volume) at what they would hold, the growths that
   * wait there, and {@code release.checkout-memory} for every release volume it holds that no live
   * lease mounts — a request opened whose checkout has not run yet. Only {@link
   * SlotAllocator#volumeTarget} ranks by it: twenty requests opened in one burst would otherwise all
   * see the same free pool and land on one target.
   */
  Map<UUID, Long> pendingReleaseInTransaction() {
    Map<String, WorkVolume> volumes = new HashMap<>();
    for (WorkVolume volume : WorkVolume.<WorkVolume>list(
        "purgeRequestedAt is null and lostAt is null")) {
      if (volume.workKey != null && volume.workKey.startsWith(Leases.RELEASE_WORK_KEY_PREFIX)) {
        volumes.put(volume.ownerApp + "/" + volume.workKey, volume);
      }
    }
    Map<UUID, Long> pending = new HashMap<>();
    Set<String> mounted = new java.util.HashSet<>();
    Set<LeaseState> live = java.util.EnumSet.of(LeaseState.QUEUED);
    live.addAll(LeaseState.OCCUPYING);
    for (Lease lease :
        Lease.<Lease>list("state in ?1 and slotType in ?2", live, RELEASE_TYPES)) {
      String key = lease.ownerApp + "/" + lease.workKey;
      if (lease.volumeKey() != null) {
        mounted.add(key);
      }
      if (lease.state == LeaseState.QUEUED) {
        WorkVolume volume = lease.volumeKey() == null ? null : volumes.get(key);
        UUID pinned = volume != null ? volume.targetId : lease.pinTargetId;
        if (pinned != null) {
          pending.merge(pinned, (long) requestOf(lease, pinned).poolHold(), Long::sum);
        }
      } else if (lease.releaseMemoryRequested != null && lease.targetId != null) {
        pending.merge(
            lease.targetId,
            (long) Math.max(0, poolHoldAt(lease.releaseMemoryRequested) - poolHoldOf(lease)),
            Long::sum);
      }
    }
    long checkout = Math.max(checkoutMb(), poolHoldAt(0));
    for (Map.Entry<String, WorkVolume> volume : volumes.entrySet()) {
      if (!mounted.contains(volume.getKey())) {
        pending.merge(volume.getValue().targetId, checkout, Long::sum);
      }
    }
    return pending;
  }

  /**
   * How many of each target's GRANTED, RUNNING and ENDING leases send image builds to its builder
   * (qits-2568): what {@link SlotAllocator.Builder#building()} counts.
   */
  static Map<UUID, Integer> buildingInTransaction() {
    Map<UUID, Integer> building = new HashMap<>();
    List<Object[]> rows =
        Lease.getEntityManager()
            .createQuery(
                "select l.targetId, count(l) from Lease l where l.targetId is not null"
                    + " and l.builds = true and l.state in :occupying group by l.targetId",
                Object[].class)
            .setParameter("occupying", LeaseState.OCCUPYING)
            .getResultList();
    for (Object[] row : rows) {
      building.put((UUID) row[0], ((Number) row[1]).intValue());
    }
    return building;
  }

  /**
   * The charge of the most recently granted lease of each type on each target, whatever its state
   * now: what an unused reservation of that type is priced at.
   *
   * <p>One {@code distinct on} pass over the lease table, reading only the memory text out of the
   * spec. The first form, a correlated {@code max(granted_at)} per row, cost a scan of the whole
   * table per lease: on 17,839 rows it held every allocation pass for about 46 s, and every lease
   * queued that long behind it (qits-2362, live on 2026-11-21).
   */
  @SuppressWarnings("unchecked")
  static Map<UUID, Map<SlotType, Long>> lastChargesInTransaction() {
    Map<UUID, Map<SlotType, Long>> charges = new HashMap<>();
    List<Object[]> rows =
        Lease.getEntityManager()
            .createNativeQuery(
                "select distinct on (target_id, slot_type) target_id, slot_type,"
                    + " spec -> 'limits' ->> 'memory' from lease"
                    + " where target_id is not null and granted_at is not null"
                    + " order by target_id, slot_type, granted_at desc, id desc")
            .getResultList();
    for (Object[] row : rows) {
      // Of two granted in the same instant the larger id is the one kept.
      charges
          .computeIfAbsent((UUID) row[0], k -> new EnumMap<>(SlotType.class))
          .put(SlotType.valueOf((String) row[1]), DockerSizes.parse((String) row[2]).orElse(0));
    }
    return charges;
  }

  /**
   * {@link #lastChargesInTransaction()} for one target: the charge of the most recently granted
   * lease of each type on {@code targetId} (qits-2581, the patch door's memory check).
   */
  @SuppressWarnings("unchecked")
  static Map<SlotType, Long> lastChargesInTransaction(UUID targetId) {
    Map<SlotType, Long> charges = new EnumMap<>(SlotType.class);
    List<Object[]> rows =
        Lease.getEntityManager()
            .createNativeQuery(
                "select distinct on (slot_type) slot_type, spec -> 'limits' ->> 'memory' from lease"
                    + " where target_id = :target and granted_at is not null"
                    + " order by slot_type, granted_at desc, id desc")
            .setParameter("target", targetId)
            .getResultList();
    for (Object[] row : rows) {
      charges.put(SlotType.valueOf((String) row[0]), DockerSizes.parse((String) row[1]).orElse(0));
    }
    return charges;
  }

  /**
   * The price of each type on {@code targetId} as {@link SlotAllocator#slotsByMemory} reads it
   * (qits-2940): the target's own last charge of the type ({@link #lastChargesInTransaction(UUID)}),
   * else the charge of the newest lease of it granted anywhere ({@link #newestChargeInTransaction}).
   * A type with neither above 0 is left out: its price is unknown.
   */
  static Map<SlotType, Long> pricesInTransaction(UUID targetId) {
    Map<SlotType, Long> own = lastChargesInTransaction(targetId);
    Map<SlotType, Long> prices = new EnumMap<>(SlotType.class);
    for (SlotType type : SlotType.values()) {
      long price = own.getOrDefault(type, 0L);
      if (price <= 0) {
        price = newestChargeInTransaction(type);
      }
      if (price > 0) {
        prices.put(type, price);
      }
    }
    return prices;
  }

  /**
   * {@link SlotAllocator#slotsByMemory} of {@code target} as its row and the leases stand, inside the
   * caller's transaction: its capacity less its reserve ({@link #capacityOf}), its builder, its
   * reservations and maximums, and {@link #pricesInTransaction}. Null when it cannot be derived.
   */
  static Integer slotsByMemoryInTransaction(Target target, long globalReserveBytes) {
    Long capacity = capacityOf(target, globalReserveBytes);
    if (capacity == null) {
      return null;
    }
    return SlotAllocator.slotsByMemory(
        capacity,
        builderChargeOf(target),
        target.reservations(),
        target.maximums(),
        pricesInTransaction(target.id));
  }

  /**
   * The work volume's name on {@code targetId}: an adopted volume keeps its own name; a new one is
   * {@code qits-system-runner-work-<workKey>-<id8>}.
   */
  static String volumeName(Lease lease, UUID targetId) {
    var adopt = LeaseSpecs.parse(lease.adopt);
    if (adopt != null && adopt.hasNonNull("volume")) {
      return adopt.get("volume").asText();
    }
    return volumeName(lease.workKey, targetId);
  }

  /** {@code qits-system-runner-work-<workKey>-<id8>}: the name the runner gives a work volume. */
  static String volumeName(String workKey, UUID targetId) {
    return "qits-system-runner-work-" + workKey + "-" + targetId.toString().substring(0, 8);
  }

  private static boolean setDetail(Lease lease, String detail) {
    if (Objects.equals(lease.detail, detail)) {
      return false;
    }
    lease.detail = detail;
    return true;
  }

  // --- the estate -------------------------------------------------------------------------------

  /**
   * One lease as a target's estate carries it. Spec and adopt are JSON text; {@code workKey} is what
   * the wire's {@code workVolume} carries (the runner derives the volume's name from it); {@code
   * generation} is the lease's refresh counter (qits-2091), which the runner recreates on.
   */
  public record EstateEntry(
      UUID leaseId,
      SlotType slotType,
      String desired,
      String spec,
      String specHash,
      String workKey,
      String adopt,
      long generation,
      String memory,
      String role,
      UUID projectId,
      String repository,
      String imageBuild) {

    /** An entry without an imageBuild: the shape before qits-3379. */
    public EstateEntry(
        UUID leaseId,
        SlotType slotType,
        String desired,
        String spec,
        String specHash,
        String workKey,
        String adopt,
        long generation,
        String memory,
        String role,
        UUID projectId,
        String repository) {
      this(
          leaseId,
          slotType,
          desired,
          spec,
          specHash,
          workKey,
          adopt,
          generation,
          memory,
          role,
          projectId,
          repository,
          null);
    }

    /** An entry that names no repository: the shape before qits-3545. */
    public EstateEntry(
        UUID leaseId,
        SlotType slotType,
        String desired,
        String spec,
        String specHash,
        String workKey,
        String adopt,
        long generation,
        String memory,
        String role) {
      this(
          leaseId, slotType, desired, spec, specHash, workKey, adopt, generation, memory, role, null,
          null);
    }

    /** An entry with no memory of its own and no role: the shape before qits-3601. */
    public EstateEntry(
        UUID leaseId,
        SlotType slotType,
        String desired,
        String spec,
        String specHash,
        String workKey,
        String adopt,
        long generation) {
      this(leaseId, slotType, desired, spec, specHash, workKey, adopt, generation, null, null);
    }
  }

  /**
   * A target's whole desired state. {@code warmImages} are the full references its runner keeps
   * pulled (qits-1692): the warm image of every slot type the target can ever run ({@link
   * WarmImages#forTarget}). {@code workVolumes} are the work keys of every work volume the target
   * holds that is not being purged (qits-3371): a volume commissioned before any lease mounts it is
   * made by the runner from this list.
   */
  public record EstateView(
      List<EstateEntry> leases,
      List<String> purges,
      List<String> warmImages,
      List<String> workVolumes) {

    public EstateView {
      warmImages = warmImages == null ? List.of() : List.copyOf(warmImages);
      workVolumes = workVolumes == null ? List.of() : List.copyOf(workVolumes);
    }

    /** An estate that names no work volume to hold. */
    public EstateView(List<EstateEntry> leases, List<String> purges, List<String> warmImages) {
      this(leases, purges, warmImages, null);
    }
  }

  private record EstateRead(List<EstateEntry> leases, List<String> warmImages) {}

  /**
   * {@code targetId}'s estate: every lease on it that has not ENDED, the volumes it is to purge, and
   * the images it keeps warm.
   * GRANTED, RUNNING and EXITED leases are {@code desired: RUNNING} — the runner never restarts an
   * exited container, and keeping it listed keeps it on the node until its owner ends the lease,
   * which makes it ENDED and so unlisted, and the runner removes what its estate does not list;
   * ENDING and FAILED ones are {@code ENDED}, which the runner stops and removes.
   */
  public EstateView estateOf(UUID targetId) {
    EstateRead read =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<EstateEntry> out = new ArrayList<>();
                  for (Lease lease :
                      Lease.<Lease>find(
                              "targetId = ?1 and state <> ?2 order by grantedAt, id",
                              targetId,
                              LeaseState.ENDED)
                          .list()) {
                    if (lease.state == LeaseState.QUEUED) {
                      continue;
                    }
                    out.add(
                        new EstateEntry(
                            lease.id,
                            lease.slotType,
                            desired(lease.state),
                            lease.spec,
                            lease.specHash,
                            lease.volumeKey(),
                            lease.adopt,
                            lease.generation,
                            memoryOf(lease),
                            lease.role,
                            lease.projectId,
                            lease.repository,
                            lease.imageBuild));
                  }
                  Target target = Target.findById(targetId);
                  List<String> warm =
                      target == null
                          ? List.of()
                          : WarmImages.forTarget(
                              target.slotsTotal,
                              target.reservations(),
                              target.maximums(),
                              WarmImages.currentInTransaction());
                  return new EstateRead(out, warm);
                });
    return new EstateView(
        read.leases(),
        workVolumes.purgesOf(targetId),
        read.warmImages(),
        workVolumes.heldOf(targetId));
  }

  /**
   * The memory limit the runner applies to a RELEASE lease's container, a request's or a preparer's
   * (qits-3601, qits-3950): its granted MB, or {@code release.idle-memory} at 0 MB. A resize changes
   * it in place, without a new spec. Null for every other type.
   */
  String memoryOf(Lease lease) {
    if (lease.slotType != SlotType.RELEASE || lease.releaseMemory == null) {
      return null;
    }
    return lease.releaseMemory > 0 ? lease.releaseMemory + "m" : config.release().idleMemory();
  }

  /** The estate's {@code desired} for a lease on a target; see {@link #estateOf}. */
  static String desired(LeaseState state) {
    return state == LeaseState.GRANTED || state == LeaseState.RUNNING || state == LeaseState.EXITED
        ? "RUNNING"
        : "ENDED";
  }

  @PreDestroy
  void stop() {
    worker.shutdownNow();
  }
}
