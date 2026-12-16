package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.control.TargetUsages;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.events.TargetUsageChanged;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.NodeUsage;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-3963, end to end: a runner's {@code usage} frame over the real socket, {@code GET
 * /targets/usage}, and {@link TargetUsageChanged} as it reaches the bus — throttled per target.
 */
@QuarkusTest
class TargetUsageTest {

  private static final String BEARER = "Bearer runner-client-token";

  private static final String CLIENT = "target-runner-client-lab";

  private static final Duration SETTLE = Duration.ofMillis(500);

  private static final long GIB = 1L << 30;

  @TestHTTPResource("/")
  URI base;

  @Inject ContractBearers bearers;

  @Inject RecordingEventBus bus;

  @Inject TargetUsages usages;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    usages.useClock(Clock.systemUTC());
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, CLIENT, false);
    bearers.grant(BEARER, CLIENT, "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    bearers.reset();
    usages.useClock(Clock.systemUTC());
    usages.forget(target);
  }

  private FakeTargetRunner servingRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    runner.await(Estate.class);
    return runner;
  }

  private ValidatableResponse usage() {
    return given()
        .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
        .get("/system/api/targets/usage")
        .then()
        .statusCode(200);
  }

  private void awaitSample() throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (usages.latest(target) == null && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  private List<TargetUsageChanged> events(int count) throws InterruptedException {
    return bus.await(
        TargetUsageChanged.class, e -> e.targetId().equals(target.toString()), count, SETTLE);
  }

  @Test
  void aTargetThatSentNoUsageIsListedOfflineWithNoFigures() {
    usage()
        .body("targets[0].name", equalTo("lab"))
        .body("targets[0].online", equalTo(false))
        .body("targets[0].connectionState", equalTo("DISCONNECTED"))
        .body("targets[0].cpu.busyPercent", nullValue())
        .body("targets[0].memory.totalBytes", nullValue())
        .body("targets[0].storage.usedBytes", nullValue())
        .body("targets[0].leases.running", equalTo(0))
        .body("targets[0].leases.queued", equalTo(0))
        .body("targets[0].sampledAt", nullValue())
        .body("unplacedQueued", equalTo(0));
  }

  @Test
  void theRunnersUsageIsServedAndAnnouncedAndTheTargetReadsOfflineOnceItsRunnerIsGone()
      throws Exception {
    FakeTargetRunner runner = servingRunner();
    runner.send(new NodeUsage(42.5, 16, 32 * GIB, 20 * GIB, 512 * GIB, 200 * GIB));
    awaitSample();
    usage()
        .body("targets[0].online", equalTo(true))
        .body("targets[0].connectionState", equalTo("CONNECTED"))
        .body("targets[0].cpu.busyPercent", equalTo(42.5f))
        .body("targets[0].cpu.cores", equalTo(16))
        .body("targets[0].memory.usedBytes", equalTo(12 * GIB))
        .body("targets[0].memory.totalBytes", equalTo(32 * GIB))
        .body("targets[0].storage.usedBytes", equalTo(200 * GIB))
        .body("targets[0].storage.totalBytes", equalTo(512 * GIB))
        .body("targets[0].sampledAt", notNullValue());
    List<TargetUsageChanged> events = events(1);
    assertEquals(1, events.size(), events.toString());
    TargetUsageChanged event = events.get(0);
    assertEquals("lab", event.targetName());
    assertEquals(42.5, event.cpuBusyPercent());
    assertEquals(12 * GIB, event.memoryUsedBytes());
    assertEquals("TargetUsageChanged", event.name());

    runner.close();
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline
        && usage().extract().<Boolean>path("targets[0].online")) {
      Thread.sleep(20);
    }
    usage()
        .body("targets[0].online", equalTo(false))
        .body("targets[0].cpu.busyPercent", equalTo(42.5f));
  }

  @Test
  void theEventIsAnnouncedAtMostEveryFiveSecondsAndOnlyWhenAFigureMoved() throws Exception {
    Instant t0 = Instant.parse("2026-12-15T12:00:00Z");
    usages.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    usages.record(target, "lab", new NodeUsage(10.0, 4, 8 * GIB, 4 * GIB, 100 * GIB, 50 * GIB));
    // Moved, but within five seconds of the last event: kept, not announced.
    usages.useClock(Clock.fixed(t0.plusSeconds(2), ZoneOffset.UTC));
    usages.record(target, "lab", new NodeUsage(90.0, 4, 8 * GIB, 4 * GIB, 100 * GIB, 50 * GIB));
    assertEquals(90.0, usages.latest(target).cpuBusyPercent());
    // Due, but nothing moved by a step: not announced.
    usages.useClock(Clock.fixed(t0.plusSeconds(6), ZoneOffset.UTC));
    usages.record(target, "lab", new NodeUsage(10.2, 4, 8 * GIB, 4 * GIB, 100 * GIB, 50 * GIB));
    // Due and moved: announced.
    usages.useClock(Clock.fixed(t0.plusSeconds(7), ZoneOffset.UTC));
    usages.record(target, "lab", new NodeUsage(55.0, 4, 8 * GIB, 4 * GIB, 100 * GIB, 50 * GIB));
    List<TargetUsageChanged> events = events(2);
    assertEquals(2, events.size(), events.toString());
    assertEquals(10.0, events.get(0).cpuBusyPercent());
    assertEquals(55.0, events.get(1).cpuBusyPercent());
  }

  @Test
  void runningLeavesOutThePreparerAndQueuedCountsWhatIsBoundToTheTarget() {
    UUID running = UUID.randomUUID();
    UUID preparer = UUID.randomUUID();
    UUID pinned = UUID.randomUUID();
    UUID free = UUID.randomUUID();
    TargetRows.lease(running, SlotType.CI, "qits-ci", "run-1", LeaseState.RUNNING, target);
    TargetRows.lease(
        preparer, SlotType.RELEASE, "qits-release", "preparer", LeaseState.RUNNING, target);
    TargetRows.lease(pinned, SlotType.CI, "qits-ci", "run-2", LeaseState.QUEUED, null);
    TargetRows.lease(free, SlotType.CI, "qits-ci", "run-3", LeaseState.QUEUED, null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease.<Lease>findById(preparer).role = Lease.PREPARER;
              Lease.<Lease>findById(pinned).pinTargetId = target;
              Target.<Target>findById(target).maxReleaseMemory = 8000;
            });
    usage()
        .body("targets[0].leases.running", equalTo(1))
        .body("targets[0].leases.queued", equalTo(1))
        .body("targets[0].releaseMemory.total", equalTo(8000))
        .body("unplacedQueued", equalTo(1));
  }
}
