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
        .body("releaseMemory.free", equalTo(8000));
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

  @Test
  void checkoutAndDependencyWorkMountsTheVolumeWithNoReleaseMemoryUnderTheFixedLimit()
      throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    hold("rel-rr-2").then().statusCode(201);
    UUID all = build("rel-rr-2-build", "rel-rr-2", 8000);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(all).state);

    UUID checkout = build("rel-rr-2-checkout", "rel-rr-2", 0);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(checkout).state);
    assertEquals(target, TargetRows.reload(checkout).targetId);
    service("dev-qits-release")
        .get(LEASES + "/" + checkout)
        .then()
        .body("releaseMemory", equalTo(0))
        .body("spec.limits.memory", equalTo("1g"));
    admin().get(TARGETS + "/" + target).then().body("releaseMemory.used", equalTo(8000));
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

  // --- an image build from the git host (qits-3952) ---------------------------------------------

  private static final String GIT_ENV =
      "\"env\":{\"QITS_IMAGE_BUILD_GIT_URL\":\"http://githost:8080/git/p/qits-ci-service.git\","
          + "\"QITS_IMAGE_BUILD_GIT_SHA\":\""
          + "a".repeat(40)
          + "\",\"QITS_IMAGE_BUILD_GIT_TOKEN\":\"t0ken\"}";

  /** An IMAGE_BUILD lease of project {@code project} naming {@code repository}, plus {@code extra}. */
  private static Response fromGit(
      String ownerRef, UUID project, String repository, String imageBuild, String extra) {
    return service("dev-qits-release")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\""
                + ownerRef
                + "\",\"projectId\":\""
                + project
                + "\""
                + repository
                + extra
                + ",\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\","
                + "\"user\":\"build\","
                + GIT_ENV
                + "},\"imageBuild\":"
                + imageBuild
                + "}")
        .post(LEASES);
  }

  private static final String GIT_BUILD =
      "{\"context\":\".\",\"dockerfileDir\":\"docker\",\"image\":\"registry.example/app:1\"}";

  /**
   * qits-3952: an IMAGE_BUILD lease that names a repository of its own project builds from the git
   * host. It takes no workKey and no worktree; the lease keeps the repository and the estate
   * carries it, which is what the runner runs without a volume.
   */
  @Test
  void anImageBuildFromTheGitHostNamesItsRepositoryAndNoVolume() throws Exception {
    UUID target = connectedLab();
    offer(target, "8000").then().statusCode(200);
    UUID project = UUID.randomUUID();
    String id =
        fromGit("rel-rr-git-build", project, repository(project, "qits-ci-service"), GIT_BUILD, "")
            .then()
            .statusCode(201)
            .body("slotType", equalTo("IMAGE_BUILD"))
            .body("repository", equalTo("qits-ci-service"))
            .body("workKey", nullValue())
            .body("releaseMemory", equalTo(4000))
            .extract()
            .path("id");
    UUID lease = UUID.fromString(id);
    assertEquals("qits-ci-service", TargetRows.reload(lease).repository);

    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(lease).state);
    assertEquals(
        0L,
        (long) QuarkusTransaction.requiringNew().call(() -> WorkVolume.count()),
        "a from-git build makes no work volume");
    Estate sent =
        runner.await(
            Estate.class,
            e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(lease.toString())));
    var entry =
        sent.leases().stream()
            .filter(l -> l.leaseId().equals(lease.toString()))
            .findFirst()
            .orElseThrow();
    assertEquals(new LeaseRepository(project.toString(), "qits-ci-service"), entry.repository());
    assertNull(entry.workVolume());
    assertNull(entry.imageBuild().worktree());
  }

  @Test
  void anImageBuildFromTheGitHostTakesNoWorkKeyWorktreeOrOutputDir() {
    UUID project = UUID.randomUUID();
    String named = repository(project, "qits-ci-service");
    fromGit("rel-rr-git-a", project, named, GIT_BUILD, ",\"workKey\":\"rel-rr-git\"")
        .then()
        .statusCode(400)
        .body(
            "message",
            equalTo(
                "An IMAGE_BUILD lease that names a repository builds from the git host and keeps"
                    + " no work volume, so it takes no workKey"));
    fromGit(
            "rel-rr-git-b",
            project,
            named,
            "{\"worktree\":\"worktrees/fold\",\"context\":\".\"}",
            "")
        .then()
        .statusCode(400)
        .body(
            "message",
            equalTo(
                "An IMAGE_BUILD lease that names a repository builds from the git host, so its"
                    + " imageBuild names no worktree"));
    fromGit("rel-rr-git-c", project, named, "{\"context\":\".\",\"outputDir\":\"out\"}", "")
        .then()
        .statusCode(400)
        .body(
            "message",
            equalTo(
                "An IMAGE_BUILD lease that names a repository has no work volume to export to, so"
                    + " its imageBuild names no outputDir"));
    // A malformed imageBuild is refused in its own words, not as a from-git one.
    fromGit("rel-rr-git-d", project, named, "\"worktrees/fold\"", "")
        .then()
        .statusCode(400)
        .body("message", equalTo("An IMAGE_BUILD lease needs an imageBuild object"));
    // Another project's repository is the RELEASE lease's 403.
    fromGit("rel-rr-git-e", project, repository(UUID.randomUUID(), "qits"), GIT_BUILD, "")
        .then()
        .statusCode(403)
        .body("code", equalTo("REPOSITORY_NOT_IN_PROJECT"));
    // A volume build without a repository still needs its work key.
    imageBuild("rel-rr-git-f", "rel-rr-git", null).then().statusCode(201);
    service("dev-qits-release")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\"rel-rr-git-g\",\"releaseMemory\":4000,"
                + "\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\"},"
                + "\"imageBuild\":{\"worktree\":\"worktrees/fold\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
    // CI still names no repository.
    service("dev-qits-ci")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"CI\",\"ownerRef\":\"run-git\",\"projectId\":\""
                + project
                + "\""
                + named
                + ",\"spec\":{\"image\":"
                + "\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\"}}")
        .post(LEASES)
        .then()
        .statusCode(400)
        .body("message", equalTo("Only a RELEASE or IMAGE_BUILD lease names a repository"));
  }

  /**
   * qits-3952: a from-git build is pinned to no volume's target. Its request's volume sits on
   * {@code lab}, whose builder a first build of that request fills; a second volume build of it
   * waits there, and the from-git build is granted on {@code lab-b}.
   */
  @Test
  void anImageBuildFromTheGitHostIsNotPinnedToItsRequestsVolume() throws Exception {
    UUID lab = connectedLab();
    TargetRows.memory(lab, 16 * GIB, 8 * GIB);
    offer(lab, "12000").then().statusCode(200);
    UUID labB = UUID.randomUUID();
    TargetRows.target(labB, "lab-b", 4, "client-lab-b", false);
    TargetRows.memory(labB, 16 * GIB, 8 * GIB);
    offer(labB, "8000").then().statusCode(200);
    bearers.grant("Bearer runner-lab-b", "client-lab-b", "qits:target-runner");
    try (FakeTargetRunner second = FakeTargetRunner.dial(base, "Bearer runner-lab-b")) {
      second.hello(4, "qits-system-runner-dot-claude-lab");
      second.await(Ack.class);
      second.await(Estate.class);
      TargetRows.workVolume("qits-release", "rel-rr-pin", lab);
      // The request's first build fills lab's builder: 6000 of its 8192 MB.
      UUID first =
          UUID.fromString(
              imageBuild("rel-rr-pin-first", "rel-rr-pin", "6000")
                  .then()
                  .statusCode(201)
                  .extract()
                  .path("id"));
      allocation.pass();
      assertEquals(LeaseState.GRANTED, TargetRows.reload(first).state);
      assertEquals(lab, TargetRows.reload(first).targetId);

      UUID pinned =
          UUID.fromString(
              imageBuild("rel-rr-pin-volume", "rel-rr-pin", null)
                  .then()
                  .statusCode(201)
                  .extract()
                  .path("id"));
      UUID project = UUID.randomUUID();
      UUID free =
          UUID.fromString(
              fromGit(
                      "rel-rr-pin-git",
                      project,
                      repository(project, "qits-ci-service"),
                      GIT_BUILD,
                      "")
                  .then()
                  .statusCode(201)
                  .extract()
                  .path("id"));

      allocation.pass();
      assertEquals(LeaseState.QUEUED, TargetRows.reload(pinned).state);
      assertEquals(
          "target lab's builder has 2192 of 8192 MB free for image builds, not 4000",
          TargetRows.reload(pinned).detail);
      assertEquals(LeaseState.GRANTED, TargetRows.reload(free).state);
      assertEquals(labB, TargetRows.reload(free).targetId);
      assertEquals(
          1L,
          (long) QuarkusTransaction.requiringNew().call(() -> WorkVolume.count()),
          "the from-git build made no volume of its own");
    }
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
