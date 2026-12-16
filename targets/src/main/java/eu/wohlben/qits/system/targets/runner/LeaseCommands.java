package eu.wohlben.qits.system.targets.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.system.targets.control.LeaseSpecs;
import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.ReleaseIsolation;
import eu.wohlben.qits.system.targets.control.TargetEvents;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecExited;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.SecretKeys;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * <b>Commands in a RELEASE lease</b> (qits-3601): qits-release runs a request's steps one after
 * another in one long-lived container, and the work every request shares in a target's standing
 * preparer. Each command is a {@link LeaseExec} row and an {@code exec} frame to the lease's runner
 * ({@link TargetExec}).
 *
 * <ul>
 *   <li><b>Start</b>: the lease must be RELEASE and RUNNING, and run fewer than {@link
 *       #MAX_RUNNING} commands ({@code release.preparer-concurrency} in a preparer). In a preparer,
 *       a command names the request it works for ({@code workKey}, {@code rel-<request>}) or none,
 *       and one runs at a time for each. Repository code is trusted (owner ruling 2026-12-09), so
 *       any lease may take a secret variable; it is redacted from the log.
 *       The row is written first, under the lease's lock, so two starts never pass the limit.
 *   <li><b>The environment</b> travels once, in the start frame. Its values are never stored,
 *       logged or answered: only its keys, and whether one names a secret.
 *   <li><b>States</b> are refreshed from the runner on every read while the lease runs. A command
 *       its runner no longer reports (its container was recreated), or one whose lease stopped
 *       running, is FAILED.
 *   <li><b>A log page</b> is at most 256 KiB from a byte cursor, secrets redacted. A command started
 *       with a secret whose runner restarted has its log withheld (409 EXEC_LOG_WITHHELD).
 * </ul>
 */
@ApplicationScoped
public class LeaseCommands {

  private static final Logger LOG = Logger.getLogger(LeaseCommands.class);

  /** The most commands a lease runs at once. */
  public static final int MAX_RUNNING = SystemRunnerProtocol.MAX_RUNNING_EXECS;

  /** The most variables of one command. */
  public static final int MAX_ENV = 128;

  /** The most bytes of a command's argv, or of its environment. */
  public static final int MAX_BYTES = 128 * 1024;

  /** How long a start the runner never confirmed stays RUNNING before it is FAILED. */
  static final Duration UNCONFIRMED = Duration.ofMinutes(2);

  /** A caller's key for a start: a short token, unique in its lease. */
  static final Pattern START_KEY = Pattern.compile("[A-Za-z0-9._-]{1,128}");

  /** An environment key a shell can export. */
  static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

  /**
   * A {@code script} runs as {@code /bin/sh -c SCRIPT_WRAPPER qits-step <script>}: under bash where
   * the image has it, else sh.
   */
  public static final String SCRIPT_WRAPPER =
      "if command -v bash >/dev/null 2>&1; then exec bash -c \"$1\"; fi; exec sh -c \"$1\"";

  @Inject Leases leases;

  @Inject TargetExec exec;

  @Inject TargetEvents events;

  @Inject eu.wohlben.qits.system.targets.control.TargetsConfig config;

  /**
   * What a start asks: {@code argv} or {@code script} (one of them), the environment of this command
   * alone, where it runs (null: {@code /workspace}, a preparer's {@code /work/<work key>} or {@code
   * /tmp}), in a preparer the request it works for, and the caller's {@code key} for it (null:
   * none), which makes a repeated start find the command the first one started. With {@code
   * secretFiles} (qits-3510) the variables {@link SecretKeys} names secret reach the command as
   * files, each named by {@code <KEY>_FILE}, never in its environment; only a runner that reports
   * {@code releaseIsolation} is sent one.
   */
  public record Start(
      List<String> argv,
      String script,
      Map<String, String> env,
      String workdir,
      String workKey,
      String key,
      boolean secretFiles) {

    /** A start whose secrets, if any, go into the command's environment. */
    public Start(
        List<String> argv,
        String script,
        Map<String, String> env,
        String workdir,
        String workKey,
        String key) {
      this(argv, script, env, workdir, workKey, key, false);
    }

    /** A start without a key. */
    public Start(
        List<String> argv, String script, Map<String, String> env, String workdir, String workKey) {
      this(argv, script, env, workdir, workKey, null);
    }
  }

  /** A start's command, and whether a start with its key had made it already. */
  public record Started(LeaseExec exec, boolean existing) {}

  /** One page of a command's log, and the cursor after it. */
  public record Page(String text, long cursor, boolean more) {}

  /**
   * Starts a command in {@code leaseId}, owned by {@code ownerApp}. With a {@code key} that a
   * command of the lease holds already, it starts nothing and answers that command, whatever its
   * state, the command it asks being ignored. Only a command that never reached its runner (FAILED
   * with no start time) gives its key up to the new start.
   *
   * @throws TargetRefusal 400 for a malformed start; 403 NOT_YOUR_LEASE; 404;
   *     409 NOT_A_RELEASE_LEASE, LEASE_NOT_RUNNING, EXEC_LIMIT, EXEC_BUSY, EXEC_REFUSED or
   *     TARGET_UNAVAILABLE; 502 DOCKER_FAILED; 504 DOCKER_TIMEOUT (the command may run: read it)
   */
  public Started start(UUID leaseId, String ownerApp, Start start) {
    Lease lease = owned(leaseId, ownerApp);
    String key = keyOf(start.key());
    List<String> argv = argvOf(start);
    Map<String, String> env = envOf(start.env());
    if (start.workdir() != null && !start.workdir().startsWith("/")) {
      throw TargetRefusal.badRequest("A workdir is an absolute path, not " + start.workdir());
    }
    String workKey = workKeyOf(lease, start.workKey());
    boolean secretEnv = env.keySet().stream().anyMatch(SecretKeys::isSecret);
    if (start.secretFiles() && lease.targetId != null) {
      // qits-3510: never to a runner that would put the secrets in the environment after all
      ReleaseIsolation.require(
          QuarkusTransaction.requiringNew().call(() -> Target.<Target>findById(lease.targetId)),
          "A command with secretFiles");
    }
    Started started =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  if (key != null) {
                    Lease.findById(leaseId, LockModeType.PESSIMISTIC_WRITE);
                    LeaseExec earlier =
                        LeaseExec.<LeaseExec>find("leaseId = ?1 and startKey = ?2", leaseId, key)
                            .firstResult();
                    if (earlier != null) {
                      if (!LeaseExec.FAILED.equals(earlier.state) || earlier.startedAt != null) {
                        return new Started(earlier, true);
                      }
                      earlier.startKey = null;
                      earlier.flush();
                    }
                  }
                  Lease locked = runningRelease(leaseId, LockModeType.PESSIMISTIC_WRITE);
                  List<LeaseExec> running =
                      LeaseExec.<LeaseExec>list(
                          "leaseId = ?1 and state = ?2", leaseId, LeaseExec.RUNNING);
                  int most = locked.preparer() ? config.release().preparerConcurrency() : MAX_RUNNING;
                  if (running.size() >= most) {
                    throw TargetRefusal.conflict(
                        TargetRefusal.EXEC_LIMIT,
                        "Lease " + leaseId + " runs " + running.size() + " commands already, the most");
                  }
                  if (locked.preparer()) {
                    for (LeaseExec other : running) {
                      if (Objects.equals(other.workKey, workKey)) {
                        throw TargetRefusal.conflict(
                            TargetRefusal.EXEC_BUSY,
                            "Command "
                                + other.id
                                + " for "
                                + (workKey == null ? "no request" : workKey)
                                + " still runs; the preparer runs one at a time for each request");
                      }
                    }
                  }
                  LeaseExec made = new LeaseExec();
                  made.id = Ids.newId();
                  made.leaseId = leaseId;
                  made.workKey = workKey;
                  made.argv = LeaseSpecs.text(array(argv));
                  made.envKeys = LeaseSpecs.text(array(List.copyOf(env.keySet())));
                  made.secretEnv = secretEnv;
                  made.workdir = start.workdir();
                  made.startKey = key;
                  made.state = LeaseExec.RUNNING;
                  made.createdAt = Instant.now();
                  made.persist();
                  return new Started(made, false);
                });
    if (started.existing()) {
      LOG.infof("%s asked again for command %s in lease %s", ownerApp, started.exec().id, leaseId);
      return new Started(get(leaseId, started.exec().id), true);
    }
    LeaseExec row = started.exec();
    Exec frame =
        new Exec(
            Ids.newId(),
            ExecOp.START,
            leaseId.toString(),
            row.id.toString(),
            argv,
            env,
            start.workdir(),
            null,
            workKey,
            null,
            null,
            start.secretFiles());
    TargetExec.Outcome outcome = exec.call(lease.targetId, frame);
    if (outcome instanceof TargetExec.Answered answered
        && answered.result().status() == DockerStatus.OK) {
      LOG.infof("%s started command %s in lease %s", ownerApp, row.id, leaseId);
      return new Started(update(row.id, r -> r.startedAt = Instant.now()), false);
    }
    if (outcome instanceof TargetExec.TimedOut timedOut) {
      update(row.id, r -> r.startedAt = Instant.now());
      throw TargetRefusal.of(
          504,
          TargetRefusal.DOCKER_TIMEOUT,
          "The runner did not answer within "
              + timedOut.waited()
              + "; command "
              + row.id
              + " may run: read it");
    }
    TargetRefusal refusal =
        outcome instanceof TargetExec.Answered answered
                && answered.result().status() == DockerStatus.NOT_FOUND
            ? TargetRefusal.conflict(TargetRefusal.LEASE_NOT_RUNNING, answered.result().detail())
            : refusal(outcome, leaseId, row.id);
    update(
        row.id,
        r -> {
          r.state = LeaseExec.FAILED;
          r.detail = refusal.getMessage();
          r.endedAt = Instant.now();
        });
    throw refusal;
  }

  /**
   * The lease's commands, oldest first, refreshed from its runner while it runs; with a {@code
   * key} (qits-3545), only the command that holds it: none or one, as a key is unique in its lease.
   *
   * @throws TargetRefusal 400 for a key that is not a short token
   */
  public List<LeaseExec> list(UUID leaseId, String key) {
    String wanted = keyOf(key);
    refresh(leaseId);
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                wanted == null
                    ? LeaseExec.<LeaseExec>list("leaseId = ?1 order by createdAt, id", leaseId)
                    : LeaseExec.<LeaseExec>list(
                        "leaseId = ?1 and startKey = ?2 order by createdAt, id", leaseId, wanted));
  }

  /**
   * One command, refreshed.
   *
   * @throws TargetRefusal 404 NO_SUCH_EXEC
   */
  public LeaseExec get(UUID leaseId, UUID execId) {
    find(leaseId, execId);
    refresh(leaseId);
    return find(leaseId, execId);
  }

  /**
   * Cancels a running command: TERM to its process group, KILL 10 s later. One that ended already
   * is answered as it is.
   *
   * @throws TargetRefusal 403 NOT_YOUR_LEASE; 404; 409 TARGET_UNAVAILABLE; 502; 504
   */
  public LeaseExec cancel(UUID leaseId, String ownerApp, UUID execId) {
    Lease lease = owned(leaseId, ownerApp);
    LeaseExec row = find(leaseId, execId);
    refresh(leaseId);
    row = find(leaseId, execId);
    if (!row.running()) {
      return row;
    }
    TargetExec.Outcome outcome =
        exec.call(
            lease.targetId,
            new Exec(
                Ids.newId(),
                ExecOp.CANCEL,
                leaseId.toString(),
                execId.toString(),
                null,
                null,
                null,
                null));
    if (outcome instanceof TargetExec.Answered answered
        && answered.result().status() == DockerStatus.OK) {
      LOG.infof("%s cancelled command %s in lease %s", ownerApp, execId, leaseId);
      for (ExecReport report : answered.result().execs()) {
        if (report.execId().equals(execId.toString())) {
          LeaseExec updated = update(execId, r -> apply(r, report, Instant.now()));
          if (updated != null && !updated.running()) {
            events.execChanged(lease, updated);
          }
          return updated;
        }
      }
      return find(leaseId, execId);
    }
    throw refusal(outcome, leaseId, execId);
  }

  /**
   * One page of a command's log from byte {@code cursor}. The log lives in the lease's container,
   * so it is read while the lease runs, the command's end or exit code notwithstanding.
   *
   * <p>A command qits-system knows is never answered 404 (qits-3969): a runner that holds no log for
   * it is a 409 — EXEC_LOG_GONE when the runner has no such command in the lease's container (it
   * was recreated), TARGET_UNAVAILABLE when the runner does not hold the lease running now (its
   * estate has not caught up, or its container is not seen running), which a later read may find.
   * Before, both were 404 NO_SUCH_EXEC, which a caller that had just read the command's exit code
   * took for a log that never was.
   *
   * @throws TargetRefusal 400 for a negative cursor; 404 NO_SUCH_EXEC for a command it does not
   *     know; 409 LEASE_NOT_RUNNING, EXEC_LOG_WITHHELD, EXEC_LOG_GONE or TARGET_UNAVAILABLE; 502;
   *     504
   */
  public Page page(UUID leaseId, UUID execId, long cursor) {
    if (cursor < 0) {
      throw TargetRefusal.badRequest("A cursor is a byte offset, 0 or more");
    }
    LeaseExec row = find(leaseId, execId);
    Lease lease = leases.get(leaseId);
    if (lease.state != LeaseState.RUNNING || lease.targetId == null) {
      throw TargetRefusal.conflict(
          TargetRefusal.LEASE_NOT_RUNNING,
          "Lease " + leaseId + " is " + lease.state + "; its commands' logs went with its container");
    }
    TargetExec.Outcome outcome =
        exec.call(
            lease.targetId,
            new Exec(
                Ids.newId(),
                ExecOp.LOG_PAGE,
                leaseId.toString(),
                execId.toString(),
                null,
                null,
                null,
                cursor,
                null,
                row.secretEnv));
    if (outcome instanceof TargetExec.Answered answered) {
      ExecResult result = answered.result();
      if (result.status() == DockerStatus.OK) {
        long next = result.offset() == null ? cursor : result.offset();
        return new Page(result.text(), next, result.more());
      }
      if (result.status() == DockerStatus.REFUSED
          && result.detail() != null
          && result.detail().contains("withheld")) {
        throw TargetRefusal.conflict(TargetRefusal.EXEC_LOG_WITHHELD, result.detail());
      }
      if (result.status() == DockerStatus.NOT_FOUND) {
        throw logNotFound(leaseId, execId, row, result.detail());
      }
    }
    throw refusal(outcome, leaseId, execId);
  }

  /**
   * The runner's prefix of its answer for a command it has no directory of in the lease's container
   * ({@code LeaseExecs#noSuchExec}); its other NOT_FOUND answers are about the lease.
   */
  static final String RUNNER_NO_EXEC = "no exec ";

  /** The 409 for a runner's NOT_FOUND to the log read of a command this service knows (qits-3969). */
  static TargetRefusal logNotFound(UUID leaseId, UUID execId, LeaseExec row, String detail) {
    String said = detail == null || detail.isBlank() ? "no answer" : detail;
    if (detail != null && detail.startsWith(RUNNER_NO_EXEC)) {
      return TargetRefusal.conflict(
          TargetRefusal.EXEC_LOG_GONE,
          "Command "
              + execId
              + " ("
              + row.state
              + (row.exitCode == null ? "" : ", exit code " + row.exitCode)
              + ") ran in lease "
              + leaseId
              + ", but its runner holds no log for it: its container was recreated ("
              + said
              + ")");
    }
    return TargetRefusal.conflict(
        TargetRefusal.TARGET_UNAVAILABLE,
        "The runner of lease "
            + leaseId
            + " does not hold it running now, so command "
            + execId
            + "'s log is not read yet ("
            + said
            + ")");
  }

  // --- refresh --------------------------------------------------------------------------------

  /**
   * The lease's RUNNING commands brought up to date: from its runner while the lease runs, a
   * command it no longer reports FAILED; all of them FAILED once the lease stopped running. A runner
   * that does not answer changes nothing.
   */
  void refresh(UUID leaseId) {
    Lease lease = leases.find(leaseId);
    if (lease == null) {
      return;
    }
    List<LeaseExec> running =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    LeaseExec.<LeaseExec>list(
                        "leaseId = ?1 and state = ?2 order by id", leaseId, LeaseExec.RUNNING));
    if (running.isEmpty()) {
      return;
    }
    Instant now = Instant.now();
    if (lease.state != LeaseState.RUNNING || lease.targetId == null) {
      settle(lease, running, Map.of(), "its lease is " + lease.state, now);
      return;
    }
    List<String> ids =
        running.stream().filter(r -> r.startedAt != null).map(r -> r.id.toString()).toList();
    Map<String, ExecReport> reports = new HashMap<>();
    if (!ids.isEmpty()) {
      TargetExec.Outcome outcome =
          exec.call(
              lease.targetId,
              new Exec(
                  Ids.newId(),
                  ExecOp.STATES,
                  leaseId.toString(),
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  ids));
      if (!(outcome instanceof TargetExec.Answered answered)
          || answered.result().status() != DockerStatus.OK) {
        return;
      }
      for (ExecReport report : answered.result().execs()) {
        reports.put(report.execId(), report);
      }
    }
    settle(
        lease,
        running,
        reports,
        "its runner no longer has it: its container was recreated, or it never started",
        now);
  }

  /**
   * Unsolicited completion push from a target's runner: settles the row immediately and publishes
   * {@code TargetExecChanged} so the lease's owner wakes up without waiting for its next poll.
   */
  public void onExecExited(UUID targetId, ExecExited frame) {
    if (targetId == null || frame == null || frame.report() == null) {
      return;
    }
    UUID leaseId;
    UUID execId;
    try {
      leaseId = UUID.fromString(frame.leaseId());
      execId = UUID.fromString(frame.report().execId());
    } catch (IllegalArgumentException ignored) {
      return;
    }
    Lease lease = leases.find(leaseId);
    if (lease == null || !targetId.equals(lease.targetId)) {
      return;
    }
    Instant now = Instant.now();
    LeaseExec settled =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  LeaseExec row = LeaseExec.findById(execId, LockModeType.PESSIMISTIC_WRITE);
                  if (row == null || !leaseId.equals(row.leaseId) || !row.running()) {
                    return null;
                  }
                  apply(row, frame.report(), now);
                  return row.running() ? null : row;
                });
    if (settled != null) {
      events.execChanged(lease, settled);
    }
  }

  /** Each RUNNING row against its report: applied, or FAILED with {@code missing} when none. */
  private void settle(
      Lease lease,
      List<LeaseExec> running,
      Map<String, ExecReport> reports,
      String missing,
      Instant now) {
    List<LeaseExec> finished =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<LeaseExec> ended = new ArrayList<>();
                  for (LeaseExec stale : running) {
                    LeaseExec row = LeaseExec.findById(stale.id, LockModeType.PESSIMISTIC_WRITE);
                    if (row == null || !row.running()) {
                      continue;
                    }
                    ExecReport report = reports.get(row.id.toString());
                    if (report != null) {
                      apply(row, report, now);
                      if (!row.running()) {
                        ended.add(row);
                      }
                    } else if (row.startedAt != null
                        || row.createdAt.plus(UNCONFIRMED).isBefore(now)
                        || !missing.startsWith("its runner")) {
                      row.state = LeaseExec.FAILED;
                      row.detail = missing;
                      row.endedAt = now;
                      ended.add(row);
                    }
                  }
                  return ended;
                });
    for (LeaseExec done : finished) {
      events.execChanged(lease, done);
    }
  }

  /** A runner's report onto its row. */
  static void apply(LeaseExec row, ExecReport report, Instant now) {
    String state = report.state().name();
    if (!row.running()) {
      return;
    }
    row.state = state;
    row.exitCode = report.exitCode();
    row.oomKilled = report.oomKilled();
    row.detail = report.detail();
    if (!row.running()) {
      row.endedAt = now;
    }
  }

  // --- internals ------------------------------------------------------------------------------

  private Lease owned(UUID leaseId, String ownerApp) {
    Lease lease = leases.get(leaseId);
    if (ownerApp == null || !ownerApp.equals(lease.ownerApp)) {
      throw TargetRefusal.forbidden(
          TargetRefusal.NOT_YOUR_LEASE, "Lease " + leaseId + " is " + lease.ownerApp + "'s");
    }
    return lease;
  }

  /** The lease, locked, when it is a RUNNING RELEASE lease on a target; else a 404 or 409. */
  private static Lease runningRelease(UUID leaseId, LockModeType lock) {
    Lease lease = Lease.findById(leaseId, lock);
    if (lease == null) {
      throw TargetRefusal.notFound("No lease " + leaseId);
    }
    if (lease.slotType != SlotType.RELEASE) {
      throw TargetRefusal.conflict(
          TargetRefusal.NOT_A_RELEASE_LEASE,
          "Lease " + leaseId + " is " + lease.slotType + "; commands run in a RELEASE lease");
    }
    if (lease.state != LeaseState.RUNNING || lease.targetId == null) {
      throw TargetRefusal.conflict(
          TargetRefusal.LEASE_NOT_RUNNING,
          "Lease " + leaseId + " is " + lease.state + "; commands run in a RUNNING lease");
    }
    return lease;
  }

  private LeaseExec find(UUID leaseId, UUID execId) {
    LeaseExec row =
        execId == null
            ? null
            : QuarkusTransaction.requiringNew().call(() -> LeaseExec.findById(execId));
    if (row == null || !row.leaseId.equals(leaseId)) {
      throw TargetRefusal.notFound(
          TargetRefusal.NO_SUCH_EXEC, "No command " + execId + " in lease " + leaseId);
    }
    return row;
  }

  private static LeaseExec update(UUID id, java.util.function.Consumer<LeaseExec> change) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              LeaseExec row = LeaseExec.findById(id, LockModeType.PESSIMISTIC_WRITE);
              change.accept(row);
              return row;
            });
  }

  /** A start's key, or null for none; 400 when it is not a short token. */
  static String keyOf(String key) {
    if (key == null) {
      return null;
    }
    if (!START_KEY.matcher(key).matches()) {
      throw TargetRefusal.badRequest(
          "A start's key is 1 to 128 of A-Z, a-z, 0-9, '.', '_' and '-', not " + key);
    }
    return key;
  }

  /** A start's argv: its own, or its script wrapped; 400 when neither, both, or malformed. */
  static List<String> argvOf(Start start) {
    boolean hasArgv = start.argv() != null && !start.argv().isEmpty();
    boolean hasScript = start.script() != null && !start.script().isBlank();
    if (hasArgv == hasScript) {
      throw TargetRefusal.badRequest("A command is an argv or a script: exactly one of them");
    }
    List<String> argv =
        hasArgv
            ? start.argv()
            : List.of("/bin/sh", "-c", SCRIPT_WRAPPER, "qits-step", start.script());
    long bytes = 0;
    for (String element : argv) {
      if (element == null || element.indexOf('\0') >= 0) {
        throw TargetRefusal.badRequest("A command's argument is null or holds a NUL");
      }
      bytes += element.getBytes(StandardCharsets.UTF_8).length;
    }
    if (bytes > MAX_BYTES) {
      throw TargetRefusal.badRequest("A command is at most " + MAX_BYTES + " bytes");
    }
    return List.copyOf(argv);
  }

  /** A start's environment, checked; 400 for a key a shell cannot export or a value it cannot hold. */
  static Map<String, String> envOf(Map<String, String> env) {
    if (env == null) {
      return Map.of();
    }
    if (env.size() > MAX_ENV) {
      throw TargetRefusal.badRequest("A command takes at most " + MAX_ENV + " variables");
    }
    long bytes = 0;
    for (Map.Entry<String, String> variable : env.entrySet()) {
      if (variable.getKey() == null || !ENV_KEY.matcher(variable.getKey()).matches()) {
        throw TargetRefusal.badRequest("Not an environment key: " + variable.getKey());
      }
      if (variable.getValue() == null || variable.getValue().indexOf('\0') >= 0) {
        throw TargetRefusal.badRequest(
            "The value of " + variable.getKey() + " is null or holds a NUL");
      }
      bytes += variable.getValue().getBytes(StandardCharsets.UTF_8).length;
    }
    if (bytes > MAX_BYTES) {
      throw TargetRefusal.badRequest("A command's environment is at most " + MAX_BYTES + " bytes");
    }
    return new java.util.LinkedHashMap<>(env);
  }

  /**
   * The request a command works for: in a preparer the one it names ({@code rel-…}) or none; in a
   * request's own lease always that lease's, and naming another is a 400.
   */
  static String workKeyOf(Lease lease, String asked) {
    String named = asked == null || asked.isBlank() ? null : asked.strip();
    if (lease.preparer()) {
      if (named != null) {
        Leases.requireReleaseWorkKey(named);
      }
      return named;
    }
    if (named != null && !named.equals(lease.workKey)) {
      throw TargetRefusal.badRequest(
          "A command in a request's lease works for its request, " + lease.workKey + ", not " + named);
    }
    return lease.workKey;
  }

  /** The refusal for an outcome that is not an OK answer. */
  static TargetRefusal refusal(TargetExec.Outcome outcome, UUID leaseId, UUID execId) {
    return switch (outcome) {
      case TargetExec.NotConnected none ->
          TargetRefusal.conflict(
              TargetRefusal.TARGET_UNAVAILABLE,
              "The runner of lease " + leaseId + "'s target is not connected");
      case TargetExec.TimedOut late ->
          TargetRefusal.of(
              504,
              TargetRefusal.DOCKER_TIMEOUT,
              "The runner did not answer within " + late.waited());
      case TargetExec.Answered answered -> {
        ExecResult result = answered.result();
        yield switch (result.status()) {
          case NOT_FOUND ->
              TargetRefusal.notFound(
                  TargetRefusal.NO_SUCH_EXEC,
                  "The runner has no command " + execId + " in lease " + leaseId + ": " + result.detail());
          case REFUSED -> TargetRefusal.conflict(TargetRefusal.EXEC_REFUSED, result.detail());
          default -> TargetRefusal.of(502, TargetRefusal.DOCKER_FAILED, result.detail());
        };
      }
    };
  }

  private static ArrayNode array(List<String> values) {
    ArrayNode array = JsonNodeFactory.instance.arrayNode();
    values.forEach(array::add);
    return array;
  }

  /** A stored JSON array of strings as a list; empty when it is none. */
  public static List<String> strings(String stored) {
    JsonNode node = LeaseSpecs.parse(stored);
    List<String> out = new ArrayList<>();
    if (node != null && node.isArray()) {
      node.forEach(member -> out.add(member.asText()));
    }
    return List.copyOf(out);
  }
}
