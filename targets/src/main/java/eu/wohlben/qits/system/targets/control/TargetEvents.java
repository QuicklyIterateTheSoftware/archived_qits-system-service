package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.eventstream.CausationScope;
import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.eventstream.QitsEventBus;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.events.TargetConnectionChanged;
import eu.wohlben.qits.system.targets.events.TargetDeleted;
import eu.wohlben.qits.system.targets.events.TargetExecChanged;
import eu.wohlben.qits.system.targets.events.TargetLeaseChanged;
import eu.wohlben.qits.system.targets.events.TargetLoginChanged;
import eu.wohlben.qits.system.targets.events.TargetOomKilled;
import eu.wohlben.qits.system.targets.events.TargetUsageChanged;
import eu.wohlben.qits.system.targets.projects.ProjectSlugs;
import io.quarkus.arc.Arc;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.arc.ManagedContext;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.jboss.logging.Logger;

/**
 * The targets module's five events, handed to {@link QitsEventBus} on a thread of their own — never
 * on the caller's, which may still be inside the transaction that made the change, and never in a
 * way that can fail it. qits-workspaces-service's {@code EventstreamLifecycleAnnouncer}, kept in
 * shape: the causation of the caller is captured here and carried over.
 *
 * <p>{@code QitsEventBus.publish} serializes these with Jackson, which the native-image build
 * cannot see through: the only JAX-RS-declared types it discovers reflection for are return types,
 * and an event handed to the bus is neither. {@link EventWireReflection} is where that
 * registration lives now — for these five records, the PUT body ({@code EventEnvelope}) and the
 * canonical mix-in together, so there is one place a new wire type joins rather than two to keep in
 * sync. Without it the native binary logs "could not be published or recorded" for every lease or
 * login or connection change while every JVM test stays green, because the JVM needs no such registration.
 */
@ApplicationScoped
public class TargetEvents {

  private static final Logger LOG = Logger.getLogger(TargetEvents.class);

  private static final long DRAIN_SECONDS = 5;

  @Inject QitsEventBus bus;

  @Inject ProjectSlugs projectSlugs;

  private final ExecutorService publisher =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "system-targets-events");
            t.setDaemon(true);
            return t;
          });

  /**
   * {@link TargetLeaseChanged} for {@code lease} as it is now, naming the slug of the project the
   * lease belongs to (qits-2907). Which project is read off the row here, on the caller's thread;
   * the slug is resolved on the publisher's, so a read of qits-projects never sits inside the
   * caller's transaction.
   */
  public void leaseChanged(Lease lease) {
    UUID project = ProjectSlugs.projectOf(lease);
    announce(
        new TargetLeaseChanged(
                lease.id.toString(),
                lease.ownerApp,
                lease.ownerRef,
                lease.slotType.name(),
                lease.targetId == null ? null : lease.targetId.toString(),
                lease.state.name(),
                lease.exitCode,
                lease.detail,
                lease.oomKills,
                lease.oomScope(),
                Instant.now())
            .withTargetName(targetNameOf(lease.targetId))
            .withOomKilled(lease.oomKilled),
        project == null
            ? UnaryOperator.identity()
            : event ->
                ((TargetLeaseChanged) event).withProjectId(projectSlugs.slugOf(project)));
  }

  /** {@link TargetExecChanged}: a command in a RELEASE lease reached a terminal state. */
  public void execChanged(Lease lease, LeaseExec exec) {
    announce(
        new TargetExecChanged(
            lease.id.toString(),
            exec.id.toString(),
            lease.ownerApp,
            lease.ownerRef,
            exec.workKey,
            exec.state,
            exec.exitCode,
            exec.oomKilled,
            exec.detail,
            Instant.now()));
  }

  /**
   * The name of the target a lease runs on, the readable twin of its {@code targetId} (qits-2956):
   * read here, on the caller's thread, inside its transaction or a short one. Null while the lease
   * has no target, when the target is gone, or when it cannot be read, so the event is never held
   * back for want of a name.
   */
  private static String targetNameOf(UUID targetId) {
    if (targetId == null) {
      return null;
    }
    try {
      // Joined to the caller's transaction where there is one, else a short one of its own: the
      // allocation pass publishes its GRANTED changes after its transaction ended (qits-2956).
      return QuarkusTransaction.joiningExisting()
          .call(
              () -> {
                Target target = Target.findById(targetId);
                return target == null ? null : target.name;
              });
    } catch (RuntimeException unreadable) {
      LOG.debugf("no target name for %s: %s", targetId, unreadable.toString());
      return null;
    }
  }

  /**
   * {@link TargetOomKilled}: the target's node counter rose by {@code delta} (qits-1818), naming
   * each project by its slug (qits-2956). The slugs are resolved on the publisher's thread, as for
   * a lease; a project whose slug cannot be had keeps its id. {@code credited} are the leases the
   * same inventory credited with a kill (qits-3739), named as {@code leaseIds}; none is an empty list.
   */
  public void oomKilled(Targets.MemoryRecorded recorded, List<UUID> credited) {
    Target target = recorded.target();
    List<UUID> projects = recorded.projectIds();
    announce(
        new TargetOomKilled(
            target.id,
            target.name,
            target.nodeOomKills,
            target.kernelOomKills,
            recorded.delta(),
            projects.stream().map(UUID::toString).toList(),
            credited == null ? List.of() : credited.stream().map(UUID::toString).toList(),
            Instant.now()),
        projects.isEmpty()
            ? UnaryOperator.identity()
            : event -> ((TargetOomKilled) event).withProjectIds(slugsOf(projects)));
  }

  /** Each project's slug, or its id where there is none to be had (qits-2956). */
  private List<String> slugsOf(List<UUID> projects) {
    return projects.stream()
        .map(
            project -> {
              String slug = projectSlugs.slugOf(project);
              return slug == null ? project.toString() : slug;
            })
        .distinct()
        .toList();
  }

  /** {@link TargetLoginChanged} for {@code target} as it is now. */
  public void loginChanged(Target target, String checkedAt) {
    announce(
        new TargetLoginChanged(
            target.id.toString(),
            target.name,
            target.loginClaude == null ? null : target.loginClaude.name(),
            target.loginKimi == null ? null : target.loginKimi.name(),
            checkedAt,
            Instant.now()));
  }

  /**
   * {@link TargetConnectionChanged}: the target's connection state changed to {@code
   * connectionState}; {@code connected} is whether it is served (CONNECTED).
   * The registry decides when ({@code TargetRegistry}), comparing before and after each change to
   * its sessions; this only says it.
   */
  public void connectionChanged(
      UUID targetId,
      String targetName,
      boolean connected,
      String connectionState,
      String upgradingTo,
      String runnerVersion) {
    announce(
        new TargetConnectionChanged(
            targetId.toString(),
            targetName,
            connected,
            connectionState,
            upgradingTo,
            runnerVersion,
            Instant.now()));
  }

  /**
   * {@link TargetDeleted}: {@code target} was decommissioned (qits-2022). Called once {@code
   * registry.deleted} and the client decommission have both succeeded; the controller publishes
   * nothing for a delete that answered 404.
   */
  public void targetDeleted(UUID targetId, String targetName) {
    announce(new TargetDeleted(targetId.toString(), targetName, Instant.now()));
  }

  /**
   * {@link TargetUsageChanged}: a target's node reported its live use (qits-3963). {@link
   * TargetUsages} decides when; this only says it.
   */
  public void usageChanged(UUID targetId, String targetName, TargetUsages.Sample sample) {
    announce(
        new TargetUsageChanged(
            targetId.toString(),
            targetName,
            sample.cpuBusyPercent(),
            sample.cpuCount(),
            sample.memoryUsedBytes(),
            sample.memoryTotalBytes(),
            sample.diskUsedBytes(),
            sample.diskTotalBytes(),
            sample.sampledAt(),
            Instant.now()));
  }

  void announce(QitsEvent event) {
    announce(event, UnaryOperator.identity());
  }

  /**
   * {@code event}, completed by {@code complete} on the publisher's thread — a step that may read a
   * peer, kept off the caller's. A {@code complete} that throws publishes {@code event} as it is.
   */
  private void announce(QitsEvent event, UnaryOperator<QitsEvent> complete) {
    UUID parent = CausationScope.current();
    try {
      publisher.execute(() -> publish(completed(event, complete), parent));
    } catch (RejectedExecutionException stopped) {
      LOG.warnf("%s %s not published: this process is stopping", event.signature(), event.eventId());
    }
  }

  private static QitsEvent completed(QitsEvent event, UnaryOperator<QitsEvent> complete) {
    try {
      return complete.apply(event);
    } catch (RuntimeException e) {
      LOG.warnf("%s %s published incomplete: %s", event.signature(), event.eventId(), e.toString());
      return event;
    }
  }

  private void publish(QitsEvent event, UUID parent) {
    ManagedContext requestContext = Arc.container().requestContext();
    boolean activated = !requestContext.isActive();
    if (activated) {
      requestContext.activate();
    }
    try {
      bus.publish(event, parent);
    } catch (RuntimeException e) {
      LOG.warnf("%s %s not published: %s", event.signature(), event.eventId(), e.toString());
    } finally {
      if (activated) {
        requestContext.terminate();
      }
    }
  }

  @PreDestroy
  void drain() {
    publisher.shutdown();
    try {
      if (!publisher.awaitTermination(DRAIN_SECONDS, TimeUnit.SECONDS)) {
        LOG.warnf(
            "%d target event(s) still queued after %ds; dropped",
            publisher.shutdownNow().size(), DRAIN_SECONDS);
      }
    } catch (InterruptedException e) {
      publisher.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
