package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.WorkVolumes;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.ReleaseRequestPeak;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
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
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The RELEASE slot type through the APIs (qits-3371): release memory by the MB, a volume held with
 * no lease for a release request's whole life, and checkout steps that take no release memory.
 */
@QuarkusTest
class ReleaseLeasesTest {

  private static final String LEASES = "/system/api/leases";
  private static final String VOLUMES = "/system/api/work-volumes";
  private static final String TARGETS = "/system/api/targets";

  static final String RELEASE_IMAGE = "registry.qits.wohlben.eu/qits/build-images/maven:2026.1";

  private static final long GIB = 1024L * 1024 * 1024;

  @Inject TargetAllocation allocation;

  @Inject eu.wohlben.qits.system.targets.control.Leases leases;

  @Inject WorkVolumes workVolumes;

  @Inject eu.wohlben.qits.system.targets.control.Targets targets;

  @Inject ContractBearers bearers;

  @TestHTTPResource("/")
  URI base;

  private FakeTargetRunner runner;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
  }

  @AfterEach
  void disarm() {
    if (runner != null) {
      runner.close();
      runner = null;
    }
    bearers.reset();
  }

  /** Target {@code lab}, 16 GiB, 4 slots, its runner connected. */
  private UUID connectedLab() throws InterruptedException {
    UUID target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, "client-lab", false);
    TargetRows.memory(target, 16 * GIB, null);
    bearers.grant("Bearer runner-lab", "client-lab", "qits:target-runner");
    runner = FakeTargetRunner.dial(base, "Bearer runner-lab");
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    runner.await(Estate.class);
    return target;
  }

  private static RequestSpecification admin() {
    return given().header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"));
  }

  private static RequestSpecification service(String clientId) {
    return given().header("Authorization", ContractBearers.bearer(clientId, "qits:system"));
  }

  private static Response offer(UUID target, String releaseMemory) {
    return admin()
        .contentType("application/json")
        .body("{\"releaseMemory\":" + releaseMemory + "}")
        .patch(TARGETS + "/" + target);
  }

  private static Response hold(String workKey) {
    return service("dev-qits-release").put(VOLUMES + "/" + workKey);
  }

  private static Response release(String clientId, String ownerRef, String extra) {
    return service(clientId)
        .contentType("application/json")
        .body(
            "{\"slotType\":\"RELEASE\",\"ownerRef\":\""
                + ownerRef
                + "\",\"spec\":{\"image\":\""
                + RELEASE_IMAGE
                + "\",\"user\":\"1001\",\"limits\":{\"memory\":\"64g\"}}"
                + extra
                + "}")
        .post(LEASES);
  }

  private static UUID build(String ownerRef, String workKey, int mb) {
    String id =
        release(
                "dev-qits-release",
                ownerRef,
                ",\"workKey\":\"" + workKey + "\",\"releaseMemory\":" + mb)
            .then()
            .statusCode(201)
            .body("state", equalTo("QUEUED"))
            .body("releaseMemory", equalTo(mb))
            .extract()
            .path("id");
    return UUID.fromString(id);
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

  @SuppressWarnings("unchecked")
  private static List<String> workVolumesOf(Map<String, Object> estate) {
    Object keys = estate.get("workVolumes");
    return keys == null ? List.of() : (List<String>) keys;
  }

  // --- the release memory a target offers --------------------------------------------------------

  /**
   * qits-3377: a target that starts offering release memory turns its git and artifacts node
   * mirrors on in the same patch, and keeps them while it offers any: a patch that turns either
   * off is refused 409 RELEASE_NEEDS_MIRRORS, as is an offer that names one off. Once it offers
   * none, the mirrors may go.
   */
  @Test
  void aTargetOfferingReleaseMemoryKeepsItsGitAndArtifactsMirrors() {
    UUID target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, "client-lab", false);
    TargetRows.memory(target, 16 * GIB, null);
    admin()
        .contentType("application/json")
        .body("{\"releaseMemory\":8000,\"artifactsMirror\":false}")
        .patch(TARGETS + "/" + target)
        .then()
        .statusCode(409)
        .body("code", equalTo("RELEASE_NEEDS_MIRRORS"));
    assertNull(TargetRows.reloadTarget(target).maxReleaseMemory, "a refused patch changes nothing");

    offer(target, "8000")
        .then()
        .statusCode(200)
        .body("releaseMemory.total", equalTo(8000))
        .body("gitMirror", equalTo(true))
        .body("artifactsMirror", equalTo(true));
    var row = TargetRows.reloadTarget(target);
    assertTrue(row.gitMirror && row.artifactsMirror && row.nodeMirrorClientId != null, "both on, one client");

    for (String off : List.of("{\"gitMirror\":false}", "{\"artifactsMirror\":false}")) {
      admin()
          .contentType("application/json")
          .body(off)
          .patch(TARGETS + "/" + target)
          .then()
          .statusCode(409)
          .body("code", equalTo("RELEASE_NEEDS_MIRRORS"));
    }
    offer(target, "9000").then().statusCode(200).body("gitMirror", equalTo(true));
    admin()
        .contentType("application/json")
        .body("{\"description\":\"the lab\"}")
        .patch(TARGETS + "/" + target)
        .then()
        .statusCode(200);

    offer(target, "null").then().statusCode(200).body("releaseMemory", nullValue());
    admin()
        .contentType("application/json")
        .body("{\"gitMirror\":false,\"artifactsMirror\":false}")
        .patch(TARGETS + "/" + target)
        .then()
        .statusCode(200)
        .body("gitMirror", equalTo(false))
        .body("artifactsMirror", equalTo(false));
  }

  @Test
  void aTargetOffersReleaseMemoryByThePatchAndNeverMoreThanItsMemory() {
    UUID target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, "client-lab", false);
    TargetRows.memory(target, 16 * GIB, null);
    // 16 GiB less the 2g reserve is 14336 MB.
    offer(target, "14337")
        .then()
        .statusCode(400)
        .body("code", equalTo("RELEASE_MEMORY_EXCEEDS_MEMORY"));
    offer(target, "-1").then().statusCode(400);
    offer(target, "\"8g\"").then().statusCode(400);
    offer(target, "8000")
        .then()
        .statusCode(200)
        .body("releaseMemory.total", equalTo(8000))
        .body("releaseMemory.used", equalTo(0))
        .body("releaseMemory.free", equalTo(8000))
        .body("releaseMemory.requestsAtOnce", equalTo(2))
        .body("releaseMemory.provisioned", equalTo(0))
        .body("releaseMemory.requestsFree", equalTo(2));
    assertEquals(8000, TargetRows.reloadTarget(target).maxReleaseMemory);
    offer(target, "null").then().statusCode(200).body("releaseMemory", nullValue());
    assertNull(TargetRows.reloadTarget(target).maxReleaseMemory);
  }

  // --- leases by the MB ------------------------------------------------------------------------

  @Test
  void aFourGigabyteLeaseOnAnEightGigabyteTargetLeavesFourThousandWhateverTheNumberOfLeases()
      throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    hold("rel-rr-1").then().statusCode(201).body("targetId", equalTo(target.toString()));

    UUID big = build("rel-rr-1-build-a", "rel-rr-1", 4000);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(big).state);
    assertEquals(target, TargetRows.reload(big).targetId);
    service("dev-qits-release")
        .get(LEASES + "/" + big)
        .then()
        .body("spec.limits.memory", equalTo("4000m"));
    admin()
        .get(TARGETS + "/" + target)
        .then()
        .body("releaseMemory.used", equalTo(4000))
        .body("releaseMemory.free", equalTo(4000));
    admin()
        .get(TARGETS + "/capacity?slotType=release")
        .then()
        .statusCode(200)
        .body("held", equalTo(4000))
        .body("grantable", equalTo(4000));

    // Four more of 1000 MB each: more leases than the target has slots, and all fit.
    List<UUID> small =
        List.of(
            build("rel-rr-1-build-b", "rel-rr-1", 1000),
            build("rel-rr-1-build-c", "rel-rr-1", 1000),
            build("rel-rr-1-build-d", "rel-rr-1", 1000),
            build("rel-rr-1-build-e", "rel-rr-1", 1000));
    allocation.pass();
    for (UUID lease : small) {
      assertEquals(LeaseState.GRANTED, TargetRows.reload(lease).state);
    }
    UUID over = build("rel-rr-1-build-f", "rel-rr-1", 1);
    allocation.pass();
    assertEquals(LeaseState.QUEUED, TargetRows.reload(over).state);
    assertEquals(
        "target lab has 0 of 8000 MB of release memory free, not 1",
        TargetRows.reload(over).detail);

    // A CI lease still has its slots: RELEASE takes none.
    UUID ci = UUID.randomUUID();
    TargetRows.lease(ci, eu.wohlben.qits.system.targets.entity.SlotType.CI, "qits-ci", "run-1",
        LeaseState.QUEUED, null);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(ci).state);
  }

  /**
   * qits-3950: a 0 MB lease is idle: it runs under the 128m idle limit and holds that of the pool,
   * and nothing of the memory beside it; every read says so.
   */
  @Test
  void anIdleLeaseHoldsTheIdleLimitOfThePoolAndEveryReadSaysSo() throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    hold("rel-rr-2").then().statusCode(201);
    UUID most = build("rel-rr-2-build", "rel-rr-2", 7872);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(most).state);

    UUID idle = build("rel-rr-2-c1", "rel-rr-2", 0);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(idle).state);
    assertEquals(target, TargetRows.reload(idle).targetId);
    service("dev-qits-release")
        .get(LEASES + "/" + idle)
        .then()
        .body("releaseMemory", equalTo(0))
        .body("spec.limits.memory", equalTo("128m"));
    admin()
        .get(TARGETS + "/" + target)
        .then()
        .body("releaseMemory.used", equalTo(8000))
        .body("releaseMemory.free", equalTo(0));
    admin()
        .get(TARGETS + "/capacity?slotType=release")
        .then()
        .statusCode(200)
        .body("held", equalTo(8000))
        .body("grantable", equalTo(0));

    // The pool is full, so the next one waits, though the memory beside it is all free.
    UUID next = build("rel-rr-2-c2", "rel-rr-2", 0);
    allocation.pass();
    assertEquals(LeaseState.QUEUED, TargetRows.reload(next).state);
    assertEquals(
        "target lab has 0 of 8000 MB of release memory free, not 128",
        TargetRows.reload(next).detail);
  }

  /**
   * qits-3950: a volume goes to the target with the most pool free once what is bound for each is
   * counted, so requests opened in a burst, before their first container, spread.
   */
  @Test
  void requestsOpenedInABurstSpreadTheirVolumes() throws Exception {
    UUID alpha = connectedLab();
    offer(alpha, "8000").then().statusCode(200);
    UUID beta = UUID.randomUUID();
    TargetRows.target(beta, "lab2", 4, "client-lab2", false);
    TargetRows.memory(beta, 16 * GIB, null);
    bearers.grant("Bearer runner-lab2", "client-lab2", "qits:target-runner");
    FakeTargetRunner second = FakeTargetRunner.dial(base, "Bearer runner-lab2");
    try {
      second.hello(4, "qits-system-runner-dot-claude-lab2");
      second.await(Ack.class);
      second.await(Estate.class);
      offer(beta, "8000").then().statusCode(200);

      // the same 8000 MB free: the name decides, then the volume held there counts against it
      hold("rel-rr-a").then().statusCode(201).body("targetId", equalTo(alpha.toString()));
      hold("rel-rr-b").then().statusCode(201).body("targetId", equalTo(beta.toString()));
      hold("rel-rr-c").then().statusCode(201).body("targetId", equalTo(alpha.toString()));
      hold("rel-rr-d").then().statusCode(201).body("targetId", equalTo(beta.toString()));
      // 8000 MB runs two 4000 MB builds at once: each lab holds two requests, the fifth waits
      hold("rel-rr-e")
          .then()
          .statusCode(409)
          .body("code", equalTo("RELEASE_TARGETS_BUSY"));
      // one ends, and the waiting one takes its place
      service("dev-qits-release").delete(VOLUMES + "/rel-rr-b").then().statusCode(202);
      hold("rel-rr-e").then().statusCode(201).body("targetId", equalTo(beta.toString()));
      // A volume held and abandoned (no lease ever came) stops holding its place after the grace.
      hold("rel-rr-f").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  WorkVolume.update(
                      "createdAt = ?1 where workKey = 'rel-rr-c'",
                      java.time.Instant.now().minus(java.time.Duration.ofMinutes(11))));
      hold("rel-rr-f").then().statusCode(201).body("targetId", equalTo(alpha.toString()));
    } finally {
      second.close();
    }
  }

  /**
   * qits-3950: on a target that runs one request at once, a volume held and then abandoned holds
   * its place only for the grace, and one whose request closed (purged) not at all.
   */
  @Test
  void anAbandonedVolumeNeverHoldsATargetsOnlyPlace() throws Exception {
    UUID lab = connectedLab();
    offer(lab, "4000").then().statusCode(200);
    hold("rel-rr-a").then().statusCode(201);
    hold("rel-rr-b").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    // its request closed: the volume is purged and frees the place at once
    service("dev-qits-release").delete(VOLUMES + "/rel-rr-a").then().statusCode(202);
    hold("rel-rr-b").then().statusCode(201);
    hold("rel-rr-c").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    // no lease ever came for rel-rr-b: after the grace it no longer counts
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                WorkVolume.update(
                    "createdAt = ?1 where workKey = 'rel-rr-b'",
                    java.time.Instant.now().minus(java.time.Duration.ofMinutes(11))));
    hold("rel-rr-c").then().statusCode(201);
  }

  /**
   * qits-3958: no fixed count of requests per target. Each request is sized by the most its steps
   * held at once, and one that has run no step yet by the requests that ended (qits-4016); a target
   * takes another while they fit its release memory and its CPUs are not all busy.
   */
  @Test
  void requestsThatHoldLessLetATargetTakeMoreAndBusyCpusTakeNone() throws Exception {
    UUID lab = connectedLab();
    offer(lab, "8000").then().statusCode(200);
    hold("rel-rr-a").then().statusCode(201);
    hold("rel-rr-b").then().statusCode(201);
    // Unknown, each counts as one 4000 MB build: the lab is full.
    hold("rel-rr-c").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    // Their steps learned to hold 1000 MB, as did the requests that ended before (qits-4016: those
    // size a new one): 8000 MB runs eight such requests.
    QuarkusTransaction.requiringNew()
        .run(() -> WorkVolume.update("peakReleaseMemory = 1000 where workKey like 'rel-rr-%'"));
    ended(20, 1000);
    for (String key : List.of("rel-rr-c", "rel-rr-d", "rel-rr-e", "rel-rr-f", "rel-rr-g", "rel-rr-h")) {
      hold(key).then().statusCode(201);
    }
    hold("rel-rr-i").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    service("dev-qits-release").delete(VOLUMES + "/rel-rr-a").then().statusCode(202);
    // Every core busy: no request is taken, though one would fit. (32 cores build eight at once,
    // qits-4005, so the cores bound nothing else here.)
    assertTrue(targets.recordCpu(lab, 32, 32.0), "busy now");
    hold("rel-rr-i").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    assertTrue(targets.recordCpu(lab, 32, 1.5), "free again");
    assertFalse(targets.recordCpu(lab, 32, 1.0), "still free");
    hold("rel-rr-i").then().statusCode(201);
  }

  /** Sets the builds {@code target}'s shared builder runs at once, as its runner reports them. */
  private static void width(UUID target, int builds) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eu.wohlben.qits.system.targets.entity.Target.<eu.wohlben.qits.system.targets.entity
                            .Target>
                        findById(target)
                    .builderConcurrentBuilds = builds);
  }

  /** Sets {@code target}'s CPU cores, idle, as its runner reports them (qits-3958). */
  private static void cores(UUID target, int cores) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var row =
                  eu.wohlben.qits.system.targets.entity.Target.<eu.wohlben.qits.system.targets.entity
                          .Target>
                      findById(target);
              row.cpuCount = cores;
              row.cpuLoad = 0.5;
            });
  }

  /**
   * qits-3977, owner ruling 2026-12-16: "if it can only run one build, it should only prep one
   * build". The night of 2026-12-16 the workstation was offline and qits-laptop took all five
   * requests that arrived. A node is given only as many requests as it builds at once, however
   * small they learned to be; the rest wait unprovisioned in the one queue (no volume), and go to
   * the first node that frees or comes online. qits-4005: since each request builds its images in
   * its own container (qits-3959), what it builds at once is its cores over {@code
   * release.cores-per-build} (4) and its release memory over a request's learned peak, never its
   * shared builder's width.
   */
  @Test
  void aNodeIsGivenOnlyAsManyRequestsAsItBuildsAtOnceAndANodeThatComesOnlineTakesTheRest()
      throws Exception {
    UUID laptop = connectedLab();
    offer(laptop, "13000").then().statusCode(200);
    // four cores build one request at once; a builder of three does not raise it
    cores(laptop, 4);
    width(laptop, 3);
    // the workstation is declared but offline
    UUID workstation = UUID.randomUUID();
    TargetRows.target(workstation, "workstation", 6, "client-workstation", false);
    TargetRows.memory(workstation, 64 * GIB, null);
    hold("rel-rr-1").then().statusCode(201).body("targetId", equalTo(laptop.toString()));
    // its steps learned to hold 1000 MB: memory alone would let the laptop take all five
    QuarkusTransaction.requiringNew()
        .run(() -> WorkVolume.update("peakReleaseMemory = 1000 where workKey like 'rel-rr-%'"));
    for (String key : List.of("rel-rr-2", "rel-rr-3", "rel-rr-4", "rel-rr-5")) {
      hold(key).then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    }
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                assertEquals(
                    1, WorkVolume.count("workKey like 'rel-rr-%'"), "the four others hold no volume"));
    // the workstation comes online: it takes the queued requests up to the three it builds at once
    bearers.grant("Bearer runner-workstation", "client-workstation", "qits:target-runner");
    FakeTargetRunner second = FakeTargetRunner.dial(base, "Bearer runner-workstation");
    try {
      second.hello(6, "qits-system-runner-dot-claude-workstation");
      second.await(Ack.class);
      second.await(Estate.class);
      offer(workstation, "32000").then().statusCode(200);
      // twelve cores build three at once; a builder of one does not lower it
      cores(workstation, 12);
      width(workstation, 1);
      for (String key : List.of("rel-rr-2", "rel-rr-3", "rel-rr-4")) {
        hold(key).then().statusCode(201).body("targetId", equalTo(workstation.toString()));
      }
      hold("rel-rr-5").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
      // the laptop's request ends: the last one goes to the node that freed first
      service("dev-qits-release").delete(VOLUMES + "/rel-rr-1").then().statusCode(202);
      hold("rel-rr-5").then().statusCode(201).body("targetId", equalTo(laptop.toString()));
      // then each ends, and every volume goes
      for (String key : List.of("rel-rr-2", "rel-rr-3", "rel-rr-4", "rel-rr-5")) {
        service("dev-qits-release").delete(VOLUMES + "/" + key).then().statusCode(202);
      }
    } finally {
      second.close();
    }
  }

  /**
   * qits-4005: qits-laptop (12 cores, 13000 MB, a shared builder of one build) sat at 10-15% CPU
   * with one request. It builds three at once when its requests are sized at about 4 GB: the target
   * view shows that, and it is given three requests, not one. qits-4016: the size is a high
   * percentile of the requests that ended, not of the live ones, so one heavy live request does not
   * change the count; the memory-sum check still keeps what the live ones hold from being overrun.
   */
  @Test
  void theLaptopIsGivenTheThreeRequestsItsMemoryAndCoresBuildAtOnce() throws Exception {
    UUID laptop = connectedLab();
    offer(laptop, "13000").then().statusCode(200);
    cores(laptop, 12);
    width(laptop, 1);
    // no request has ended yet: the declared image-build memory, 4000 MB, sizes them
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsAtOnce", equalTo(3))
        .body("releaseMemory.provisioned", equalTo(0))
        .body("releaseMemory.requestsFree", equalTo(3));
    hold("rel-rr-1").then().statusCode(201);
    hold("rel-rr-2").then().statusCode(201);
    // qits-4019: the two it holds are what requestsAtOnce bounds; requestsFree, what qits-maintenance
    // reads, is what a hold is admitted by, here and at every step below
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.provisioned", equalTo(2))
        .body("releaseMemory.requestsFree", equalTo(1));
    // one live request learned a heavy step: the count stays
    peak("rel-rr-1", 12000);
    peak("rel-rr-2", 500);
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsAtOnce", equalTo(3));
    admin().get(TARGETS + "/usage").then().statusCode(200)
        .body("targets[0].releaseMemory.requestsAtOnce", equalTo(3));
    // but what the live ones hold is still summed: 12000 + 500 + 4000 > 13000, so no third
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsFree", equalTo(0));
    hold("rel-rr-3").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    peak("rel-rr-1", 3000);
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsFree", equalTo(1));
    hold("rel-rr-3").then().statusCode(201).body("targetId", equalTo(laptop.toString()));
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsFree", equalTo(0));
    hold("rel-rr-4").then().statusCode(409).body("code", equalTo("RELEASE_TARGETS_BUSY"));
    // the requests end: their peaks are kept after their volumes go
    for (String key : List.of("rel-rr-1", "rel-rr-2", "rel-rr-3")) {
      service("dev-qits-release").delete(VOLUMES + "/" + key).then().statusCode(202);
    }
    assertEquals(
        List.of(3000, 500),
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    ReleaseRequestPeak.<ReleaseRequestPeak>list("order by workKey").stream()
                        .map(r -> r.peakReleaseMemory)
                        .toList()),
        "the peaks of the ended requests that ran; rel-rr-3 never ran a step");
    // twenty requests ended that learned to hold 6000 MB: its memory admits two
    ended(20, 6000);
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsAtOnce", equalTo(2));
    // twenty more that hold about 3.5 GB: three again; the older ones aged out of the newest 20
    ended(20, 3500);
    admin().get(TARGETS + "/" + laptop).then().statusCode(200)
        .body("releaseMemory.requestsAtOnce", equalTo(3));
  }

  /** Sets the peak {@code mb} the live request {@code key} learned (qits-3950). */
  private static void peak(String key, int mb) {
    QuarkusTransaction.requiringNew()
        .run(() -> WorkVolume.update("peakReleaseMemory = ?1 where workKey = ?2", mb, key));
  }

  /** {@code count} release requests ended just now, each with the peak {@code mb}. */
  private static void ended(int count, int mb) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              java.time.Instant now = java.time.Instant.now();
              for (int i = 0; i < count; i++) {
                ReleaseRequestPeak row = new ReleaseRequestPeak();
                row.ownerApp = "dev-qits-release";
                row.workKey = "rel-ended-" + UUID.randomUUID();
                row.targetId = UUID.randomUUID();
                row.peakReleaseMemory = mb;
                row.purgedAt = now.plusMillis(i);
                row.persist();
              }
            });
  }

  /**
   * qits-3950: a request's priority changes. Its owner re-ranks one live lease of it: every live
   * lease of the request moves to that priority, so its queued work and its growths are re-ranked
   * at once. Another request's do not. A lease that ended answers 404 and nothing is made.
   */
  @Test
  void reRankingALeaseMovesTheWholeRequestAndNeverMakesALease() {
    String container = created(release("dev-qits-release", "rel-rr-7-c1", ",\"workKey\":\"rel-rr-7\",\"releaseMemory\":0"));
    String image = created(release("dev-qits-release", "rel-rr-7-img", ",\"workKey\":\"rel-rr-7\",\"releaseMemory\":100"));
    String other = created(release("dev-qits-release", "rel-rr-8-c1", ",\"workKey\":\"rel-rr-8\",\"releaseMemory\":0"));
    priority("dev-qits-release", container, 5).then().statusCode(200).body("priority", equalTo(5));
    for (String id : List.of(container, image)) {
      assertEquals(5, TargetRows.reload(UUID.fromString(id)).priority, id);
    }
    assertEquals(0, TargetRows.reload(UUID.fromString(other)).priority);
    priority("dev-qits-release", image, 0).then().statusCode(200);
    assertEquals(0, TargetRows.reload(UUID.fromString(container)).priority);
    // Not the owner's: refused, nothing moves.
    priority("dev-qits-ci", other, 5).then().statusCode(403);
    assertEquals(0, TargetRows.reload(UUID.fromString(other)).priority);
    // A lease that ended: 404, and no lease is made for it.
    service("dev-qits-release").delete(LEASES + "/" + other).then().statusCode(200);
    long before = TargetRows.leaseCount();
    priority("dev-qits-release", other, 5).then().statusCode(404);
    priority("dev-qits-release", UUID.randomUUID().toString(), 5).then().statusCode(404);
    assertEquals(before, TargetRows.leaseCount());
    // A repeated create does not re-rank (only this API does).
    release("dev-qits-release", "rel-rr-7-c1", ",\"workKey\":\"rel-rr-7\",\"releaseMemory\":0,\"priority\":4")
        .then()
        .statusCode(409);
    assertEquals(0, TargetRows.reload(UUID.fromString(container)).priority);
  }

  private static Response priority(String clientId, String id, int priority) {
    return service(clientId)
        .contentType("application/json")
        .body("{\"priority\":" + priority + "}")
        .put(LEASES + "/" + id + "/priority");
  }

  private static String created(Response response) {
    return response.then().statusCode(201).extract().path("id");
  }

  @Test
  void aReleaseLeaseNamesItsMemoryAndItsVolumeAndNoOtherTypeDoes() {
    release("dev-qits-release", "rel-rr-3-build", ",\"workKey\":\"rel-rr-3\"")
        .then()
        .statusCode(400);
    release("dev-qits-release", "rel-rr-3-build", ",\"workKey\":\"rel-rr-3\",\"releaseMemory\":-1")
        .then()
        .statusCode(400);
    release("dev-qits-release", "rel-rr-3-build", ",\"releaseMemory\":100").then().statusCode(400);
    release("dev-qits-ci", "rel-rr-3-build", ",\"workKey\":\"rel-rr-3\",\"releaseMemory\":100")
        .then()
        .statusCode(403)
        .body("code", equalTo("SLOT_TYPE_NOT_YOURS"));
    service("dev-qits-ci")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"CI\",\"ownerRef\":\"run-1\",\"releaseMemory\":100,\"spec\":{\"image\":"
                + "\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
    release(
            "dev-qits-release",
            "rel-rr-3-build",
            ",\"workKey\":\"rel-rr-3\",\"releaseMemory\":100,\"spec\":{\"image\":"
                + "\"registry.qits.wohlben.eu/qits/workspace:1\"}")
        .then()
        .statusCode(400);
  }

  // --- the repository a release lease is for (qits-3545) ----------------------------------------

  private static String repository(UUID project, String name) {
    return ",\"repository\":{\"projectId\":\"" + project + "\",\"name\":\"" + name + "\"}";
  }

  /**
   * qits-3545: a RELEASE lease names the repository it is for, and only one of its own project.
   * The name is kept on the lease, shown in its view and carried in the target's estate with the
   * lease's project, so the runner can mount that repository's objects from the node git mirror.
   */
  @Test
  void aReleaseLeaseNamesARepositoryOfItsOwnProjectAndTheEstateCarriesIt() throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    hold("rel-rr-9").then().statusCode(201);
    UUID project = UUID.randomUUID();
    String id =
        release(
                "dev-qits-release",
                "rel-rr-9-checkout",
                ",\"workKey\":\"rel-rr-9\",\"releaseMemory\":0,\"projectId\":\""
                    + project
                    + "\""
                    + repository(project, "qits-ci-service"))
            .then()
            .statusCode(201)
            .body("repository", equalTo("qits-ci-service"))
            .body("projectId", equalTo(project.toString()))
            .extract()
            .path("id");
    UUID lease = UUID.fromString(id);
    assertEquals("qits-ci-service", TargetRows.reload(lease).repository);

    allocation.pass();
    TargetAllocation.EstateEntry entry =
        allocation.estateOf(target).leases().stream()
            .filter(e -> e.leaseId().equals(lease))
            .findFirst()
            .orElseThrow();
    assertEquals(project, entry.projectId());
    assertEquals("qits-ci-service", entry.repository());
    Estate sent =
        runner.await(
            Estate.class,
            e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(lease.toString())));
    assertEquals(
        new LeaseRepository(project.toString(), "qits-ci-service"),
        sent.leases().stream()
            .filter(l -> l.leaseId().equals(lease.toString()))
            .findFirst()
            .orElseThrow()
            .repository());

    UUID plain = build("rel-rr-9-build", "rel-rr-9", 0);
    service("dev-qits-release").get(LEASES + "/" + plain).then().body("repository", nullValue());
  }

  @Test
  void aRepositoryOfAnotherProjectOrOfALeaseWithoutOneIsRefused() {
    UUID project = UUID.randomUUID();
    String base = ",\"workKey\":\"rel-rr-8\",\"releaseMemory\":0";
    release(
            "dev-qits-release",
            "rel-rr-8-a",
            base + ",\"projectId\":\"" + project + "\"" + repository(UUID.randomUUID(), "qits"))
        .then()
        .statusCode(403)
        .body("code", equalTo("REPOSITORY_NOT_IN_PROJECT"));
    release("dev-qits-release", "rel-rr-8-b", base + repository(project, "qits"))
        .then()
        .statusCode(403)
        .body("code", equalTo("REPOSITORY_NOT_IN_PROJECT"));
    release(
            "dev-qits-release",
            "rel-rr-8-c",
            base + ",\"projectId\":\"" + project + "\",\"repository\":{\"name\":\"qits\"}")
        .then()
        .statusCode(403)
        .body("code", equalTo("REPOSITORY_NOT_IN_PROJECT"));
    for (String name : List.of("a/b", "qits.git", "..", ".hidden", "", "a b")) {
      release(
              "dev-qits-release",
              "rel-rr-8-d",
              base + ",\"projectId\":\"" + project + "\"" + repository(project, name))
          .then()
          .statusCode(400);
    }
    release(
            "dev-qits-release",
            "rel-rr-8-e",
            base + ",\"projectId\":\"" + project + "\",\"repository\":{\"projectId\":\"" + project
                + "\"}")
        .then()
        .statusCode(400);
    service("dev-qits-ci")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"CI\",\"ownerRef\":\"run-9\",\"projectId\":\""
                + project
                + "\""
                + repository(project, "qits")
                + ",\"spec\":{\"image\":"
                + "\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
  }

  @Test
  void anImageBuildLeaseDrawsReleaseMemoryCarriesImageBuildAndRecordsDigest() throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    hold("rel-rr-img").then().statusCode(201);

    String id =
        service("dev-qits-release")
            .contentType("application/json")
            .body(
                "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\"rel-rr-img-build\",\"workKey\":\"rel-rr-img\","
                    + "\"releaseMemory\":4000,"
                    + "\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\",\"user\":\"build\"},"
                    + "\"imageBuild\":{\"worktree\":\"worktrees/fold\",\"context\":\".\",\"dockerfileDir\":\"docker\",\"buildArgs\":{\"QITS_DOMAIN\":\"wohlben.eu\"}}}")
            .post(LEASES)
            .then()
            .statusCode(201)
            .body("slotType", equalTo("IMAGE_BUILD"))
            .body("releaseMemory", equalTo(4000))
            .body("imageBuild.worktree", equalTo("worktrees/fold"))
            .body("digest", nullValue())
            .extract()
            .path("id");
    UUID lease = UUID.fromString(id);

    allocation.pass();
    Estate sent =
        runner.await(
            Estate.class,
            e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(lease.toString())));
    var entry =
        sent.leases().stream()
            .filter(l -> l.leaseId().equals(lease.toString()))
            .findFirst()
            .orElseThrow();
    assertEquals(
        eu.wohlben.qits.systemrunner.protocol.SlotType.IMAGE_BUILD, entry.slotType());
    assertEquals("worktrees/fold", entry.imageBuild().worktree());

    String digest = "sha256:" + "b".repeat(64);
    leases.apply(
        target,
        List.of(
            new eu.wohlben.qits.system.targets.control.Leases.Held(
                lease,
                "EXITED",
                entry.specHash(),
                0,
                null,
                null,
                null,
                null,
                false,
                List.of(),
                false,
                null,
                digest)));
    service("dev-qits-release")
        .get(LEASES + "/" + lease)
        .then()
        .statusCode(200)
        .body("state", equalTo("EXITED"))
        .body("exitCode", equalTo(0))
        .body("digest", equalTo(digest));

    // Refusals: missing imageBuild or setting QITS_RELEASE_STEP
    service("dev-qits-release")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\"rel-rr-img-bad1\",\"workKey\":\"rel-rr-img\","
                + "\"releaseMemory\":4000,"
                + "\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\",\"user\":\"build\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
    service("dev-qits-release")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\"rel-rr-img-bad2\",\"workKey\":\"rel-rr-img\","
                + "\"releaseMemory\":4000,"
                + "\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\",\"user\":\"build\",\"env\":{\"QITS_RELEASE_STEP\":\"echo hi\"}},"
                + "\"imageBuild\":{\"worktree\":\"worktrees/fold\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
  }

  private static Response imageBuild(String ownerRef, String workKey, String releaseMemory) {
    return service("dev-qits-release")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\""
                + ownerRef
                + "\",\"workKey\":\""
                + workKey
                + "\""
                + (releaseMemory == null ? "" : ",\"releaseMemory\":" + releaseMemory)
                + ",\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\",\"user\":\"build\"},"
                + "\"imageBuild\":{\"worktree\":\"worktrees/fold\",\"context\":\".\"}}")
        .post(LEASES);
  }

  /**
   * qits-3886: every IMAGE_BUILD lease's build runs in the target's one shared buildkitd, so the
   * builder's memory (builder_memory_bytes) holds them as well as the release memory. Two 6000 MB
   * builds fit a 12000 MB pool, not an 8 GiB builder: the second waits, naming the builder, and is
   * granted once the first ends. A RELEASE lease is never held by the builder.
   */
  @Test
  void aSecondImageBuildThatWouldOverfillTheBuilderQueuesUntilTheFirstEnds() throws Exception {
    UUID target = connectedLab();
    TargetRows.memory(target, 16 * GIB, 8 * GIB);
    offer(target, "12000").then().statusCode(200);
    hold("rel-rr-oom").then().statusCode(201);

    UUID first =
        UUID.fromString(
            imageBuild("rel-rr-oom-img-a", "rel-rr-oom", "6000")
                .then()
                .statusCode(201)
                .extract()
                .path("id"));
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(first).state);

    UUID second =
        UUID.fromString(
            imageBuild("rel-rr-oom-img-b", "rel-rr-oom", "6000")
                .then()
                .statusCode(201)
                .extract()
                .path("id"));
    allocation.pass();
    assertEquals(LeaseState.QUEUED, TargetRows.reload(second).state);
    assertEquals(
        "target lab's builder has 2192 of 8192 MB free for image builds, not 6000",
        TargetRows.reload(second).detail);
    admin()
        .get(TARGETS + "/capacity?slotType=image_build")
        .then()
        .statusCode(200)
        .body("grantable", equalTo(2192));

    // The release memory the builder does not hold still goes to a RELEASE lease.
    UUID step = build("rel-rr-oom-step", "rel-rr-oom", 6000);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(step).state);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eu.wohlben.qits.system.targets.entity.Lease
                        .<eu.wohlben.qits.system.targets.entity.Lease>findById(step)
                        .state =
                    LeaseState.ENDED);

    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eu.wohlben.qits.system.targets.entity.Lease
                        .<eu.wohlben.qits.system.targets.entity.Lease>findById(first)
                        .state =
                    LeaseState.ENDED);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(second).state);
    assertEquals(target, TargetRows.reload(second).targetId);
  }

  /**
   * qits-3886: a client from before it names no releaseMemory on an IMAGE_BUILD lease, or 0; either
   * takes qits.system.targets.release.image-build-memory (4000), so no image build reserves nothing.
   */
  @Test
  void anImageBuildLeaseThatNamesNoMemoryTakesTheDefault() throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    hold("rel-rr-old").then().statusCode(201);

    imageBuild("rel-rr-old-img-a", "rel-rr-old", null)
        .then()
        .statusCode(201)
        .body("releaseMemory", equalTo(4000));
    imageBuild("rel-rr-old-img-b", "rel-rr-old", "0")
        .then()
        .statusCode(201)
        .body("releaseMemory", equalTo(4000));
    imageBuild("rel-rr-old-img-c", "rel-rr-old", "-1").then().statusCode(400);
    // A RELEASE lease still names its memory.
    release("dev-qits-release", "rel-rr-old-step", ",\"workKey\":\"rel-rr-old\"")
        .then()
        .statusCode(400);
  }

  // --- the volume of a release request ---------------------------------------------------------

  @Test
  void aHeldVolumeOutlivesTheLeasesThatMountItAndGoesWhenItsRequestEnds() throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    String name = "qits-system-runner-work-rel-rr-4-" + target.toString().substring(0, 8);

    hold("rel-rr-4")
        .then()
        .statusCode(201)
        .body("ownerApp", equalTo("qits-release"))
        .body("workKey", equalTo("rel-rr-4"))
        .body("targetId", equalTo(target.toString()))
        .body("volumeName", equalTo(name));
    hold("rel-rr-4").then().statusCode(200).body("volumeName", equalTo(name));
    runner.awaitRawEstate(estate -> workVolumesOf(estate).contains("rel-rr-4"));

    UUID step = build("rel-rr-4-build", "rel-rr-4", 4000);
    allocation.pass();
    assertEquals(target, TargetRows.reload(step).targetId);
    Map<String, Object> estate =
        runner.awaitRawEstate(
            e ->
                e.get("leases") instanceof List<?> leases
                    && leases.stream()
                        .anyMatch(l -> ((Map<?, ?>) l).get("leaseId").equals(step.toString())));
    @SuppressWarnings("unchecked")
    Map<String, Object> entry =
        ((List<Map<String, Object>>) estate.get("leases"))
            .stream().filter(l -> l.get("leaseId").equals(step.toString())).findFirst().orElseThrow();
    assertEquals("RELEASE", entry.get("slotType"));
    assertEquals("rel-rr-4", entry.get("workVolume"));

    // The lease ends; the volume stays.
    service("dev-qits-release").delete(LEASES + "/" + step).then().statusCode(200);
    runner.inventory(List.of(), List.of(name));
    await(() -> TargetRows.reload(step).state == LeaseState.ENDED, "the lease ENDED");
    assertTrue(workVolumes.heldOf(target).contains("rel-rr-4"), "the volume outlives its lease");
    admin()
        .get(VOLUMES + "?ownerApp=qits-release")
        .then()
        .statusCode(200)
        .body("[0].workKey", equalTo("rel-rr-4"))
        .body("[0].purgeRequestedAt", nullValue());

    // The request ends: its owner purges the volume, and the runner's next report reaps the row.
    service("dev-qits-release").delete(VOLUMES + "/rel-rr-4").then().statusCode(202);
    assertEquals(List.of(name), allocation.estateOf(target).purges());
    assertFalse(allocation.estateOf(target).workVolumes().contains("rel-rr-4"));
    hold("rel-rr-4").then().statusCode(409).body("code", equalTo("WORK_VOLUME_PURGING"));
    runner.inventory(List.of(), List.of());
    await(
        () ->
            QuarkusTransaction.requiringNew()
                    .call(() -> WorkVolume.findById(new WorkVolume.Key("qits-release", "rel-rr-4")))
                == null,
        "the volume's row is reaped");
  }

  @Test
  void aVolumeIsHeldOnlyWhereReleaseMemoryIsOfferedAndOnlyByAReleaseTenant() throws Exception {
    UUID target = connectedLab();
    hold("rel-rr-5").then().statusCode(409).body("code", equalTo("NO_RELEASE_TARGET"));
    service("dev-qits-workspaces-goservice")
        .put(VOLUMES + "/ws-5")
        .then()
        .statusCode(403)
        .body("code", equalTo("SLOT_TYPE_NOT_YOURS"));
    hold("not a key").then().statusCode(400);
    offer(target, "1000").then().statusCode(200);
    hold("rel-rr-5").then().statusCode(201).body("targetId", equalTo(target.toString()));
  }
}
