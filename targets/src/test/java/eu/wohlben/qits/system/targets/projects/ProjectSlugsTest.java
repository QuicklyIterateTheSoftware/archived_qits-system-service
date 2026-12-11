package eu.wohlben.qits.system.targets.projects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.SlotType;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** qits-2907: which project a lease belongs to, and how its id becomes the slug an event names. */
class ProjectSlugsTest {

  private static final UUID QITS = UUID.fromString("8273c743-e0bb-4d93-90d4-391aa10d9151");

  private final List<ProjectListing.Project> listing = new ArrayList<>();
  private int reads;
  private RuntimeException failure;
  private Instant now = Instant.parse("2026-11-30T20:00:00Z");
  private ProjectSlugs slugs;

  @BeforeEach
  void setUp() {
    slugs = new ProjectSlugs();
    slugs.listing =
        () -> {
          reads++;
          if (failure != null) {
            throw failure;
          }
          return List.copyOf(listing);
        };
    slugs.clock =
        new Clock() {
          @Override
          public ZoneOffset getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now;
          }
        };
    listing.add(new ProjectListing.Project(QITS.toString(), "qits"));
  }

  @Test
  void aLeaseThatStatesItsProjectBelongsToIt() {
    assertEquals(QITS, ProjectSlugs.projectOf(lease(SlotType.WORKSPACE, "qits-workspaces", "385", QITS)));
    assertEquals(
        QITS,
        ProjectSlugs.projectOf(
            lease(SlotType.AGENT, "qits-agents", UUID.randomUUID().toString(), QITS)));
  }

  @Test
  void aDeskLeaseOfQitsProjectsBelongsToTheProjectItsOwnerRefNames() {
    assertEquals(QITS, ProjectSlugs.projectOf(lease(SlotType.DESK, "qits-projects", QITS.toString(), null)));
    assertEquals(
        QITS,
        ProjectSlugs.projectOf(lease(SlotType.DESK, "qits-projects-goservice", QITS.toString(), null)));
    assertNull(ProjectSlugs.projectOf(lease(SlotType.DESK, "qits-projects", "not-an-id", null)));
    assertNull(
        ProjectSlugs.projectOf(lease(SlotType.DESK, "qits-projects-goservice", "not-an-id", null)));
  }

  @Test
  void aLeaseNoProjectOwnsBelongsToNone() {
    assertNull(ProjectSlugs.projectOf(lease(SlotType.CI, "qits-ci", QITS.toString(), null)));
    assertNull(ProjectSlugs.projectOf(lease(SlotType.AGENT, "qits-agents", QITS.toString(), null)));
  }

  @Test
  void anIdIsNamedByItsSlugAndTheListingIsReadOnce() {
    assertEquals("qits", slugs.slugOf(QITS));
    assertEquals("qits", slugs.slugOf(QITS));
    assertEquals(1, reads);
    assertNull(slugs.slugOf(null));
    assertEquals(1, reads);
  }

  @Test
  void anUnknownProjectRereadsTheListingAtMostOncePerFloor() {
    assertEquals("qits", slugs.slugOf(QITS));
    UUID fresh = UUID.randomUUID();
    listing.add(new ProjectListing.Project(fresh.toString(), "fresh"));

    assertNull(slugs.slugOf(fresh));
    assertEquals(1, reads);

    now = now.plus(ProjectSlugs.REFRESH_FLOOR);
    assertEquals("fresh", slugs.slugOf(fresh));
    assertEquals(2, reads);
  }

  @Test
  void anUnreachableListingIsNoSlugAndIsAskedAgainOnlyAfterTheFloor() {
    failure = new IllegalStateException("qits-projects is down");
    assertNull(slugs.slugOf(QITS));
    assertNull(slugs.slugOf(QITS));
    assertEquals(1, reads);

    failure = null;
    now = now.plus(ProjectSlugs.REFRESH_FLOOR);
    assertEquals("qits", slugs.slugOf(QITS));
  }

  private static Lease lease(SlotType type, String ownerApp, String ownerRef, UUID projectId) {
    Lease lease = new Lease();
    lease.slotType = type;
    lease.ownerApp = ownerApp;
    lease.ownerRef = ownerRef;
    lease.projectId = projectId;
    return lease;
  }
}
