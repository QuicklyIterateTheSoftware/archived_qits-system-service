package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.control.LeaseSpecs;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-3510 through the APIs: a RELEASE request's lease that sees its git store read-only ({@code
 * spec.mountPolicy: GIT_READ_ONLY}) and a command whose secrets reach it as files ({@code
 * secretFiles}) — relayed to a runner that reports {@code releaseIsolation}, and never sent to one
 * that does not: refused 409 where the door knows the target, held QUEUED where the pass does.
 */
@QuarkusTest
class ReleaseIsolationTest {

  private static final String LEASES = "/system/api/leases";
  private static final String VOLUMES = "/system/api/work-volumes";
  private static final String TARGETS = "/system/api/targets";
  private static final String IMAGE = ReleaseLeasesTest.RELEASE_IMAGE;
  private static final long GIB = 1024L * 1024 * 1024;

  @Inject TargetAllocation allocation;

  @Inject ContractBearers bearers;

  @TestHTTPResource("/")
  URI base;

  private FakeTargetRunner runner;

  private UUID target;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, "client-lab", false);
    TargetRows.memory(target, 16 * GIB, null);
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

  /** Target {@code lab}'s runner connected, reporting {@code releaseIsolation} or not. */
  private void connect(boolean releaseIsolation) throws InterruptedException {
    if (runner != null) {
      runner.close();
    }
    runner = FakeTargetRunner.dial(base, "Bearer runner-lab");
    runner.hello(SystemRunnerBinary.VERSION, 4, "qits-system-runner-dot-claude-lab", releaseIsolation);
    runner.await(Ack.class);
    runner.await(Estate.class);
  }

  private static RequestSpecification release() {
    return given().header("Authorization", ContractBearers.bearer("dev-qits-release", "qits:system"));
  }

  private static RequestSpecification admin() {
    return given().header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"));
  }

  private void offer(int mb) {
    admin()
        .contentType("application/json")
        .body("{\"releaseMemory\":" + mb + "}")
        .patch(TARGETS + "/" + target)
        .then()
        .statusCode(200);
  }

  private static void hold(String workKey) {
    release().put(VOLUMES + "/" + workKey).then().statusCode(201);
  }

  private static String spec(String mountPolicy) {
    return "{\"image\":\""
        + IMAGE
        + "\",\"user\":\"1001\",\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"}"
        + (mountPolicy == null ? "" : ",\"mountPolicy\":" + mountPolicy)
        + "}";
  }

  private static Response create(String ownerRef, String workKey, String mountPolicy) {
    return release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"RELEASE\",\"ownerRef\":\""
                + ownerRef
                + "\",\"workKey\":\""
                + workKey
                + "\",\"releaseMemory\":1000,\"spec\":"
                + spec(mountPolicy)
                + "}")
        .post(LEASES);
  }

  private static UUID id(Response created) {
    return UUID.fromString(created.then().statusCode(201).extract().path("id"));
  }

  private static LeaseEntry entryOf(Estate estate, UUID lease) {
    return estate.leases().stream()
        .filter(l -> l.leaseId().equals(lease.toString()))
        .findFirst()
        .orElse(null);
  }

  /** Each lease's raw {@code spec} from the next raw estate that lists all of them. */
  @SuppressWarnings("unchecked")
  private Map<String, Map<String, Object>> rawSpecsOf(UUID... leases) throws InterruptedException {
    List<String> wanted = java.util.Arrays.stream(leases).map(UUID::toString).toList();
    Map<String, Object> estate =
        runner.awaitRawEstate(
            e ->
                e.get("leases") instanceof List<?> listed
                    && listed.stream()
                        .map(l -> ((Map<?, ?>) l).get("leaseId"))
                        .toList()
                        .containsAll(wanted));
    Map<String, Map<String, Object>> specs = new java.util.HashMap<>();
    for (Map<String, Object> entry : (List<Map<String, Object>>) estate.get("leases")) {
      if (wanted.contains(entry.get("leaseId"))) {
        specs.put((String) entry.get("leaseId"), (Map<String, Object>) entry.get("spec"));
      }
    }
    return specs;
  }

  // --- the lease's mount policy -----------------------------------------------------------------

  @Test
  void aReleaseRequestLeaseWithAReadOnlyGitStoreIsShownHashedAndRelayedToItsRunner()
      throws Exception {
    connect(true);
    offer(8000);
    hold("rel-rr-1");
    UUID isolated =
        id(
            create("rr-1-build", "rel-rr-1", "\"GIT_READ_ONLY\"")
                .then()
                .body("spec.mountPolicy", equalTo("GIT_READ_ONLY"))
                .body("spec.env.QITS_TOKEN", equalTo(LeaseSpecs.REDACTED))
                .extract()
                .response());
    UUID plain = id(create("rr-1-test", "rel-rr-1", null).then().extract().response());
    release().get(LEASES + "/" + plain).then().body("spec.mountPolicy", nullValue());

    Lease row = TargetRows.reload(isolated);
    assertEquals(LeaseSpecs.hash(LeaseSpecs.parse(row.spec)), row.specHash);
    assertEquals("GIT_READ_ONLY", LeaseSpecs.parse(row.spec).get("mountPolicy").asText());
    assertFalse(TargetRows.reload(plain).spec.contains("mountPolicy"));

    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(isolated).state);
    Map<String, Map<String, Object>> raw = rawSpecsOf(isolated, plain);
    assertEquals("GIT_READ_ONLY", raw.get(isolated.toString()).get("mountPolicy"));
    assertFalse(
        raw.get(plain.toString()).containsKey("mountPolicy"), "absent on the wire without one");
    Estate sent = runner.await(Estate.class, e -> entryOf(e, isolated) != null);
    assertEquals(MountPolicy.GIT_READ_ONLY, entryOf(sent, isolated).spec().mountPolicy());
    assertEquals(row.specHash, entryOf(sent, isolated).specHash());
  }

  @Test
  void aSpecWithoutAMountPolicyHashesAsItAlwaysDidAndANullOneIsNone() {
    UUID none = id(create("rr-2-a", "rel-rr-2", null));
    UUID nulled = id(create("rr-2-b", "rel-rr-2", "null"));
    Lease a = TargetRows.reload(none);
    Lease b = TargetRows.reload(nulled);
    assertEquals(a.spec, b.spec);
    assertEquals(a.specHash, b.specHash);
  }

  @Test
  void aMountPolicyIsRefusedWithAClearCodeWhereItIsNotAllowed() {
    create("rr-3-build", "rel-rr-3", "\"READ_ONLY_EVERYTHING\"")
        .then()
        .statusCode(400)
        .body("message", containsString("GIT_READ_ONLY"));
    create("rr-3-build", "rel-rr-3", "true").then().statusCode(400);
    release()
        .contentType("application/json")
        .body("{\"spec\":" + spec("\"GIT_READ_ONLY\"") + "}")
        .put("/system/api/release-preparer")
        .then()
        .statusCode(400)
        .body("code", equalTo("MOUNT_POLICY_NOT_ALLOWED"));
  }

  @Test
  void aLeaseWhoseKnownTargetCannotHonourItsMountPolicyIsRefused409() throws Exception {
    connect(false);
    offer(8000);
    hold("rel-rr-4");
    create("rr-4-build", "rel-rr-4", "\"GIT_READ_ONLY\"")
        .then()
        .statusCode(409)
        .body("code", equalTo("RELEASE_ISOLATION_UNSUPPORTED"))
        .body("message", containsString("lab"));
    id(create("rr-4-build", "rel-rr-4", null));
  }

  @Test
  void aLeaseWhoseTargetIsNotKnownYetWaitsQueuedUntilItsRunnerReportsReleaseIsolation()
      throws Exception {
    connect(false);
    offer(8000);
    UUID lease = id(create("rr-5-build", "rel-rr-5", "\"GIT_READ_ONLY\""));

    allocation.pass();
    Lease held = TargetRows.reload(lease);
    assertEquals(LeaseState.QUEUED, held.state);
    assertNotNull(held.detail);
    assertTrue(held.detail.contains("releaseIsolation"), held.detail);
    assertTrue(
        runner.seen(Estate.class).stream().allMatch(e -> entryOf(e, lease) == null),
        "never sent to a runner that would ignore it");

    connect(true);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(lease).state);
    assertEquals("GIT_READ_ONLY", rawSpecsOf(lease).get(lease.toString()).get("mountPolicy"));
  }

  @Test
  void aLeaseWhoseWorkVolumeIsOnATargetWithoutReleaseIsolationWaitsQueued() throws Exception {
    connect(false);
    offer(8000);
    UUID lease = id(create("rr-6-build", "rel-rr-6", "\"GIT_READ_ONLY\""));
    TargetRows.workVolume("qits-release", "rel-rr-6", target);

    allocation.pass();
    Lease held = TargetRows.reload(lease);
    assertEquals(LeaseState.QUEUED, held.state);
    assertTrue(held.detail.contains("target lab"), held.detail);
  }

  // --- the command's secrets as files -----------------------------------------------------------

  private UUID running() {
    UUID id = UUID.randomUUID();
    TargetRows.lease(id, SlotType.RELEASE, "qits-release", "rr-7-" + id, LeaseState.RUNNING, target);
    QuarkusTransaction.requiringNew()
        .run(() -> Lease.<Lease>findById(id).workKey = "rel-rr-7");
    return id;
  }

  private static Response start(UUID lease, String body) {
    return release().contentType("application/json").body(body).post(LEASES + "/" + lease + "/execs");
  }

  @Test
  void aCommandWithSecretFilesIsRelayedToARunnerThatReportsReleaseIsolation() throws Exception {
    connect(true);
    UUID lease = running();
    for (boolean files : new boolean[] {true, false}) {
      CompletableFuture<Response> call =
          CompletableFuture.supplyAsync(
              () ->
                  start(
                      lease,
                      "{\"script\":\"./release.sh\",\"env\":{\"QITS_TOKEN\":\"qits_tok_step\"}"
                          + (files ? ",\"secretFiles\":true" : "")
                          + "}"));
      Exec frame =
          runner.await(
              Exec.class, e -> e.op() == ExecOp.START && e.secretFiles() == files);
      runner.send(
          new ExecResult(frame.requestId(), DockerStatus.OK, null, null, null, false, List.of()));
      call.get().then().statusCode(201).body("state", equalTo("RUNNING"));
      assertEquals("qits_tok_step", frame.env().get("QITS_TOKEN"));
    }
  }

  @Test
  void aCommandWithSecretFilesIsRefused409ByARunnerWithoutReleaseIsolationAndNeverSent()
      throws Exception {
    connect(false);
    UUID lease = running();
    start(lease, "{\"argv\":[\"true\"],\"secretFiles\":true}")
        .then()
        .statusCode(409)
        .body("code", equalTo("RELEASE_ISOLATION_UNSUPPORTED"));
    assertTrue(runner.seen(Exec.class).isEmpty(), "no exec frame reached the runner");
    assertEquals(
        0L,
        (long)
            QuarkusTransaction.requiringNew().call(() -> LeaseExec.count("leaseId", lease)));
  }
}
