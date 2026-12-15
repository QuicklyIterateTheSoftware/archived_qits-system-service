package eu.wohlben.qits.system.targets;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.runner.protocol.Heartbeat;
import eu.wohlben.qits.runner.protocol.Hello;
import eu.wohlben.qits.runner.protocol.RunnerCodec;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import eu.wohlben.qits.runner.protocol.health.HealthReport;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.HealthChecked;
import eu.wohlben.qits.systemrunner.protocol.Inventory;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import eu.wohlben.qits.systemrunner.protocol.LeaseState;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import eu.wohlben.qits.systemrunner.protocol.LoginState;
import eu.wohlben.qits.systemrunner.protocol.NodeMemory;
import eu.wohlben.qits.systemrunner.protocol.SignInProgress;
import eu.wohlben.qits.systemrunner.protocol.SignInState;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCapabilities;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCodec;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerMessage;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A qits-system-runner as the socket sees one: a real WebSocket to {@code /system/targets/socket},
 * speaking the runner protocol through the same codecs the runner uses, and keeping every frame the
 * server sent so a test can wait for the one it is about.
 */
public final class FakeTargetRunner implements AutoCloseable {

  static final Duration TIMEOUT = Duration.ofSeconds(20);

  static final RunnerCodec<SystemRunnerMessage> CODEC =
      new RunnerCodec<>(SystemRunnerProtocol.VOCABULARY, new SystemRunnerCodec());

  private static final ObjectMapper JSON = new ObjectMapper();

  private final WebSocket socket;
  private final LinkedBlockingQueue<RunnerMessage> inbox = new LinkedBlockingQueue<>();
  private final List<RunnerMessage> seen = new ArrayList<>();
  /**
   * Every {@code estate}'s {@code warmImages} as the raw text carried it (qits-1692) — a field the
   * pinned protocol jar's {@code Estate} does not hold yet, so the decoded frame drops it.
   */
  private final LinkedBlockingQueue<Object> warmImages = new LinkedBlockingQueue<>();
  /**
   * Every {@code estate} as the raw text carried it (qits-3371): its {@code workVolumes} and a
   * RELEASE entry's slot type, which the pinned protocol jar does not spell yet.
   */
  private final LinkedBlockingQueue<Map<String, Object>> rawEstates = new LinkedBlockingQueue<>();
  private final CountDownLatch closed = new CountDownLatch(1);
  private final AtomicInteger closeCode = new AtomicInteger(-1);
  private final AtomicReference<String> closeReason = new AtomicReference<>("");

  /**
   * What answers a {@code docker} frame the moment it arrives, as the runner would, or null: then
   * the frame is kept for a test to {@link #await} and answer with {@link #dockerResult}. A caller
   * that cannot wait for the frame itself — a synchronous recording — installs one ({@link
   * #answering}).
   */
  private final AtomicReference<Function<Docker, DockerResult>> answering = new AtomicReference<>();

  private FakeTargetRunner(URI uri, String authorization) {
    WebSocket.Builder builder = HttpClient.newHttpClient().newWebSocketBuilder();
    builder.header("Authorization", authorization);
    this.socket = builder.buildAsync(uri, new Collector()).join();
  }

  /** Dials {@code base}'s target socket with {@code authorization}. */
  public static FakeTargetRunner dial(URI base, String authorization) {
    return new FakeTargetRunner(
        URI.create("ws://" + base.getAuthority() + SystemRunnerProtocol.SOCKET_PATH), authorization);
  }

  public void hello(int slots, String credentialVolume) {
    hello(SystemRunnerBinary.VERSION, slots, credentialVolume);
  }

  /**
   * A hello as {@code version}, reporting {@code releaseIsolation} (qits-3510) as the pinned runner
   * does.
   */
  public void hello(String version, int slots, String credentialVolume) {
    hello(version, slots, credentialVolume, true);
  }

  /** A hello that reports {@code releaseIsolation} or, as a runner before qits-3510, does not. */
  public void hello(String version, int slots, String credentialVolume, boolean releaseIsolation) {
    SystemRunnerCapabilities capabilities =
        new SystemRunnerCapabilities(
            true,
            "amd64",
            "linux",
            slots,
            "ENGINE-1",
            "node-1",
            credentialVolume,
            true,
            releaseIsolation);
    send(
        new Hello(
            version,
            SystemRunnerProtocol.CAPABILITY_VERSION,
            slots,
            capabilities.toWire(),
            List.of(),
            Map.of()));
  }

  public void heartbeat() {
    send(new Heartbeat());
  }

  public void loginState(LoginPresence claude, LoginPresence kimi, String volume) {
    loginState(claude, kimi, "2026-10-23T08:00:00Z", volume);
  }

  /** A login probe stamped {@code checkedAt}, an ISO instant (qits-2975). */
  public void loginState(
      LoginPresence claude, LoginPresence kimi, String checkedAt, String volume) {
    send(new LoginState(claude, kimi, checkedAt, volume));
  }

  /** A sign-in moved, as the runner reports it. */
  public void signInProgress(
      String signInId, String harness, SignInState state, String url, String userCode, String detail) {
    send(new SignInProgress(signInId, harness, state, url, userCode, detail));
  }

  public void inventory(List<LeaseReport> leases, List<String> volumes) {
    send(new Inventory(leases, volumes));
  }

  /** An inventory carrying the node's memory facts (qits-1818); null is a runner that read none. */
  public void inventory(List<LeaseReport> leases, List<String> volumes, NodeMemory node) {
    send(new Inventory(leases, volumes, node));
  }

  public static LeaseReport report(String leaseId, LeaseState state) {
    return new LeaseReport(leaseId, state, null, state == LeaseState.EXITED ? 0 : null, null);
  }

  /** A report carrying the lease's memory facts (qits-1818). */
  public static LeaseReport report(
      String leaseId,
      LeaseState state,
      Long oomKills,
      Long oomEvents,
      Long memoryPeakBytes,
      Boolean oomKilled) {
    return new LeaseReport(
        leaseId,
        state,
        null,
        state == LeaseState.EXITED ? 137 : null,
        null,
        oomKills,
        oomEvents,
        memoryPeakBytes,
        oomKilled);
  }

  public void healthChecked(String requestId, boolean ok) {
    send(HealthChecked.of(new HealthReport(ok, ok ? "" : "docker is gone", requestId, List.of())));
  }

  /** A report naming its checks, as the toolkit's {@code HealthChecks} send it. */
  public void healthChecked(
      String requestId, List<eu.wohlben.qits.runner.protocol.health.CheckResult> checks) {
    boolean ok = checks.stream().allMatch(eu.wohlben.qits.runner.protocol.health.CheckResult::ok);
    send(HealthChecked.of(new HealthReport(ok, ok ? "" : "a check failed", requestId, checks)));
  }

  /**
   * Answers every {@code docker} frame from now on with {@code answer}'s result, off the socket's
   * thread; null goes back to keeping them for {@link #await}. An answer of null leaves that frame
   * unanswered (the service times it out) and unkept.
   */
  public void answering(Function<Docker, DockerResult> answer) {
    answering.set(answer);
  }

  private final AtomicReference<Function<eu.wohlben.qits.systemrunner.protocol.Exec,
          eu.wohlben.qits.systemrunner.protocol.ExecResult>>
      answeringExec = new AtomicReference<>();

  /** As {@link #answering}, for {@code exec} frames (qits-3601); null keeps them for {@link #await}. */
  public void answeringExec(
      Function<eu.wohlben.qits.systemrunner.protocol.Exec,
              eu.wohlben.qits.systemrunner.protocol.ExecResult>
          answer) {
    answeringExec.set(answer);
  }

  /** Answers a {@code docker} request as the runner would. */
  public void dockerResult(Docker request, DockerStatus status, String body) {
    send(new DockerResult(request.requestId(), status, body, false, null, null));
  }

  /**
   * Sends {@code message} in frames of at most 64 KiB, the way the runner's Vert.x client splits a
   * large message (qits-3566); {@link #send} puts it in one frame, which the host refuses past its
   * frame size.
   */
  public void sendInFrames(RunnerMessage message) {
    try {
      sendTextInFrames(JSON.writeValueAsString(CODEC.encode(message)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** Raw text in frames of at most 64 KiB, as {@link #sendInFrames}; a write cut short is fine. */
  public void sendTextInFrames(String text) {
    int frame = 32 * 1024;
    try {
      for (int from = 0; from < text.length(); from += frame) {
        int to = Math.min(text.length(), from + frame);
        socket
            .sendText(text.substring(from, to), to == text.length())
            .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      }
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException cutShort) {
      // The host closed the socket under the message, or stopped reading it.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public void send(RunnerMessage message) {
    try {
      socket.sendText(JSON.writeValueAsString(CODEC.encode(message)), true).join();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** The next frame of {@code type} the server sent that matches, waiting for it; earlier ones are kept. */
  public synchronized <T extends RunnerMessage> T await(Class<T> type, Predicate<T> matching)
      throws InterruptedException {
    for (RunnerMessage message : seen) {
      if (type.isInstance(message) && matching.test(type.cast(message))) {
        seen.remove(message);
        return type.cast(message);
      }
    }
    long deadline = System.currentTimeMillis() + TIMEOUT.toMillis();
    while (System.currentTimeMillis() < deadline) {
      RunnerMessage message = inbox.poll(50, TimeUnit.MILLISECONDS);
      if (message == null) {
        continue;
      }
      if (type.isInstance(message) && matching.test(type.cast(message))) {
        return type.cast(message);
      }
      seen.add(message);
    }
    throw new AssertionError("never received a matching " + type.getSimpleName() + "; got " + seen);
  }

  public <T extends RunnerMessage> T await(Class<T> type) throws InterruptedException {
    return await(type, m -> true);
  }

  /**
   * The next {@code estate}'s raw {@code warmImages} that matches, waiting for it; the ones before
   * it are dropped. A frame without the field reads as null.
   */
  @SuppressWarnings("unchecked")
  public List<String> awaitWarmImages(Predicate<List<String>> matching)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + TIMEOUT.toMillis();
    List<Object> got = new ArrayList<>();
    while (System.currentTimeMillis() < deadline) {
      Object next = warmImages.poll(50, TimeUnit.MILLISECONDS);
      if (next == null) {
        continue;
      }
      List<String> images = next == ABSENT ? null : (List<String>) next;
      if (matching.test(images)) {
        return images;
      }
      got.add(next);
    }
    throw new AssertionError("never received an estate with matching warmImages; got " + got);
  }

  private static final Object ABSENT = new Object();

  /**
   * The next raw {@code estate} that matches, waiting for it; the ones before it are dropped
   * (qits-3371).
   */
  public Map<String, Object> awaitRawEstate(Predicate<Map<String, Object>> matching)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + TIMEOUT.toMillis();
    List<Object> got = new ArrayList<>();
    while (System.currentTimeMillis() < deadline) {
      Map<String, Object> next = rawEstates.poll(50, TimeUnit.MILLISECONDS);
      if (next == null) {
        continue;
      }
      if (matching.test(next)) {
        return next;
      }
      got.add(next);
    }
    throw new AssertionError("never received a matching estate; got " + got);
  }

  /** Every frame of {@code type} arrived so far and not awaited yet, without waiting (qits-3510). */
  public synchronized <T extends RunnerMessage> List<T> seen(Class<T> type) {
    inbox.drainTo(seen);
    return seen.stream().filter(type::isInstance).map(type::cast).toList();
  }

  /** Whether any frame of {@code type} has arrived so far, without waiting for one. */
  public synchronized boolean received(Class<? extends RunnerMessage> type) {
    inbox.drainTo(seen);
    return seen.stream().anyMatch(type::isInstance);
  }

  public int awaitClose() throws InterruptedException {
    if (!closed.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
      throw new AssertionError("the server never closed the socket");
    }
    return closeCode.get();
  }

  /** The close status the server sent so far, or -1 while the socket is open. */
  public int closeCodeSoFar() {
    return closeCode.get();
  }

  public String closeReason() {
    return closeReason.get();
  }

  @Override
  public void close() {
    try {
      socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
    } catch (RuntimeException ignored) {
      // Already gone.
    }
  }

  private void autoAnswer(Function<Docker, DockerResult> answer, Docker request) {
    DockerResult result = answer.apply(request);
    if (result != null) {
      send(result);
    }
  }

  private final class Collector implements WebSocket.Listener {
    private final StringBuilder partial = new StringBuilder();

    @Override
    @SuppressWarnings("unchecked")
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
      partial.append(data);
      if (last) {
        try {
          Map<String, Object> frame = JSON.readValue(partial.toString(), Map.class);
          if (SystemRunnerProtocol.Type.ESTATE.equals(frame.get(SystemRunnerProtocol.Field.TYPE))) {
            Object images = frame.get("warmImages");
            warmImages.add(images == null ? ABSENT : images);
            rawEstates.add(JSON.readValue(partial.toString(), Map.class));
          }
          RunnerMessage message = CODEC.decode(frame);
          Function<Docker, DockerResult> answer = answering.get();
          var execAnswer = answeringExec.get();
          if (answer != null && message instanceof Docker request) {
            CompletableFuture.runAsync(() -> autoAnswer(answer, request));
          } else if (execAnswer != null
              && message instanceof eu.wohlben.qits.systemrunner.protocol.Exec exec) {
            CompletableFuture.runAsync(
                () -> {
                  var result = execAnswer.apply(exec);
                  if (result != null) {
                    send(result);
                  }
                });
          } else {
            inbox.add(message);
          }
        } catch (Exception e) {
          throw new IllegalStateException("an undecodable frame: " + partial, e);
        }
        partial.setLength(0);
      }
      webSocket.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      closeCode.set(statusCode);
      closeReason.set(reason);
      closed.countDown();
      return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      closed.countDown();
    }
  }
}
