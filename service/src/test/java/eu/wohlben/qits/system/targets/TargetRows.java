package eu.wohlben.qits.system.targets;

import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.LoginIssue;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.TargetAudit;
import eu.wohlben.qits.system.targets.entity.WarmImage;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.narayana.jta.QuarkusTransaction;
import java.time.Instant;
import java.util.UUID;

/** The rows a test stands up directly, with fixed values, and the one way they are all removed. */
public final class TargetRows {

  public static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private TargetRows() {}

  /** Removes every sign-in issue row, audit row, warm image, lease, work volume and target. */
  public static void clear() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LoginIssue.deleteAll();
              TargetAudit.deleteAll();
              WarmImage.deleteAll();
              eu.wohlben.qits.system.targets.entity.LeaseExec.deleteAll();
              eu.wohlben.qits.system.targets.entity.ReleasePreparer.deleteAll();
              Lease.deleteAll();
              WorkVolume.deleteAll();
              eu.wohlben.qits.system.targets.entity.LostWorkVolume.deleteAll();
              eu.wohlben.qits.system.targets.entity.ReleaseRequestPeak.deleteAll();
              Target.deleteAll();
            });
  }

  /** A target row: registered as {@code clientId} when that is set, quarantined or not. */
  public static Target target(
      UUID id, String name, int slots, String clientId, boolean quarantined) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = new Target();
              target.id = id;
              target.name = name;
              target.slotsTotal = slots;
              target.slotsReported = slots;
              target.clientId = clientId;
              target.registeredAt = clientId == null ? null : T0;
              target.loginClaude = LoginValue.UNKNOWN;
              target.loginKimi = LoginValue.UNKNOWN;
              target.createdAt = T0;
              if (quarantined) {
                target.quarantinedAt = T0;
                target.quarantineReason = "awaiting first health check";
              }
              target.persist();
              return target;
            });
  }

  /** Sets a target's registration token, as a create would have. */
  public static void registrationToken(UUID id, String tokenId, String subject) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.registrationTokenId = tokenId;
              target.registrationTokenSubject = subject;
            });
  }

  /** A lease row in {@code state} on {@code targetId} (null while QUEUED). */
  public static Lease lease(
      UUID id, SlotType type, String ownerApp, String ownerRef, LeaseState state, UUID targetId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Lease lease = new Lease();
              lease.id = id;
              lease.slotType = type;
              lease.ownerApp = ownerApp;
              lease.ownerRef = ownerRef;
              lease.state = state;
              lease.targetId = targetId;
              lease.spec = "{\"image\":\"registry.qits.wohlben.eu/qits/workspace:1\"}";
              lease.specHash = "hash";
              lease.requestedAt = T0;
              lease.grantedAt = targetId == null ? null : T0;
              // qits-3371: a RELEASE lease always names its MB; 0 takes none.
              lease.releaseMemory = type == SlotType.RELEASE ? 0 : null;
              lease.persist();
              return lease;
            });
  }

  /** A work volume of {@code ownerApp} for {@code workKey} held on {@code targetId}, as the runner names it. */
  public static void workVolume(String ownerApp, String workKey, UUID targetId) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              WorkVolume volume = new WorkVolume();
              volume.ownerApp = ownerApp;
              volume.workKey = workKey;
              volume.targetId = targetId;
              volume.volumeName =
                  "qits-system-runner-work-" + workKey + "-" + targetId.toString().substring(0, 8);
              volume.createdAt = T0;
              volume.persist();
            });
  }

  /** Sets the memory a target reports: its MemTotal and its builder's cap, null for none. */
  public static void memory(UUID id, Long memoryTotalBytes, Long builderMemoryBytes) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.memoryTotalBytes = memoryTotalBytes;
              target.builderMemoryBytes = builderMemoryBytes;
            });
  }

  /** Sets a lease's {@code spec.limits.memory}, the charge placement prices its type at. */
  public static void memoryLimit(UUID leaseId, String memory) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(leaseId);
              lease.spec =
                  "{\"image\":\"registry.qits.wohlben.eu/qits/workspace:1\","
                      + "\"limits\":{\"memory\":\""
                      + memory
                      + "\"}}";
            });
  }

  /** Sets a lease's project, as its owner's create would have. */
  public static void project(UUID leaseId, UUID projectId) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(leaseId);
              lease.projectId = projectId;
            });
  }

  /** An ENDING lease on {@code targetId}, ENDING since {@code since}. */
  public static Lease ending(
      UUID id, SlotType type, String ownerApp, String ownerRef, UUID targetId, Instant since) {
    lease(id, type, ownerApp, ownerRef, LeaseState.ENDING, targetId);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Lease lease = Lease.findById(id);
              lease.endingSince = since;
              return lease;
            });
  }

  /** The audit rows of {@code leaseId}, oldest first. */
  public static java.util.List<TargetAudit> audit(UUID leaseId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> TargetAudit.<TargetAudit>find("leaseId = ?1 order by at, id", leaseId).list());
  }

  /** Every audit row, oldest first. */
  public static java.util.List<TargetAudit> allAudit() {
    return QuarkusTransaction.requiringNew()
        .call(() -> TargetAudit.<TargetAudit>find("order by at, id").list());
  }

  public static long leaseCount() {
    return QuarkusTransaction.requiringNew().call(() -> Lease.count());
  }

  public static Lease reload(UUID leaseId) {
    return QuarkusTransaction.requiringNew().call(() -> Lease.findById(leaseId));
  }

  public static Target reloadTarget(UUID targetId) {
    return QuarkusTransaction.requiringNew().call(() -> Target.findById(targetId));
  }
}
