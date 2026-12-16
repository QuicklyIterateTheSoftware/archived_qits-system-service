package eu.wohlben.qits.system.targets.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.TargetUsages;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * {@code GET /targets/usage}'s wire shapes (qits-3963): every node's live use, online state and
 * leases at a glance, and how a target becomes one.
 */
@ApplicationScoped
public class TargetUsageViews {

  @Inject Targets targets;

  @Inject TargetRegistry registry;

  @Inject TargetUsages usages;

  @Inject TargetAllocation allocation;

  @Schema(name = "TargetsUsage")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record UsageDto(
      @Schema(description = "Every target, by name") List<TargetUsageDto> targets,
      @Schema(
              description =
                  "QUEUED leases that any target may take: neither pinned to one nor bound to one"
                      + " by their work volume")
          int unplacedQueued) {}

  @Schema(name = "TargetUsage")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record TargetUsageDto(
      UUID id,
      String name,
      @Schema(
              description =
                  "Whether the target's runner is online: connectionState CONNECTED or UPGRADING")
          boolean online,
      @Schema(description = "As the target view's connectionState") String connectionState,
      boolean quarantined,
      @Schema(description = "The node's CPU") Cpu cpu,
      @Schema(description = "The node's memory: MemTotal, and used as MemTotal less MemAvailable")
          Bytes memory,
      @Schema(
              description =
                  "The filesystem docker keeps its data on, under the runner's state volume")
          Bytes storage,
      @Schema(
              description =
                  "The release memory the target offers and its RELEASE leases hold, in MB; null"
                      + " when it offers none")
          TargetViews.ReleaseMemory releaseMemory,
      @Schema(description = "The target's leases") Leases leases,
      @Schema(
              description =
                  "When the runner sent the figures above (its usage frame, every 5 s); null"
                      + " when it sent none since qits-system started. Figures of an offline"
                      + " target are its last")
          Instant sampledAt) {}

  @Schema(name = "TargetUsageCpu")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Cpu(
      @Schema(
              description =
                  "The share of the node's CPU time that was busy since the sample before, 0 to"
                      + " 100; null when unknown")
          Double busyPercent,
      @Schema(description = "The node's online CPUs; null when unknown") Integer cores) {}

  @Schema(name = "TargetUsageBytes")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Bytes(
      @Schema(description = "Bytes in use; null when unknown") Long usedBytes,
      @Schema(description = "Bytes in all; null when unknown") Long totalBytes) {}

  @Schema(name = "TargetUsageLeases")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Leases(
      @Schema(
              description =
                  "GRANTED, RUNNING and ENDING leases on the target, its standing release preparer"
                      + " left out")
          int running,
      @Schema(
              description =
                  "QUEUED leases that can only run on this target: bound by their work volume or"
                      + " pinned to it")
          int queued) {}

  /** Every target's use now. */
  public UsageDto usage() {
    List<Target> rows = targets.list();
    TargetUsages.LeaseCounts counts = usages.leaseCounts();
    return new UsageDto(
        rows.stream().map(target -> view(target, counts)).toList(), counts.unplaced());
  }

  TargetUsageDto view(Target target, TargetUsages.LeaseCounts counts) {
    TargetRegistry.ConnectionState state = registry.connection(target.id).state();
    TargetUsages.Sample sample = usages.latest(target.id);
    return new TargetUsageDto(
        target.id,
        target.name,
        state == TargetRegistry.ConnectionState.CONNECTED
            || state == TargetRegistry.ConnectionState.UPGRADING,
        state.name(),
        target.quarantined(),
        sample == null
            ? new Cpu(null, null)
            : new Cpu(sample.cpuBusyPercent(), sample.cpuCount()),
        sample == null
            ? new Bytes(null, null)
            : new Bytes(sample.memoryUsedBytes(), sample.memoryTotalBytes()),
        sample == null
            ? new Bytes(null, null)
            : new Bytes(sample.diskUsedBytes(), sample.diskTotalBytes()),
        TargetViews.ReleaseMemory.of(
            target.maxReleaseMemory,
            target.maxReleaseMemory == null ? 0 : allocation.releaseUsed(target.id)),
        new Leases(
            counts.running().getOrDefault(target.id, 0),
            counts.queued().getOrDefault(target.id, 0)),
        sample == null ? null : sample.sampledAt());
  }
}
