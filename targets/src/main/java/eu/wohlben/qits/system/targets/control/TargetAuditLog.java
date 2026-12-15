package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.system.targets.entity.TargetAudit;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/**
 * The {@code target_audit} rows: who did what to a target or a lease beyond its owner's own doors.
 * Every row is written in a transaction of its own ({@code requiringNew}), never the caller's, so a
 * refused or failed call is recorded as well as one that changed something.
 *
 * <p>A row that could not be written is logged and dropped: by then the change it describes has
 * committed (or been refused), and failing the caller over its record would misreport what happened.
 */
@ApplicationScoped
public class TargetAuditLog {

  private static final Logger LOG = Logger.getLogger(TargetAuditLog.class);

  /** The actor of what this service does by itself (a deadline, a reconcile). */
  public static final String SYSTEM_ACTOR = "qits-system";

  public static final String LEASE_END = "LEASE_END";
  public static final String LEASE_ENDING_DEADLINE = "LEASE_ENDING_DEADLINE";

  /** An operator's refresh of a lease: its generation raised, its container recreated (qits-2091). */
  public static final String LEASE_REFRESH = "LEASE_REFRESH";

  /** A GRANTED lease queued again because its target never started it (qits-1829). */
  public static final String LEASE_REQUEUED = "LEASE_REQUEUED";

  /**
   * A GRANTED lease with a work key FAILED because its runner did not start it within the GRANTED
   * deadline and the grace after the nudge (qits-3565); {@code args {from: GRANTED, to: FAILED}}.
   */
  public static final String LEASE_GRANTED_DEADLINE = "LEASE_GRANTED_DEADLINE";

  /**
   * A RUNNING CI or RELEASE lease, or a GRANTED lease with a work key (qits-3565), FAILED, or an
   * ENDING lease ENDED, because its target was gone past the absent deadline (qits-2227).
   */
  public static final String LEASE_ABANDONED = "LEASE_ABANDONED";

  /**
   * An operator's purge of a work volume, any owner's (qits-3212): {@code resource} the volume's
   * name, {@code args {ownerApp, workKey}}.
   */
  public static final String WORK_VOLUME_PURGE = "WORK_VOLUME_PURGE";

  /**
   * A release work volume lost because its target was offline past the offline grace (qits-3962):
   * {@code resource} the volume's name, {@code args {ownerApp, workKey}}.
   */
  public static final String WORK_VOLUME_LOST = "WORK_VOLUME_LOST";

  /**
   * A live lease ENDED because its target was offline past the offline grace (qits-3962): a lease
   * of a lost volume's work, or a release lease on that target; {@code args {from, to: ENDED}}.
   */
  public static final String LEASE_LOST = "LEASE_LOST";

  /** The most rows one read answers. */
  public static final int MAX_READ = 500;

  /**
   * One row to write. {@code roles} is the caller's {@code qits:*} groups comma-joined ({@link
   * #roles}); {@code args} is any JSON, or null.
   */
  public record Entry(
      String actor,
      String roles,
      UUID targetId,
      UUID leaseId,
      String operation,
      String resource,
      JsonNode args,
      String outcome,
      String detail) {}

  /** Writes {@code entry} at {@code at} in its own transaction; never throws. */
  public void record(Entry entry, Instant at) {
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                TargetAudit row = new TargetAudit();
                row.id = Ids.newId();
                row.at = at;
                row.actor = entry.actor() == null ? "(anonymous)" : entry.actor();
                row.roles = entry.roles() == null ? "" : entry.roles();
                row.targetId = entry.targetId();
                row.leaseId = entry.leaseId();
                row.operation = entry.operation();
                row.resource = entry.resource();
                row.args = entry.args() == null ? null : LeaseSpecs.text(entry.args());
                row.outcome = entry.outcome();
                row.detail = entry.detail();
                row.persist();
              });
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not record %s %s by %s on lease %s: %s",
          entry.operation(), entry.outcome(), entry.actor(), entry.leaseId(), e.toString());
    }
  }

  /** {@link #record(Entry, Instant)} now. */
  public void record(Entry entry) {
    record(entry, Instant.now());
  }

  /** A target's rows, newest first, at most {@code limit} (capped at {@link #MAX_READ}). */
  public List<TargetAudit> ofTarget(UUID targetId, int limit) {
    int bounded = Math.max(1, Math.min(limit, MAX_READ));
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                TargetAudit.<TargetAudit>find("targetId = ?1 order by at desc, id", targetId)
                    .page(0, bounded)
                    .list());
  }

  /** The caller's {@code qits:*} groups, sorted and comma-joined. */
  public static String roles(SecurityIdentity identity) {
    if (identity == null || identity.isAnonymous()) {
      return "";
    }
    return identity.getRoles().stream()
        .filter(role -> role.startsWith("qits:"))
        .sorted()
        .collect(Collectors.joining(","));
  }
}
