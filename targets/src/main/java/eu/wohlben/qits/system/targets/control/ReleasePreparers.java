package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.ReleasePreparer;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * <b>One standing release preparer on each target that offers release memory</b> (qits-3601).
 * qits-release does the work every request shares — checkouts, platform checks, fetches — in it,
 * one command per task ({@code exec}), instead of a lease per request.
 *
 * <p>The owner (the application that holds RELEASE) puts one spec ({@link #put}); this keeps, for
 * every target whose {@code max_release_memory} is above 0, one RELEASE lease with role PREPARER:
 * owner ref {@code preparer-<target id>}, pinned there, 0 MB of release memory asked. It has no
 * standing budget (qits-3950): at 0 MB it runs under {@code release.idle-memory} and holds that,
 * and its owner grows it for the commands it runs and gives the memory back after, through {@code
 * PUT /leases/{id}/memory}, like a request's container. Its runner restarts it when it dies ({@code
 * --restart unless-stopped}) and makes it again after a runner or target restart, since the lease
 * stays in the estate. The absent deadline never fails it.
 *
 * <p>{@link #reconcile} runs on every put, and every {@code
 * qits.system.targets.release.preparer-check} (30 s): a target that offers release memory and has
 * no live preparer gets one; a preparer whose target no longer offers any, whose spec is not the
 * current one, or which EXITED or FAILED, is ended, and made again on a later pass once it ENDED.
 */
@ApplicationScoped
public class ReleasePreparers {

  private static final Logger LOG = Logger.getLogger(ReleasePreparers.class);

  /** A preparer's owner ref: this and its target's id. */
  public static final String OWNER_REF_PREFIX = "preparer-";

  @Inject Leases leases;

  @Inject TargetsConfig config;

  /** The current spec and its owner, and the preparers that run it. */
  public record View(ReleasePreparer row, List<Lease> leases) {}

  /**
   * The preparers' spec, from now on: {@code spec} as a RELEASE lease's ({@link LeaseSpecs#require}),
   * with the idle limit in place of any it names (the lease's MB decide its limit, qits-3950).
   * Preparers of an older spec are replaced.
   *
   * @throws TargetRefusal 400 for a spec a RELEASE lease cannot have; 403 NOT_YOUR_LEASE when
   *     another application owns the preparers
   */
  public View put(String ownerApp, JsonNode spec) {
    // qits-3510: the preparer writes the git store, so it takes no mountPolicy
    ObjectNode limited =
        limited(LeaseSpecs.require(spec, SlotType.RELEASE, config.slotImages(), true));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleasePreparer row = ReleasePreparer.findById(ReleasePreparer.ID);
              if (row != null && !row.ownerApp.equals(ownerApp)) {
                throw TargetRefusal.forbidden(
                    TargetRefusal.NOT_YOUR_LEASE, "The release preparers are " + row.ownerApp + "'s");
              }
              if (row == null) {
                row = new ReleasePreparer();
                row.ownerApp = ownerApp;
              }
              row.spec = LeaseSpecs.text(limited);
              row.specHash = LeaseSpecs.hash(limited);
              row.updatedAt = Instant.now();
              row.persist();
            });
    LOG.infof("%s put the release preparers' spec", ownerApp);
    reconcile();
    return get();
  }

  /** The spec and its preparers; a null row when none was put. */
  public View get() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                new View(
                    ReleasePreparer.findById(ReleasePreparer.ID),
                    Lease.<Lease>list(
                        "role = ?1 and state <> ?2 order by requestedAt, id",
                        Lease.PREPARER,
                        LeaseState.ENDED)));
  }

  /**
   * No preparers any more: the spec is removed and every preparer ended.
   *
   * @throws TargetRefusal 403 NOT_YOUR_LEASE when another application owns them
   */
  public View delete(String ownerApp) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleasePreparer row = ReleasePreparer.findById(ReleasePreparer.ID);
              if (row == null) {
                return;
              }
              if (!row.ownerApp.equals(ownerApp)) {
                throw TargetRefusal.forbidden(
                    TargetRefusal.NOT_YOUR_LEASE, "The release preparers are " + row.ownerApp + "'s");
              }
              row.delete();
            });
    LOG.infof("%s removed the release preparers", ownerApp);
    reconcile();
    return get();
  }

  @Scheduled(
      every = "{qits.system.targets.release.preparer-check}",
      delayed = "{qits.system.targets.release.preparer-check}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    try {
      reconcile();
    } catch (RuntimeException e) {
      LOG.warnf("The release preparers were not reconciled: %s", e.toString());
    }
  }

  /** What one pass does: the preparers to end, and the targets to make one on. */
  public record Plan(String ownerApp, ObjectNode spec, List<Lease> end, List<UUID> make) {}

  /** One pass: see the class. Answers what it planned. */
  public synchronized Plan reconcile() {
    Plan plan = QuarkusTransaction.requiringNew().call(ReleasePreparers::planInTransaction);
    for (Lease stale : plan.end()) {
      String why =
          plan.spec() == null
              ? "the release preparers were removed"
              : stale.state == LeaseState.EXITED || stale.state == LeaseState.FAILED
                  ? "the release preparer " + stale.state + "; it is made again"
                  : "the release preparer is replaced";
      leases.endBySystem(stale.id, why);
    }
    for (UUID target : plan.make()) {
      try {
        leases.createPreparer(plan.ownerApp(), target, plan.spec());
      } catch (TargetRefusal refused) {
        LOG.debugf("No release preparer on target %s yet: %s", target, refused.getMessage());
      }
    }
    return plan;
  }

  static Plan planInTransaction() {
    ReleasePreparer row = ReleasePreparer.findById(ReleasePreparer.ID);
    Set<UUID> offering = new HashSet<>();
    if (row != null) {
      for (Target target : Target.<Target>listAll()) {
        if (target.maxReleaseMemory != null && target.maxReleaseMemory > 0) {
          offering.add(target.id);
        }
      }
    }
    List<Lease> end = new ArrayList<>();
    Set<UUID> kept = new HashSet<>();
    for (Lease lease :
        Lease.<Lease>list(
            "role = ?1 and state <> ?2 order by id", Lease.PREPARER, LeaseState.ENDED)) {
      UUID target = lease.pinTargetId;
      boolean wanted =
          row != null
              && offering.contains(target)
              && row.ownerApp.equals(lease.ownerApp)
              && row.specHash.equals(lease.specHash)
              && lease.state != LeaseState.EXITED
              && lease.state != LeaseState.FAILED;
      if (wanted || lease.state == LeaseState.ENDING) {
        kept.add(target);
      } else {
        end.add(lease);
      }
    }
    List<UUID> make = new ArrayList<>();
    for (UUID target : offering) {
      if (!kept.contains(target)) {
        make.add(target);
      }
    }
    make.sort(null);
    return new Plan(
        row == null ? null : row.ownerApp,
        row == null ? null : (ObjectNode) LeaseSpecs.parse(row.spec),
        end,
        make);
  }

  /** {@code spec} with the idle memory limit; the lease's MB replace it while it runs commands. */
  ObjectNode limited(ObjectNode spec) {
    ObjectNode limited = spec.deepCopy();
    JsonNode limits = limited.get("limits");
    ObjectNode bounds = limits instanceof ObjectNode object ? object : limited.putObject("limits");
    bounds.put("memory", config.release().idleMemory());
    return (ObjectNode) LeaseSpecs.canonical(limited);
  }
}
