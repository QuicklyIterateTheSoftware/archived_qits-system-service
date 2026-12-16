package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.ReleasePreparers;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.ReleasePreparer;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecExited;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.ExecState;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-3601 through the APIs: commands in a RELEASE lease, its memory resized in place, and the
 * standing release preparer on each target that offers release memory.
 */
@QuarkusTest
class ReleaseExecTest {

  private static final String LEASES = "/system/api/leases";
  private static final String PREPARER = "/system/api/release-preparer";
  private static final String IMAGE = "registry.qits.wohlben.eu/qits/build-images/maven:2026.1";
  private static final long GIB = 1024L * 1024 * 1024;

  @Inject ContractBearers bearers;

  @Inject ReleasePreparers preparers;

  @Inject Leases leases;

  @Inject eu.wohlben.qits.system.targets.control.TargetAllocation allocation;

  @TestHTTPResource("/")
  URI base;

  private UUID target;

  private FakeTargetRunner runner;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, "client-lab", false);
    TargetRows.memory(target, 16 * GIB, null);
    offer(target, 1000);
    bearers.grant("Bearer runner-lab", "client-lab", "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    if (runner != null) {
      runner.close();
      runner = null;
    }
    bearers.reset();
  }

  private void connect() throws InterruptedException {
    runner = FakeTargetRunner.dial(base, "Bearer runner-lab");
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    runner.await(Estate.class);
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
    return given().header("Authorization", ContractBearers.bearer("dev-qits-release", "qits:system"));
  }

  private static RequestSpecification other() {
    return given().header("Authorization", ContractBearers.bearer("dev-qits-ci", "qits:system"));
  }

  private static RequestSpecification operator() {
    return given().header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"));
  }

  private static <T> CompletableFuture<T> async(Supplier<T> call) {
    return CompletableFuture.supplyAsync(call);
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

  /** A RUNNING RELEASE lease of qits-release on {@code lab} holding {@code mb}. */
  private UUID running(int mb, String workKey) {
    UUID id = UUID.randomUUID();
    TargetRows.lease(id, SlotType.RELEASE, "qits-release", "rr-1-" + id, LeaseState.RUNNING, target);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.releaseMemory = mb;
              lease.workKey = workKey;
            });
    return id;
  }

  private UUID preparerLease() {
    UUID id = running(0, null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.role = Lease.PREPARER;
              lease.ownerRef = ReleasePreparers.OWNER_REF_PREFIX + target;
            });
    return id;
  }

  private static Response start(UUID lease, String body) {
    return release().contentType("application/json").body(body).post(LEASES + "/" + lease + "/execs");
  }

  private void answer(Exec request, DockerStatus status, String detail) {
    runner.send(new ExecResult(request.requestId(), status, detail, null, null, false, List.of()));
  }

  private UUID startedOk(UUID lease, String body) throws Exception {
    CompletableFuture<Response> call = async(() -> start(lease, body));
    Exec frame = runner.await(Exec.class, e -> e.op() == ExecOp.START);
    answer(frame, DockerStatus.OK, null);
    Response response = call.get();
    response.then().statusCode(201).body("state", equalTo("RUNNING")).body("startedAt", notNullValue());
    return UUID.fromString(response.path("id"));
  }

  private static LeaseExec row(UUID id) {
    return QuarkusTransaction.requiringNew().call(() -> LeaseExec.findById(id));
  }

  // --- commands ----------------------------------------------------------------------------------

  @Test
  void aCommandStartsWithItsEnvironmentOnTheWireOnlyAndReadsBackWithoutIt() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    CompletableFuture<Response> call =
        async(
            () ->
                start(
                    lease,
                    "{\"script\":\"mvn verify\",\"env\":{\"MAVEN_OPTS\":\"-Xmx1g\"},"
                        + "\"workdir\":\"/workspace/app\"}"));
    Exec frame = runner.await(Exec.class, e -> e.op() == ExecOp.START);
    assertEquals(lease.toString(), frame.leaseId());
    assertEquals("rel-rr-1", frame.workKey());
    assertEquals(Map.of("MAVEN_OPTS", "-Xmx1g"), frame.env());
    assertEquals("/workspace/app", frame.workdir());
    assertEquals("/bin/sh", frame.argv().get(0));
    assertEquals("mvn verify", frame.argv().get(4));
    answer(frame, DockerStatus.OK, null);
    Response started = call.get();
    started
        .then()
        .statusCode(201)
        .body("envKeys", equalTo(List.of("MAVEN_OPTS")))
        .body("workKey", equalTo("rel-rr-1"))
        .body("argv[3]", equalTo("qits-step"));
    assertFalse(started.asString().contains("-Xmx1g"), started.asString());
    assertEquals(frame.execId(), started.path("id"));
    LeaseExec stored = row(UUID.fromString(frame.execId()));
    assertFalse(stored.envKeys.contains("Xmx"), stored.envKeys);
    assertFalse(stored.secretEnv);
  }

  @Test
  void aRequestsOwnLeaseTakesASecretButNoOtherRequestsKey() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    UUID secret = startedOk(lease, "{\"argv\":[\"true\"],\"env\":{\"QITS_TOKEN\":\"t\"}}");
    assertTrue(row(secret).secretEnv);
    start(lease, "{\"argv\":[\"true\"],\"workKey\":\"rel-rr-2\"}").then().statusCode(400);
    assertEquals(1L, QuarkusTransaction.requiringNew().call(() -> LeaseExec.count()));
  }

  @Test
  void aMalformedStartIsRefusedBeforeAnythingIsWritten() throws Exception {
    UUID lease = running(0, "rel-rr-1");
    for (String body :
        List.of(
            "{}",
            "{\"argv\":[\"a\"],\"script\":\"b\"}",
            "{\"argv\":[]}",
            "{\"script\":\"  \"}",
            "{\"argv\":[\"a\",null]}",
            "{\"argv\":[\"a\\u0000b\"]}",
            "{\"argv\":[\"" + "x".repeat(eu.wohlben.qits.system.targets.runner.LeaseCommands.MAX_BYTES + 1) + "\"]}",
            "{\"argv\":[\"a\"],\"env\":{\"1BAD\":\"v\"}}",
            "{\"argv\":[\"a\"],\"env\":{\"OK\":null}}",
            "{\"argv\":[\"a\"],\"env\":{\"OK\":\"a\\u0000\"}}",
            "{\"argv\":[\"a\"],\"env\":{\"OK\":\"" + "x".repeat(eu.wohlben.qits.system.targets.runner.LeaseCommands.MAX_BYTES + 1) + "\"}}",
            "{\"argv\":[\"a\"],\"workdir\":\"relative\"}")) {
      start(lease, body).then().statusCode(400);
    }
    StringBuilder many = new StringBuilder("{\"argv\":[\"a\"],\"env\":{");
    for (int i = 0; i <= eu.wohlben.qits.system.targets.runner.LeaseCommands.MAX_ENV; i++) {
      many.append(i == 0 ? "" : ",").append("\"K").append(i).append("\":\"v\"");
    }
    start(lease, many + "}}").then().statusCode(400);
    release().contentType("application/json").post(LEASES + "/" + lease + "/execs").then().statusCode(400);
    assertEquals(0L, QuarkusTransaction.requiringNew().call(() -> LeaseExec.count()));
  }

  @Test
  void onlyTheOwnerStartsAndOnlyInARunningReleaseLease() throws Exception {
    UUID lease = running(0, "rel-rr-1");
    other()
        .contentType("application/json")
        .body("{\"argv\":[\"true\"]}")
        .post(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(403)
        .body("code", equalTo("NOT_YOUR_LEASE"));
    start(UUID.randomUUID(), "{\"argv\":[\"true\"]}").then().statusCode(404);
    UUID ci = UUID.randomUUID();
    TargetRows.lease(ci, SlotType.CI, "qits-release", "ci-1", LeaseState.RUNNING, target);
    start(ci, "{\"argv\":[\"true\"]}").then().statusCode(409).body("code", equalTo("NOT_A_RELEASE_LEASE"));
    UUID queued = UUID.randomUUID();
    TargetRows.lease(queued, SlotType.RELEASE, "qits-release", "q-1", LeaseState.QUEUED, null);
    start(queued, "{\"argv\":[\"true\"]}").then().statusCode(409).body("code", equalTo("LEASE_NOT_RUNNING"));
  }

  @Test
  void aRunnerThatIsNotConnectedOrRefusesLeavesAFailedCommand() throws Exception {
    UUID lease = running(0, "rel-rr-1");
    start(lease, "{\"argv\":[\"true\"]}")
        .then()
        .statusCode(409)
        .body("code", equalTo("TARGET_UNAVAILABLE"));
    connect();
    CompletableFuture<Response> refused = async(() -> start(lease, "{\"argv\":[\"true\"]}"));
    answer(runner.await(Exec.class, e -> e.op() == ExecOp.START), DockerStatus.REFUSED, "no such user");
    refused.get().then().statusCode(409).body("code", equalTo("EXEC_REFUSED"));
    CompletableFuture<Response> gone = async(() -> start(lease, "{\"argv\":[\"true\"]}"));
    answer(runner.await(Exec.class, e -> e.op() == ExecOp.START), DockerStatus.NOT_FOUND, "no container");
    gone.get().then().statusCode(409).body("code", equalTo("LEASE_NOT_RUNNING"));
    CompletableFuture<Response> failed = async(() -> start(lease, "{\"argv\":[\"true\"]}"));
    answer(runner.await(Exec.class, e -> e.op() == ExecOp.START), DockerStatus.FAILED, "docker died");
    failed.get().then().statusCode(502).body("code", equalTo("DOCKER_FAILED"));
    List<LeaseExec> rows = QuarkusTransaction.requiringNew().call(() -> LeaseExec.<LeaseExec>listAll());
    assertEquals(4, rows.size());
    assertTrue(rows.stream().allMatch(r -> r.state.equals(LeaseExec.FAILED) && r.endedAt != null));
  }

  @Test
  void aStartTheRunnerNeverAnswersIsA504AndReadsAsRunning() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    Response late = start(lease, "{\"argv\":[\"true\"]}");
    late.then().statusCode(504).body("code", equalTo("DOCKER_TIMEOUT")).body("message", containsString("may run"));
    LeaseExec only = QuarkusTransaction.requiringNew().call(() -> LeaseExec.<LeaseExec>listAll().get(0));
    assertEquals(LeaseExec.RUNNING, only.state);
    assertTrue(only.startedAt != null);
  }

  @Test
  void aStartWithAKeyItsLeaseHoldsAnswersThatCommandAndStartsNothing() throws Exception {
    UUID lease = running(0, "rel-rr-1");
    // never reached a runner: the key is given up to the next start
    start(lease, "{\"argv\":[\"true\"],\"key\":\"build.1\"}")
        .then()
        .statusCode(409)
        .body("code", equalTo("TARGET_UNAVAILABLE"));
    connect();
    UUID first = startedOk(lease, "{\"argv\":[\"true\"],\"key\":\"build.1\"}");
    assertEquals(
        1L,
        QuarkusTransaction.requiringNew()
            .call(() -> LeaseExec.count("startKey is null and state = ?1", LeaseExec.FAILED)),
        "the failed start gave its key up");

    // repeated: the same command, 200, and nothing started
    long before = QuarkusTransaction.requiringNew().call(() -> LeaseExec.count());
    Response again = start(lease, "{\"argv\":[\"other\"],\"key\":\"build.1\"}");
    again
        .then()
        .statusCode(200)
        .body("id", equalTo(first.toString()))
        .body("key", equalTo("build.1"))
        .body("argv", equalTo(List.of("true")));
    assertEquals(before, QuarkusTransaction.requiringNew().call(() -> LeaseExec.count()));
    release()
        .get(LEASES + "/" + lease + "/execs/" + first)
        .then()
        .statusCode(200)
        .body("key", equalTo("build.1"));
    release()
        .get(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(200)
        .body("findAll { it.key == 'build.1' }.size()", equalTo(1));

    // a key is the lease's own
    UUID second = running(0, "rel-rr-2");
    startedOk(second, "{\"argv\":[\"true\"],\"key\":\"build.1\"}");
    // a start the runner never answered is found again too
    Response late = start(lease, "{\"argv\":[\"true\"],\"key\":\"late_2\"}");
    late.then().statusCode(504);
    UUID lateId =
        QuarkusTransaction.requiringNew()
            .call(() -> LeaseExec.<LeaseExec>find("startKey", "late_2").firstResult().id);
    start(lease, "{\"argv\":[\"true\"],\"key\":\"late_2\"}")
        .then()
        .statusCode(200)
        .body("id", equalTo(lateId.toString()));

    // a malformed key is refused before anything is written
    long rows = QuarkusTransaction.requiringNew().call(() -> LeaseExec.count());
    for (String key : List.of("", "a b", "a/b", "x".repeat(129), "ü")) {
      start(lease, "{\"argv\":[\"true\"],\"key\":\"" + key + "\"}").then().statusCode(400);
    }
    assertEquals(rows, QuarkusTransaction.requiringNew().call(() -> LeaseExec.count()));
  }

  /** An ended command of {@code lease}, started with {@code key} (null: none), written directly. */
  private static UUID ended(UUID lease, String key, Instant at) {
    UUID id = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LeaseExec row = new LeaseExec();
              row.id = id;
              row.leaseId = lease;
              row.argv = "[\"true\"]";
              row.envKeys = "[]";
              row.startKey = key;
              row.state = LeaseExec.EXITED;
              row.exitCode = 0;
              row.createdAt = at;
              row.startedAt = at;
              row.endedAt = at;
              row.persist();
            });
    return id;
  }

  @Test
  void aListingWithAKeyAnswersOnlyTheCommandThatHoldsIt() {
    // qits-3545: a preparer's 1,742 commands no longer fit in one answer; a caller that looks for
    // one command asks for its key
    UUID lease = running(0, "rel-rr-1");
    Instant t0 = Instant.parse("2026-12-10T00:00:00Z");
    ended(lease, null, t0);
    UUID one = ended(lease, "step.1", t0.plusSeconds(1));
    ended(lease, "step.2", t0.plusSeconds(2));
    UUID elsewhere = running(0, "rel-rr-2");
    ended(elsewhere, "step.3", t0);

    release().get(LEASES + "/" + lease + "/execs").then().statusCode(200).body("", hasSize(3));
    release()
        .queryParam("key", "step.1")
        .get(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(200)
        .body("", hasSize(1))
        .body("[0].id", equalTo(one.toString()))
        .body("[0].key", equalTo("step.1"));
    operator()
        .queryParam("key", "step.1")
        .get(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(200)
        .body("", hasSize(1));
    // a key of another lease, or none at all: no command
    release()
        .queryParam("key", "step.3")
        .get(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(200)
        .body("", hasSize(0));
    release()
        .queryParam("key", "never")
        .get(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(200)
        .body("", hasSize(0));
    release().queryParam("key", "a b").get(LEASES + "/" + lease + "/execs").then().statusCode(400);
    other().queryParam("key", "step.1").get(LEASES + "/" + lease + "/execs").then().statusCode(404);
  }

  @Test
  void aLeaseRunsAtMostFourCommandsAndAPreparerOneForEachRequest() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    for (int i = 0; i < 4; i++) {
      startedOk(lease, "{\"argv\":[\"sleep\",\"9\"]}");
    }
    start(lease, "{\"argv\":[\"true\"]}").then().statusCode(409).body("code", equalTo("EXEC_LIMIT"));

    UUID preparer = preparerLease();
    startedOk(preparer, "{\"argv\":[\"git\",\"fetch\"],\"workKey\":\"rel-rr-1\",\"env\":{\"QITS_TOKEN\":\"t\"}}");
    start(preparer, "{\"argv\":[\"true\"],\"workKey\":\"rel-rr-1\"}")
        .then()
        .statusCode(409)
        .body("code", equalTo("EXEC_BUSY"));
    startedOk(preparer, "{\"argv\":[\"true\"]}");
    start(preparer, "{\"argv\":[\"true\"]}").then().statusCode(409).body("code", equalTo("EXEC_BUSY"));
    startedOk(preparer, "{\"argv\":[\"true\"],\"workKey\":\"rel-rr-2\"}");
    start(preparer, "{\"argv\":[\"true\"],\"workKey\":\"nope\"}").then().statusCode(400);
    startedOk(preparer, "{\"argv\":[\"true\"],\"workKey\":\"rel-rr-3\"}");
    start(preparer, "{\"argv\":[\"true\"],\"workKey\":\"rel-rr-4\"}")
        .then()
        .statusCode(409)
        .body("code", equalTo("EXEC_LIMIT"));
    LeaseExec secret =
        QuarkusTransaction.requiringNew()
            .call(() -> LeaseExec.<LeaseExec>find("workKey = ?1 and leaseId = ?2", "rel-rr-1", preparer).firstResult());
    assertTrue(secret.secretEnv);
  }

  @Test
  void readsRefreshFromTheRunnerAndAMissingCommandFails() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    UUID a = startedOk(lease, "{\"argv\":[\"a\"]}");
    UUID b = startedOk(lease, "{\"argv\":[\"b\"]}");
    CompletableFuture<Response> list =
        async(() -> release().get(LEASES + "/" + lease + "/execs"));
    Exec states = runner.await(Exec.class, e -> e.op() == ExecOp.STATES);
    assertEquals(List.of(a.toString(), b.toString()).stream().sorted().toList(), states.execIds().stream().sorted().toList());
    runner.send(
        new ExecResult(
            states.requestId(),
            DockerStatus.OK,
            null,
            null,
            null,
            false,
            List.of(new ExecReport(a.toString(), ExecState.EXITED, 137, true, null))));
    list.get()
        .then()
        .statusCode(200)
        .body("", hasSize(2))
        .body("find { it.id == '" + a + "' }.state", equalTo("EXITED"))
        .body("find { it.id == '" + a + "' }.exitCode", equalTo(137))
        .body("find { it.id == '" + a + "' }.oomKilled", equalTo(true))
        .body("find { it.id == '" + b + "' }.state", equalTo("FAILED"));
    // nothing runs: a read asks the runner nothing
    release().get(LEASES + "/" + lease + "/execs/" + a).then().statusCode(200).body("state", equalTo("EXITED"));
    release().get(LEASES + "/" + lease + "/execs/" + UUID.randomUUID()).then().statusCode(404).body("code", equalTo("NO_SUCH_EXEC"));
    release().get(LEASES + "/" + lease + "/execs/not-a-uuid").then().statusCode(404);
    UUID otherLease = running(0, "rel-rr-2");
    release().get(LEASES + "/" + otherLease + "/execs/" + a).then().statusCode(404);
  }

  @Test
  void aRunnerThatDoesNotAnswerTheStatesChangesNothing() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    UUID a = startedOk(lease, "{\"argv\":[\"a\"]}");
    CompletableFuture<Response> read = async(() -> release().get(LEASES + "/" + lease + "/execs/" + a));
    answer(runner.await(Exec.class, e -> e.op() == ExecOp.STATES), DockerStatus.FAILED, "docker died");
    read.get().then().statusCode(200).body("state", equalTo("RUNNING"));
  }

  @Test
  void aCommandOfALeaseThatStoppedRunningFails() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    UUID a = startedOk(lease, "{\"argv\":[\"a\"]}");
    QuarkusTransaction.requiringNew().run(() -> Lease.<Lease>findById(lease).state = LeaseState.EXITED);
    release()
        .get(LEASES + "/" + lease + "/execs")
        .then()
        .statusCode(200)
        .body("[0].state", equalTo("FAILED"))
        .body("[0].detail", containsString("EXITED"));
    release()
        .get(LEASES + "/" + lease + "/execs/" + a + "/log-page")
        .then()
        .statusCode(409)
        .body("code", equalTo("LEASE_NOT_RUNNING"));
  }

  @Test
  void anUnconfirmedStartFailsOnlyOnceItIsOld() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    UUID fresh = UUID.randomUUID();
    UUID old = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (UUID id : List.of(fresh, old)) {
                LeaseExec row = new LeaseExec();
                row.id = id;
                row.leaseId = lease;
                row.argv = "[\"a\"]";
                row.envKeys = "[]";
                row.secretEnv = false;
                row.state = LeaseExec.RUNNING;
                row.createdAt = id == old ? Instant.now().minusSeconds(600) : Instant.now();
                row.persist();
              }
            });
    release().get(LEASES + "/" + lease + "/execs").then().statusCode(200);
    assertEquals(LeaseExec.RUNNING, row(fresh).state);
    assertEquals(LeaseExec.FAILED, row(old).state);
  }

  @Test
  void aCancelReachesTheRunnerAndAnEndedCommandIsAnsweredAsItIs() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    UUID a = startedOk(lease, "{\"argv\":[\"a\"]}");
    other().post(LEASES + "/" + lease + "/execs/" + a + "/cancel").then().statusCode(403);
    CompletableFuture<Response> cancel =
        async(() -> release().post(LEASES + "/" + lease + "/execs/" + a + "/cancel"));
    Exec states = runner.await(Exec.class, e -> e.op() == ExecOp.STATES);
    runner.send(
        new ExecResult(
            states.requestId(), DockerStatus.OK, null, null, null, false,
            List.of(new ExecReport(a.toString(), ExecState.RUNNING, null, null, null))));
    Exec frame = runner.await(Exec.class, e -> e.op() == ExecOp.CANCEL);
    assertEquals(a.toString(), frame.execId());
    runner.send(
        new ExecResult(
            frame.requestId(), DockerStatus.OK, null, null, null, false,
            List.of(new ExecReport(a.toString(), ExecState.CANCELLED, 143, false, null))));
    cancel.get().then().statusCode(200).body("state", equalTo("CANCELLED")).body("endedAt", notNullValue());
    release().post(LEASES + "/" + lease + "/execs/" + a + "/cancel").then().statusCode(200).body("state", equalTo("CANCELLED"));

    UUID b = startedOk(lease, "{\"argv\":[\"b\"]}");
    runner.answeringExec(
        e -> e.op() == ExecOp.STATES
            ? new ExecResult(e.requestId(), DockerStatus.OK, null, null, null, false,
                List.of(new ExecReport(b.toString(), ExecState.RUNNING, null, null, null)))
            : e.op() == ExecOp.CANCEL
                ? new ExecResult(e.requestId(), DockerStatus.OK, null, null, null, false, List.of())
                : null);
    release().post(LEASES + "/" + lease + "/execs/" + b + "/cancel").then().statusCode(200).body("state", equalTo("RUNNING"));
    runner.answeringExec(
        e -> e.op() == ExecOp.STATES
            ? new ExecResult(e.requestId(), DockerStatus.OK, null, null, null, false,
                List.of(new ExecReport(b.toString(), ExecState.RUNNING, null, null, null)))
            : new ExecResult(e.requestId(), DockerStatus.NOT_FOUND, "gone", null, null, false, List.of()));
    release().post(LEASES + "/" + lease + "/execs/" + b + "/cancel").then().statusCode(404).body("code", equalTo("NO_SUCH_EXEC"));
    runner.answeringExec(null);
  }

  @Test
  void aLogPageCarriesWhetherTheCommandHadASecretAndAWithheldOneIsA409() throws Exception {
    connect();
    UUID preparer = preparerLease();
    UUID a = startedOk(preparer, "{\"argv\":[\"a\"],\"env\":{\"QITS_TOKEN\":\"t\"}}");
    CompletableFuture<Response> page =
        async(() -> operator().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page?cursor=5"));
    Exec frame = runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE);
    assertEquals(5L, frame.offset());
    assertEquals(Boolean.TRUE, frame.secretEnv());
    runner.send(new ExecResult(frame.requestId(), DockerStatus.OK, null, "line ***\n", 14L, true, List.of()));
    page.get()
        .then()
        .statusCode(200)
        .body("execId", equalTo(a.toString()))
        .body("text", equalTo("line ***\n"))
        .body("cursor", equalTo(14))
        .body("truncated", equalTo(true));

    CompletableFuture<Response> withheld =
        async(() -> release().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page"));
    Exec second = runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE && e.offset() == 0L);
    runner.send(new ExecResult(second.requestId(), DockerStatus.REFUSED, "the log is withheld", null, null, false, List.of()));
    withheld.get().then().statusCode(409).body("code", equalTo("EXEC_LOG_WITHHELD"));

    CompletableFuture<Response> refused =
        async(() -> release().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page?cursor=1"));
    Exec third = runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE && e.offset() == 1L);
    runner.send(new ExecResult(third.requestId(), DockerStatus.REFUSED, "other", null, null, false, List.of()));
    refused.get().then().statusCode(409).body("code", equalTo("EXEC_REFUSED"));

    CompletableFuture<Response> empty =
        async(() -> release().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page?cursor=2"));
    Exec fourth = runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE && e.offset() == 2L);
    runner.send(new ExecResult(fourth.requestId(), DockerStatus.OK, null, "", null, false, List.of()));
    empty.get().then().statusCode(200).body("cursor", equalTo(2)).body("truncated", equalTo(false));

    release().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page?cursor=-1").then().statusCode(400);
    release().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page?cursor=x").then().statusCode(400);
    other().get(LEASES + "/" + preparer + "/execs/" + a + "/log-page").then().statusCode(404);
    other().get(LEASES + "/" + preparer + "/execs").then().statusCode(404);
    release().get(LEASES + "/" + UUID.randomUUID() + "/execs").then().statusCode(404);
  }

  // --- resize ------------------------------------------------------------------------------------

  @Test
  void aShrinkAppliesAtOnceAndAGrowthWaitsRunningUntilThereIsRoom() throws Exception {
    offer(target, 4000);
    connect();
    UUID big = running(2400, "rel-rr-1");
    // qits-3950: a 0 MB lease holds its 128m idle limit, so 1472 are free.
    UUID small = running(0, "rel-rr-2");
    operator().get("/system/api/targets/" + target).then().body("releaseMemory.used", equalTo(2528));
    resize(small, 2000)
        .then()
        .statusCode(200)
        .body("state", equalTo("RUNNING"))
        .body("releaseMemory", equalTo(0))
        .body("releaseMemoryRequested", equalTo(2000));
    await(
        () -> String.valueOf(TargetRows.reload(small).detail).startsWith("waits to grow to 2000 MB"),
        "the growth waits for the 1872 MB it lacks");
    resize(small, 2100).then().statusCode(200).body("releaseMemoryRequested", equalTo(2100));
    resize(small, 2000).then().statusCode(200).body("releaseMemoryRequested", equalTo(2000));
    resize(big, 1500).then().statusCode(200).body("releaseMemory", equalTo(1500)).body("releaseMemoryRequested", nullValue());
    await(() -> Integer.valueOf(2000).equals(TargetRows.reload(small).releaseMemory), "the growth is granted");
    Lease grown = TargetRows.reload(small);
    assertNull(grown.releaseMemoryRequested);
    assertNull(grown.detail);
    Estate estate =
        runner.await(
            Estate.class,
            e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(small.toString()) && "2000m".equals(l.memory())));
    assertEquals(
        "1500m",
        estate.leases().stream().filter(l -> l.leaseId().equals(big.toString())).findFirst().orElseThrow().memory());
    operator()
        .get("/system/api/targets/" + target)
        .then()
        .statusCode(200)
        .body("releaseMemory.total", equalTo(4000))
        .body("releaseMemory.used", equalTo(3500));
  }

  @Test
  void aShrinkDropsAWaitingGrowthAndAZeroLeaseGetsTheIdleLimit() throws Exception {
    offer(target, 4000);
    connect();
    running(2000, "rel-rr-1");
    UUID small = running(1500, "rel-rr-2");
    resize(small, 2600).then().statusCode(200).body("releaseMemoryRequested", equalTo(2600));
    await(() -> String.valueOf(TargetRows.reload(small).detail).startsWith("waits to grow"), "the growth waits");
    // 0 MB holds its 128m idle limit: less than the 1500 it holds, so at once.
    resize(small, 0).then().statusCode(200).body("releaseMemory", equalTo(0)).body("releaseMemoryRequested", nullValue());
    assertNull(TargetRows.reload(small).detail);
    runner.await(
        Estate.class,
        e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(small.toString()) && "128m".equals(l.memory())));
  }

  @Test
  void aResizeToZeroThatRaisesTheLimitWaitsForRoom() throws Exception {
    // qits-3950: 50 MB resized to 0 runs under the 128m idle limit, so it grows by 78 MB.
    offer(target, 1000);
    connect();
    running(900, "rel-rr-1");
    UUID tiny = running(50, "rel-rr-2");
    resize(tiny, 0)
        .then()
        .statusCode(200)
        .body("releaseMemory", equalTo(50))
        .body("releaseMemoryRequested", equalTo(0));
    await(
        () -> String.valueOf(TargetRows.reload(tiny).detail).startsWith("waits to grow to 128 MB"),
        "the growth waits");
    resize(tiny, 20).then().statusCode(200).body("releaseMemory", equalTo(20)).body("releaseMemoryRequested", nullValue());
  }

  @Test
  void aQueuedLeaseIsSimplyAskedForTheNewSize() {
    UUID queued = UUID.randomUUID();
    TargetRows.lease(queued, SlotType.RELEASE, "qits-release", "q-1", LeaseState.QUEUED, null);
    offer(target, 0);
    resize(queued, 300).then().statusCode(200).body("state", equalTo("QUEUED")).body("releaseMemory", equalTo(300));
    assertTrue(TargetRows.reload(queued).spec.contains("300m"), TargetRows.reload(queued).spec);
  }

  @Test
  void growthsAreGrantedOldestFirstAndASmallOneNeverPassesABigOne() throws Exception {
    // qits-3950: the workstation's 10000 MB, a 6000 MB command running.
    offer(target, 10000);
    connect();
    UUID running = running(6000, "rel-rr-1");
    UUID big = running(0, "rel-rr-2");
    UUID small = running(0, "rel-rr-3");
    resize(big, 6000).then().statusCode(200).body("releaseMemoryRequested", equalTo(6000));
    await(() -> String.valueOf(TargetRows.reload(big).detail).startsWith("waits to grow"), "the big one waits");
    Thread.sleep(5);
    resize(small, 1000).then().statusCode(200).body("releaseMemoryRequested", equalTo(1000));
    allocation.pass();
    // 3744 MB are free, enough for the small one, but they go to the big one asked first.
    await(
        () ->
            String.valueOf(TargetRows.reload(small).detail)
                .equals(
                    "waits to grow to 1000 MB of release memory: target lab has 3744 of 10000 MB of"
                        + " release memory free, but 5872 MB of it go first to what was asked"
                        + " before; this waits for 872"),
        "the small one waits behind the big one");
    assertEquals(0, TargetRows.reload(small).releaseMemory);
    // The running command ends: its memory goes back, and both are granted, oldest first.
    resize(running, 0).then().statusCode(200);
    await(() -> Integer.valueOf(6000).equals(TargetRows.reload(big).releaseMemory), "the big one grows");
    await(() -> Integer.valueOf(1000).equals(TargetRows.reload(small).releaseMemory), "then the small one");
    operator().get("/system/api/targets/" + target).then().body("releaseMemory.used", equalTo(128 + 6000 + 1000));
  }

  /** A held work volume of {@code workKey} on the target, held at {@code at}: a run's start. */
  private void volume(String workKey, Instant at) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.system.targets.entity.WorkVolume volume =
                  new eu.wohlben.qits.system.targets.entity.WorkVolume();
              volume.ownerApp = "qits-release";
              volume.workKey = workKey;
              volume.targetId = target;
              volume.volumeName = "qits-work-" + workKey;
              volume.createdAt = at;
              volume.persist();
            });
  }

  @Test
  void aRequestThatStartedFirstKeepsItsTurnBetweenItsSteps() throws Exception {
    // qits-3950: 10000 MB, two requests started in order, each running 6000 MB steps. When 1's step
    // ends, the memory its next step needs stays its own: 2 waits until 1 runs nothing more.
    offer(target, 10000);
    connect();
    Instant now = Instant.now();
    volume("rel-rr-1", now.minusSeconds(60));
    volume("rel-rr-2", now.minusSeconds(30));
    UUID one = running(0, "rel-rr-1");
    UUID two = running(0, "rel-rr-2");
    resize(one, 6000).then().statusCode(200);
    await(() -> Integer.valueOf(6000).equals(TargetRows.reload(one).releaseMemory), "1 grows");
    resize(two, 6000).then().statusCode(200);
    allocation.pass();
    assertEquals(0, TargetRows.reload(two).releaseMemory);
    assertEquals(
        6000,
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    eu.wohlben.qits.system.targets.entity.WorkVolume.<eu.wohlben.qits.system.targets
                                .entity.WorkVolume>
                            findById(
                                new eu.wohlben.qits.system.targets.entity.WorkVolume.Key(
                                    "qits-release", "rel-rr-1"))
                        .peakReleaseMemory));
    // 1's step ends; its next is not asked yet. 2 still waits: 1 keeps 6000 less its idle 128.
    UUID command = commandEnded(one, "rel-rr-1", Instant.now());
    resize(one, 0).then().statusCode(200);
    allocation.pass();
    allocation.pass();
    assertEquals(0, TargetRows.reload(two).releaseMemory, "2 took the memory 1's next step needs");
    // 1 runs nothing more: its container ends, and 2 grows.
    QuarkusTransaction.requiringNew()
        .run(() -> Lease.<Lease>findById(one).state = LeaseState.ENDED);
    allocation.pass();
    await(() -> Integer.valueOf(6000).equals(TargetRows.reload(two).releaseMemory), "then 2 grows");
    assertTrue(row(command).endedAt != null);
  }

  /** A command of {@code lease} for {@code workKey} that ended at {@code endedAt}. */
  private static UUID commandEnded(UUID lease, String workKey, Instant endedAt) {
    UUID id = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LeaseExec exec = new LeaseExec();
              exec.id = id;
              exec.leaseId = lease;
              exec.workKey = workKey;
              exec.argv = "[\"true\"]";
              exec.envKeys = "[]";
              exec.state = LeaseExec.EXITED;
              exec.exitCode = 0;
              exec.createdAt = endedAt.minusSeconds(30);
              exec.startedAt = endedAt.minusSeconds(30);
              exec.endedAt = endedAt;
              exec.persist();
            });
    return id;
  }

  @Test
  void aRunThatRunsNothingKeepsNothingAndTheOldestThatRunsAlwaysRuns() throws Exception {
    // qits-3977, qits-laptop 2026-12-16 10:28: 13000 MB, five requests' containers idle at 128 MB
    // each after steps of up to 5248 MB. Their earlier runs ran no command for minutes (a gate, an
    // approval, a rejection), yet kept 22792 MB, more than the node offers, and a 5248 MB step of a
    // later run waited with 11488 MB free. A run that runs nothing keeps nothing.
    offer(target, 13000);
    connect();
    Instant now = Instant.now();
    int[] peaks = {5248, 5248, 4500, 4000, 3796};
    UUID[] containers = new UUID[peaks.length];
    for (int i = 0; i < peaks.length; i++) {
      String key = "rel-rr-" + (i + 1);
      volume(key, now.minusSeconds(600 - i * 10L));
      containers[i] = running(0, key);
      int peak = peaks[i];
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  eu.wohlben.qits.system.targets.entity.WorkVolume.update(
                      "peakReleaseMemory = ?1 where workKey = ?2", peak, key));
      // their last commands ended minutes ago: none proceeds now
      commandEnded(containers[i], key, now.minusSeconds(300));
    }
    UUID later = running(0, "rel-rr-6");
    volume("rel-rr-6", now.minusSeconds(10));
    resize(later, 5248).then().statusCode(200);
    allocation.pass();
    await(
        () -> Integer.valueOf(5248).equals(TargetRows.reload(later).releaseMemory),
        "the later run's step runs in the free memory");
    // The capacity answer reads the same: 13000 less 6 × 128 idle less 5248 is free for more.
    operator()
        .get("/system/api/targets/capacity?slotType=RELEASE")
        .then()
        .statusCode(200)
        .body("targets[0].grantable", equalTo(13000 - 6 * 128 - 5120));
    // Run 1 proceeds again (a command just ended): it keeps its next step, never above the offer,
    // and the capacity answer holds that back too.
    commandEnded(containers[0], "rel-rr-1", Instant.now());
    allocation.pass();
    operator()
        .get("/system/api/targets/capacity?slotType=RELEASE")
        .then()
        .statusCode(200)
        .body("targets[0].grantable", equalTo(13000 - 6 * 128 - 5120 - (5248 - 128)));
  }

  @Test
  void onTheLaptopACheckoutRunsBesideASixGigabyteStepAndFourteenNeverFit() throws Exception {
    // qits-3950: qits-laptop's 13000 MB, its preparer and a request's container idle.
    offer(target, 13000);
    connect();
    UUID preparer = preparerLease();
    UUID container = running(0, "rel-rr-1");
    UUID other = running(0, "rel-rr-2");
    resize(container, 6000).then().statusCode(200);
    resize(preparer, 1000).then().statusCode(200);
    await(
        () ->
            Integer.valueOf(6000).equals(TargetRows.reload(container).releaseMemory)
                && Integer.valueOf(1000).equals(TargetRows.reload(preparer).releaseMemory),
        "the 6000 MB step and the checkout run together");
    resize(other, 14000)
        .then()
        .statusCode(409)
        .body("code", equalTo("RELEASE_MEMORY_NEVER_FITS"))
        .body("message", equalTo(
            "target lab offers 13000 MB of release memory, less than the 14000 MB asked beside the"
                + " 128 MB its idle preparer holds: it never runs there; raise the target's release"
                + " memory"));
    Lease refused = TargetRows.reload(other);
    assertEquals(0, refused.releaseMemory);
    assertNull(refused.releaseMemoryRequested, "a refused growth waits for nothing");
    operator().get("/system/api/targets/" + target).then().body("releaseMemory.used", equalTo(7128));
  }

  @Test
  void aResizeIsRefusedWhereItMeansNothing() {
    UUID lease = running(0, "rel-rr-1");
    resize(lease, -1).then().statusCode(400);
    release().contentType("application/json").body("{}").put(LEASES + "/" + lease + "/memory").then().statusCode(400);
    other().contentType("application/json").body("{\"memoryMb\":1}").put(LEASES + "/" + lease + "/memory").then().statusCode(403);
    resize(UUID.randomUUID(), 1).then().statusCode(404);
    UUID ci = UUID.randomUUID();
    TargetRows.lease(ci, SlotType.CI, "qits-release", "ci-1", LeaseState.RUNNING, target);
    resize(ci, 1).then().statusCode(409).body("code", equalTo("NOT_A_RELEASE_LEASE"));
    UUID exited = UUID.randomUUID();
    TargetRows.lease(exited, SlotType.RELEASE, "qits-release", "x-1", LeaseState.EXITED, target);
    resize(exited, 1).then().statusCode(409).body("code", equalTo("LEASE_NOT_RUNNING"));
    UUID preparer = preparerLease();
    // qits-3950: a preparer is resized like a request container; only its spec is the door's.
    resize(preparer, 1).then().statusCode(200).body("releaseMemory", equalTo(1));
    release()
        .contentType("application/json")
        .body("{\"spec\":{\"image\":\"" + IMAGE + "\"}}")
        .put(LEASES + "/" + preparer + "/spec")
        .then()
        .statusCode(409)
        .body("code", equalTo("LEASE_IS_PREPARER"));
  }

  @Test
  void theRunnersAppliedLimitIsRecorded() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    runner.inventory(
        List.of(new LeaseReport(lease.toString(), eu.wohlben.qits.systemrunner.protocol.LeaseState.RUNNING,
            null, null, null, null, null, null, null, List.of(), false, 1024L * 1024 * 1024)),
        List.of());
    await(() -> Long.valueOf(GIB).equals(TargetRows.reload(lease).memoryLimitBytes), "the limit is recorded");
    release().get(LEASES + "/" + lease).then().statusCode(200).body("memoryLimitBytes", equalTo((int) GIB));
  }

  private static Response resize(UUID lease, int mb) {
    return release()
        .contentType("application/json")
        .body("{\"memoryMb\":" + mb + "}")
        .put(LEASES + "/" + lease + "/memory");
  }

  // --- the preparer ------------------------------------------------------------------------------

  private static Response putPreparer(String image) {
    return release()
        .contentType("application/json")
        .body("{\"spec\":{\"image\":\"" + image + "\",\"user\":\"1001\",\"env\":{\"QITS_TOKEN\":\"s\"},"
            + "\"limits\":{\"memory\":\"64g\"}}}")
        .put(PREPARER);
  }

  @Test
  void onePreparerStandsOnEachTargetThatOffersReleaseMemory() throws Exception {
    UUID none = UUID.randomUUID();
    TargetRows.target(none, "none", 4, null, false);
    putPreparer(IMAGE)
        .then()
        .statusCode(200)
        .body("ownerApp", equalTo("qits-release"))
        .body("spec.limits.memory", equalTo("128m"))
        .body("spec.env.QITS_TOKEN", equalTo("<redacted>"))
        .body("leases", hasSize(1))
        .body("leases[0].role", equalTo("PREPARER"))
        .body("leases[0].ownerRef", equalTo("preparer-" + target))
        .body("leases[0].releaseMemory", equalTo(0));
    connect();
    UUID lease = UUID.fromString(release().get(PREPARER).path("leases[0].id"));
    // qits-3950: the preparer has no standing budget. Idle, it holds its 128m limit, so even a
    // target that offers 1000 MB takes it.
    allocation.pass();
    await(() -> TargetRows.reload(lease).state == LeaseState.GRANTED, "the preparer is granted");
    operator().get("/system/api/targets/" + target).then().body("releaseMemory.used", equalTo(128));
    Estate estate =
        runner.await(Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(lease.toString())));
    var entry = estate.leases().stream().filter(l -> l.leaseId().equals(lease.toString())).findFirst().orElseThrow();
    assertEquals("PREPARER", entry.role());
    assertEquals("128m", entry.memory());
    // It grows for a command and shrinks after, as a request's container does.
    resize(lease, 900).then().statusCode(200);
    await(() -> Integer.valueOf(900).equals(TargetRows.reload(lease).releaseMemory), "the preparer grows");
    runner.await(
        Estate.class,
        e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(lease.toString()) && "900m".equals(l.memory())));
    operator().get("/system/api/targets/" + target).then().body("releaseMemory.used", equalTo(900));
    resize(lease, 0).then().statusCode(200).body("releaseMemory", equalTo(0));
    operator().get("/system/api/targets/" + target).then().body("releaseMemory.used", equalTo(128));
    // A command larger than the whole budget never runs there: refused, not queued.
    resize(lease, 1500)
        .then()
        .statusCode(409)
        .body("code", equalTo("RELEASE_MEMORY_NEVER_FITS"))
        .body(
            "message",
            equalTo(
                "target lab offers 1000 MB of release memory, less than the 1500 MB asked: it never"
                    + " runs there; raise the target's release memory"));
    assertNull(TargetRows.reload(lease).releaseMemoryRequested);
    assertEquals(0, preparers.reconcile().make().size());
    given().header("Authorization", ContractBearers.bearer("an-agent", "qits:agent")).get(PREPARER).then().statusCode(200);

    // a new spec replaces it: ended now, made again once it ENDED
    putPreparer(IMAGE.replace("2026.1", "2026.2")).then().statusCode(200);
    assertEquals(LeaseState.ENDING, TargetRows.reload(lease).state);
    QuarkusTransaction.requiringNew().run(() -> Lease.<Lease>findById(lease).state = LeaseState.ENDED);
    assertEquals(1, preparers.reconcile().make().size());

    // one that EXITED is ended and made again
    UUID second = UUID.fromString(release().get(PREPARER).path("leases[0].id"));
    QuarkusTransaction.requiringNew().run(() -> Lease.<Lease>findById(second).state = LeaseState.EXITED);
    assertEquals(1, preparers.reconcile().end().size());

    // a target that stops offering loses it; no spec, no preparers
    offer(target, 0);
    release().delete(PREPARER).then().statusCode(200).body("ownerApp", nullValue());
    release().delete(PREPARER).then().statusCode(200);
    assertTrue(preparers.reconcile().end().isEmpty());
  }

  @Test
  void thePreparerIsItsOwnersAndAnAbandonSparesIt() throws Exception {
    other().contentType("application/json").body("{\"spec\":{\"image\":\"" + IMAGE + "\"}}").put(PREPARER).then().statusCode(403);
    release().contentType("application/json").body("{}").put(PREPARER).then().statusCode(400);
    release().contentType("application/json").put(PREPARER).then().statusCode(400);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ReleasePreparer row = new ReleasePreparer();
              row.ownerApp = "someone-else";
              row.spec = "{}";
              row.specHash = "h";
              row.updatedAt = Instant.now();
              row.persist();
            });
    putPreparer(IMAGE).then().statusCode(403).body("code", equalTo("NOT_YOUR_LEASE"));
    release().delete(PREPARER).then().statusCode(403);
    QuarkusTransaction.requiringNew().run(() -> ReleasePreparer.deleteAll());
    UUID preparer = preparerLease();
    // a target gone past the absent deadline fails its RUNNING RELEASE leases, but not a preparer
    UUID step = running(0, "rel-rr-1");
    List<UUID> settled = leases.onTargets().stream().map(Leases.OnTarget::id).toList();
    assertTrue(settled.contains(step), settled.toString());
    assertFalse(settled.contains(preparer), settled.toString());
  }

  @Test
  void execExitedPushSettlesCommandImmediatelyWithoutPolling() throws Exception {
    connect();
    UUID lease = running(0, "rel-rr-1");
    CompletableFuture<Response> started = async(() -> start(lease, "{\"argv\":[\"true\"]}"));
    Exec frame = runner.await(Exec.class, e -> e.op() == ExecOp.START);
    runner.send(
        new ExecResult(
            frame.requestId(),
            DockerStatus.OK,
            null,
            "",
            null,
            false,
            List.of(new ExecReport(frame.execId(), ExecState.RUNNING, null, null, null))));
    String execId = started.get().then().statusCode(201).extract().path("id");

    runner.send(
        new ExecExited(
            lease.toString(),
            new ExecReport(execId, ExecState.EXITED, 0, false, null)));

    await(
        () -> {
          LeaseExec row =
              QuarkusTransaction.requiringNew()
                  .call(() -> LeaseExec.findById(UUID.fromString(execId)));
          return row != null && LeaseExec.EXITED.equals(row.state) && Integer.valueOf(0).equals(row.exitCode);
        },
        "exec settled by runner push");
    // Reading the settled command serves directly from DB without needing a STATES frame.
    release()
        .get(LEASES + "/" + lease + "/execs/" + execId)
        .then()
        .statusCode(200)
        .body("state", equalTo("EXITED"))
        .body("exitCode", equalTo(0));
  }

  /**
   * qits-3969: a command that ran two seconds and exited answers its log after its exit code was
   * read, in a preparer and in a request's lease alike; a runner that holds no log for it is a 409
   * that says why, never a 404 for a command this service just reported.
   */
  @Test
  void anEndedCommandAnswersItsLogAfterItsExitCodeAndIsNeverA404() throws Exception {
    connect();
    for (UUID lease : List.of(preparerLease(), running(0, "rel-rr-1"))) {
      UUID exec = startedOk(lease, "{\"argv\":[\"sh\",\"-c\",\"sleep 2; echo two; exit 2\"]}");
      Thread.sleep(2_000);
      runner.send(
          new ExecExited(
              lease.toString(), new ExecReport(exec.toString(), ExecState.EXITED, 2, false, null)));
      await(() -> LeaseExec.EXITED.equals(row(exec).state), "the exit settles");
      release()
          .get(LEASES + "/" + lease + "/execs/" + exec)
          .then()
          .statusCode(200)
          .body("state", equalTo("EXITED"))
          .body("exitCode", equalTo(2));

      CompletableFuture<Response> page =
          async(() -> release().get(LEASES + "/" + lease + "/execs/" + exec + "/log-page"));
      Exec read = runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE && exec.toString().equals(e.execId()));
      runner.send(new ExecResult(read.requestId(), DockerStatus.OK, null, "two\n", 4L, false, List.of()));
      page.get().then().statusCode(200).body("text", equalTo("two\n")).body("cursor", equalTo(4));

      CompletableFuture<Response> gone =
          async(() -> release().get(LEASES + "/" + lease + "/execs/" + exec + "/log-page?cursor=4"));
      Exec second =
          runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE && e.offset() == 4L && exec.toString().equals(e.execId()));
      runner.send(
          new ExecResult(
              second.requestId(), DockerStatus.NOT_FOUND, "no exec " + exec + " in lease " + lease,
              null, null, false, List.of()));
      gone.get()
          .then()
          .statusCode(409)
          .body("code", equalTo("EXEC_LOG_GONE"))
          .body("message", containsString("exit code 2"));

      CompletableFuture<Response> notNow =
          async(() -> release().get(LEASES + "/" + lease + "/execs/" + exec + "/log-page?cursor=5"));
      Exec third =
          runner.await(Exec.class, e -> e.op() == ExecOp.LOG_PAGE && e.offset() == 5L && exec.toString().equals(e.execId()));
      runner.send(
          new ExecResult(
              third.requestId(), DockerStatus.NOT_FOUND,
              "no running RELEASE lease " + lease + " on this target", null, null, false, List.of()));
      notNow.get().then().statusCode(409).body("code", equalTo("TARGET_UNAVAILABLE"));

      release()
          .get(LEASES + "/" + lease + "/execs/" + UUID.randomUUID() + "/log-page")
          .then()
          .statusCode(404)
          .body("code", equalTo("NO_SUCH_EXEC"));
    }
  }
}
