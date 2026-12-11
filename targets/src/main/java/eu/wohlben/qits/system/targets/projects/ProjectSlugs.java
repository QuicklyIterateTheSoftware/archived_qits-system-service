package eu.wohlben.qits.system.targets.projects;

import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.SlotType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The project a lease's {@code TargetLeaseChanged} names (qits-2907): the SLUG of the project the
 * lease belongs to, the value the events store filters a project's events by ({@code
 * attr=projectid=<slug>}) and the logical id epic qits-2909 rules every event names a project by.
 *
 * <p><b>Which project a lease belongs to</b> is {@link #projectOf}: its own {@code project_id} when
 * the owner stated one at {@code POST /leases} (qits-workspaces does for a WORKSPACE lease,
 * qits-agents for an AGENT lease), else, for a DESK lease qits-projects owns, its {@code ownerRef} —
 * qits-projects names a desk lease by the project's id. Any other lease — a CI slot, which no
 * project owns here — names none.
 *
 * <p>The id becomes the slug through {@link ProjectListing}, read once and kept; an id the listing
 * does not know triggers one re-read, at most every {@link #REFRESH_FLOOR}, failed reads included.
 * <b>It never throws</b>: an unreachable qits-projects or an unknown project is null, and the event
 * goes out without a project, as it did before this class existed.
 */
@ApplicationScoped
public class ProjectSlugs {

  private static final Logger LOG = Logger.getLogger(ProjectSlugs.class);

  /** The owners that name a DESK lease by its project's id. */
  static final Set<String> DESK_OWNERS = Set.of("qits-projects", "qits-projects-goservice");

  /** The least time between two listing reads caused by an unknown project. */
  static final Duration REFRESH_FLOOR = Duration.ofMinutes(1);

  @Inject ProjectListing listing;

  Clock clock = Clock.systemUTC();

  /** Project id → slug; null until the first successful read. */
  private volatile Map<String, String> slugs;

  private Instant lastRead = Instant.EPOCH;

  /** The id of the project {@code lease} belongs to, or null — see the class javadoc. */
  public static UUID projectOf(Lease lease) {
    if (lease.projectId != null) {
      return lease.projectId;
    }
    if (lease.slotType == SlotType.DESK
        && lease.ownerApp != null
        && DESK_OWNERS.contains(lease.ownerApp)) {
      try {
        return lease.ownerRef == null ? null : UUID.fromString(lease.ownerRef);
      } catch (IllegalArgumentException notAnId) {
        return null;
      }
    }
    return null;
  }

  /** The slug of project {@code projectId}, or null when there is none to be had. */
  public String slugOf(UUID projectId) {
    if (projectId == null) {
      return null;
    }
    String key = projectId.toString();
    Map<String, String> known = slugs;
    if (known != null && known.containsKey(key)) {
      return known.get(key);
    }
    known = refresh(known);
    return known == null ? null : known.get(key);
  }

  /** Forgets the listing — for the suite, whose listing changes between tests. */
  public synchronized void reset() {
    slugs = null;
    lastRead = Instant.EPOCH;
  }

  private synchronized Map<String, String> refresh(Map<String, String> seen) {
    if (slugs != seen) {
      return slugs;
    }
    Instant now = clock.instant();
    if (now.isBefore(lastRead.plus(REFRESH_FLOOR))) {
      return slugs;
    }
    lastRead = now;
    try {
      Map<String, String> fresh = new HashMap<>();
      for (ProjectListing.Project project : listing.projects()) {
        fresh.put(project.id(), project.slug());
      }
      slugs = Map.copyOf(fresh);
    } catch (RuntimeException e) {
      LOG.warnf("Reading qits-projects' listing for lease event project slugs failed: %s", e.toString());
    }
    return slugs;
  }
}
