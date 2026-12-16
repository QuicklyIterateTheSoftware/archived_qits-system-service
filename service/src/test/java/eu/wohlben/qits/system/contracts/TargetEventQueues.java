package eu.wohlben.qits.system.contracts;

import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.TargetEvents;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ClientProxy;
import java.lang.reflect.Field;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * <b>Waits out the two single-thread queues every target event passes through</b> (qits-3410), so
 * the golden-master recording's window over {@code PublishedEvents} is the same on every run.
 *
 * <p>{@code TargetEvents} never publishes on the caller's thread: a request that changes a lease or
 * deletes a target builds its event there and hands it to the {@code system-targets-events}
 * executor, which publishes it whenever it gets to it — before the answer is read on one run and
 * after it on another. The same holds one step back for the {@code system-targets-allocator}, whose
 * pass a request asks for and whose lease changes go the same way. Each executor is a single thread
 * working in order, so a no-op submitted to it has run once everything handed to it before has: the
 * allocator first, since its pass hands events on to the publisher.
 *
 * <p>Both are private fields of the shipped beans, reached by reflection; the shipped code has no
 * reason to expose them and the suite no other way to wait for them.
 */
final class TargetEventQueues {

  private static final long TIMEOUT_SECONDS = 30;

  private TargetEventQueues() {}

  /** Returns once every allocation pass and every target event queued so far has gone out. */
  static void settle() {
    drain(TargetAllocation.class, "worker");
    drain(TargetEvents.class, "publisher");
  }

  private static void drain(Class<?> type, String name) {
    Object bean = ClientProxy.unwrap(Arc.container().instance(type).get());
    try {
      Field field = type.getDeclaredField(name);
      field.setAccessible(true);
      ExecutorService executor = (ExecutorService) field.get(bean);
      executor.submit(() -> {}).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(type.getSimpleName() + "." + name + " was not drained", e);
    } catch (ReflectiveOperationException | ExecutionException | TimeoutException e) {
      throw new AssertionError(type.getSimpleName() + "." + name + " was not drained", e);
    }
  }
}
