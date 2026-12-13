package eu.wohlben.qits.system.targets.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A command in a RELEASE lease reached a terminal state ({@code EXITED}, {@code CANCELLED}, or
 * {@code FAILED}). Published so the lease's owner (qits-release) wakes up immediately instead of
 * waiting for its next polling tick.
 */
public record TargetExecChanged(
    UUID eventId,
    String leaseId,
    String execId,
    String ownerApp,
    String ownerRef,
    String workKey,
    String state,
    Integer exitCode,
    Boolean oomKilled,
    String detail,
    Instant occurredAt)
    implements QitsEvent {

  public TargetExecChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  public TargetExecChanged(
      String leaseId,
      String execId,
      String ownerApp,
      String ownerRef,
      String workKey,
      String state,
      Integer exitCode,
      Boolean oomKilled,
      String detail,
      Instant occurredAt) {
    this(
        null,
        leaseId,
        execId,
        ownerApp,
        ownerRef,
        workKey,
        state,
        exitCode,
        oomKilled,
        detail,
        occurredAt);
  }
}
