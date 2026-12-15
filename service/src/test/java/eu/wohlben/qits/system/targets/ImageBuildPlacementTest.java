package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-3952: an image build from the git host (an IMAGE_BUILD lease that names a repository) is not
 * pinned by its request's work volume. A burst of them runs at once on every release target with
 * builder room and release memory; one that names a worktree still waits for its volume's target.
 */
@QuarkusTest
class ImageBuildPlacementTest {

  private static final String LEASES = "/system/api/leases";
  private static final String TARGETS = "/system/api/targets";
  private static final long GIB = 1024L * 1024 * 1024;
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  @Inject TargetAllocation allocation;

  @Inject ContractBearers bearers;

  @TestHTTPResource("/")
  URI base;

  private final List<FakeTargetRunner> runners = new ArrayList<>();

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
  }

  @AfterEach
  void disarm() {
    runners.forEach(FakeTargetRunner::close);
    runners.clear();
    bearers.reset();
  }

  /**
   * A connected target with 16 GiB, an 8 GiB builder (one 6000 MB build at a time, as a builder
   * gate one wide holds it) and 12000 MB of release memory.
   */
  private UUID releaseTarget(String name) throws InterruptedException {
    UUID target = UUID.randomUUID();
    TargetRows.target(target, name, 4, "client-" + name, false);
    TargetRows.memory(target, 16 * GIB, 8 * GIB);
    bearers.grant("Bearer runner-" + name, "client-" + name, "qits:target-runner");
    FakeTargetRunner runner = FakeTargetRunner.dial(base, "Bearer runner-" + name);
    runners.add(runner);
    runner.hello(4, "qits-system-runner-dot-claude-" + name);
    runner.await(Ack.class);
    runner.await(Estate.class);
    admin()
        .contentType("application/json")
        .body("{\"releaseMemory\":12000}")
        .patch(TARGETS + "/" + target)
        .then()
        .statusCode(200);
    return target;
  }

  private static RequestSpecification admin() {
    return given().header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"));
  }

  private static RequestSpecification release() {
    return given()
        .header("Authorization", ContractBearers.bearer("dev-qits-release", "qits:system"));
  }

  private static void hold(String workKey, UUID on) {
    release()
        .put("/system/api/work-volumes/" + workKey)
        .then()
        .statusCode(201)
        .body("targetId", equalTo(on.toString()));
  }

  /** An image build from git of {@code project}'s qits-x-service, 6000 MB. */
  private static Response gitBuild(String ownerRef, String workKey, UUID project) {
    return release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\""
                + ownerRef
                + "\",\"workKey\":\""
                + workKey
                + "\",\"releaseMemory\":6000,\"projectId\":\""
                + project
                + "\",\"repository\":{\"projectId\":\""
                + project
                + "\",\"name\":\"qits-x-service\"},"
                + "\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\","
                + "\"user\":\"build\",\"env\":{"
                + "\"QITS_IMAGE_BUILD_GIT_URL\":\"https://githost.qits.wohlben.eu/git/qits/qits-x-service\","
                + "\"QITS_IMAGE_BUILD_GIT_SHA\":\""
                + SHA
                + "\",\"QITS_IMAGE_BUILD_GIT_TOKEN\":\"tok\"}},"
                + "\"imageBuild\":{\"context\":\".\",\"dockerfileDir\":\"docker\","
                + "\"image\":\"registry.qits.wohlben.eu/qits/x:1\",\"push\":true}}")
        .post(LEASES);
  }

  /** An image build from the request's worktree, 6000 MB: the shape before qits-3952. */
  private static Response worktreeBuild(String ownerRef, String workKey) {
    return release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\""
                + ownerRef
                + "\",\"workKey\":\""
                + workKey
                + "\",\"releaseMemory\":6000,"
                + "\"spec\":{\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\",\"user\":\"build\"},"
                + "\"imageBuild\":{\"worktree\":\"rel/1\",\"context\":\".\",\"dockerfileDir\":\"docker\"}}")
        .post(LEASES);
  }

  private static UUID created(Response r) {
    return UUID.fromString(r.then().statusCode(201).extract().path("id"));
  }

  private static void end(UUID lease) {
    QuarkusTransaction.requiringNew()
        .run(() -> Lease.<Lease>findById(lease).state = LeaseState.ENDED);
  }

  /**
   * The user's case: six image builds of six requests whose volumes all sit on one target, three
   * release targets with a builder one build wide each. Three run at once, one per target; the
   * other three wait and follow in the order they were asked as builders free up.
   */
  @Test
  void sixGitImageBuildsRunThreeAtOnceOnePerTargetAndTheRestFollowInOrder() throws Exception {
    UUID alpha = releaseTarget("alpha");
    // Six volumes on one target: more than it admits at once since qits-3950, so they are made as
    // rows, the oldest request first.
    for (int i = 1; i <= 6; i++) {
      TargetRows.workVolume("qits-release", "rel-rr-" + i, alpha);
    }
    UUID beta = releaseTarget("beta");
    UUID gamma = releaseTarget("gamma");
    UUID project = UUID.randomUUID();

    List<UUID> builds = new ArrayList<>();
    for (int i = 1; i <= 6; i++) {
      builds.add(created(gitBuild("img-" + i, "rel-rr-" + i, project)));
      Thread.sleep(5);
    }
    allocation.pass();

    Set<UUID> on = new HashSet<>();
    for (int i = 0; i < 3; i++) {
      Lease l = TargetRows.reload(builds.get(i));
      assertEquals(LeaseState.GRANTED, l.state, "build " + (i + 1) + ": " + l.detail);
      on.add(l.targetId);
    }
    assertEquals(Set.of(alpha, beta, gamma), on, "one build on each target");
    for (int i = 3; i < 6; i++) {
      Lease l = TargetRows.reload(builds.get(i));
      assertEquals(LeaseState.QUEUED, l.state);
      assertEquals("no target's builder has 6000 MB free for an image build", l.detail);
    }

    // Each grant on another target made no volume there, and its estate entry names none.
    UUID onBeta =
        builds.subList(0, 3).stream()
            .filter(id -> beta.equals(TargetRows.reload(id).targetId))
            .findFirst()
            .orElseThrow();
    TargetAllocation.EstateEntry entry =
        allocation.estateOf(beta).leases().stream()
            .filter(e -> e.leaseId().equals(onBeta))
            .findFirst()
            .orElseThrow();
    assertNull(entry.workKey(), "an image build from git mounts no volume");
    assertEquals("qits-x-service", entry.repository());
    Estate sent =
        runners.get(1).await(
            Estate.class,
            e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(onBeta.toString())));
    LeaseEntry wire =
        sent.leases().stream()
            .filter(l -> l.leaseId().equals(onBeta.toString()))
            .findFirst()
            .orElseThrow();
    assertNull(wire.workVolume());
    assertEquals(new LeaseRepository(project.toString(), "qits-x-service"), wire.repository());
    assertNull(wire.imageBuild().worktree());
    assertEquals(
        1L,
        QuarkusTransaction.requiringNew()
            .call(() -> eu.wohlben.qits.system.targets.entity.WorkVolume.count("workKey", "rel-rr-1")),
        "the request keeps its one volume, on alpha");

    // The build on beta ends: the oldest waiting one, the fourth, takes its builder.
    end(onBeta);
    allocation.pass();
    assertEquals(LeaseState.GRANTED, TargetRows.reload(builds.get(3)).state);
    assertEquals(beta, TargetRows.reload(builds.get(3)).targetId);
    assertEquals(LeaseState.QUEUED, TargetRows.reload(builds.get(4)).state);
    assertEquals(LeaseState.QUEUED, TargetRows.reload(builds.get(5)).state);

    // Then the fifth and the sixth, in order, wherever a builder frees up.
    UUID onGamma =
        builds.subList(0, 3).stream()
            .filter(id -> gamma.equals(TargetRows.reload(id).targetId))
            .findFirst()
            .orElseThrow();
    end(onGamma);
    allocation.pass();
    assertEquals(gamma, TargetRows.reload(builds.get(4)).targetId);
    assertEquals(LeaseState.QUEUED, TargetRows.reload(builds.get(5)).state);
  }

  /**
   * The user's queue: the volume's target is busy with a build, and the next build of that request
   * goes to another release target with builder room. One that names a worktree (the shape before
   * qits-3952) still waits for the volume's target.
   */
  @Test
  void aGitImageBuildGoesElsewhereWhileAWorktreeBuildWaitsForItsVolumesTarget() throws Exception {
    UUID alpha = releaseTarget("alpha");
    hold("rel-rr-w", alpha);
    UUID beta = releaseTarget("beta");
    UUID project = UUID.randomUUID();

    UUID first = created(worktreeBuild("img-w-1", "rel-rr-w"));
    allocation.pass();
    assertEquals(alpha, TargetRows.reload(first).targetId, "pinned by its volume");

    UUID second = created(worktreeBuild("img-w-2", "rel-rr-w"));
    UUID git = created(gitBuild("img-w-git", "rel-rr-w", project));
    allocation.pass();
    Lease waiting = TargetRows.reload(second);
    assertEquals(LeaseState.QUEUED, waiting.state, "a worktree build stays on its volume's target");
    assertEquals(
        "target alpha's builder has 2192 of 8192 MB free for image builds, not 6000",
        waiting.detail);
    Lease moved = TargetRows.reload(git);
    assertEquals(LeaseState.GRANTED, moved.state, moved.detail);
    assertEquals(beta, moved.targetId);
  }

  /** An image build from git names its address, commit and token, and no worktree or export. */
  @Test
  void aGitImageBuildWithAWorktreeOrWithoutItsCommitIsRefused() throws Exception {
    UUID alpha = releaseTarget("alpha");
    hold("rel-rr-x", alpha);
    UUID project = UUID.randomUUID();
    String good =
        gitBuild("img-x-0", "rel-rr-x", project).then().statusCode(201).extract().asString();
    assertEquals(true, good.contains("qits-x-service"));
    String repo =
        ",\"projectId\":\""
            + project
            + "\",\"repository\":{\"projectId\":\""
            + project
            + "\",\"name\":\"qits-x-service\"}";
    String env =
        "\"env\":{\"QITS_IMAGE_BUILD_GIT_URL\":\"https://githost/git/a/b\",\"QITS_IMAGE_BUILD_GIT_SHA\":\""
            + SHA
            + "\",\"QITS_IMAGE_BUILD_GIT_TOKEN\":\"t\"}";
    String image = "\"image\":\"registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1\"";
    release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\"img-x-1\",\"workKey\":\"rel-rr-x\""
                + repo
                + ",\"spec\":{"
                + image
                + ",\"user\":\"b\","
                + env
                + "},\"imageBuild\":{\"worktree\":\"rel/1\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
    release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"IMAGE_BUILD\",\"ownerRef\":\"img-x-2\",\"workKey\":\"rel-rr-x\""
                + repo
                + ",\"spec\":{"
                + image
                + ",\"user\":\"b\",\"env\":{\"QITS_IMAGE_BUILD_GIT_URL\":\"https://githost/git/a/b\","
                + "\"QITS_IMAGE_BUILD_GIT_SHA\":\"main\",\"QITS_IMAGE_BUILD_GIT_TOKEN\":\"t\"}},"
                + "\"imageBuild\":{\"context\":\".\"}}")
        .post(LEASES)
        .then()
        .statusCode(400);
  }
}
