package eu.wohlben.qits.system.targets.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A target's node reported its live use (qits-3963): the runner's {@code usage} sample, as {@code
 * GET /targets/usage} shows it. Published at most once per {@code TargetUsages#PUBLISH_EVERY} per
 * target, and only when a figure moved (CPU by a whole point, memory or disk by {@code
 * TargetUsages#BYTES_STEP}), so a page can follow a node live without polling. Every figure is null
 * when the runner could not read it.
 *
 * <p>Lease counts and the online state are not here: {@link TargetLeaseChanged} and {@link
 * TargetConnectionChanged} say when those move.
 *
 * <p>{@code targetName}, not {@code name}, for {@link TargetConnectionChanged}'s reason.
 */
public record TargetUsageChanged(
    UUID eventId,
    String targetId,
    String targetName,
    Double cpuBusyPercent,
    Integer cpuCount,
    Long memoryUsedBytes,
    Long memoryTotalBytes,
    Long diskUsedBytes,
    Long diskTotalBytes,
    Instant sampledAt,
    Instant occurredAt)
    implements QitsEvent {

  public TargetUsageChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  public TargetUsageChanged(
      String targetId,
      String targetName,
      Double cpuBusyPercent,
      Integer cpuCount,
      Long memoryUsedBytes,
      Long memoryTotalBytes,
      Long diskUsedBytes,
      Long diskTotalBytes,
      Instant sampledAt,
      Instant occurredAt) {
    this(
        null,
        targetId,
        targetName,
        cpuBusyPercent,
        cpuCount,
        memoryUsedBytes,
        memoryTotalBytes,
        diskUsedBytes,
        diskTotalBytes,
        sampledAt,
        occurredAt);
  }
}
