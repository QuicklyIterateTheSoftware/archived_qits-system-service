package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A hold may name the target a new volume goes on (qits-3964): qits-release moves a request that
 * waits on a full node to one with room. The named target takes it whatever its load; one that is
 * not available or offers no release memory is refused, and an existing volume is answered as it
 * is.
 */
@QuarkusTest
class NamedVolumeTargetTest {

  private static final String VOLUMES = "/system/api/work-volumes";
  private static final long GIB = 1024L * 1024 * 1024;

  @Inject ContractBearers bearers;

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
}
