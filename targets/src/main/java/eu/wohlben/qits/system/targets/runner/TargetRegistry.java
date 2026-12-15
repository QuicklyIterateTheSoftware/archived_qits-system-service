package eu.wohlben.qits.system.targets.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.mirrornode.image.MirrorNodeImage;
import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Hello;
import eu.wohlben.qits.runner.protocol.Quarantined;
import eu.wohlben.qits.runner.protocol.Reinstated;
import eu.wohlben.qits.runner.protocol.Retire;
import eu.wohlben.qits.runner.protocol.RunnerCapabilities;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import eu.wohlben.qits.runner.protocol.RunnerWire;
import eu.wohlben.qits.runner.protocol.Upgrade;
import eu.wohlben.qits.system.targets.control.LeaseSpecs;
import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.TargetEvents;
import eu.wohlben.qits.system.targets.control.TargetPresence;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.system.targets.control.WorkVolumes;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.issues.LoginIssues;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.ExecExited;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.HealthChecked;
import eu.wohlben.qits.systemrunner.protocol.Inventory;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import eu.wohlben.qits.systemrunner.protocol.LoginState;
import eu.wohlben.qits.systemrunner.protocol.NodeMemory;
import eu.wohlben.qits.systemrunner.protocol.ProbeLogin;
import eu.wohlben.qits.systemrunner.protocol.SignInProgress;
import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerAck;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCapabilities;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import io.quarkus.runtime.Startup;
import io.quarkus.scheduler.Scheduled;
import io.quarkus.websockets.next.CloseReason;
import io.quarkus.websockets.next.WebSocketConnection;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * Every target runner holding a socket to this process: one {@link Session} per connection, what
 * each was told, and what each reported. {@link TargetRunnerSocket} owns the WebSocket lifecycle and
 * forwards frames here — the {@code CiRunnerSocket}/{@code CiRunnerRegistry} split every runner host
 * on the estate keeps, with qits-projects-service's {@code DeskRunnerRegistry} as the shape: <b>the
 * server pushes an {@code estate}, the runner answers with an {@code inventory}</b>. There are no
 * pull frames ({@code reserve}, {@code backlog}): {@link TargetAllocation} decides, and the estate
 * carries the decision.
 *
 * <p><b>A session is one connection; a target has at most one per version.</b> A second connection
 * that says {@code hello} in the same version replaces the first, closed 1008 {@link
 * #ALREADY_CONNECTED}. A runner not at the pin ({@link TargetPins}) is sent {@link Upgrade} and
 * {@code ack{slots: 0}} and drains; once its successor says {@code hello} at the pin every other
 * connection of the target is sent {@link Retire}. Lease containers outlive the runner process, so
 * the successor's {@code inventory} reports the same leases.
 *
 * <p><b>What a greeted connection is told, in order</b>: {@code ack} with the slot images, the probe
 * image, the registry mirrors and the node mirror ({@link #nodeMirror}, qits-3003) — {@code slots}
 * 0 while quarantined, followed by {@code
 * quarantined} — then {@code estate}; and {@code healthCheck} when the target awaits its first one
 * or is the first connection after a drop, inside the reconnect grace or past it ({@link
 * TargetHealth}, qits-3565). The estate is sent again on every change ({@link
 * #estateChanged}) and every {@code estate-interval}, always from a successful read: the runner
 * removes whatever is not on it.
 *
 * <p><b>A dropped runner is still present for {@code qits.system.targets.reconnect-grace}</b>
 * ({@link #present}): its leases are left exactly as they are (they run on the node whatever this
 * socket does), and a socket inside the grace is not a comeback: it quarantines nothing, and is only
 * asked for a health check (qits-3565). One after it is, and is quarantined until a health check
 * passes. A disconnected target is granted nothing. Once the grace has passed
 * its GRANTED leases without a work key go back to QUEUED ({@code LeaseEndingDeadline}, qits-1829):
 * nothing was started for them, so nothing would ever report them. Its RUNNING CI and RELEASE, its
 * GRANTED leases with a work key (qits-3565) and its ENDING leases are left as they are for {@code qits.system.leases.absent-deadline}, counted from {@link
 * #absentSince}, and settled after it (qits-2227); its RUNNING WORKSPACE, DESK and AGENT leases for good. A process that just started has seen no
 * runner yet, and counts each from its own start — the grace and the absent deadline alike.
 *
 * <p><b>Sign-in.</b> {@code loginState} is written to the row ({@link Targets#recordLogin}) and
 * announced when it changed; the login commands are rendered only once one has arrived on the
 * current connection ({@link #loginStateSeen}), the proof the probe image is on the node. A
 * harness sign-in runs on the serving connection and reports {@code signInProgress} ({@link
 * TargetSignIns}); a connection that closes fails whatever it was signing in.
 *
 * <p><b>Whether a target is served is announced when it FLIPS</b> ({@code TargetConnectionChanged},
 * qits-1674): {@link #connected} is read after every change to a target's sessions — a {@code
 * hello}, a close, a delete, a re-registration — and compared with what was last announced ({@link
 * #announceConnection}), never inferred from which change it was. A {@code hello} at the pin on a
 * target nobody served says {@code true}; the close of its last serving connection, or a serving
 * connection's {@code hello} at another version (it drains), says {@code false}. A handover — a
 * re-dialled runner replacing its connection, or a runner at the pin succeeding one being upgraded
 * while the other serves — keeps the target served at every comparison and says nothing. Comparing
 * the outcome rather than the path is what keeps {@code onHello}'s early returns (an upgrade, an
 * unconfigured runner image) and {@code settle}'s replacement from each needing a rule of their own;
 * a comparison made while a {@code hello} is still in flight is deferred to the one it ends with.
 * What is compared is the {@link ConnectionState} (qits-3630), so a runner that drains to upgrade
 * is announced UPGRADING, not merely not served, and its last close after that is announced too.
 */
@Startup
@ApplicationScoped
public class TargetRegistry implements TargetPresence {

  private static final Logger LOG = Logger.getLogger(TargetRegistry.class);

  public static final int CLOSE_POLICY = RunnerWire.CLOSE_POLICY_VIOLATION;

  public static final String ALREADY_CONNECTED = "ALREADY_CONNECTED";

  /**
   * The close reason of a connection whose client was replaced by a re-registration (qits-1579).
   * Deliberately not {@link RunnerWire.CloseReason#RUNNER_DELETED}: the target lives on, and the
   * runner must not remove its namespace from the node, which the new runner takes over.
   */
  public static final String REREGISTERED = "REREGISTERED";

  /**
   * The close reason of a connection that sent no frame for {@code
   * qits.system.targets.silence-limit} (qits-2944). Any close but {@link
   * RunnerWire.CloseReason#RUNNER_DELETED} has a live runner dial again.
   */
  public static final String SILENT = "SILENT";

  static final Duration SEND_TIMEOUT = Duration.ofSeconds(30);

  static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

  static final Duration SEEN_INTERVAL = Duration.ofMinutes(1);

  @Inject TargetFrames frames;

  @Inject Targets targets;

  @Inject Leases leases;

  @Inject WorkVolumes workVolumes;

  @Inject TargetAllocation allocation;

  @Inject TargetEvents events;

  @Inject TargetPins pins;

  @Inject TargetAddresses addresses;

  @Inject TargetsConfig config;

  @Inject TargetHealth health;

  @Inject ProbeImages probeImages;

  @Inject TargetSignIns signIns;

  @Inject TargetDocker docker;

  @Inject TargetExec execs;

  @Inject LeaseCommands commands;

  @Inject LoginIssues loginIssues;

  @Inject ObjectMapper objectMapper;

  private final ConcurrentHashMap<UUID, List<Session>> sessions = new ConcurrentHashMap<>();

  private final AtomicLong admitted = new AtomicLong();

  private final ConcurrentHashMap<UUID, Instant> connectedSince = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<UUID, Instant> droppedAt = new ConcurrentHashMap<>();

  /**
   * When this registry began: the drop of every target it has not seen since (qits-1829). The bean
   * is created at boot ({@code @Startup}), so this is the process's start and a restart does not
   * push the absent deadline out to whenever the registry was first used (qits-2227).
   */
  private final Instant started = Instant.now();

  /**
   * The targets last announced as served or upgrading, with the version their runner said; absent
   * is last announced as disconnected (or never). Changed only inside {@link #announceConnection}'s
   * {@code compute}, which is what makes two racing changes to one target announce a flip once.
   */
  private final ConcurrentHashMap<UUID, Announced> announced = new ConcurrentHashMap<>();

  /**
   * What was announced for a target: its state (never DISCONNECTED: that one is absent), and the
   * runner version its serving or draining connection said.
   */
  private record Announced(ConnectionState state, String runnerVersion) {}

  private final ScheduledExecutorService pushes =
      Executors.newScheduledThreadPool(
          2,
          r -> {
            Thread t = new Thread(r, "system-targets-push");
            t.setDaemon(true);
            return t;
          });

  /** One runner's connection. */
  public static final class Session {

    private final UUID targetId;
    private final String targetName;
    /** The client the connection's bearer named: the target's client when it was admitted. */
    private final String clientId;
    private final WebSocketConnection connection;
    private final long order;
    private volatile boolean open = true;
    private volatile boolean greeted;
    private volatile boolean draining;
    private volatile boolean loginSeen;
    /**
     * Inside {@link #onHello}: its outcome is not settled, and {@link #announceConnection} waits for
     * the announce that hello ends with.
     */
    private volatile boolean greeting;
    private volatile String runnerVersion;
    /**
     * The pin this connection was sent {@link Upgrade} to, and when (qits-3630); null while it was
     * sent none. What makes a draining connection read as {@link ConnectionState#UPGRADING}.
     */
    private volatile String upgradingTo;

    private volatile Instant upgradeRequestedAt;
    private volatile Instant seenWrittenAt;
    /**
     * When this connection last sent a frame — any frame, a heartbeat included — or was admitted
     * (qits-2944): what {@link #closeSilent} judges it by.
     */
    private volatile Instant heardAt = Instant.now();
    /** The probe image this connection's newest {@code ack} named; null for none. */
    private volatile String probeImage;

    /** This connection's last {@code estate} was too large for the runner (qits-3371). */
    private volatile boolean estateTooLarge;

    Session(Target target, WebSocketConnection connection, long order) {
      this.targetId = target.id;
      this.targetName = target.name;
      this.clientId = target.clientId;
      this.connection = connection;
      this.order = order;
    }

    public UUID targetId() {
      return targetId;
    }

    public String targetName() {
      return targetName;
    }

    public String clientId() {
      return clientId;
    }

    public boolean greeted() {
      return greeted;
    }

    public boolean draining() {
      return draining;
    }

    public String runnerVersion() {
      return runnerVersion;
    }

    public boolean isOpen() {
      return open;
    }
  }

  /** How a {@code hello} was received. */
  public enum Greeting {
    GREETED,
    VERSION_MISMATCH,
    TARGET_GONE
  }

  // --- the socket side --------------------------------------------------------------------------

  /** Binds a connection to its target, beside any session it has; its {@code hello} settles which stays. */
  public Session admit(Target target, WebSocketConnection connection) {
    Session fresh = new Session(target, connection, admitted.incrementAndGet());
    boolean[] first = {false};
    sessions.compute(
        target.id,
        (id, present) -> {
          List<Session> next = new ArrayList<>();
          if (present != null) {
            present.stream().filter(Session::isOpen).forEach(next::add);
          }
          first[0] = next.isEmpty();
          next.add(fresh);
          return List.copyOf(next);
        });
    if (first[0]) {
      Instant now = Instant.now();
      connectedSince.put(target.id, now);
      Instant dropped = droppedAt.remove(target.id);
      if (dropped != null) {
        if (!dropped.plus(config.reconnectGrace()).isAfter(now)) {
          health.cameBack(target.id, target.name, Duration.between(dropped, now));
        } else {
          // qits-3565: inside the grace it is no comeback and quarantines nothing, but a runner
          // that dropped is still asked whether it is well.
          health.redialled(target.id);
        }
      }
    }
    LOG.infof("Target %s (%s) connected (connection %s)", target.name, target.id, connection.id());
    return fresh;
  }

  /**
   * The runner said who it is: version against the pin, then the capability, then what it said is
   * recorded (its slots are the target's reported total, one figure of the effective one,
   * qits-2940), the same-version rule settled, and it is answered with the effective total.
   */
  public Greeting onHello(Session session, Hello hello) {
    session.greeting = true;
    try {
      return greet(session, hello);
    } finally {
      session.greeting = false;
      announceConnection(session.targetId, session.targetName);
    }
  }

  private Greeting greet(Session session, Hello hello) {
    Optional<String> pin = pins.version();
    boolean current = pin.isEmpty() || pin.get().equals(hello.runnerVersion());
    boolean speaks = hello.capabilityVersion() == SystemRunnerProtocol.CAPABILITY_VERSION;
    if (current && !speaks) {
      LOG.warnf(
          "Target %s announced capability version %d and this host speaks %d; refusing it",
          session.targetName, hello.capabilityVersion(), SystemRunnerProtocol.CAPABILITY_VERSION);
      return Greeting.VERSION_MISMATCH;
    }
    RunnerCapabilities machine = hello.capabilities();
    String volume =
        machine == null || !speaks ? null : SystemRunnerCapabilities.of(machine).credentialVolume();
    Target row =
        targets.recordHello(
            session.targetId,
            hello.slots(),
            hello.runnerVersion(),
            capabilities(hello, speaks),
            volume);
    if (row == null) {
      return Greeting.TARGET_GONE;
    }
    session.seenWrittenAt = Instant.now();
    session.runnerVersion = hello.runnerVersion();
    session.draining = !current;
    List<Session> retiring = settle(session);
    if (!current) {
      String image;
      try {
        image = addresses.runnerImage(pin.orElseThrow());
      } catch (TargetRefusal unconfigured) {
        LOG.errorf(
            "Target %s said hello as %s and the pin is %s, and it cannot be upgraded: %s",
            row.name, hello.runnerVersion(), pin.orElseThrow(), unconfigured.getMessage());
        if (speaks) {
          send(session, ack(session, row, 0));
        }
        return Greeting.GREETED;
      }
      LOG.infof(
          "Target %s said hello as %s and the pin is %s; upgrading it to %s",
          row.name, hello.runnerVersion(), pin.orElseThrow(), image);
      session.upgradingTo = pin.orElseThrow();
      session.upgradeRequestedAt = Instant.now();
      send(session, new Upgrade(pin.orElseThrow(), image, null));
      if (speaks) {
        send(session, ack(session, row, 0));
      }
      return Greeting.GREETED;
    }
    int slots = slots(row);
    LOG.infof(
        "Target %s said hello: %s, %d slot(s)%s",
        row.name,
        hello.runnerVersion(),
        row.slotsTotal,
        row.quarantined() ? "; quarantined: " + row.quarantineReason : "");
    send(session, ack(session, row, slots));
    if (row.quarantined()) {
      send(session, quarantinedFrame(row.quarantineReason, row.quarantinedAt));
    }
    session.greeted = true;
    sendEstate(session);
    health.onGreeted(row);
    for (Session old : retiring) {
      LOG.infof(
          "Target %s's %s connection %s is superseded by %s; retiring it",
          row.name, old.runnerVersion, old.connection.id(), hello.runnerVersion());
      send(old, new Retire("superseded by " + hello.runnerVersion()));
    }
    allocation.requestPass();
    return Greeting.GREETED;
  }

  /** What a {@code hello} says about the machine, as the capabilities column keeps it. */
  private String capabilities(Hello hello, boolean speaks) {
    ObjectNode said = objectMapper.createObjectNode();
    said.put("runnerVersion", hello.runnerVersion());
    RunnerCapabilities machine = speaks ? hello.capabilities() : null;
    if (machine != null) {
      said.put(RunnerWire.Field.DOCKER, machine.docker());
      said.put(RunnerWire.Field.ARCH, machine.arch());
      said.put(RunnerWire.Field.OS, machine.os());
      if (!machine.labels().isEmpty()) {
        said.set(RunnerWire.Field.LABELS, objectMapper.valueToTree(machine.labels()));
      }
      machine.extensions().forEach((key, value) -> said.set(key, objectMapper.valueToTree(value)));
    }
    return LeaseSpecs.text(said);
  }

  private List<Session> settle(Session session) {
    List<Session> replaced = new ArrayList<>();
    List<Session> retiring = new ArrayList<>();
    sessions.computeIfPresent(
        session.targetId,
        (id, present) -> {
          List<Session> kept = new ArrayList<>();
          for (Session other : present) {
            if (other == session || other.runnerVersion == null) {
              kept.add(other);
            } else if (other.runnerVersion.equals(session.runnerVersion)) {
              replaced.add(other);
            } else {
              kept.add(other);
              if (!session.draining) {
                retiring.add(other);
              }
            }
          }
          return kept.isEmpty() ? null : List.copyOf(kept);
        });
    for (Session previous : replaced) {
      LOG.warnf(
          "Target %s said hello again as %s; closing its previous connection %s %s",
          session.targetName, session.runnerVersion, previous.connection.id(), ALREADY_CONNECTED);
      previous.open = false;
      closeBounded(
          previous.connection,
          new CloseReason(CLOSE_POLICY, ALREADY_CONNECTED),
          "the replaced connection of target " + session.targetName);
    }
    return retiring;
  }

  /** When the target's serving connection last sent a frame (qits-2944); empty when none serves. */
  public Optional<Instant> heardAt(UUID targetId) {
    Session session = serving(targetId);
    return session == null ? Optional.empty() : Optional.of(session.heardAt);
  }

  /** {@code session} sent a frame: it is not silent (qits-2944). */
  public void heard(Session session) {
    session.heardAt = Instant.now();
  }

  /**
   * <b>A socket nobody speaks on is not a connection</b> (qits-2944). A runner sends a heartbeat
   * every ten seconds; a machine that goes to sleep sends nothing at all, not even a FIN, so its
   * socket stays open here until the TCP stack gives up — measured on the workstation at about
   * sixteen minutes. For all that time the target read as connected: an end of its lease went
   * ENDING rather than ENDED, and the ENDING deadline nudged a dead socket and then quarantined the
   * target for not acting on it. So every open connection that has sent no frame since before
   * {@code now - silence-limit} is dropped — out of the registry at once ({@link #onClose}, so the
   * target is disconnected, announced, and its reconnect grace and absent deadline run from now),
   * then closed {@link #SILENT}. A runner that is alive dials again. {@code now} is the caller's
   * clock, which is how the suite judges it. Answers the targets whose connections it dropped.
   */
  public List<UUID> closeSilent(Instant now) {
    List<UUID> dropped = new ArrayList<>();
    Duration limit = config.silenceLimit();
    for (List<Session> held : List.copyOf(sessions.values())) {
      for (Session session : held) {
        Instant heard = session.heardAt;
        if (!session.isOpen() || heard.plus(limit).isAfter(now)) {
          continue;
        }
        LOG.warnf(
            "Target %s (%s) sent nothing on connection %s since %s; dropping it %s",
            session.targetName, session.targetId, session.connection.id(), heard, SILENT);
        onClose(session);
        closeBounded(
            session.connection,
            new CloseReason(CLOSE_POLICY, SILENT),
            "the silent connection of target " + session.targetName);
        if (!dropped.contains(session.targetId)) {
          dropped.add(session.targetId);
        }
      }
    }
    return dropped;
  }

  @Scheduled(
      every = "{qits.system.targets.silence-check-interval}",
      delayed = "{qits.system.targets.silence-check-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void silenceCheck() {
    try {
      closeSilent(Instant.now());
    } catch (RuntimeException e) {
      LOG.warnf("The silence check of the target runner sockets did not complete: %s", e.toString());
    }
  }

  public void onHeartbeat(Session session) {
    Instant now = Instant.now();
    Instant written = session.seenWrittenAt;
    if (written != null && written.plus(SEEN_INTERVAL).isAfter(now)) {
      return;
    }
    session.seenWrittenAt = now;
    try {
      targets.touchSeen(session.targetId);
    } catch (RuntimeException e) {
      LOG.debugf("Could not stamp target %s as seen: %s", session.targetName, e.getMessage());
    }
  }

  /**
   * What the runner holds: its leases move, its purged volumes' rows go, and the node's memory facts
   * (qits-1818) are written to the target — a rise of its OOM counter announced as {@code
   * TargetOomKilled}. An inventory without them (a runner before qits-1818) leaves them as they were.
   * A quarantine its start failures began or renewed (qits-525, {@link Leases#apply}) is sent back
   * to this session: {@code quarantined}, then an ack of 0 slots.
   *
   * <p>The node's warn (qits-2502) names the leases this same {@link Leases#apply} call credited
   * with a kill ({@code Applied.credited()}), so a kill the node lost alone — docker, the runner,
   * buildkitd or another node process, or a lease whose exit lands in a later report — says so
   * instead of naming nothing. A failed {@code apply} credits none. The same leases are the
   * {@code TargetOomKilled}'s {@code leaseIds} (qits-3739), so the desk trigger built from it can
   * name the lease whose processes died, not only the projects that were on the target.
   */
  public void onInventory(Session session, Inventory inventory) {
    List<Leases.Held> held = new ArrayList<>();
    for (LeaseReport lease : inventory.leases()) {
      UUID id = uuid(lease.leaseId());
      if (id != null) {
        held.add(
            new Leases.Held(
                id,
                lease.state().name(),
                lease.specHash(),
                lease.exitCode(),
                lease.detail(),
                lease.oomKills(),
                lease.oomEvents(),
                lease.memoryPeakBytes(),
                lease.oomKilled(),
                lease.resolvers(),
                lease.resolversStale(),
                lease.memoryLimitBytes(),
                lease.digest()));
      }
    }
    List<UUID> credited = List.of();
    List<String> creditedNamed = List.of();
    try {
      Leases.Applied applied = leases.apply(session.targetId, held);
      credited = applied.credited();
      // Each credited lease with its owner (qits-3739): a credited lease is always among the
      // changed ones, which carry the rows.
      List<UUID> creditedIds = credited;
      creditedNamed =
          creditedIds.stream()
              .map(
                  id ->
                      applied.changed().stream()
                          .filter(l -> id.equals(l.id))
                          .findFirst()
                          .map(l -> id + " (" + l.ownerApp + " " + l.ownerRef + ")")
                          .orElse(id.toString()))
              .toList();
      Targets.Quarantine quarantine = applied.quarantine();
      // A start failure that quarantined the target (qits-525) is this runner's to hear, as an
      // owner's end tells it through LeaseController: the frame, then an ack of 0 slots.
      if (quarantine != null
          && quarantine.target() != null
          && (quarantine.began() || quarantine.reasonChanged())) {
        send(
            session,
            quarantinedFrame(
                quarantine.target().quarantineReason, quarantine.target().quarantinedAt));
        reAck(session);
      }
    } catch (RuntimeException e) {
      LOG.warnf("Target %s's inventory was not applied: %s", session.targetName, e.toString());
    }
    NodeMemory node = inventory.node();
    if (node != null) {
      try {
        Targets.MemoryRecorded recorded =
            targets.recordMemory(
                session.targetId,
                node.nodeOomKills(),
                node.kernelOomKills(),
                node.memoryMaxBytes(),
                node.memoryTotalBytes(),
                node.builderMemoryBytes(),
                node.builderConcurrentBuilds(),
                node.memoryAvailableBytes(),
                node.swapTotalBytes(),
                node.swapFreeBytes(),
                node.memoryPressureFullAvg300());
        if (recorded != null && recorded.killed()) {
          LOG.warnf(
              "Target %s lost %d process(es) to the OOM killer (node %s, kernel %s); projects %s;"
                  + " credited %s",
              session.targetName,
              recorded.delta(),
              recorded.target().nodeOomKills,
              recorded.target().kernelOomKills,
              recorded.projectIds(),
              credited.isEmpty()
                  ? "no lease in this inventory (dockerd, the runner, buildkitd or another node"
                      + " process, or a lease whose exit lands in a later report)"
                  : creditedNamed);
          events.oomKilled(recorded, credited);
        }
      } catch (RuntimeException e) {
        LOG.warnf("Target %s's memory was not recorded: %s", session.targetName, e.toString());
      }
    }
    try {
      if (workVolumes.onVolumes(session.targetId, inventory.volumes()) > 0) {
        estateChanged(session.targetId);
      }
    } catch (RuntimeException e) {
      LOG.warnf("Target %s's volumes were not reconciled: %s", session.targetName, e.toString());
    }
  }

  /**
   * The node's CPUs (qits-3958): written to the row; a pass when that moved whether they are busy,
   * so release work that waited for them is placed.
   */
  public void onCpu(Session session, TargetFrames.NodeCpu cpu) {
    try {
      if (targets.recordCpu(session.targetId, cpu.cores(), cpu.load())) {
        allocation.requestPass();
      }
    } catch (RuntimeException e) {
      LOG.warnf("Target %s's CPUs were not recorded: %s", session.targetName, e.toString());
    }
  }

  /** The node's sign-in, as last probed: written to the row, announced when it changed. */
  public void onLoginState(Session session, LoginState login) {
    session.loginSeen = true;
    try {
      Targets.LoginRecorded recorded =
          targets.recordLogin(
              session.targetId,
              LoginValue.parse(login.claude().name()),
              LoginValue.parse(login.kimi().name()),
              instant(login.checkedAt()),
              login.volume());
      if (recorded != null && recorded.changed()) {
        LOG.infof(
            "Target %s's sign-in is claude %s, kimi %s",
            session.targetName, recorded.target().loginClaude, recorded.target().loginKimi);
        events.loginChanged(recorded.target(), login.checkedAt());
        allocation.requestPass();
        loginIssues.nudge();
      }
    } catch (RuntimeException e) {
      LOG.warnf("Target %s's login state was not recorded: %s", session.targetName, e.toString());
    }
  }

  public void onHealthChecked(Session session, HealthChecked checked) {
    health.onHealthChecked(session.targetId, checked.requestId(), checked.report());
  }

  /** A docker request's answer ({@link TargetDocker}). */
  public void onDockerResult(Session session, DockerResult result) {
    docker.onResult(session.targetId, result);
  }

  /** A command's answer (qits-3601), for its asker ({@link TargetExec}). */
  public void onExecResult(Session session, ExecResult result) {
    execs.onResult(session.targetId, result);
  }

  /** Unsolicited command completion pushed by a runner ({@link LeaseCommands}). */
  public void onExecExited(Session session, ExecExited exited) {
    commands.onExecExited(session.targetId, exited);
  }

  /** A harness sign-in moved ({@link TargetSignIns}). */
  public void onSignInProgress(Session session, SignInProgress progress) {
    signIns.onProgress(session, progress);
  }

  /**
   * A connection went away; when it was the target's last, the reconnect grace starts.
   *
   * <p><b>The drop is on record before the last connection stops counting as open</b> (qits-2233):
   * it is written inside the {@code compute} that takes the session out, so a reader that finds no
   * open connection finds the drop too — never {@link #started}, which would read a target that
   * just closed as gone since the process began. The session is marked closed after that.
   */
  public void onClose(Session session) {
    Instant closedAt = Instant.now();
    boolean[] last = {false};
    sessions.computeIfPresent(
        session.targetId,
        (id, present) -> {
          List<Session> kept = new ArrayList<>(present);
          kept.remove(session);
          kept.removeIf(other -> !other.isOpen());
          last[0] = kept.isEmpty();
          if (last[0]) {
            connectedSince.remove(id);
            droppedAt.put(id, closedAt);
          }
          return kept.isEmpty() ? null : List.copyOf(kept);
        });
    session.open = false;
    signIns.onClose(session);
    announceConnection(session.targetId, session.targetName);
    if (last[0]) {
      LOG.infof(
          "Target %s (%s) disconnected (connection %s); it is waited for %s",
          session.targetName, session.targetId, session.connection.id(), config.reconnectGrace());
    }
  }

  // --- presence ---------------------------------------------------------------------------------

  @Override
  public boolean connected(UUID targetId) {
    return serving(targetId) != null;
  }

  @Override
  public OptionalLong servingConnection(UUID targetId) {
    Session session = serving(targetId);
    return session == null ? OptionalLong.empty() : OptionalLong.of(session.order);
  }

  /** How a target's connection reads (qits-3630). */
  public enum ConnectionState {
    /** A connection serves it: it takes new leases ({@link #connected}). */
    CONNECTED,
    /**
     * None serves it, and an open connection was told to upgrade and drains: its runner is online,
     * runs its leases to their end and takes no new ones until its successor says hello at the pin.
     */
    UPGRADING,
    /** Neither. */
    DISCONNECTED
  }

  /**
   * A target's {@link ConnectionState}; the other three are set only for {@link
   * ConnectionState#UPGRADING}: the version the draining runner said, the pin it was told to
   * upgrade to, and when it was told.
   */
  public record Connection(
      ConnectionState state, String upgradingFrom, String upgradingTo, Instant upgradingSince) {

    static final Connection CONNECTED = new Connection(ConnectionState.CONNECTED, null, null, null);

    static final Connection DISCONNECTED =
        new Connection(ConnectionState.DISCONNECTED, null, null, null);
  }

  /**
   * The target's connection state (qits-3630). {@link #connected} keeps its meaning — takes new
   * leases — and this tells an upgrading runner, which takes none, from one that is gone: the
   * newest open connection that was sent {@link Upgrade} and drains makes it UPGRADING.
   */
  public Connection connection(UUID targetId) {
    if (serving(targetId) != null) {
      return Connection.CONNECTED;
    }
    Session upgrading = null;
    for (Session session : open(targetId)) {
      if (session.draining && session.upgradingTo != null) {
        upgrading = session;
      }
    }
    return upgrading == null
        ? Connection.DISCONNECTED
        : new Connection(
            ConnectionState.UPGRADING,
            upgrading.runnerVersion,
            upgrading.upgradingTo,
            upgrading.upgradeRequestedAt);
  }

  /** Since when it has held a socket without a break; null while it holds none. */
  public Instant connectedSince(UUID targetId) {
    return targetId == null || open(targetId).isEmpty() ? null : connectedSince.get(targetId);
  }

  /**
   * Connected, or dropped less than the reconnect grace before {@code now}; a target with no drop on
   * record (not seen since this process started, or deleted) counts from {@link #started}.
   */
  @Override
  public boolean present(UUID targetId, Instant now) {
    if (targetId == null) {
      return false;
    }
    return absentSince(targetId)
        .map(since -> since.plus(config.reconnectGrace()).isAfter(now))
        .orElse(true);
  }

  /**
   * Empty while the target holds an open connection — greeted or not, since an open socket is one
   * its runner can still report on; otherwise its drop on record, or {@link #started} when there is
   * none (qits-2227). A drop gone missing between the two reads is a reconnect's ({@link #admit}
   * adds the session before it clears the drop), so the connections are asked again before {@link
   * #started} is answered (qits-2233).
   */
  @Override
  public Optional<Instant> absentSince(UUID targetId) {
    if (targetId == null) {
      return Optional.of(started);
    }
    if (!open(targetId).isEmpty()) {
      return Optional.empty();
    }
    Instant dropped = droppedAt.get(targetId);
    if (dropped == null && !open(targetId).isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(dropped == null ? started : dropped);
  }

  /** Whether a {@code loginState} arrived on the target's serving connection. */
  public boolean loginStateSeen(UUID targetId) {
    Session session = serving(targetId);
    return session != null && session.loginSeen;
  }

  /** The probe image the target's serving connection was last acked with, or null. */
  public String ackedProbeImage(UUID targetId) {
    Session session = serving(targetId);
    return session == null ? null : session.probeImage;
  }

  /** The runner version the target's serving connection said, or null. */
  public String connectedVersion(UUID targetId) {
    Session session = serving(targetId);
    return session == null ? null : session.runnerVersion;
  }

  Session current(UUID targetId) {
    List<Session> open = open(targetId);
    return open.stream()
        .filter(s -> s.greeted && !s.draining)
        .findFirst()
        .orElseGet(() -> open.isEmpty() ? null : open.get(open.size() - 1));
  }

  /** The session a target is served on — greeted, at the pin, open — or null. */
  Session serving(UUID targetId) {
    Session session = current(targetId);
    return session != null && session.greeted && !session.draining && session.isOpen()
        ? session
        : null;
  }

  List<Session> open(UUID targetId) {
    List<Session> present = targetId == null ? null : sessions.get(targetId);
    if (present == null) {
      return List.of();
    }
    return present.stream()
        .filter(Session::isOpen)
        .sorted(Comparator.comparingLong(s -> s.order))
        .toList();
  }

  // --- the signals ------------------------------------------------------------------------------

  @Override
  public void estateChanged(UUID targetId) {
    if (targetId == null) {
      return;
    }
    async(
        () -> {
          Session session = serving(targetId);
          if (session != null) {
            sendEstate(session);
          }
        },
        "the estate of target " + targetId);
  }

  /**
   * The probe image is chosen from the leases ({@link ProbeImages}); every serving connection whose
   * {@code ack} named another one is acked again. The runner takes the probe image from every
   * {@code ack} and probes at once, so a fresh target re-probes as soon as the first WORKSPACE (or
   * DESK, or AGENT) lease is asked for.
   */
  @Override
  public void probeImageMayHaveChanged() {
    async(
        () -> {
          String image = probeImages.current();
          for (UUID targetId : List.copyOf(sessions.keySet())) {
            Session session = serving(targetId);
            if (session != null && !java.util.Objects.equals(session.probeImage, image)) {
              LOG.infof(
                  "Target %s's login probe image is now %s; re-sending its ack",
                  session.targetName, image);
              reAck(session);
            }
          }
        },
        "the login probe image");
  }

  @Override
  public void slotsChanged(UUID targetId) {
    if (targetId == null) {
      return;
    }
    async(
        () -> {
          Session session = serving(targetId);
          if (session != null) {
            reAck(session);
            sendEstate(session);
          }
        },
        "the slots of target " + targetId);
    allocation.requestPass();
  }

  @Override
  public void nodeMirrorChanged(UUID targetId) {
    if (targetId == null) {
      return;
    }
    async(
        () -> {
          Session session = serving(targetId);
          if (session != null) {
            reAck(session);
          }
        },
        "the node mirror of target " + targetId);
  }

  /** {@code probeLogin} to the target's serving connection; false when none took it. */
  public boolean probeLogin(UUID targetId) {
    Session session = serving(targetId);
    return session != null && send(session, new ProbeLogin());
  }

  public void reinstated(UUID targetId, String by) {
    Session session = serving(targetId);
    if (session != null) {
      send(session, new Reinstated(by));
      reAck(session);
    }
    allocation.requestPass();
  }

  @Override
  public void requestHealthCheck(UUID targetId) {
    if (targetId != null && health.request(targetId) == null) {
      LOG.warnf("Target %s was due a health check and it could not be sent", targetId);
    }
  }

  @Override
  public void quarantined(UUID targetId, String reason, Instant since) {
    Session session = serving(targetId);
    if (session != null) {
      send(session, quarantinedFrame(reason, since));
      reAck(session);
    }
  }

  /**
   * The target's row was deleted: every connection is sent {@code retire{DELETED}}, on which the
   * runner removes its own namespace from the node, and is closed 1008 {@code RUNNER_DELETED}.
   */
  public void deleted(UUID targetId) {
    List<Session> open = open(targetId);
    for (Session session : open) {
      LOG.infof(
          "Target %s (%s) was deleted; retiring its connection %s for good",
          session.targetName, session.targetId, session.connection.id());
      send(session, Retire.deleted("the target was deleted"));
      session.open = false;
      closeBounded(
          session.connection,
          new CloseReason(CLOSE_POLICY, RunnerWire.CloseReason.RUNNER_DELETED),
          "the connection of deleted target " + session.targetName);
    }
    sessions.remove(targetId);
    if (!open.isEmpty()) {
      announceConnection(targetId, open.get(0).targetName);
    }
    droppedAt.remove(targetId);
    connectedSince.remove(targetId);
    health.forget(targetId);
    signIns.forget(targetId);
  }

  /**
   * The target registered again (qits-1579): every connection admitted on {@code previousClientId}
   * is closed 1008 {@link #REREGISTERED} — no {@code retire{DELETED}}, since the target, its leases
   * and its work volumes stay, and the runner installed with the new token takes them over. A
   * connection the new client opens is untouched; a later dial with the old client finds no row and
   * is refused at the socket. When they were all it had, the drop is recorded before they stop
   * counting as open, inside the {@code compute} a racing {@link #admit} waits for (qits-2233).
   */
  public void reregistered(UUID targetId, String previousClientId) {
    if (targetId == null || previousClientId == null) {
      return;
    }
    Instant closedAt = Instant.now();
    List<Session> replaced = new ArrayList<>();
    sessions.computeIfPresent(
        targetId,
        (id, present) -> {
          List<Session> open = present.stream().filter(Session::isOpen).toList();
          open.stream().filter(s -> previousClientId.equals(s.clientId)).forEach(replaced::add);
          if (!replaced.isEmpty() && replaced.size() == open.size()) {
            connectedSince.remove(id);
            droppedAt.put(id, closedAt);
          }
          replaced.forEach(s -> s.open = false);
          return present;
        });
    if (replaced.isEmpty()) {
      return;
    }
    for (Session session : replaced) {
      LOG.infof(
          "Target %s (%s) registered again; closing its connection %s of replaced client %s",
          session.targetName, session.targetId, session.connection.id(), previousClientId);
      closeBounded(
          session.connection,
          new CloseReason(CLOSE_POLICY, REREGISTERED),
          "the replaced connection of target " + session.targetName);
    }
    announceConnection(targetId, replaced.get(0).targetName);
  }

  /**
   * Announces {@code TargetConnectionChanged} when the target's {@link ConnectionState} differs from
   * what was last announced for it, and records the new value (qits-3630: before it, only whether
   * it was served; CONNECTED to UPGRADING still says {@code connected: false}, and UPGRADING to
   * DISCONNECTED now says it a second time, with the state that tells them apart). Called after every change to the
   * target's sessions; a call that finds nothing changed is a no-op, which is why a handover, where
   * some connection serves at every call, publishes nothing. On {@code false} the version is the one
   * announced with the {@code true} before it: the connection that stopped serving is gone by now.
   *
   * <p><b>Nothing is announced while a {@code hello} on the target is in flight.</b> A re-dial
   * replaces the old connection from inside its successor's hello ({@code settle}), and the old
   * socket's close runs on another thread before the successor is greeted — compared then, the
   * handover would read as a drop and a return. Deferring is safe because every hello ends with
   * this same comparison, which sees the settled outcome and announces it if it is a flip.
   */
  private void announceConnection(UUID targetId, String targetName) {
    announced.compute(
        targetId,
        (id, was) -> {
          if (open(id).stream().anyMatch(s -> s.greeting)) {
            return was;
          }
          Session serving = serving(id);
          Connection now = serving != null ? Connection.CONNECTED : connection(id);
          ConnectionState before = was == null ? ConnectionState.DISCONNECTED : was.state();
          if (now.state() == before) {
            return was;
          }
          String version =
              switch (now.state()) {
                case CONNECTED -> serving.runnerVersion;
                case UPGRADING -> now.upgradingFrom();
                case DISCONNECTED -> was.runnerVersion();
              };
          events.connectionChanged(
              id,
              targetName,
              now.state() == ConnectionState.CONNECTED,
              now.state().name(),
              now.upgradingTo(),
              version);
          return now.state() == ConnectionState.DISCONNECTED
              ? null
              : new Announced(now.state(), version);
        });
  }

  // --- frames -----------------------------------------------------------------------------------

  /** {@code estate}, from a successful read only: a read that failed sends nothing. */
  void sendEstate(Session session) {
    String estate;
    try {
      estate = frames.encodeEstate(allocation.estateOf(session.targetId));
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not read target %s's leases; no estate sent: %s", session.targetName, e.toString());
      return;
    }
    warnIfTooLarge(session, estate);
    sendText(session, Estate.class.getSimpleName(), estate);
  }

  /**
   * The largest text message a runner takes: 16 MiB, qits-runner-toolkit's {@code
   * ControlSocket.MAX_MESSAGE_BYTES} since qits-3371 (Vert.x's default of 256 KiB before it). A
   * runner on that toolkit closes and re-dials on a larger message; one on an older toolkit drops it
   * without a word and keeps the connection. Either way its leases are not started, so a larger
   * estate is still warned of. Follow the toolkit when it moves (qits-3566).
   */
  static final int RUNNER_MESSAGE_LIMIT = 16 * 1024 * 1024;

  /** Whether {@code text} is larger than a runner takes, counted in UTF-8 bytes as on the wire. */
  static boolean tooLarge(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length > RUNNER_MESSAGE_LIMIT;
  }

  /** One WARN while a connection's estate is too large; again after it fits once more. */
  private static void warnIfTooLarge(Session session, String estate) {
    boolean tooLarge = tooLarge(estate);
    if (tooLarge && !session.estateTooLarge) {
      LOG.warnf(
          "Target %s's estate is %d bytes, more than the %d its runner takes; the runner drops it"
              + " and starts none of its leases",
          session.targetName,
          estate.getBytes(StandardCharsets.UTF_8).length,
          RUNNER_MESSAGE_LIMIT);
    }
    session.estateTooLarge = tooLarge;
  }

  private void reAck(Session session) {
    Target row = targets.find(session.targetId);
    if (row != null) {
      send(session, ack(session, row, slots(row)));
    }
  }

  private int slots(Target row) {
    return row.quarantined() ? 0 : Math.max(0, row.slotsTotal);
  }

  /**
   * {@code ack} with the system runner's extension: slot images, probe image, registry mirrors and
   * the target's node mirror ({@link #nodeMirror}). The slot images carry RELEASE's prefix
   * (qits-3408), without which the runner refuses every RELEASE lease.
   */
  Ack ack(Session session, Target row, int slots) {
    String probe = probeImages.current();
    session.probeImage = probe;
    Map<String, String> images = config.slotImages();
    SystemRunnerAck extension =
        new SystemRunnerAck(
            new SlotImages(
                images.get(SlotType.CI.key()),
                images.get(SlotType.WORKSPACE.key()),
                images.get(SlotType.DESK.key()),
                images.get(SlotType.AGENT.key()),
                images.get(SlotType.RELEASE.key())),
            probe,
            addresses.registryMirrors(),
            nodeMirror(row),
            nodeMirrorResets(row));
    Map<String, Object> keys = extension.extensions();
    Integer builder = builderMemory(row);
    if (builder != null) {
      keys.put(BUILDER_MEMORY, builder);
    }
    return new Ack(SystemRunnerProtocol.CAPABILITY_VERSION, slots, null, keys);
  }

  /**
   * The {@code Ack}'s {@code builderMemory} key (qits-3957), {@code SystemRunnerProtocol.Field
   * .BUILDER_MEMORY} in the runner's protocol from the release that reads it. Spelled here until
   * this service's pin carries that constant; a runner before it ignores the key.
   */
  static final String BUILDER_MEMORY = "builderMemory";

  /**
   * The MB the target's builder may take (qits-3957): its release memory, which every image build
   * is charged from — one budget, so the runner's builder runs under all of it and lets in as many
   * builds as it holds. Null, the key left out, while the target offers none: the runner keeps its
   * own builder.
   */
  static Integer builderMemory(Target row) {
    return row.maxReleaseMemory == null || row.maxReleaseMemory <= 0 ? null : row.maxReleaseMemory;
  }

  /**
   * The {@code nodeMirrorResets} an ack carries (qits-3021): the row's generation per option (git,
   * artifacts since qits-3004, images since qits-3005), or null — the key left out — while no reset
   * of any was ever asked, so the ack is spelled as before.
   */
  static NodeMirrorResets nodeMirrorResets(Target row) {
    return row.nodeMirrorGitResetGeneration > 0
            || row.nodeMirrorArtifactsResetGeneration > 0
            || row.nodeMirrorImagesResetGeneration > 0
        ? new NodeMirrorResets(
            row.nodeMirrorGitResetGeneration,
            row.nodeMirrorArtifactsResetGeneration,
            row.nodeMirrorImagesResetGeneration)
        : null;
  }

  /**
   * The {@code nodeMirror} an ack carries (qits-3003): with the row's options ({@code git}, {@code
   * artifacts} since qits-3004, {@code images} since qits-3005), the image, the row's {@code
   * node-mirror} client and the platform's public addresses — githost, events and projects whichever
   * option is on; the registry while artifacts or images is (one {@code registryUrl} both share);
   * the mirror and the Go module prefix (qits-3357) only while artifacts is, and the image mirror
   * only while images is, so a git-only
   * object keeps the spelling it had before — while any option is on and there is a public domain;
   * else {@link NodeMirror#OFF}. The image is {@code
   * qits.system.targets.node-mirror-image} when a deployment set it (blank is unset), else the
   * pinned {@code <registry host>/qits/qits-mirror-node:}{@link MirrorNodeImage#VERSION} (qits-3010)
   * — the root pom's {@code qits.mirror-node-image.version}, moved by the maintenance bump. A quarantine does not turn it off: the mirror serves the leases that are still
   * there, and a quarantine that came and went would otherwise replace the container twice.
   */
  NodeMirror nodeMirror(Target row) {
    return nodeMirror(row, config.nodeMirrorImage(), addresses);
  }

  /**
   * {@link #nodeMirror(Target)} with the override {@code configured}, pure but for the addresses:
   * an empty or blank override is the pinned image.
   */
  static NodeMirror nodeMirror(
      Target row, Optional<String> configured, TargetAddresses addresses) {
    if (row == null
        || !(row.gitMirror || row.artifactsMirror || row.imageMirror)
        || row.nodeMirrorClientId == null
        || row.nodeMirrorClientSecret == null
        || !addresses.configured()) {
      return NodeMirror.OFF;
    }
    String image =
        (configured == null ? Optional.<String>empty() : configured)
            .map(String::trim)
            .filter(value -> !value.isEmpty())
            .orElseGet(() -> MirrorNodeImage.reference(addresses.registryHost()));
    return new NodeMirror(
        row.gitMirror,
        row.artifactsMirror,
        row.imageMirror,
        image,
        row.nodeMirrorClientId,
        row.nodeMirrorClientSecret,
        addresses.tokenUrl(),
        addresses.githostUrl(),
        addresses.eventsUrl(),
        addresses.projectsUrl(),
        row.artifactsMirror || row.imageMirror ? addresses.registryUrl() : null,
        row.artifactsMirror ? addresses.mirrorUrl() : null,
        row.imageMirror ? addresses.mirrorUrl() : null,
        row.artifactsMirror ? addresses.goModulePrefix() : null);
  }

  private static Quarantined quarantinedFrame(String reason, Instant since) {
    return new Quarantined(
        reason == null ? "" : reason, since == null ? Instant.now().toString() : since.toString());
  }

  /** Sends one frame on the target's serving connection, bounded. */
  public boolean send(UUID targetId, RunnerMessage message) {
    Session session = serving(targetId);
    return session != null && send(session, message);
  }

  /** Sends one frame on a session, bounded. False when it could not leave. */
  public boolean send(Session session, RunnerMessage message) {
    return sendText(session, message.getClass().getSimpleName(), () -> frames.encode(message));
  }

  /** {@link #send} for a frame already encoded as text (the estate, see {@code encodeEstate}). */
  boolean sendText(Session session, String frame, String text) {
    return sendText(session, frame, () -> text);
  }

  private boolean sendText(
      Session session, String frame, java.util.function.Supplier<String> text) {
    WebSocketConnection connection = session.connection;
    if (!session.isOpen() || !connection.isOpen()) {
      LOG.debugf("No live socket for target %s; dropped %s", session.targetName, frame);
      return false;
    }
    try {
      connection.sendText(text.get()).await().atMost(SEND_TIMEOUT);
      return true;
    } catch (RuntimeException e) {
      LOG.warnf("Could not send %s to target %s: %s", frame, session.targetName, e.getMessage());
      return false;
    }
  }

  /** Every target with an open connection, in memory. */
  public Set<UUID> connectedTargetIds() {
    return Set.copyOf(sessions.keySet());
  }

  private void async(Runnable work, String what) {
    try {
      pushes.execute(
          () -> {
            try {
              work.run();
            } catch (RuntimeException e) {
              LOG.debugf("%s failed: %s", what, e.getMessage());
            }
          });
    } catch (RuntimeException rejected) {
      LOG.debugf("%s was not scheduled: %s", what, rejected.getMessage());
    }
  }

  @PreDestroy
  void stop() {
    pushes.shutdownNow();
  }

  static void closeBounded(WebSocketConnection connection, CloseReason reason, String what) {
    try {
      connection.close(reason).await().atMost(CLOSE_TIMEOUT);
    } catch (RuntimeException e) {
      LOG.debugf("Closing the socket of %s did not complete: %s", what, e.getMessage());
    }
  }

  private static UUID uuid(String value) {
    try {
      return value == null ? null : UUID.fromString(value);
    } catch (IllegalArgumentException notAUuid) {
      return null;
    }
  }

  private static Instant instant(String text) {
    if (text == null || text.isBlank()) {
      return Instant.now();
    }
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException unparseable) {
      return Instant.now();
    }
  }
}
