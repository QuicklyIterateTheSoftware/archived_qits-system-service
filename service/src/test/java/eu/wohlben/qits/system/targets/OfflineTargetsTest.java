package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.control.OfflineTargets;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.TargetPresence;
import eu.wohlben.qits.system.targets.control.WorkVolumes;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.LostWorkVolume;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import eu.wohlben.qits.system.targets.events.TargetLeaseChanged;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A node that goes offline gives up its release work (qits-3962): past the offline grace (PT3M) its
 * release volumes are lost, their leases ENDED and their commands FAILED, a hold or a lease of that
 * work is refused WORK_VOLUME_LOST until its owner purges it, the next hold lands on an online
 * target, nothing is placed on the offline one, and a returning runner is told to purge what was
 * lost there.
 */
@QuarkusTest
class OfflineTargetsTest {

  private static final String LEASES = "/system/api/leases";
  private static final String VOLUMES = "/system/api/work-volumes";
  private static final long GIB = 1024L * 1024 * 1024;
  private static final Duration GRACE = Duration.ofMinutes(3);

  @Inject OfflineTargets offline;

  @Inject TargetAllocation allocation;

  @Inject TargetPresence presence;

  @Inject WorkVolumes workVolumes;

  @Inject RecordingEventBus bus;

  @Inject ContractBearers bearers;

  @TestHTTPResource("/")
  URI base;

  private UUID lab;

  private UUID lab2;

  private FakeTargetRunner one;

  private FakeTargetRunner two;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
    lab = UUID.randomUUID();
    lab2 = UUID.randomUUID();
    TargetRows.target(lab, "lab", 4, "client-lab", false);
    TargetRows.target(lab2, "lab-2", 4, "client-lab-2", false);
    TargetRows.memory(lab, 16 * GIB, null);
    TargetRows.memory(lab2, 16 * GIB, null);
    bearers.grant("Bearer runner-lab", "client-lab", "qits:target-runner");
    bearers.grant("Bearer runner-lab-2", "client-lab-2", "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    for (FakeTargetRunner runner : new FakeTargetRunner[] {one, two}) {
      if (runner != null) {
        runner.close();
      }
    }
    one = null;
    two = null;
    bearers.reset();
  }

  private FakeTargetRunner connect(String bearer) throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, bearer);
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    runner.await(Estate.class);
    return runner;
  }

  private static void offer(UUID id, int mb) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target row = Target.findById(id);
              row.maxReleaseMemory = mb;
            });
  }

  private static RequestSpecification release() {
    return given()
        .header("Authorization", ContractBearers.bearer("dev-qits-release", "qits:system"));
  }

  private static Response hold(String workKey) {
    return release().put(VOLUMES + "/" + workKey);
  }

  private static Response lease(String ownerRef, String workKey, int mb) {
    return release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"RELEASE\",\"ownerRef\":\""
                + ownerRef
                + "\",\"workKey\":\""
                + workKey
                + "\",\"releaseMemory\":"
                + mb
                + ",\"spec\":{\"image\":\""
                + ReleaseLeasesTest.RELEASE_IMAGE
                + "\",\"user\":\"1001\"}}")
        .post(LEASES);
  }

  private static UUID leased(String ownerRef, String workKey, int mb) {
    return UUID.fromString(lease(ownerRef, workKey, mb).then().statusCode(201).extract().path("id"));
  }

  private static String volumeName(String workKey, UUID target) {
    return "qits-system-runner-work-" + workKey + "-" + target.toString().substring(0, 8);
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 20_000;
    while (System.currentTimeMillis() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("never: " + what);
  }

  /** A RUNNING command of {@code lease} in the request's directory {@code workKey}. */
  private static UUID command(UUID lease, String workKey) {
    UUID id = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LeaseExec row = new LeaseExec();
              row.id = id;
              row.leaseId = lease;
              row.workKey = workKey;
              row.argv = "[\"true\"]";
              row.envKeys = "[]";
              row.state = LeaseExec.RUNNING;
              row.createdAt = Instant.now();
              row.startedAt = Instant.now();
              row.persist();
            });
    return id;
  }

  private static LeaseExec reloadCommand(UUID id) {
    return QuarkusTransaction.requiringNew().call(() -> LeaseExec.findById(id));
  }

  /** {@code lab} holds rel-rr-1 with a step RUNNING on it and a step QUEUED for it. */
  private record OnLab(UUID step, UUID queued, UUID command, UUID ci) {}

  private OnLab requestOnLab() throws InterruptedException {
    one = connect("Bearer runner-lab");
    two = connect("Bearer runner-lab-2");
    offer(lab, 4000);
    hold("rel-rr-1").then().statusCode(201).body("targetId", equalTo(lab.toString()));
    offer(lab2, 8000);
    UUID step = leased("rel-rr-1-step", "rel-rr-1", 1000);
    allocation.pass();
    assertEquals(lab, TargetRows.reload(step).targetId);
    one.inventory(
        List.of(FakeTargetRunner.report(step.toString(), eu.wohlben.qits.systemrunner.protocol.LeaseState.RUNNING)),
        List.of(volumeName("rel-rr-1", lab)));
    await(() -> TargetRows.reload(step).state == LeaseState.RUNNING, "the step runs");
    // More than lab's whole pool: it waits there, pinned by the volume.
    UUID queued = leased("rel-rr-1-big", "rel-rr-1", 5000);
    allocation.pass();
    assertEquals(LeaseState.QUEUED, TargetRows.reload(queued).state);
    UUID command = command(step, "rel-rr-1");
    // Another type's lease on the same target is the absent deadline's, not this sweep's.
    UUID ci = UUID.randomUUID();
    TargetRows.lease(ci, SlotType.CI, "qits-ci", "ci-1", LeaseState.RUNNING, lab);
    return new OnLab(step, queued, command, ci);
  }

  /** Closes lab's runner and answers when the server saw it go. */
  private Instant drop() throws InterruptedException {
    one.close();
    one = null;
    await(() -> !presence.connected(lab), "the server saw lab's runner go");
    return presence.absentSince(lab).orElseThrow();
  }

  @Test
  void aRequestOnATargetOfflinePastTheGraceIsLostAndHeldAgainOnAnOnlineTarget() throws Exception {
    OnLab on = requestOnLab();
    Instant dropped = drop();

    // Inside the grace nothing moves.
    OfflineTargets.Swept early = offline.sweep(dropped.plus(GRACE).minusSeconds(1));
    assertTrue(early.lost().isEmpty() && early.ended().isEmpty(), early.toString());
    assertEquals(LeaseState.RUNNING, TargetRows.reload(on.step()).state);
    hold("rel-rr-1").then().statusCode(200);

    OfflineTargets.Swept swept = offline.sweep(dropped.plus(GRACE).plusSeconds(1));
    assertEquals(List.of(lab), swept.offline());
    assertEquals(
        List.of(new WorkVolumes.Lost("qits-release", "rel-rr-1", volumeName("rel-rr-1", lab))),
        swept.lost());
    assertEquals(List.of(on.step(), on.queued()).stream().sorted().toList(), swept.ended());
    for (UUID id : List.of(on.step(), on.queued())) {
      Lease ended = TargetRows.reload(id);
      assertEquals(LeaseState.ENDED, ended.state);
      assertTrue(ended.detail.startsWith("lost: target lab offline since "), ended.detail);
      await(
          () ->
              !bus.published(
                      TargetLeaseChanged.class,
                      e -> e.leaseId().equals(id.toString()) && e.state().equals("ENDED"))
                  .isEmpty(),
          "the owner hears its lease ENDED");
    }
    assertEquals(LeaseState.RUNNING, TargetRows.reload(on.ci()).state, "a CI lease waits for the absent deadline");
    LeaseExec command = reloadCommand(on.command());
    assertEquals(LeaseExec.FAILED, command.state);
    assertTrue(command.detail.startsWith("lost: "), command.detail);
    assertTrue(
        TargetRows.allAudit().stream().anyMatch(a -> a.operation.equals("WORK_VOLUME_LOST")),
        "the loss is audited");

    // The owner hears it from the hold and the lease alike.
    hold("rel-rr-1").then().statusCode(409).body("code", equalTo("WORK_VOLUME_LOST"));
    lease("rel-rr-1-again", "rel-rr-1", 1000)
        .then()
        .statusCode(409)
        .body("code", equalTo("WORK_VOLUME_LOST"));
    // A second sweep finds nothing left to do.
    OfflineTargets.Swept again = offline.sweep(dropped.plus(GRACE).plusSeconds(30));
    assertTrue(again.lost().isEmpty() && again.ended().isEmpty(), again.toString());

    // Nothing is placed on the offline target: a new request goes to lab-2.
    hold("rel-rr-2").then().statusCode(201).body("targetId", equalTo(lab2.toString()));
    assertFalse(allocation.estateOf(lab).workVolumes().contains("rel-rr-1"));
    assertTrue(allocation.estateOf(lab).purges().contains(volumeName("rel-rr-1", lab)));

    // The owner purges the lost volume, at once, and holds it again: on lab-2.
    release()
        .delete(VOLUMES + "/rel-rr-1")
        .then()
        .statusCode(202)
        .body("lostAt", notNullValue());
    hold("rel-rr-1")
        .then()
        .statusCode(201)
        .body("targetId", equalTo(lab2.toString()))
        .body("volumeName", equalTo(volumeName("rel-rr-1", lab2)));
    UUID moved = leased("rel-rr-1-step-2", "rel-rr-1", 1000);
    allocation.pass();
    assertEquals(lab2, TargetRows.reload(moved).targetId);
    assertEquals(LeaseState.GRANTED, TargetRows.reload(moved).state);
    // The lost volume still waits on lab for its runner.
    assertTrue(allocation.estateOf(lab).purges().contains(volumeName("rel-rr-1", lab)));
  }

  /**
   * qits-4022: a request lost with its node while every other node holds as many requests as it
   * builds at once is not pushed onto one: it waits unprovisioned, holding no volume, and takes the
   * first place that frees.
   */
  @Test
  void aRequestLostWhileEveryOtherNodeIsFullWaitsUnprovisioned() throws Exception {
    requestOnLab();
    // lab-2's 8000 MB build two requests of 4000 MB at once: it is full
    hold("rel-rr-8").then().statusCode(201).body("targetId", equalTo(lab2.toString()));
    hold("rel-rr-9").then().statusCode(201).body("targetId", equalTo(lab2.toString()));
    Instant dropped = drop();
    offline.sweep(dropped.plus(GRACE).plusSeconds(1));
    release().delete(VOLUMES + "/rel-rr-1").then().statusCode(202);
    hold("rel-rr-1").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    assertNull(
        QuarkusTransaction.requiringNew()
            .call(() -> WorkVolume.findById(new WorkVolume.Key("qits-release", "rel-rr-1"))),
        "it holds no volume while it waits");
    // a request on lab-2 ends: the place is the lost request's
    release().delete(VOLUMES + "/rel-rr-9").then().statusCode(202);
    hold("rel-rr-1").then().statusCode(201).body("targetId", equalTo(lab2.toString()));
  }

  @Test
  void aReturningTargetPurgesWhatWasLostThere() throws Exception {
    OnLab on = requestOnLab();
    Instant dropped = drop();
    offline.sweep(dropped.plus(GRACE).plusSeconds(1));
    String name = volumeName("rel-rr-1", lab);

    one = connect("Bearer runner-lab");
    Map<String, Object> estate =
        one.awaitRawEstate(e -> e.get("purges") instanceof List<?> p && p.contains(name));
    assertFalse(
        estate.get("leases") instanceof List<?> leases
            && leases.stream()
                .anyMatch(l -> ((Map<?, ?>) l).get("leaseId").equals(on.step().toString())),
        "no estate lists a lost lease, so the runner removes its container");
    assertFalse(
        estate.get("workVolumes") instanceof List<?> keys && keys.contains("rel-rr-1"),
        "nor the lost volume");

    // Still on the node: still purged.
    one.inventory(List.of(), List.of(name));
    Thread.sleep(300);
    assertTrue(workVolumes.purgesOf(lab).contains(name));
    // Gone from the node: the row is reaped.
    one.inventory(List.of(), List.of());
    await(() -> !workVolumes.purgesOf(lab).contains(name), "the lost volume's row is reaped");
  }

  /**
   * A request lost on lab and held again while lab, back, still holds the lost volume: the new
   * volume would have the same name there, and lab's purge of the lost one would remove it. So lab
   * is skipped until its runner purged the lost volume; then the request may land there again, and
   * that volume survives every later estate.
   */
  @Test
  void aRequestHeldAgainOnItsReturnedTargetKeepsItsVolume() throws Exception {
    requestOnLab();
    Instant dropped = drop();
    offline.sweep(dropped.plus(GRACE).plusSeconds(1));
    String name = volumeName("rel-rr-1", lab);
    one = connect("Bearer runner-lab");
    release().delete(VOLUMES + "/rel-rr-1").then().statusCode(202);
    // lab-2 takes no release work: only lab has room, and it still holds the lost volume.
    offer(lab2, 0);
    hold("rel-rr-1").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    assertTrue(workVolumes.purgesOf(lab).contains(name));

    // lab's runner purged it: the request is held on lab again, under the same name.
    one.inventory(List.of(), List.of());
    await(() -> !workVolumes.purgesOf(lab).contains(name), "the lost volume's row is reaped");
    hold("rel-rr-1")
        .then()
        .statusCode(201)
        .body("targetId", equalTo(lab.toString()))
        .body("volumeName", equalTo(name));
    assertTrue(allocation.estateOf(lab).workVolumes().contains("rel-rr-1"));

    // A tombstone of the same name, however it came to be, never purges the live volume.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LostWorkVolume row = new LostWorkVolume();
              row.targetId = lab;
              row.volumeName = name;
              row.ownerApp = "qits-release";
              row.workKey = "rel-rr-1";
              row.lostAt = Instant.now();
              row.persist();
            });
    assertFalse(workVolumes.purgesOf(lab).contains(name));
    assertFalse(allocation.estateOf(lab).purges().contains(name));
  }

  @Test
  void aTargetBackWithinTheGraceKeepsItsWork() throws Exception {
    OnLab on = requestOnLab();
    Instant dropped = drop();
    one = connect("Bearer runner-lab");
    OfflineTargets.Swept swept = offline.sweep(dropped.plus(GRACE).plusSeconds(1));
    assertTrue(swept.lost().isEmpty() && swept.ended().isEmpty(), swept.toString());
    assertEquals(LeaseState.RUNNING, TargetRows.reload(on.step()).state);
    hold("rel-rr-1").then().statusCode(200).body("targetId", equalTo(lab.toString()));
    assertNotEquals(LeaseExec.FAILED, reloadCommand(on.command()).state);
  }
}
