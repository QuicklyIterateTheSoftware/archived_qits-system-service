package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.Target;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/**
 * <b>A target offline past the grace gives up its release work</b> (qits-3962). A release request's
 * work volume pins every lease of it to one target, so a node that goes away held its requests, its
 * preparer commands and its queued leases for ever. A target is offline once it has been without a
 * connection ({@link TargetPresence#absentSince}) for {@code qits.system.targets.offline-grace}
 * (PT3M). Nothing is placed or admitted there already, since only a connected target is available.
 * Every sweep, for each offline target:
 *
 * <ol>
 *   <li>every release work volume it holds is lost ({@link WorkVolumes#loseOn}): its row says so,
 *       a hold answers 409 {@code WORK_VOLUME_LOST}, and the owner's purge frees the work key, so
 *       its next hold lands on an online target. The volume on the node stays a {@code
 *       lost_work_volume} row, purged by the node's estate when its runner returns;
 *   <li>every live lease of that work, QUEUED ones too, and every live RELEASE or IMAGE_BUILD lease
 *       on the target but its preparer is ENDED ({@link Leases#endLost}), announced as {@code
 *       TargetLeaseChanged}, so the owner reads at once that its step is gone; a returning runner
 *       removes their containers, since no estate lists them;
 *   <li>every RUNNING command of that work, in any lease (the preparers included), is FAILED, so a
 *       read of it answers at once instead of asking a runner that is not there.
 * </ol>
 *
 * Each is a {@code target_audit} row ({@link TargetAuditLog#WORK_VOLUME_LOST}, {@link
 * TargetAuditLog#LEASE_LOST}). A CI, WORKSPACE, DESK or AGENT lease is left to the absent deadline
 * ({@link LeaseEndingDeadline}): the grace here is short because a release request moves, which
 * those do not. {@link #sweep} takes the clock, which is how the suite drives it.
 */
@ApplicationScoped
public class OfflineTargets {

  private static final Logger LOG = Logger.getLogger(OfflineTargets.class);

  @Inject TargetPresence presence;

  @Inject WorkVolumes volumes;

  @Inject Leases leases;

  @Inject TargetAuditLog audit;

  @Inject TargetAllocation allocation;

  @Inject TargetEvents events;

  @Inject TargetsConfig config;

  /** What one sweep did: the offline targets, the volumes lost, the leases ended, the commands failed. */
  public record Swept(
      List<UUID> offline, List<WorkVolumes.Lost> lost, List<UUID> ended, List<UUID> failedExecs) {}

  @Scheduled(
      every = "{qits.system.targets.offline-check-interval}",
      delayed = "{qits.system.targets.offline-check-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    sweep(Instant.now());
  }

  /** Whether {@code targetId} is offline as of {@code now}: without a connection for the grace. */
  public boolean offline(UUID targetId, Instant now) {
    if (presence.connected(targetId)) {
      return false;
    }
    Optional<Instant> since = presence.absentSince(targetId);
    return since.isPresent() && !now.isBefore(since.get().plus(config.offlineGrace()));
  }

  /** One sweep as of {@code now}; never throws. */
  public Swept sweep(Instant now) {
    Swept swept = new Swept(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    Map<UUID, String> targets;
    try {
      targets =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      Target.<Target>listAll().stream()
                          .collect(Collectors.toMap(t -> t.id, t -> t.name)));
    } catch (RuntimeException e) {
      if (LaunchMode.current() != LaunchMode.TEST) {
        LOG.warnf("Could not read the targets: %s", e.toString());
      }
      return swept;
    }
    for (Map.Entry<UUID, String> target : targets.entrySet()) {
      try {
        if (offline(target.getKey(), now)) {
          settle(target.getKey(), target.getValue(), now, swept);
        }
      } catch (RuntimeException e) {
        LOG.warnf("The release work of offline target %s was not settled: %s", target.getValue(), e);
      }
    }
    if (!swept.ended().isEmpty() || !swept.lost().isEmpty()) {
      allocation.requestPass();
    }
    return swept;
  }

  private void settle(UUID targetId, String name, Instant now, Swept swept) {
    Instant since = presence.absentSince(targetId).orElse(now);
    String detail = LeaseEndingDeadline.offlineSince(name, since);
    List<WorkVolumes.Lost> lost = volumes.loseOn(targetId, now, detail);
    List<UUID> ids = leases.lostWith(targetId, lost);
    if (lost.isEmpty() && ids.isEmpty()) {
      return;
    }
    swept.offline().add(targetId);
    for (WorkVolumes.Lost volume : lost) {
      LOG.warnf(
          "Work volume %s of %s (%s) is lost: %s",
          volume.workKey(), volume.ownerApp(), volume.volumeName(), detail);
      ObjectNode args = JsonNodeFactory.instance.objectNode();
      args.put("ownerApp", volume.ownerApp());
      args.put("workKey", volume.workKey());
      audit.record(
          new TargetAuditLog.Entry(
              TargetAuditLog.SYSTEM_ACTOR,
              "",
              targetId,
              null,
              TargetAuditLog.WORK_VOLUME_LOST,
              volume.volumeName(),
              args,
              "LOST",
              detail),
          now);
      swept.lost().add(volume);
    }
    String leaseDetail = "lost: " + detail;
    for (UUID id : ids) {
      Leases.LostLease ended = leases.endLost(id, now, leaseDetail);
      if (ended == null) {
        continue;
      }
      ObjectNode args = JsonNodeFactory.instance.objectNode();
      args.put("from", ended.before().name());
      args.put("to", ended.lease().state.name());
      audit.record(
          new TargetAuditLog.Entry(
              TargetAuditLog.SYSTEM_ACTOR,
              "",
              ended.lease().targetId,
              id,
              TargetAuditLog.LEASE_LOST,
              null,
              args,
              ended.lease().state.name(),
              leaseDetail),
          now);
      swept.ended().add(id);
    }
    failCommands(lost, now, leaseDetail, swept);
  }

  /** Every RUNNING command of the lost work, in any lease, FAILED and announced. */
  private void failCommands(
      List<WorkVolumes.Lost> lost, Instant now, String detail, Swept swept) {
    if (lost.isEmpty()) {
      return;
    }
    List<LeaseExec> failed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<LeaseExec> rows = new ArrayList<>();
                  for (WorkVolumes.Lost volume : lost) {
                    for (LeaseExec row :
                        LeaseExec.<LeaseExec>find(
                                "workKey = ?1 and state = ?2", volume.workKey(), LeaseExec.RUNNING)
                            .withLock(LockModeType.PESSIMISTIC_WRITE)
                            .list()) {
                      Lease lease = Lease.findById(row.leaseId);
                      if (lease == null || !lease.ownerApp.equals(volume.ownerApp()) && !lease.preparer()) {
                        continue;
                      }
                      row.state = LeaseExec.FAILED;
                      row.detail = detail;
                      row.endedAt = now;
                      rows.add(row);
                    }
                  }
                  return rows;
                });
    for (LeaseExec row : failed) {
      Lease lease = leases.find(row.leaseId);
      if (lease != null) {
        events.execChanged(lease, row);
      }
      swept.failedExecs().add(row.id);
    }
  }
}
