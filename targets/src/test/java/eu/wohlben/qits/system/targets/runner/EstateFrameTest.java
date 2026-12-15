package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The {@code estate} frame (qits-3371): an {@code ENDED} entry carries no spec, so failed leases
 * that wait for their owner do not fill the runner's message limit, and {@link
 * TargetRegistry#tooLarge} says when an estate is still too large for the runner.
 */
class EstateFrameTest {

  /** About the size of a rendered release checkout script. */
  private static final String SCRIPT = "echo step\n".repeat(2_400);

  private static TargetFrames frames() {
    TargetFrames frames = new TargetFrames();
    frames.objectMapper = new ObjectMapper();
    return frames;
  }

  private static String spec() throws Exception {
    return new ObjectMapper()
        .writeValueAsString(
            Map.of(
                "image",
                "registry.example/ci-slot:1",
                "user",
                "build",
                "env",
                Map.of("QITS_RELEASE_STEP", SCRIPT),
                "limits",
                Map.of("memory", "1g")));
  }

  private static TargetAllocation.EstateEntry entry(String desired) throws Exception {
    return new TargetAllocation.EstateEntry(
        UUID.randomUUID(), SlotType.RELEASE, desired, spec(), "hash-1", "rel-a-rr-1", null, 0);
  }

  private static TargetAllocation.EstateView view(List<TargetAllocation.EstateEntry> leases) {
    return new TargetAllocation.EstateView(leases, List.of(), List.of(), List.of());
  }

  @Test
  void aRunningEntryKeepsItsSpecAndAnEndedOneCarriesNone() throws Exception {
    TargetAllocation.EstateEntry running = entry("RUNNING");
    TargetAllocation.EstateEntry ended = entry("ENDED");

    Estate estate = frames().estate(view(List.of(running, ended)));

    LeaseEntry first = estate.leases().get(0);
    assertEquals(DesiredState.RUNNING, first.desired());
    assertNotNull(first.spec());
    assertEquals(SCRIPT, first.spec().env().get("QITS_RELEASE_STEP"));
    assertEquals("hash-1", first.specHash());
    LeaseEntry second = estate.leases().get(1);
    assertEquals(ended.leaseId().toString(), second.leaseId());
    assertEquals(DesiredState.ENDED, second.desired());
    assertNull(second.spec());
    assertNull(second.specHash());
    assertEquals("rel-a-rr-1", second.workVolume());
  }

  @Test
  void anEndedEntryWithoutASpecSurvivesTheWire() throws Exception {
    TargetFrames frames = frames();
    String text = frames.encodeEstate(view(List.of(entry("ENDED"))));

    Estate decoded = (Estate) frames.decode(text);

    assertEquals(1, decoded.leases().size());
    assertNull(decoded.leases().getFirst().spec());
    assertFalse(text.contains("QITS_RELEASE_STEP"));
  }

  @Test
  void tenFailedReleaseLeasesNoLongerFillTheRunnersLimit() throws Exception {
    List<TargetAllocation.EstateEntry> leases = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      leases.add(entry("ENDED"));
    }
    for (int i = 0; i < 3; i++) {
      leases.add(entry("RUNNING"));
    }
    List<TargetAllocation.EstateEntry> allRunning = new ArrayList<>();
    for (int i = 0; i < 13; i++) {
      allRunning.add(entry("RUNNING"));
    }

    assertFalse(TargetRegistry.tooLarge(frames().encodeEstate(view(leases))));
    assertFalse(
        TargetRegistry.tooLarge(frames().encodeEstate(view(allRunning))),
        "thirteen specs of this size were more than the old 256 KiB, and a runner takes them now"
            + " (qits-3566)");
  }

  @Test
  void anEstateOverTheRunnersLimitIsStillTooLarge() throws Exception {
    int perEntry = spec().length();
    List<TargetAllocation.EstateEntry> running = new ArrayList<>();
    for (int i = 0; i <= TargetRegistry.RUNNER_MESSAGE_LIMIT / perEntry; i++) {
      running.add(entry("RUNNING"));
    }

    assertTrue(TargetRegistry.tooLarge(frames().encodeEstate(view(running))));
  }

  @Test
  void theLimitIsCountedInUtf8Bytes() {
    assertFalse(TargetRegistry.tooLarge("a".repeat(TargetRegistry.RUNNER_MESSAGE_LIMIT)));
    assertTrue(TargetRegistry.tooLarge("a".repeat(TargetRegistry.RUNNER_MESSAGE_LIMIT + 1)));
    assertTrue(TargetRegistry.tooLarge("ä".repeat(TargetRegistry.RUNNER_MESSAGE_LIMIT / 2 + 1)));
  }

  /**
   * qits-3952: an IMAGE_BUILD entry carries its repository, which is what the runner keys its
   * IMAGE_BUILD_GIT policy (no work volume) on; a CI entry still carries none.
   */
  @Test
  void anImageBuildEntryCarriesItsRepository() throws Exception {
    UUID project = UUID.randomUUID();
    String build = "{\"context\":\".\",\"image\":\"registry.example/app:1\",\"push\":true}";
    TargetAllocation.EstateEntry fromGit =
        new TargetAllocation.EstateEntry(
            UUID.randomUUID(), SlotType.IMAGE_BUILD, "RUNNING", spec(), "hash-1", null, null, 0,
            "1g", null, project, "qits-ci-service", build);
    TargetAllocation.EstateEntry ci =
        new TargetAllocation.EstateEntry(
            UUID.randomUUID(), SlotType.CI, "RUNNING", spec(), "hash-2", null, null, 0, null, null,
            project, "qits-ci-service", null);

    TargetFrames frames = frames();
    Estate decoded = (Estate) frames.decode(frames.encodeEstate(view(List.of(fromGit, ci))));

    LeaseEntry image = decoded.leases().get(0);
    assertEquals(
        new eu.wohlben.qits.systemrunner.protocol.LeaseRepository(
            project.toString(), "qits-ci-service"),
        image.repository());
    assertNull(image.workVolume());
    assertNull(image.imageBuild().worktree());
    assertNull(decoded.leases().get(1).repository());
  }
}
