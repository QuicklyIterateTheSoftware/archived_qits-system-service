package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.LostWorkVolume;
import eu.wohlben.qits.system.targets.entity.ReleaseRequestPeak;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The work-volume rows: a purge an owner asks for, and the runner's report that it happened.
 *
 * <p>A purge is a mark ({@code purge_requested_at}), carried in the target's estate as {@code
 * purges[volumeName]}; the row goes once the runner's {@code inventory} no longer lists the volume.
 * While the mark stands, a new lease for the same work waits rather than being granted onto a
 * volume that is about to disappear.
 *
 * <p>A purge is refused while a lease of the same work is {@link #IN_USE}: GRANTED, RUNNING,
 * EXITED, FAILED or ENDING — placed on the volume's target, its container there or not yet
 * removed. A QUEUED lease does not hold the volume (qits-3212): it waits, its detail {@code its work
 * volume is being purged}, until the runner reports the volume gone and the row is reaped, and is
 * then placed afresh. The owner purges its own ({@link #purge}); an operator any ({@link
 * #purgeByOperator}), each call a {@code target_audit} row. There is no re-pin: a purge is the
 * un-pin. A volume on an offline target stays marked until its runner reports again; deleting the
 * target drops its rows.
 *
 * <p><b>A volume can be held with no lease</b> (qits-3371). A RELEASE tenant commissions the volume
 * of a release request when the request opens ({@link #commission}): the row is made at once on the
 * available target with the most free release memory, and every lease of that work is pinned there.
 * The runner makes the volume from the estate's {@code workVolumes}. The volume outlives the leases
 * that mount it, as every work volume does, and the owner removes it with its purge when the request
 * ends.
 *
 * <p><b>A release volume on a target offline past the grace is lost</b> (qits-3962, {@link
 * OfflineTargets}). Its row is marked ({@code lost_at}): a hold answers 409 {@link
 * TargetRefusal#WORK_VOLUME_LOST}, and the owner's purge deletes the row at once, whatever its leases
 * (they were ended with the loss), so the next hold places a new volume on an online target. The
 * volume on the offline node is a {@link LostWorkVolume} row, carried in that node's {@code purges}
 * and reaped like a purge once its runner no longer reports the volume.
 */
@ApplicationScoped
public class WorkVolumes {

  private static final Logger LOG = Logger.getLogger(WorkVolumes.class);

  /**
   * The lease states that hold a work volume against a purge: placed on its target, the container
   * there or not yet removed. QUEUED and ENDED do not.
   */
  public static final List<LeaseState> IN_USE =
      List.of(
          LeaseState.GRANTED,
          LeaseState.RUNNING,
          LeaseState.EXITED,
          LeaseState.FAILED,
          LeaseState.ENDING);

  @Inject TargetPresence presence;

  @Inject TargetAuditLog audit;

  @Inject TargetAllocation allocation;

  /** A commission as it was made: the volume, and whether this call made it. */
  public record Commissioned(WorkVolume volume, boolean created) {}

  /**
   * Holds {@code ownerApp}'s volume for {@code workKey} with no lease (qits-3371): an existing row as
   * it is, else a new one on {@link TargetAllocation#volumeTargetInTransaction}'s target. The
   * target's estate then names it, so its runner makes it.
   *
   * @throws TargetRefusal 400 for a malformed work key, {@link TargetRefusal#NOT_A_RELEASE_WORK_KEY}
   *     for one that does not start with {@code rel-} (qits-3408); 409 {@link
   *     TargetRefusal#WORK_VOLUME_PURGING}
   *     while the volume is marked for purging; 409 {@link TargetRefusal#NO_RELEASE_TARGET} when no
   *     available target offers release memory; 409 {@link TargetRefusal#RELEASE_TARGETS_BUSY} when
   *     every one holds as many requests as it runs at once (qits-3950)
   */
  public Commissioned commission(String ownerApp, String workKey) {
    return commission(ownerApp, workKey, null);
  }

  /** {@link #commission(String, String, UUID, boolean)} without force. */
  public Commissioned commission(String ownerApp, String workKey, UUID target) {
    return commission(ownerApp, workKey, target, false);
  }

  /**
   * {@link #commission(String, String)} on {@code target} when not null (qits-3964): a new volume
   * goes there and nowhere else, so the owner can move its work to a target with room. An existing
   * volume is answered as it is, wherever it is.
   *
   * <p>The target takes it only while it takes one more request (qits-4022, {@link
   * TargetAllocation#takesAnotherRequestInTransaction}): a request that moves, by itself or on
   * command, never lands on a target that holds as many requests as it builds at once. With {@code
   * force} it takes it whatever its load: a person chose that target.
   *
   * @throws TargetRefusal 409 {@link TargetRefusal#RELEASE_TARGET_UNAVAILABLE} when {@code target}
   *     is unknown, not available, offers no release memory, still holds the key's lost volume, or,
   *     without {@code force}, holds as many requests as it builds at once
   */
  public Commissioned commission(String ownerApp, String workKey, UUID target, boolean force) {
    if (workKey == null || !Leases.WORK_KEY.matcher(workKey).matches()) {
      throw TargetRefusal.badRequest(
          "A work key is a letter or digit, then up to 127 letters, digits, '.', '_' or '-'");
    }
    Leases.requireReleaseWorkKey(workKey);
    Commissioned commissioned;
    try {
      commissioned =
          QuarkusTransaction.requiringNew().call(() -> held(ownerApp, workKey, target, force));
    } catch (jakarta.persistence.PersistenceException raced) {
      commissioned =
          QuarkusTransaction.requiringNew().call(() -> held(ownerApp, workKey, target, force));
    }
    WorkVolume volume = commissioned.volume();
    if (commissioned.created()) {
      LOG.infof(
          "%s holds work volume %s (%s) on target %s",
          ownerApp, workKey, volume.volumeName, volume.targetId);
      presence.estateChanged(volume.targetId);
    }
    return commissioned;
  }

  private Commissioned held(String ownerApp, String workKey, UUID named, boolean force) {
    WorkVolume existing = WorkVolume.findById(new WorkVolume.Key(ownerApp, workKey));
    if (existing != null) {
      if (existing.lost()) {
        throw TargetRefusal.conflict(
            TargetRefusal.WORK_VOLUME_LOST,
            "Work volume "
                + workKey
                + " was lost ("
                + existing.lostDetail
                + "); purge it, then hold it again on an online target");
      }
      if (existing.purgeRequestedAt != null) {
        throw TargetRefusal.conflict(
            TargetRefusal.WORK_VOLUME_PURGING,
            "Work volume " + workKey + " is being purged; hold it again once it is gone");
      }
      return new Commissioned(existing, false);
    }
    // qits-3962: a target still holding this key's lost volume would derive the same name, and its
    // returning runner would purge the new volume as the lost one. It is skipped until reaped.
    Set<UUID> stale =
        LostWorkVolume.<LostWorkVolume>find("workKey = ?1 and ownerApp = ?2", workKey, ownerApp)
            .list()
            .stream()
            .filter(v -> v.volumeName.equals(TargetAllocation.volumeName(workKey, v.targetId)))
            .map(v -> v.targetId)
            .collect(java.util.stream.Collectors.toSet());
    if (named != null) {
      if (stale.contains(named) || !allocation.releaseTargetAvailableInTransaction(named)) {
        throw TargetRefusal.conflict(
            TargetRefusal.RELEASE_TARGET_UNAVAILABLE,
            "Target "
                + named
                + " is unknown, not available, offers no release memory or still holds this"
                + " request's lost volume");
      }
      if (!force && !allocation.takesAnotherRequestInTransaction(named)) {
        // qits-4022: a move is placed by the same bound as a new request.
        throw TargetRefusal.conflict(
            TargetRefusal.RELEASE_TARGET_UNAVAILABLE,
            "Target "
                + named
                + " holds as many release requests as it builds at once; hold the volume without a"
                + " target to wait for the next free place, or with force to exceed it");
      }
      return new Commissioned(newVolume(ownerApp, workKey, named), true);
    }
    UUID target = allocation.volumeTargetInTransaction(stale);
    if (target == null && !stale.isEmpty() && allocation.anyReleaseTargetInTransaction()) {
      throw TargetRefusal.conflict(
          TargetRefusal.RELEASE_TARGETS_BUSY,
          "The only release target with room still holds this request's lost volume; asked again"
              + " later, it is placed once that target's runner purged it");
    }
    if (target == null && allocation.anyReleaseTargetInTransaction()) {
      // qits-3950: every target holds as many requests as it runs at once.
      throw TargetRefusal.conflict(
          TargetRefusal.RELEASE_TARGETS_BUSY,
          "Every release target holds as many requests as it runs at once; asked again later,"
              + " this one is placed once one of them ends");
    }
    if (target == null) {
      throw TargetRefusal.conflict(
          TargetRefusal.NO_RELEASE_TARGET, "No available target offers release memory");
    }
    return new Commissioned(newVolume(ownerApp, workKey, target), true);
  }

  private static WorkVolume newVolume(String ownerApp, String workKey, UUID target) {
    WorkVolume volume = new WorkVolume();
    volume.ownerApp = ownerApp;
    volume.workKey = workKey;
    volume.targetId = target;
    volume.volumeName = TargetAllocation.volumeName(workKey, target);
    volume.createdAt = Instant.now();
    volume.persistAndFlush();
    return volume;
  }

  /**
   * The work keys of every volume {@code targetId} holds that is not marked for purging, by work key
   * (qits-3371): what its estate's {@code workVolumes} carries. An adopted volume is left out.
   */
  public List<String> heldOf(UUID targetId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                WorkVolume.<WorkVolume>find(
                        "targetId = ?1 and purgeRequestedAt is null and lostAt is null"
                            + " order by workKey",
                        targetId)
                    .list()
                    .stream()
                    // An adopted volume keeps its own name; the runner makes only derived ones.
                    .filter(v -> v.volumeName.equals(TargetAllocation.volumeName(v.workKey, targetId)))
                    .map(v -> v.workKey)
                    .distinct()
                    .toList());
  }

  /** A mark as it was made: the volume, and whether it was already marked before this call. */
  record Marked(WorkVolume volume, boolean already) {}

  /**
   * Marks {@code ownerApp}'s volume for {@code workKey} for purging.
   *
   * @throws TargetRefusal 404 when there is none, 409 {@link TargetRefusal#WORK_VOLUME_IN_USE}
   *     while a lease of that work is GRANTED, RUNNING, EXITED, FAILED or ENDING ({@link #IN_USE})
   */
  public WorkVolume purge(String ownerApp, String workKey) {
    WorkVolume marked = mark(ownerApp, workKey).volume();
    LOG.infof(
        "%s asked for work volume %s (%s) to be purged on target %s",
        ownerApp, workKey, marked.volumeName, marked.targetId);
    afterMark(marked);
    return marked;
  }

  /**
   * An operator's purge of any owner's volume (qits-3212): the same mark and the same refusals as
   * {@link #purge}, and a {@code target_audit} row ({@link TargetAuditLog#WORK_VOLUME_PURGE}) for
   * every call, a refused one too — outcome {@code PURGE_REQUESTED}, {@code NOOP} (already marked),
   * {@code NOT_FOUND} or {@code WORK_VOLUME_IN_USE}; resource the volume's name (or {@code
   * <ownerApp>/<workKey>} when there is none), args {@code {ownerApp, workKey}}.
   */
  public WorkVolume purgeByOperator(String ownerApp, String workKey, String actor, String roles) {
    ObjectNode args = JsonNodeFactory.instance.objectNode();
    args.put("ownerApp", ownerApp);
    args.put("workKey", workKey);
    Marked marked;
    try {
      marked = mark(ownerApp, workKey);
    } catch (TargetRefusal refused) {
      WorkVolume volume =
          QuarkusTransaction.requiringNew()
              .call(() -> WorkVolume.<WorkVolume>findById(new WorkVolume.Key(ownerApp, workKey)));
      audit.record(
          new TargetAuditLog.Entry(
              actor,
              roles,
              volume == null ? null : volume.targetId,
              null,
              TargetAuditLog.WORK_VOLUME_PURGE,
              volume == null ? ownerApp + "/" + workKey : volume.volumeName,
              args,
              refused.status() == 404 ? "NOT_FOUND" : refused.code(),
              refused.getMessage()));
      throw refused;
    }
    WorkVolume volume = marked.volume();
    LOG.infof(
        "%s asked for %s's work volume %s (%s) to be purged on target %s%s",
        actor,
        ownerApp,
        workKey,
        volume.volumeName,
        volume.targetId,
        marked.already() ? " (already marked)" : "");
    audit.record(
        new TargetAuditLog.Entry(
            actor,
            roles,
            volume.targetId,
            null,
            TargetAuditLog.WORK_VOLUME_PURGE,
            volume.volumeName,
            args,
            marked.already() ? "NOOP" : "PURGE_REQUESTED",
            (marked.already() ? "already marked since " : "purge requested by " + actor + " at ")
                + volume.purgeRequestedAt));
    afterMark(volume);
    return volume;
  }

  /**
   * The work volumes, ordered by owner then work key; {@code ownerApp} and {@code targetId} filter
   * when not null.
   */
  public List<WorkVolume> list(String ownerApp, UUID targetId) {
    StringBuilder query = new StringBuilder("1 = 1");
    List<Object> params = new ArrayList<>();
    if (ownerApp != null) {
      params.add(ownerApp);
      query.append(" and ownerApp = ?").append(params.size());
    }
    if (targetId != null) {
      params.add(targetId);
      query.append(" and targetId = ?").append(params.size());
    }
    query.append(" order by ownerApp, workKey");
    return QuarkusTransaction.requiringNew()
        .call(() -> WorkVolume.<WorkVolume>find(query.toString(), params.toArray()).list());
  }

  private Marked mark(String ownerApp, String workKey) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(ownerApp, workKey));
              if (volume == null) {
                throw TargetRefusal.notFound(ownerApp + " has no work volume " + workKey);
              }
              if (volume.lost()) {
                // qits-3962: its leases ended with the loss, and the volume on the offline node is a
                // LostWorkVolume row of its own: the row goes now, so the work may be held again.
                volume.delete();
                return new Marked(volume, false);
              }
              long inUse =
                  Lease.count(
                      "ownerApp = ?1 and workKey = ?2 and state in ?3", ownerApp, workKey, IN_USE);
              if (inUse > 0) {
                throw TargetRefusal.conflict(
                    TargetRefusal.WORK_VOLUME_IN_USE,
                    "Work volume "
                        + workKey
                        + " is used by a lease that is granted, running, exited, failed or ending");
              }
              boolean already = volume.purgeRequestedAt != null;
              if (!already) {
                volume.purgeRequestedAt = Instant.now();
                keepPeak(volume);
              }
              return new Marked(volume, already);
            });
  }

  /**
   * Keeps the peak of a release request whose volume is purged now: it ended (qits-4016). The
   * newest of these size a release request for placement, so the history outlives the volume row.
   */
  static void keepPeak(WorkVolume volume) {
    if (volume.workKey == null
        || !volume.workKey.startsWith(Leases.RELEASE_WORK_KEY_PREFIX)
        || volume.peakReleaseMemory <= 0) {
      return;
    }
    ReleaseRequestPeak row =
        ReleaseRequestPeak.findById(new ReleaseRequestPeak.Key(volume.ownerApp, volume.workKey));
    boolean fresh = row == null;
    if (fresh) {
      row = new ReleaseRequestPeak();
      row.ownerApp = volume.ownerApp;
      row.workKey = volume.workKey;
    }
    row.targetId = volume.targetId;
    row.peakReleaseMemory = volume.peakReleaseMemory;
    row.purgedAt = volume.purgeRequestedAt;
    if (fresh) {
      row.persist();
    }
    // Only the newest are read; the older ones go, so the table stays small.
    ReleaseRequestPeak.delete("purgedAt < ?1", volume.purgeRequestedAt.minus(PEAK_HISTORY));
  }

  /** How long the peak of an ended release request is kept (qits-4016). */
  static final java.time.Duration PEAK_HISTORY = java.time.Duration.ofDays(30);

  /**
   * The target's estate carries the purge; a pass sets the purging detail on a QUEUED lease of the
   * same work, which waits until the row is reaped.
   */
  private void afterMark(WorkVolume marked) {
    presence.estateChanged(marked.targetId);
    allocation.requestPass();
  }

  /**
   * The volume names whose purge {@code targetId}'s estate carries: the volumes marked for purging,
   * and the ones lost there while it was offline (qits-3962).
   */
  public List<String> purgesOf(UUID targetId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              java.util.TreeSet<String> names = new java.util.TreeSet<>();
              WorkVolume.<WorkVolume>find(
                      "targetId = ?1 and purgeRequestedAt is not null", targetId)
                  .list()
                  .forEach(v -> names.add(v.volumeName));
              LostWorkVolume.<LostWorkVolume>find("targetId", targetId)
                  .list()
                  .forEach(v -> names.add(v.volumeName));
              // Never a name a live volume holds there (qits-3962): that volume is in use.
              WorkVolume.<WorkVolume>find(
                      "targetId = ?1 and purgeRequestedAt is null and lostAt is null", targetId)
                  .list()
                  .forEach(v -> names.remove(v.volumeName));
              return List.copyOf(names);
            });
  }

  /** A volume lost on an offline target (qits-3962): whose it was, and its name there. */
  public record Lost(String ownerApp, String workKey, String volumeName) {}

  /**
   * Loses every release volume {@code targetId} holds (qits-3962): the target has been offline past
   * the grace. Each row is marked lost with {@code detail}, or, when it was being purged already,
   * deleted, so its work may be held again either way; the volume on the node becomes a {@link
   * LostWorkVolume}, purged when the node's runner returns. Answers what was lost now; a volume lost
   * before is not answered again.
   */
  public List<Lost> loseOn(UUID targetId, Instant now, String detail) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              List<Lost> lost = new ArrayList<>();
              for (WorkVolume volume :
                  WorkVolume.<WorkVolume>find(
                          "targetId = ?1 and lostAt is null and workKey like ?2 order by workKey",
                          targetId,
                          Leases.RELEASE_WORK_KEY_PREFIX + "%")
                      .withLock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                      .list()) {
                if (LostWorkVolume.findById(new LostWorkVolume.Key(targetId, volume.volumeName))
                    == null) {
                  LostWorkVolume left = new LostWorkVolume();
                  left.targetId = targetId;
                  left.volumeName = volume.volumeName;
                  left.ownerApp = volume.ownerApp;
                  left.workKey = volume.workKey;
                  left.lostAt = now;
                  left.persist();
                }
                if (volume.purgeRequestedAt != null) {
                  volume.delete();
                } else {
                  volume.lostAt = now;
                  volume.lostDetail = detail;
                }
                lost.add(new Lost(volume.ownerApp, volume.workKey, volume.volumeName));
              }
              return lost;
            });
  }

  /**
   * The runner listed the work volumes it holds: every purge-marked row of this target whose volume
   * is no longer among them is gone. A report with no volume list says nothing.
   */
  public int onVolumes(UUID targetId, List<String> volumes) {
    if (volumes == null) {
      return 0;
    }
    Set<String> held = Set.copyOf(volumes);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              int reaped = 0;
              for (LostWorkVolume volume :
                  LostWorkVolume.<LostWorkVolume>find("targetId", targetId).list()) {
                if (!held.contains(volume.volumeName)) {
                  LOG.infof(
                      "Lost work volume %s is purged from target %s", volume.volumeName, targetId);
                  volume.delete();
                  reaped++;
                }
              }
              for (WorkVolume volume :
                  WorkVolume.<WorkVolume>find(
                          "targetId = ?1 and purgeRequestedAt is not null", targetId)
                      .list()) {
                if (!held.contains(volume.volumeName)) {
                  LOG.infof("Work volume %s is purged from target %s", volume.volumeName, targetId);
                  volume.delete();
                  reaped++;
                }
              }
              return reaped;
            });
  }
}
