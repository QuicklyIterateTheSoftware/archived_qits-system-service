package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.system.targets.entity.SlotType;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@link Leases#requireRepository} and {@link Leases#requireReleaseMemory} on a repository
 * (qits-3545, qits-3952): a RELEASE lease names the repository it is for; an IMAGE_BUILD lease that
 * names one builds from the git host, with no work volume, so it takes no workKey and its
 * imageBuild names no worktree and no outputDir; no other type names one.
 */
class LeaseRepositoryTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final UUID PROJECT = UUID.randomUUID();

  private static JsonNode json(String body) throws Exception {
    return JSON.readTree(body);
  }

  private static Leases.NewLease lease(
      SlotType type, String workKey, Integer releaseMemory, JsonNode imageBuild) {
    return new Leases.NewLease(
        type,
        "ref",
        PROJECT,
        workKey,
        0,
        null,
        null,
        null,
        null,
        false,
        releaseMemory,
        new Leases.Repository(PROJECT, "qits-ci-service"),
        imageBuild);
  }

  private static TargetRefusal refused(Leases.NewLease request) {
    return assertThrows(TargetRefusal.class, () -> Leases.requireRepository(request));
  }

  @Test
  void aFromGitImageBuildNamesARepositoryAndNoWorkKey() throws Exception {
    Leases.NewLease fromGit =
        lease(SlotType.IMAGE_BUILD, null, 4000, json("{\"context\":\".\",\"image\":\"r/a:1\"}"));
    assertTrue(Leases.fromGit(fromGit));
    assertDoesNotThrow(() -> Leases.requireRepository(fromGit));
    // It needs no work key for its release memory either: it has no volume.
    assertDoesNotThrow(() -> Leases.requireReleaseMemory(fromGit));
    assertDoesNotThrow(
        () -> Leases.requireReleaseMemory(lease(SlotType.IMAGE_BUILD, null, null, null)));
  }

  @Test
  void aFromGitImageBuildNamesNoWorkKeyWorktreeOrOutputDir() throws Exception {
    TargetRefusal workKey =
        refused(lease(SlotType.IMAGE_BUILD, "rel-rr-1", 4000, json("{\"context\":\".\"}")));
    assertEquals(400, workKey.status());
    assertEquals(
        "An IMAGE_BUILD lease that names a repository builds from the git host and keeps no work"
            + " volume, so it takes no workKey",
        workKey.getMessage());

    TargetRefusal worktree =
        refused(
            lease(
                SlotType.IMAGE_BUILD,
                null,
                4000,
                json("{\"worktree\":\"worktrees/fold\",\"context\":\".\"}")));
    assertEquals(400, worktree.status());
    assertTrue(worktree.getMessage().contains("no worktree"), worktree.getMessage());

    TargetRefusal outputDir =
        refused(
            lease(SlotType.IMAGE_BUILD, null, 4000, json("{\"context\":\".\",\"outputDir\":\"out\"}")));
    assertEquals(400, outputDir.status());
    assertTrue(outputDir.getMessage().contains("no outputDir"), outputDir.getMessage());
  }

  @Test
  void aMalformedImageBuildIsLeftToItsOwnCheck() throws Exception {
    for (JsonNode build : new JsonNode[] {null, json("\"worktrees/fold\""), json("[1]")}) {
      Leases.NewLease request = lease(SlotType.IMAGE_BUILD, null, 4000, build);
      assertDoesNotThrow(() -> Leases.requireRepository(request));
      TargetRefusal own =
          assertThrows(TargetRefusal.class, () -> Leases.requireImageBuild(request));
      assertEquals("An IMAGE_BUILD lease needs an imageBuild object", own.getMessage());
    }
  }

  @Test
  void anImageBuildWithoutARepositoryStillNeedsItsWorkKey() throws Exception {
    Leases.NewLease volume =
        new Leases.NewLease(
            SlotType.IMAGE_BUILD,
            "ref",
            PROJECT,
            null,
            0,
            null,
            null,
            null,
            null,
            false,
            4000,
            null,
            json("{\"worktree\":\"worktrees/fold\"}"));
    assertFalse(Leases.fromGit(volume));
    assertEquals(
        400, assertThrows(TargetRefusal.class, () -> Leases.requireReleaseMemory(volume)).status());
  }

  @Test
  void aFromGitImageBuildIsHeldToTheSameNameAndProjectChecks() throws Exception {
    Leases.NewLease otherProject =
        new Leases.NewLease(
            SlotType.IMAGE_BUILD,
            "ref",
            PROJECT,
            null,
            0,
            null,
            null,
            null,
            null,
            false,
            4000,
            new Leases.Repository(UUID.randomUUID(), "qits"),
            json("{\"context\":\".\"}"));
    TargetRefusal forbidden = refused(otherProject);
    assertEquals(403, forbidden.status());
    assertEquals(TargetRefusal.REPOSITORY_NOT_IN_PROJECT, forbidden.code());

    Leases.NewLease badName =
        new Leases.NewLease(
            SlotType.IMAGE_BUILD,
            "ref",
            PROJECT,
            null,
            0,
            null,
            null,
            null,
            null,
            false,
            4000,
            new Leases.Repository(PROJECT, "qits.git"),
            json("{\"context\":\".\"}"));
    assertEquals(400, refused(badName).status());
  }

  @Test
  void noOtherTypeNamesARepository() {
    for (SlotType type :
        List.of(SlotType.CI, SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      TargetRefusal refusal = refused(lease(type, null, null, null));
      assertEquals(400, refusal.status(), type.name());
      assertEquals("Only a RELEASE or IMAGE_BUILD lease names a repository", refusal.getMessage());
    }
    assertDoesNotThrow(
        () -> Leases.requireRepository(lease(SlotType.RELEASE, "rel-rr-1", 0, null)));
  }
}
