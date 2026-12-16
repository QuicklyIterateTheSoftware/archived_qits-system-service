package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import eu.wohlben.qits.systemrunner.protocol.NodeUsage;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each target's latest live use (qits-3963): the runner's {@code usage} frame, every few seconds,
 * kept in memory only — a reading, never a fact placement or anyone else decides by, so a restart
 * that forgets it costs one sample. {@code GET /targets/usage} shows it beside the online state and
 * the leases; {@link TargetEvents#usageChanged} announces it, at most once per {@link
 * #PUBLISH_EVERY} per target and only when a figure moved by a step: a whole CPU point, or {@link
 * #BYTES_STEP} of memory or disk. A runner that stays quiet sends nothing to announce.
 */
@ApplicationScoped
public class TargetUsages {

  /** At most one {@code TargetUsageChanged} per target this often. */
  public static final Duration PUBLISH_EVERY = Duration.ofSeconds(5);

  /** Memory or disk moved by less than this is not worth an event. */
  public static final long BYTES_STEP = 64L << 20;

  /** One target's latest sample, as the API and the event show it; every figure may be null. */
  public record Sample(
      Double cpuBusyPercent,
      Integer cpuCount,
      Long memoryUsedBytes,
      Long memoryTotalBytes,
      Long diskUsedBytes,
      Long diskTotalBytes,
      Instant sampledAt) {

    static Sample of(NodeUsage usage, Instant at) {
      Long total = usage.memoryTotalBytes();
      Long available = usage.memoryAvailableBytes();
      Long used = total == null || available == null ? null : Math.max(0, total - available);
      return new Sample(
          usage.cpuBusyPercent(),
          usage.cpuCount(),
          used,
          total,
          usage.diskUsedBytes(),
          usage.diskTotalBytes(),
          at);
    }

    /** Whether {@code next} moved far enough from this one to announce. */
    boolean movedTo(Sample next) {
      return !Objects.equals(cpuCount, next.cpuCount)
          || !Objects.equals(memoryTotalBytes, next.memoryTotalBytes)
          || !Objects.equals(diskTotalBytes, next.diskTotalBytes)
          || cpuMoved(cpuBusyPercent, next.cpuBusyPercent)
          || bytesMoved(memoryUsedBytes, next.memoryUsedBytes)
          || bytesMoved(diskUsedBytes, next.diskUsedBytes);
    }

    private static boolean cpuMoved(Double before, Double after) {
      if (before == null || after == null) {
        return (before == null) != (after == null);
      }
      return Math.round(before) != Math.round(after);
    }

    private static boolean bytesMoved(Long before, Long after) {
      if (before == null || after == null) {
        return (before == null) != (after == null);
      }
      return Math.abs(after - before) >= BYTES_STEP;
    }
  }

  @Inject TargetEvents events;

  /** The clock samples are stamped and throttled by. */
  private volatile Clock clock = Clock.systemUTC();

  private final Map<UUID, Sample> latest = new ConcurrentHashMap<>();

  /** The sample last announced per target. */
  private final Map<UUID, Sample> announced = new ConcurrentHashMap<>();

  /** Keep {@code usage} as the target's latest and announce it when it is due and moved. */
  public void record(UUID targetId, String targetName, NodeUsage usage) {
    if (targetId == null || usage == null) {
      return;
    }
    Sample sample = Sample.of(usage, clock.instant());
    latest.put(targetId, sample);
    Sample before = announced.get(targetId);
    if (before != null
        && (before.sampledAt().plus(PUBLISH_EVERY).isAfter(sample.sampledAt())
            || !before.movedTo(sample))) {
      return;
    }
    announced.put(targetId, sample);
    events.usageChanged(targetId, targetName, sample);
  }

  /** The target's latest sample, or null before one since this process started. */
  public Sample latest(UUID targetId) {
    return targetId == null ? null : latest.get(targetId);
  }

  /**
   * The leases on each target, beside its use: {@code running} its GRANTED, RUNNING and ENDING
   * leases but a standing release preparer, which is always there and does no work of its own;
   * {@code queued} the QUEUED leases that can only run there — bound by their work volume, else
   * pinned to it — as the allocator binds them. {@code unplaced} the QUEUED leases any target may
   * take.
   */
  public record LeaseCounts(Map<UUID, Integer> running, Map<UUID, Integer> queued, int unplaced) {}

  /** {@link LeaseCounts} now, in a transaction of its own. */
  public LeaseCounts leaseCounts() {
    return QuarkusTransaction.requiringNew().call(TargetUsages::leaseCountsInTransaction);
  }

  static LeaseCounts leaseCountsInTransaction() {
    Map<UUID, Integer> running = new HashMap<>();
    List<Object[]> rows =
        Lease.getEntityManager()
            .createQuery(
                "select l.targetId, count(l) from Lease l where l.targetId is not null"
                    + " and l.state in :occupying and (l.role is null or l.role <> :preparer)"
                    + " group by l.targetId",
                Object[].class)
            .setParameter("occupying", LeaseState.OCCUPYING)
            .setParameter("preparer", Lease.PREPARER)
            .getResultList();
    for (Object[] row : rows) {
      running.put((UUID) row[0], ((Number) row[1]).intValue());
    }
    Map<UUID, Integer> queued = new HashMap<>();
    int unplaced = 0;
    List<Lease> waiting = Lease.<Lease>find("state", LeaseState.QUEUED).list();
    for (Lease lease : waiting) {
      UUID bound = lease.pinTargetId;
      if (lease.workKey != null) {
        WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(lease.ownerApp, lease.workKey));
        if (volume != null && volume.targetId != null) {
          bound = volume.targetId;
        }
      }
      if (bound == null) {
        unplaced++;
      } else {
        queued.merge(bound, 1, Integer::sum);
      }
    }
    return new LeaseCounts(running, queued, unplaced);
  }

  /** Stamp and throttle by {@code clock} from now on: a suite's fixed one. */
  public void useClock(Clock clock) {
    this.clock = clock == null ? Clock.systemUTC() : clock;
  }

  /** Forget a deleted target's samples. */
  public void forget(UUID targetId) {
    if (targetId != null) {
      latest.remove(targetId);
      announced.remove(targetId);
    }
  }
}
