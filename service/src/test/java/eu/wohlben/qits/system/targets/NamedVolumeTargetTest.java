package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A hold may name the target a new volume goes on (qits-3964): qits-release moves a request that
 * waits on a full node to one with room. The named target takes it while it takes one more request,
 * the bound a new request is placed by (qits-4022), and with force whatever its load; one that is
 * not available or offers no release memory is refused, and an existing volume is answered as it
 * is.
 */
@QuarkusTest
class NamedVolumeTargetTest {

  private static final String VOLUMES = "/system/api/work-volumes";
  private static final long GIB = 1024L * 1024 * 1024;

  @Inject ContractBearers bearers;

  @Inject eu.wohlben.qits.system.targets.control.WorkVolumes workVolumes;

  @TestHTTPResource("/")
  URI base;

  private UUID big;
  private UUID small;
  private UUID away;
  private FakeTargetRunner one;
  private FakeTargetRunner two;

  @BeforeEach
  void clean() throws InterruptedException {
    TargetRows.clear();
    bearers.reset();
    big = UUID.randomUUID();
    small = UUID.randomUUID();
    away = UUID.randomUUID();
    TargetRows.target(big, "big", 4, "client-big", false);
    TargetRows.target(small, "small", 4, "client-small", false);
    TargetRows.target(away, "away", 4, "client-away", false);
    for (UUID id : new UUID[] {big, small, away}) {
      TargetRows.memory(id, 16 * GIB, null);
    }
    bearers.grant("Bearer runner-big", "client-big", "qits:target-runner");
    bearers.grant("Bearer runner-small", "client-small", "qits:target-runner");
    one = connect("Bearer runner-big");
    two = connect("Bearer runner-small");
    offer(big, 12000);
    offer(small, 2000);
    offer(away, 12000);
  }

  @AfterEach
  void disarm() {
    for (FakeTargetRunner runner : new FakeTargetRunner[] {one, two}) {
      if (runner != null) {
        runner.close();
      }
    }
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

  @Test
  void aHoldThatNamesATargetPutsTheNewVolumeThere() {
    // Unnamed, the least loaded target takes it; named, the small one does.
    release().put(VOLUMES + "/rel-rr-1").then().statusCode(201).body("targetId", equalTo(big.toString()));
    release()
        .queryParam("targetId", small.toString())
        .put(VOLUMES + "/rel-rr-2")
        .then()
        .statusCode(201)
        .body("targetId", equalTo(small.toString()));
  }

  @Test
  void anExistingVolumeIsAnsweredWhereItIs() {
    release().put(VOLUMES + "/rel-rr-3").then().statusCode(201).body("targetId", equalTo(big.toString()));
    release()
        .queryParam("targetId", small.toString())
        .put(VOLUMES + "/rel-rr-3")
        .then()
        .statusCode(200)
        .body("targetId", equalTo(big.toString()));
  }

  @Test
  void aTargetThatIsNotAvailableOrUnknownIsRefused() {
    // away is not connected.
    for (String target : new String[] {away.toString(), UUID.randomUUID().toString()}) {
      release()
          .queryParam("targetId", target)
          .put(VOLUMES + "/rel-rr-4")
          .then()
          .statusCode(409)
          .body("code", equalTo("RELEASE_TARGET_UNAVAILABLE"));
    }
    release().queryParam("targetId", "not-a-uuid").put(VOLUMES + "/rel-rr-4").then().statusCode(400);
  }

  private static io.restassured.response.Response holdOn(String workKey, UUID target) {
    return release().queryParam("targetId", target.toString()).put(VOLUMES + "/" + workKey);
  }

  private static void purge(String workKey) {
    release().delete(VOLUMES + "/" + workKey).then().statusCode(202);
  }

  /** The release requests {@code target} holds provisioned, as its view says (qits-4019). */
  private static int provisioned(UUID target) {
    return admin().get("/system/api/targets/" + target).then().statusCode(200).extract()
        .path("releaseMemory.provisioned");
  }

  private static RequestSpecification admin() {
    return given().header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"));
  }

  /**
   * qits-4022, the replay of ws-proof on 2026-12-16 about 20:20 UTC: it builds three requests at
   * once and held nine, because the requests that moved there by themselves named it and the hold
   * took them whatever its load. A move is placed by the same bound as a new request: of nine moving
   * in, three are placed and six are refused; they wait unprovisioned in the one queue while every
   * other node is full, and each takes the next free place in their order. All nine finish, and the
   * node never holds more than three.
   */
  @Test
  void nineRequestsMovingOntoANodeThatBuildsThreeAtOnceAreGivenThreeAndTheRestWait() {
    // big (ws-proof): 12000 MB, three requests at the 4000 MB a request is sized at; small, the
    // other node, holds the one it builds at once
    holdOn("rel-ws-0", small).then().statusCode(201);
    admin().get("/system/api/targets/" + big).then().statusCode(200)
        .body("releaseMemory.requestsAtOnce", equalTo(3));
    Deque<String> queue = new ArrayDeque<>();
    List<String> placed = new ArrayList<>();
    for (int i = 1; i <= 9; i++) {
      String key = "rel-rr-" + i;
      var answer = holdOn(key, big);
      if (answer.statusCode() == 201) {
        placed.add(key);
      } else {
        answer.then().statusCode(409).body("code", equalTo("RELEASE_TARGET_UNAVAILABLE"))
            .body("message", containsString("as many release requests as it builds at once"));
        queue.add(key);
      }
    }
    assertEquals(List.of("rel-rr-1", "rel-rr-2", "rel-rr-3"), placed);
    assertEquals(6, queue.size());
    assertEquals(3, provisioned(big));
    // Refused by name, each waits unprovisioned: every node is full.
    for (String key : queue) {
      release().put(VOLUMES + "/" + key).then().statusCode(409)
          .body("code", equalTo("RELEASE_TARGETS_BUSY"));
    }
    // Each request that finishes frees a place, which the first that waits takes.
    List<String> finished = new ArrayList<>();
    Deque<String> running = new ArrayDeque<>(placed);
    while (!running.isEmpty()) {
      String done = running.poll();
      purge(done);
      finished.add(done);
      String next = queue.poll();
      if (next != null) {
        release().put(VOLUMES + "/" + next).then().statusCode(201)
            .body("targetId", equalTo(big.toString()));
        running.add(next);
        for (String waits : queue) {
          release().put(VOLUMES + "/" + waits).then().statusCode(409)
              .body("code", equalTo("RELEASE_TARGETS_BUSY"));
        }
      }
      assertTrue(provisioned(big) <= 3, "ws-proof holds more than it builds at once");
    }
    assertEquals(9, finished.size(), "every request finished: " + finished);
    assertEquals(0, provisioned(big));
  }

  /**
   * qits-4022: a person may move a request onto a node that holds as many requests as it builds at
   * once, by name and with force; without force it is refused with the reason.
   */
  @Test
  void aForcedHoldByNameExceedsTheBound() {
    for (String key : List.of("rel-rr-1", "rel-rr-2", "rel-rr-3")) {
      holdOn(key, big).then().statusCode(201);
    }
    holdOn("rel-rr-4", big).then().statusCode(409)
        .body("code", equalTo("RELEASE_TARGET_UNAVAILABLE"))
        .body("message", containsString("with force to exceed it"));
    release()
        .queryParam("targetId", big.toString())
        .queryParam("force", true)
        .put(VOLUMES + "/rel-rr-4")
        .then()
        .statusCode(201)
        .body("targetId", equalTo(big.toString()));
    assertEquals(4, provisioned(big));
    // Force does not place on a target that is not available.
    release()
        .queryParam("targetId", away.toString())
        .queryParam("force", true)
        .put(VOLUMES + "/rel-rr-5")
        .then()
        .statusCode(409)
        .body("code", equalTo("RELEASE_TARGET_UNAVAILABLE"));
  }

  /**
   * qits-4037, the 2026-12-17 11:20 case: qlana-rr-56 waited at a gate on qits-laptop (one request
   * at once) and counted there no longer, so qplam-rr-48 was given the place. When qlana-rr-56
   * resumes, its lease is refused: the laptop never holds two. It moves to a node with a free
   * place, or waits in the queue when none has one.
   */
  @Test
  void aRequestThatResumesOntoItsFullNodeIsRefusedAndMovesOrWaits() {
    admin().get("/system/api/targets/" + small).then().statusCode(200)
        .body("releaseMemory.requestsAtOnce", equalTo(1));
    holdOn("rel-lana-56", small).then().statusCode(201);
    lease("rel-lana-56-c1", "rel-lana-56").then().statusCode(201);
    // A second container of a request that counts is not refused.
    lease("rel-lana-56-c2", "rel-lana-56").then().statusCode(201);
    endLeases("rel-lana-56");
    assertEquals(0, provisioned(small), "a request at a gate counts nowhere");
    holdOn("rel-plam-48", small).then().statusCode(201);
    lease("rel-plam-48-c1", "rel-plam-48").then().statusCode(201);
    assertEquals(1, provisioned(small));

    lease("rel-lana-56-c3", "rel-lana-56").then().statusCode(409)
        .body("code", equalTo("RELEASE_TARGET_UNAVAILABLE"))
        .body("message", containsString("counts on it no longer"));
    assertEquals(1, provisioned(small), "the laptop never holds two");

    // Every node full: it gives its volume back and waits in the queue.
    for (String key : List.of("rel-ws-1", "rel-ws-2", "rel-ws-3")) {
      holdOn(key, big).then().statusCode(201);
    }
    purge("rel-lana-56");
    workVolumes.onVolumes(small, List.of()); // the laptop's runner removed it
    release().put(VOLUMES + "/rel-lana-56").then().statusCode(409)
        .body("code", equalTo("RELEASE_TARGETS_BUSY"));
    // A place frees on big: the request that waits is held there, and runs.
    purge("rel-ws-3");
    release().put(VOLUMES + "/rel-lana-56").then().statusCode(201)
        .body("targetId", equalTo(big.toString()));
    lease("rel-lana-56-c4", "rel-lana-56").then().statusCode(201);
    assertEquals(3, provisioned(big));
    assertEquals(1, provisioned(small));
  }

  private static io.restassured.response.Response lease(String ownerRef, String workKey) {
    return release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"RELEASE\",\"ownerRef\":\""
                + ownerRef
                + "\",\"workKey\":\""
                + workKey
                + "\",\"releaseMemory\":0,\"spec\":{\"image\":\""
                + ReleaseLeasesTest.RELEASE_IMAGE
                + "\",\"user\":\"1001\"}}")
        .post("/system/api/leases");
  }

  /** Ends every lease of {@code workKey}, as when its container ends at a gate. */
  private static void endLeases(String workKey) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (Lease l : Lease.<Lease>list("workKey", workKey)) {
                l.state = LeaseState.ENDED;
              }
            });
  }
}
