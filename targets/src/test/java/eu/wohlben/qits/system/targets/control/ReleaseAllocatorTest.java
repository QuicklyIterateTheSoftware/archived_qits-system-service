package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.system.targets.control.SlotAllocator.Decision;
import eu.wohlben.qits.system.targets.control.SlotAllocator.Memory;
import eu.wohlben.qits.system.targets.control.SlotAllocator.ReleasePool;
import eu.wohlben.qits.system.targets.control.SlotAllocator.Request;
import eu.wohlben.qits.system.targets.control.SlotAllocator.TargetSlots;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** {@link SlotAllocator}'s RELEASE rule (qits-3371): release memory by the MB, not slots. */
class ReleaseAllocatorTest {

  private static final Instant T0 = Instant.parse("2026-12-07T08:00:00Z");
  private static final long GIB = 1024L * 1024 * 1024;
  private static final long MB = 1024L * 1024;

  private static final UUID A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
  private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

  private static Map<SlotType, Integer> used(SlotType type, int count) {
    Map<SlotType, Integer> used = new EnumMap<>(SlotType.class);
    used.put(type, count);
    return used;
  }

  /** A connected target of {@code slots} slots, {@code pool} MB of release memory, no memory figure. */
  private static TargetSlots target(UUID id, String name, int slots, int pool, int poolUsed) {
    return new TargetSlots(id, name, slots, null, null, null, true, false, false)
        .withRelease(new ReleasePool(pool, poolUsed));
  }

  private static int counter;

  private static Request build(int mb) {
    return Request.release(UUID.randomUUID(), 0, T0.plusSeconds(counter++), null, mb * MB, mb);
  }

  private static Request checkout(long chargeBytes) {
    return Request.release(UUID.randomUUID(), 0, T0.plusSeconds(counter++), null, chargeBytes, 0);
  }

  private static long granted(List<Decision> decisions) {
    return decisions.stream().filter(Decision::granted).count();
  }

  // --- the acceptance criterion ------------------------------------------------------------------

  @Test
  void aFourGigabyteLeaseOnAnEightGigabyteTargetLeavesRoomForFourThousandMore() {
    TargetSlots eight = target(A, "alpha", 4, 8000, 0);
    List<Decision> first = SlotAllocator.allocate(List.of(eight), List.of(build(4000)));
    assertEquals(1, granted(first));
    TargetSlots after = eight.plus(build(4000));
    assertEquals(4000, after.release().free());
    assertNull(SlotAllocator.refusal(after, build(4000)), "4000 more fit");
    assertTrue(
        SlotAllocator.refusal(after, build(4001)).contains("has 4000 of 8000 MB of release memory free"));
  }

  @Test
  void anyNumberOfLeasesFitWhileTheirMemoryFits() {
    // One slot, already taken by CI: RELEASE takes none, so 8 leases of 1000 MB fit and a 9th waits.
    TargetSlots oneSlot =
        new TargetSlots(A, "alpha", 1, null, null, used(SlotType.CI, 1), true, false, false)
            .withRelease(new ReleasePool(8000, 0));
    List<Request> queue = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      queue.add(build(1000));
    }
    List<Decision> decisions = SlotAllocator.allocate(List.of(oneSlot), queue);
    assertEquals(8, granted(decisions));
    assertEquals("no target has 1000 MB of release memory free", decisions.get(8).detail());
  }

  @Test
  void fortyLeasesOfOneHundredFitAsOneOfFourThousandDoes() {
    List<Request> queue = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      queue.add(build(100));
    }
    queue.add(build(4000));
    queue.add(build(1));
    List<Decision> decisions = SlotAllocator.allocate(List.of(target(A, "alpha", 2, 8000, 0)), queue);
    assertEquals(41, granted(decisions));
    assertFalse(decisions.get(41).granted());
  }

  // --- the pool and the slots --------------------------------------------------------------------

  @Test
  void releaseLeasesTakeNoSlotAndTheSlotRuleNeverGrantsOne() {
    TargetSlots busy =
        new TargetSlots(A, "alpha", 2, null, null, used(SlotType.RELEASE, 5), true, false, false)
            .withRelease(new ReleasePool(8000, 5000));
    assertEquals(0, busy.usedTotal());
    assertEquals(2, busy.free());
    assertTrue(SlotAllocator.fits(busy, SlotType.CI));
    assertFalse(SlotAllocator.slotsFit(busy, SlotType.RELEASE));
    assertFalse(SlotAllocator.canEverRun(4, Map.of(), SlotType.RELEASE));
  }

  @Test
  void aTargetThatOffersNoReleaseMemoryTakesNoReleaseLease() {
    List<Decision> none =
        SlotAllocator.allocate(List.of(target(A, "alpha", 4, 0, 0)), List.of(build(1), checkout(0)));
    assertEquals(SlotAllocator.NO_RELEASE_TARGET, none.get(0).detail());
    assertEquals(SlotAllocator.NO_RELEASE_TARGET, none.get(1).detail());
  }

  @Test
  void aQuarantinedOrDisconnectedTargetTakesNoReleaseLease() {
    TargetSlots quarantined =
        new TargetSlots(A, "alpha", 4, null, null, null, true, true, false)
            .withRelease(new ReleasePool(8000, 0));
    TargetSlots gone =
        new TargetSlots(B, "beta", 4, null, null, null, false, false, false)
            .withRelease(new ReleasePool(8000, 0));
    assertEquals(
        SlotAllocator.NO_RELEASE_TARGET,
        SlotAllocator.allocate(List.of(quarantined, gone), List.of(build(1))).get(0).detail());
    assertEquals("target alpha is quarantined", SlotAllocator.refusal(quarantined, build(1)));
  }

  @Test
  void aReleaseLeaseGoesWhereTheMostReleaseMemoryIsFree() {
    TargetSlots alpha = target(A, "alpha", 4, 8000, 6000);
    TargetSlots beta = target(B, "beta", 1, 4000, 0);
    assertEquals(B, SlotAllocator.allocate(List.of(alpha, beta), List.of(build(1000))).get(0).targetId());
    assertEquals(B, SlotAllocator.volumeTarget(List.of(alpha, beta)));
  }

  @Test
  void aPinnedReleaseLeaseWaitsOnItsVolumesTargetOnly() {
    TargetSlots alpha = target(A, "alpha", 4, 8000, 6000);
    TargetSlots beta = target(B, "beta", 4, 8000, 0);
    Request pinned = Request.release(UUID.randomUUID(), 0, T0, A, 4000 * MB, 4000);
    Decision decision = SlotAllocator.allocate(List.of(alpha, beta), List.of(pinned)).get(0);
    assertFalse(decision.granted());
    assertEquals("target alpha has 2000 of 8000 MB of release memory free, not 4000", decision.detail());
  }

  // --- the memory: never charged twice, never missed ---------------------------------------------

  @Test
  void aLeaseThatTakesReleaseMemoryIsNotChargedToTheTargetsMemory() {
    // The other leases have used the whole of the memory left beside the pool.
    TargetSlots full =
        target(A, "alpha", 4, 8000, 0).withMemory(new Memory(6 * GIB, 6 * GIB, null));
    assertNull(SlotAllocator.refusal(full, build(8000)), "the pool is its own");
    TargetSlots after = full.plus(build(8000));
    assertEquals(6 * GIB, after.memory().committedBytes(), "the 8000 MB are not in M");
  }

  @Test
  void aCheckoutHoldsItsLimitInThePoolAndNothingOfTheMemory() {
    // qits-3950: a 0 MB lease holds its 1g limit of the pool, and none of the memory beside it.
    TargetSlots poolFull =
        target(A, "alpha", 4, 8000, 8000).withMemory(new Memory(6 * GIB, 0, null));
    assertEquals(
        "target alpha has 0 of 8000 MB of release memory free, not 1024",
        SlotAllocator.refusal(poolFull, checkout(GIB)));

    TargetSlots memoryFull =
        target(A, "alpha", 4, 8000, 0).withMemory(new Memory(6 * GIB, 6 * GIB, null));
    assertNull(SlotAllocator.refusal(memoryFull, checkout(GIB)), "the memory beside is not asked");
    TargetSlots after = memoryFull.plus(checkout(GIB));
    assertEquals(1024, after.release().used(), "its limit is held in the pool");
    assertEquals(6 * GIB, after.memory().committedBytes(), "and is not charged to M");
  }

  @Test
  void aLeaseHoldsTheLargerOfItsMegabytesAndItsLimit() {
    assertEquals(1024, ReleasePool.hold(0, GIB), "a request container at 0 MB");
    assertEquals(6144, ReleasePool.hold(0, 6144 * MB), "the preparer");
    assertEquals(3000, ReleasePool.hold(3000, 3000 * MB), "a container grown to 3000 MB");
    assertEquals(4000, ReleasePool.hold(4000, GIB), "an image build under the checkout limit");
    assertEquals(1, ReleasePool.hold(0, 1), "a part of a MB is a whole one");
    assertEquals(0, ReleasePool.hold(0, 0));
  }

  @Test
  void aLeaseThatHoldsMoreThanThePoolOffersSaysItNeverFits() {
    // qits-laptop offers 6000 MB; the preparer's fixed limit is 6144m.
    Request preparer = Request.release(UUID.randomUUID(), 0, T0, A, 6144 * MB, 0);
    TargetSlots laptop = target(A, "qits-laptop", 0, 6000, 0);
    assertEquals(
        "target qits-laptop offers 6000 MB of release memory, less than the 6144 MB this lease"
            + " holds: it never fits there",
        SlotAllocator.refusal(laptop, preparer));
  }

  // --- the incident of 2026-12-15 (qits-3950) ----------------------------------------------------

  private static final UUID WORKSTATION = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID LAPTOP = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID WS_PROOF = UUID.fromString("00000000-0000-0000-0000-000000000003");

  /** The three release targets as they were: 24000, 6000 and 12000 MB offered, nothing held. */
  private static List<TargetSlots> incidentTargets() {
    return List.of(
        target(WORKSTATION, "workstation", 3, 24000, 0)
            .withMemory(new Memory(22 * GIB, 0, null)),
        target(LAPTOP, "qits-laptop", 0, 6000, 0).withMemory(new Memory(4 * GIB, 0, null)),
        target(WS_PROOF, "ws-proof", 5, 12000, 0).withMemory(new Memory(14 * GIB, 0, null)));
  }

  private static Request preparer(UUID target) {
    return Request.release(UUID.randomUUID(), 10, T0, target, 6144 * MB, 0);
  }

  @Test
  void requestContainersSpreadByWhatThePoolsReallyHaveFree() {
    Request workstationPreparer = preparer(WORKSTATION);
    Request laptopPreparer = preparer(LAPTOP);
    Request wsProofPreparer = preparer(WS_PROOF);
    List<Request> queue = new ArrayList<>();
    queue.add(workstationPreparer);
    queue.add(laptopPreparer);
    queue.add(wsProofPreparer);
    for (int i = 0; i < 22; i++) {
      queue.add(checkout(GIB));
    }
    Map<UUID, Decision> decisions = new java.util.HashMap<>();
    for (Decision decision : SlotAllocator.allocate(incidentTargets(), queue)) {
      decisions.put(decision.leaseId(), decision);
    }

    assertTrue(decisions.get(workstationPreparer.leaseId()).granted(), "the workstation's runs");
    assertEquals(
        "target qits-laptop offers 6000 MB of release memory, less than the 6144 MB this lease"
            + " holds: it never fits there",
        decisions.get(laptopPreparer.leaseId()).detail());
    assertTrue(decisions.get(wsProofPreparer.leaseId()).granted(), "ws-proof's preparer runs");

    Map<UUID, Integer> containers = new java.util.HashMap<>();
    for (Request container : queue.subList(3, queue.size())) {
      Decision decision = decisions.get(container.leaseId());
      assertTrue(decision.granted(), "every container fits somewhere: " + decision.detail());
      containers.merge(decision.targetId(), 1, Integer::sum);
    }
    assertTrue(containers.getOrDefault(LAPTOP, 0) > 0, "qits-laptop takes some: " + containers);
    assertTrue(containers.getOrDefault(WS_PROOF, 0) > 0, "ws-proof takes some: " + containers);
    assertTrue(containers.get(WORKSTATION) < 22, "not all on the workstation: " + containers);

    // Every pool ends within one container's share of the others, as the least-loaded rule
    // spreads them by the share of each pool still open (qits-3950).
    double workstationFree = (24000 - 6144 - containers.get(WORKSTATION) * 1024) / 24000.0;
    double laptopFree = (6000 - containers.get(LAPTOP) * 1024) / 6000.0;
    double wsProofFree = (12000 - 6144 - containers.get(WS_PROOF) * 1024) / 12000.0;
    double most = Math.max(workstationFree, Math.max(laptopFree, wsProofFree));
    double least = Math.min(workstationFree, Math.min(laptopFree, wsProofFree));
    assertTrue(most - least <= 1024 / 6000.0, "free " + workstationFree + "/" + laptopFree + "/" + wsProofFree);
  }

  @Test
  void requestVolumesSpreadByWhatThePoolsReallyHaveFree() {
    // The volume goes where the most is free once the leases' limits are held, not the biggest offer.
    TargetSlots workstation = target(WORKSTATION, "workstation", 3, 24000, 6144 + 17 * 1024);
    TargetSlots laptop = target(LAPTOP, "qits-laptop", 0, 6000, 0);
    TargetSlots wsProof = target(WS_PROOF, "ws-proof", 5, 12000, 6144);
    assertEquals(LAPTOP, SlotAllocator.volumeTarget(List.of(workstation, laptop, wsProof)));
    // What is bound for a pool but not held yet ranks it lower: a request opened, no lease yet.
    assertEquals(
        B,
        SlotAllocator.volumeTarget(
            List.of(target(A, "alpha", 4, 8000, 0), target(B, "beta", 4, 8000, 0)),
            Map.of(A, 1024L)));
    assertEquals(
        A,
        SlotAllocator.volumeTarget(
            List.of(target(A, "alpha", 4, 8000, 0), target(B, "beta", 4, 8000, 0)), Map.of()),
        "a tie goes by the name");
  }

  @Test
  void aSixGigabytePreparerIsGrantedWhenThePoolHasRoomForIt() {
    // The workstation's preparer waited behind 22 containers that the pool never counted.
    TargetSlots room =
        target(WORKSTATION, "workstation", 3, 24000, 10 * 1024)
            .withMemory(new Memory(22 * GIB, 22 * GIB, null));
    assertNull(SlotAllocator.refusal(room, preparer(WORKSTATION)), "the memory beside is full");
    TargetSlots full = target(WORKSTATION, "workstation", 3, 24000, 20 * 1024);
    assertEquals(
        "target workstation has 3520 of 24000 MB of release memory free, not 6144",
        SlotAllocator.refusal(full, preparer(WORKSTATION)));
  }

  @Test
  void aZeroMegabyteLeaseNeverTakesMemoryOutsideThePool() {
    TargetSlots workstation = incidentTargets().get(0);
    TargetSlots next = workstation.plus(preparer(WORKSTATION));
    for (int i = 0; i < 17; i++) {
      Request container = checkout(GIB);
      assertNull(SlotAllocator.refusal(next, container));
      next = next.plus(container);
    }
    assertEquals(0, next.memory().committedBytes(), "nothing charged beside the pool");
    assertEquals(6144 + 17 * 1024, next.release().used());
    assertEquals(
        "target workstation has 448 of 24000 MB of release memory free, not 1024",
        SlotAllocator.refusal(next, checkout(GIB)));
    // A CI lease still has the whole of the memory beside the pool.
    assertNull(SlotAllocator.refusal(next, SlotType.CI, 6 * GIB));
  }

  @Test
  void theCapacityReadCountsWhatTheLeasesHold() {
    TargetSlots alpha = target(A, "alpha", 4, 8000, 0);
    List<SlotAllocator.Grantable> grantable =
        SlotAllocator.grantable(
            List.of(alpha), List.of(checkout(GIB), checkout(GIB)), SlotType.RELEASE, 0);
    assertEquals(8000 - 2048, grantable.get(0).grantable(), "two queued containers hold 2048");
  }

  @Test
  void thePoolIsHeldBackFromTheCapacityOfEveryOtherLease() {
    Target row = new Target();
    row.memoryTotalBytes = 16 * GIB;
    assertEquals(14 * GIB, TargetAllocation.capacityOf(row, 2 * GIB));
    row.maxReleaseMemory = 8000;
    assertEquals(14 * GIB - 8000 * MB, TargetAllocation.capacityOf(row, 2 * GIB));
    assertEquals(14 * GIB, TargetAllocation.capacityBeforeReleaseOf(row, 2 * GIB));
  }

  @Test
  void theSlotsTotalByMemoryIsNeverPricedByARelease() {
    Map<SlotType, Long> prices = new EnumMap<>(SlotType.class);
    prices.put(SlotType.RELEASE, 100 * MB);
    assertNull(SlotAllocator.slotsByMemory(14 * GIB, 0, Map.of(), Map.of(), prices));
    prices.put(SlotType.CI, 6 * GIB);
    assertEquals(2, SlotAllocator.slotsByMemory(14 * GIB, 0, Map.of(), Map.of(), prices));
  }

  // --- the capacity read --------------------------------------------------------------------------

  @Test
  void whatTheTargetsCouldStillGrantOfReleaseIsCountedInMegabytes() {
    TargetSlots alpha = target(A, "alpha", 4, 8000, 4000);
    TargetSlots beta = target(B, "beta", 4, 0, 0);
    List<SlotAllocator.Grantable> grantable =
        SlotAllocator.grantable(List.of(alpha, beta), List.of(build(1000)), SlotType.RELEASE, 0);
    assertEquals(4000, grantable.get(0).held());
    assertEquals(3000, grantable.get(0).grantable(), "the queued 1000 placed first");
    assertNull(grantable.get(0).detail());
    assertEquals(0, grantable.get(1).grantable());
    assertEquals("target beta offers no release memory", grantable.get(1).detail());
  }

  // --- image builds and the shared builder (qits-3886) --------------------------------------------

  private static Request image(int mb) {
    return new Request(
        UUID.randomUUID(), SlotType.IMAGE_BUILD, 0, T0.plusSeconds(counter++), null, MB, null,
        false, mb);
  }

  /** {@code pool} MB offered, an 8 GiB builder, {@code building} MB of image builds on it. */
  private static TargetSlots withBuilder(UUID id, String name, int pool, int used, int building) {
    return new TargetSlots(id, name, 4, null, null, null, true, false, false)
        .withRelease(new ReleasePool(pool, used).withBuilder(8 * GIB, building));
  }

  @Test
  void imageBuildsQueueForTheBuilderThoughThePoolHasRoom() {
    // The workstation on 2026-12-13: 24000 MB offered, an 8 GiB builder, a batch of 4000 MB builds.
    List<Request> queue = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      queue.add(image(4000));
    }
    List<Decision> decisions =
        SlotAllocator.allocate(List.of(withBuilder(A, "workstation", 24000, 0, 0)), queue);
    assertEquals(2, granted(decisions), "8000 of 8192 MB, not the pool's six");
    assertEquals(
        "no target's builder has 4000 MB free for an image build", decisions.get(2).detail());
  }

  @Test
  void anImageBuildIsGrantedWhenTheOneBeforeItEnds() {
    TargetSlots busy = withBuilder(A, "alpha", 24000, 6000, 6000);
    assertEquals(
        "target alpha's builder has 2192 of 8192 MB free for image builds, not 6000",
        SlotAllocator.refusal(busy, image(6000)));
    TargetSlots idle = withBuilder(A, "alpha", 24000, 0, 0);
    assertNull(SlotAllocator.refusal(idle, image(6000)));
  }

  @Test
  void theBuilderHoldsOnlyImageBuildsAndAnUnknownOneHoldsNothing() {
    TargetSlots busy = withBuilder(A, "alpha", 24000, 8000, 8000);
    assertNull(SlotAllocator.refusal(busy, build(4000)), "a RELEASE lease is not a build");
    TargetSlots older =
        new TargetSlots(A, "alpha", 4, null, null, null, true, false, false)
            .withRelease(new ReleasePool(24000, 8000).withBuilder(null, 8000));
    assertNull(SlotAllocator.refusal(older, image(4000)), "an older runner reports no builder");
  }

  @Test
  void anImageBuildLargerThanTheBuilderRunsAloneRatherThanWaitingForEver() {
    assertNull(SlotAllocator.refusal(withBuilder(A, "alpha", 24000, 0, 0), image(10000)));
    assertTrue(
        SlotAllocator.refusal(withBuilder(A, "alpha", 24000, 1000, 1000), image(10000))
            .contains("builder has 7192 of 8192 MB free"));
  }

  @Test
  void whatTheTargetsCouldStillGrantOfImageBuildsIsBoundByTheBuilder() {
    List<SlotAllocator.Grantable> grantable =
        SlotAllocator.grantable(
            List.of(withBuilder(A, "alpha", 24000, 4000, 4000)), List.of(), SlotType.IMAGE_BUILD, 0);
    assertEquals(4192, grantable.get(0).grantable());
  }

  // --- one budget, run in turn (qits-3950) -------------------------------------------------------

  /** What an idle container or preparer holds: the 128m idle limit. */
  private static final int IDLE = 128;

  /** A growth of a lease placed on {@code target}: it holds {@code held} and asks to hold {@code wanted}. */
  private static Request growth(UUID lease, UUID target, int held, int wanted, Instant asked) {
    return Request.release(lease, 0, asked, target, 0, Math.max(0, wanted - held));
  }

  /**
   * One container of the replay, or a preparer: its target, what it holds of the pool, the commands
   * it runs and still has to run, and the growth it waits for.
   */
  private static final class Box {
    final UUID id = UUID.randomUUID();
    final String name;
    final UUID target;
    final java.util.ArrayDeque<Integer> todo = new java.util.ArrayDeque<>();
    final List<int[]> running = new ArrayList<>(); // {mb, passes left}
    int held = IDLE;
    Integer wanted;
    Instant askedAt;
    int waitedFor;
    int mostWaited;
    Box preparer;
    boolean checkedOut;
    boolean finished;

    Box(String name, UUID target) {
      this.name = name;
      this.target = target;
    }

    int runningMb() {
      return running.stream().mapToInt(r -> r[0]).sum();
    }
  }

  /**
   * The outcome of a replay: its passes, the most held at once, the longest wait, where the requests
   * went, and how many each target held provisioned right after the burst.
   */
  private record Replayed(
      int passes,
      int mostHeld,
      int mostWaited,
      Map<String, Integer> requests,
      Map<String, Integer> provisionedAtFirst) {}

  private static Replayed replay(Map<String, Integer> pools, int requests, int[][] steps) {
    return replay(pools, Map.of(), requests, steps);
  }

  /**
   * Today's replay, in passes: qits-release's behaviour against this rule. {@code requests} are
   * opened in one burst: each request's volume goes where {@link SlotAllocator#volumeTarget} puts
   * it, counting what is already bound for each target (a checkout each), and its container is made
   * at once there, idle. Every container holds the idle limit with nothing running; before a
   * command it asks to hold what runs plus the command, and starts it once granted; after, it gives
   * back all but what still runs, which drops a growth it waits for, and asks again (behind every
   * older ask). Each target's preparer runs up to 4 checkouts (1000 MB each) at once; each request's
   * container runs its steps after its checkout, one at a time.
   */
  private static Replayed replay(
      Map<String, Integer> pools, Map<String, Integer> runsAtOnce, int requests, int[][] steps) {
    Map<UUID, String> names = new java.util.LinkedHashMap<>();
    Map<UUID, Integer> totals = new java.util.HashMap<>();
    Map<UUID, Box> preparers = new java.util.LinkedHashMap<>();
    List<Box> all = new ArrayList<>();
    pools.forEach(
        (name, mb) -> {
          UUID id = UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
          names.put(id, name);
          totals.put(id, mb);
          Box preparer = new Box("preparer on " + name, id);
          preparers.put(id, preparer);
          all.add(preparer);
        });
    java.util.function.Function<UUID, Integer> heldOn =
        id -> all.stream().filter(b -> b.target.equals(id)).mapToInt(b -> b.held).sum();
    // The burst: every volume placed before any checkout ran, each bound for a checkout; a request
    // no target has room for waits unprovisioned, and is placed once a provisioned one ends.
    Map<UUID, Long> pending = new java.util.HashMap<>();
    Map<UUID, Integer> concurrency = new java.util.HashMap<>();
    names.forEach(
        (id, name) -> {
          if (runsAtOnce.containsKey(name)) {
            concurrency.put(id, runsAtOnce.get(name));
          }
        });
    Map<UUID, Integer> provisioned = new java.util.HashMap<>();
    Map<String, Integer> spread = new java.util.TreeMap<>();
    java.util.ArrayDeque<Box> unprovisioned = new java.util.ArrayDeque<>();
    for (int i = 0; i < requests; i++) {
      Box box = new Box("rel-rr-" + i + "-c1", null);
      for (int mb : steps[i % steps.length]) {
        box.todo.add(mb);
      }
      unprovisioned.add(box);
    }
    List<Box> containers = new ArrayList<>();
    Map<UUID, Box> byId = new java.util.HashMap<>();
    all.forEach(b -> byId.put(b.id, b));
    Map<Box, java.util.ArrayDeque<Box>> checkouts = new java.util.HashMap<>();
    Runnable provision =
        () -> {
          while (!unprovisioned.isEmpty()) {
            List<TargetSlots> slots = new ArrayList<>();
            names.forEach((id, name) -> slots.add(target(id, name, 3, totals.get(id), heldOn.apply(id))));
            UUID on = SlotAllocator.volumeTarget(slots, pending, provisioned, concurrency);
            if (on == null) {
              return;
            }
            Box waiting = unprovisioned.poll();
            Box box = new Box(waiting.name, on);
            box.todo.addAll(waiting.todo);
            pending.merge(on, 1024L, Long::sum);
            provisioned.merge(on, 1, Integer::sum);
            spread.merge(names.get(on), 1, Integer::sum);
            box.preparer = preparers.get(on);
            box.preparer.todo.add(0);
            checkouts.computeIfAbsent(box.preparer, p -> new java.util.ArrayDeque<>()).add(box);
            containers.add(box);
            all.add(box);
            byId.put(box.id, box);
          }
        };
    provision.run();
    Map<String, Integer> provisionedAtFirst = new java.util.TreeMap<>();
    provisioned.forEach((id, n) -> provisionedAtFirst.put(names.get(id), n));
    Map<Box, java.util.ArrayDeque<Box>> checkingOut = new java.util.HashMap<>();
    int mostHeld = 0;
    Instant clock = T0;
    int pass = 0;
    for (; pass < 10_000; pass++) {
      // the commands that end this pass give their memory back at once
      for (Box box : all) {
        int before = box.running.size();
        box.running.removeIf(r -> --r[1] <= 0);
        int ended = before - box.running.size();
        if (preparers.containsValue(box)) {
          for (int i = 0; i < ended; i++) {
            Box done = checkingOut.get(box).poll();
            done.checkedOut = true;
            pending.merge(done.target, -1024L, Long::sum);
          }
        } else if (ended > 0 && box.todo.isEmpty() && box.running.isEmpty() && !box.finished) {
          // the request ends: its volume goes, and a waiting one is provisioned
          box.finished = true;
          provisioned.merge(box.target, -1, Integer::sum);
        }
        if (ended > 0) {
          box.held = Math.max(IDLE, box.runningMb());
          box.wanted = null;
        }
      }
      provision.run();
      for (UUID id : concurrency.keySet()) {
        assertTrue(
            provisioned.getOrDefault(id, 0) <= concurrency.get(id),
            "pass " + pass + ": " + names.get(id) + " holds more requests than it runs at once");
      }
      // the asks: one more command each, where one may start
      for (Box box : List.copyOf(all)) {
        boolean isPreparer = preparers.containsValue(box);
        boolean mayAsk =
            isPreparer
                ? !box.todo.isEmpty() && box.running.size() < 4
                : box.checkedOut && !box.todo.isEmpty() && box.running.isEmpty();
        if (mayAsk && box.wanted == null) {
          box.wanted = box.runningMb() + (isPreparer ? 1000 : box.todo.peek());
          clock = clock.plusMillis(1);
          box.askedAt = clock;
        }
      }
      List<Request> queue = new ArrayList<>();
      for (Box box : all) {
        if (box.wanted != null) {
          queue.add(growth(box.id, box.target, box.held, box.wanted, box.askedAt));
        }
      }
      if (queue.isEmpty() && all.stream().allMatch(b -> b.running.isEmpty()) && unprovisioned.isEmpty()) {
        break;
      }
      List<TargetSlots> slots = new ArrayList<>();
      names.forEach((id, name) -> slots.add(target(id, name, 3, totals.get(id), heldOn.apply(id))));
      List<Decision> decisions = SlotAllocator.allocate(slots, queue);
      boolean anyRunning = all.stream().anyMatch(b -> !b.running.isEmpty());
      boolean anyGranted = decisions.stream().anyMatch(Decision::granted);
      assertTrue(anyRunning || anyGranted, "pass " + pass + ": nothing runs and nothing is granted");
      // oldest first: once one waits for a target's pool, nothing asked after it there is granted
      java.util.Set<UUID> oneWaits = new java.util.HashSet<>();
      for (Decision decision : decisions) {
        Box box = byId.get(decision.leaseId());
        if (decision.granted()) {
          assertFalse(oneWaits.contains(box.target), "pass " + pass + ": " + box.name + " passed an older ask");
          box.held = Math.max(box.held, box.wanted);
          if (preparers.containsValue(box)) {
            box.todo.poll();
            checkingOut.computeIfAbsent(box, p -> new java.util.ArrayDeque<>()).add(checkouts.get(box).poll());
            box.running.add(new int[] {1000, 2});
          } else {
            int mb = box.todo.poll();
            box.running.add(new int[] {mb, 1 + mb / 1000});
          }
          box.wanted = null;
          box.mostWaited = Math.max(box.mostWaited, box.waitedFor);
          box.waitedFor = 0;
        } else {
          assertTrue(decision.detail().contains("release memory"), decision.detail());
          oneWaits.add(box.target);
          box.waitedFor++;
        }
      }
      for (UUID id : names.keySet()) {
        int held = heldOn.apply(id);
        assertTrue(held <= totals.get(id), "pass " + pass + ": " + held + " MB held of " + totals.get(id));
      }
      mostHeld = Math.max(mostHeld, all.stream().mapToInt(b -> b.held).sum());
      for (Box box : all) {
        if (box.running.isEmpty()) {
          assertEquals(IDLE, box.held, "pass " + pass + ": idle " + box.name + " holds only the floor");
        }
      }
    }
    assertTrue(unprovisioned.isEmpty(), unprovisioned.size() + " requests were never provisioned");
    assertEquals(requests, containers.size());
    for (Box box : all) {
      assertTrue(box.todo.isEmpty() && box.running.isEmpty(), box.name + " never finished");
      assertEquals(IDLE, box.held, box.name + " holds only the floor at the end");
    }
    int mostWaited = all.stream().mapToInt(b -> b.mostWaited).max().orElse(0);
    return new Replayed(pass, mostHeld, mostWaited, spread, provisionedAtFirst);
  }

  @Test
  void todaysTwentyTwoRequestsOnTenThousandMegabytesAllRunInTurn() {
    // 2026-12-15: the workstation at 10000 MB, its preparer and 22 request containers, every request
    // wanting its 1g checkout and then 3000 to 6000 MB steps. It all ends, nothing deadlocks, the
    // pool is never exceeded and every idle container holds only the floor.
    int[][] steps = {{3000, 1000}, {6000}, {4000, 1000}, {5000, 6000}};
    Replayed outcome = replay(Map.of("workstation", 10000), 22, steps);
    assertTrue(outcome.mostHeld() > 6000, "the pool is used: " + outcome);
    // Nobody waits for ever: the longest wait is bounded by the work before it.
    assertTrue(outcome.mostWaited() < outcome.passes(), outcome.toString());
  }

  @Test
  void aBurstOfTwentyRequestsSpreadsOverEveryReleaseTargetByItsBudget() {
    // 20 requests opened at once against workstation 24000, qits-laptop 13000 and ws-proof 12000:
    // their volumes and containers go to all three in proportion to what each offers (24:13:12 of
    // 20 is 9.8, 5.3 and 4.9), the checkouts run on all three at once, and all of it ends.
    Map<String, Integer> pools = new java.util.LinkedHashMap<>();
    pools.put("workstation", 24000);
    pools.put("qits-laptop", 13000);
    pools.put("ws-proof", 12000);
    int[][] steps = {{3000, 1000}, {6000}, {4000, 1000}, {5000, 6000}};
    Replayed outcome = replay(pools, 20, steps);
    Map<String, Integer> spread = outcome.requests();
    assertTrue(Math.abs(spread.get("workstation") - 10) <= 1, spread.toString());
    assertTrue(Math.abs(spread.get("qits-laptop") - 5) <= 1, spread.toString());
    assertTrue(Math.abs(spread.get("ws-proof") - 5) <= 1, spread.toString());
    assertEquals(20, spread.values().stream().mapToInt(Integer::intValue).sum());
    assertTrue(outcome.mostHeld() > 24000, "all three pools work at once: " + outcome);
  }

  @Test
  void eachTargetIsGivenAsManyRequestsAheadAsItRunsAtOnce() {
    // Three targets that run 1, 2 and 3 requests at once and a burst of 20: exactly 1, 2 and 3 are
    // provisioned, the other 14 wait unprovisioned and are placed as provisioned ones end; all end.
    Map<String, Integer> pools = new java.util.LinkedHashMap<>();
    pools.put("one", 4500);
    pools.put("two", 9000);
    pools.put("three", 13500);
    Map<String, Integer> runsAtOnce = new java.util.HashMap<>();
    pools.forEach((name, mb) -> runsAtOnce.put(name, SlotAllocator.releaseConcurrency(mb, 0, 4000)));
    assertEquals(Map.of("one", 1, "two", 2, "three", 3), runsAtOnce);
    int[][] steps = {{3000, 1000}, {2000}, {4000}};
    Replayed outcome = replay(pools, runsAtOnce, 20, steps);
    assertEquals(Map.of("one", 1, "three", 3, "two", 2), outcome.provisionedAtFirst());
    assertEquals(20, outcome.requests().values().stream().mapToInt(Integer::intValue).sum());
  }

  @Test
  void whatATargetRunsAtOnceIsItsMemoryInBuildsBoundByItsBuilder() {
    assertEquals(6, SlotAllocator.releaseConcurrency(24000, 0, 4000), "an unknown builder");
    assertEquals(
        2, SlotAllocator.releaseConcurrency(24000, 8192, 4000), "an 8 GiB builder holds two");
    assertEquals(6, SlotAllocator.releaseConcurrency(24000, 24000, 4000), "qits-3957: the pool");
    assertEquals(3, SlotAllocator.releaseConcurrency(13000, 13000, 4000));
    assertEquals(1, SlotAllocator.releaseConcurrency(2000, 0, 4000), "a small pool still runs one");
    assertEquals(0, SlotAllocator.releaseConcurrency(0, 8192, 4000), "no pool, nothing");
  }

  // --- the builder follows the release memory (qits-3957) -----------------------------------------

  /** {@code pool} MB offered and a builder of as much, as the runner runs it since qits-3957. */
  private static TargetSlots budget(int pool) {
    return new TargetSlots(A, "workstation", 4, null, null, null, true, false, false)
        .withRelease(new ReleasePool(pool, 0).withBuilder(pool * MB, 0));
  }

  private static int grantedOf(int pool, int count, int mb) {
    List<Request> queue = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      queue.add(image(mb));
    }
    return (int) granted(SlotAllocator.allocate(List.of(budget(pool)), queue));
  }

  @Test
  void aNodeWith40000MbOfReleaseMemoryRunsSixBuildsOf6000MbAtOnce() {
    assertEquals(6, grantedOf(40000, 8, 6000));
  }

  @Test
  void aLaptopSizedNodeRunsWhatFits() {
    assertEquals(2, grantedOf(13000, 4, 6000));
    assertEquals(1, grantedOf(6000, 4, 6000));
  }

  @Test
  void aChangedReleaseMemoryChangesHowManyRunAtOnce() {
    assertEquals(3, grantedOf(20000, 8, 6000));
    assertEquals(6, grantedOf(40000, 8, 6000));
    assertEquals(3, SlotAllocator.releaseConcurrency(20000, 20000, 6000));
    assertEquals(6, SlotAllocator.releaseConcurrency(40000, 40000, 6000));
  }

  /**
   * The runner's gate admits {@code max(1, ⌊B / 8 GiB⌋)} CI builds (its {@code
   * BuildkitSettings.budget}); {@code builderFits} admits as many 8 GiB image builds into the same
   * {@code B}. One figure, two doors, the same answer.
   */
  @Test
  void builderFitsAndTheRunnersGateAgree() {
    int perBuild = 8192;
    for (int pool : new int[] {6000, 8192, 13000, 20000, 40000, 47000}) {
      int gate = Math.max(1, pool / perBuild);
      ReleasePool p = new ReleasePool(pool * 4, 0).withBuilder(pool * MB, 0);
      int admitted = 0;
      while (p.builderFits(perBuild) && admitted < 100) {
        p = p.plus(perBuild, perBuild);
        admitted++;
      }
      assertEquals(gate, admitted, pool + " MB");
    }
  }

  @Test
  void aBuilderInsideTheReleaseMemoryIsNotChargedToTheOtherLeasesAgain() {
    Target row = new Target();
    row.maxReleaseMemory = 40000;
    row.builderMemoryBytes = 40000 * MB;
    assertEquals(0L, TargetAllocation.builderChargeOf(row), "one budget, held back once");
    row.builderMemoryBytes = 8 * GIB;
    assertEquals(0L, TargetAllocation.builderChargeOf(row), "an older runner's builder fits in it");
    row.maxReleaseMemory = null;
    assertEquals(8 * GIB, TargetAllocation.builderChargeOf(row), "none offered: as before");
    row.maxReleaseMemory = 6000;
    assertEquals(8 * GIB - 6000 * MB, TargetAllocation.builderChargeOf(row), "only what is beyond");
  }

  @Test
  void aBigAskIsNeverPassedByASmallOneOnItsTarget() {
    // 6000 MB run; a 6000 MB ask waits; a stream of 1000 MB asks behind it never takes the 3744
    // free MB it waits for, so it runs as soon as the running one ends.
    UUID big = UUID.randomUUID();
    List<Request> queue = new ArrayList<>();
    queue.add(growth(big, A, IDLE, 6000, T0));
    for (int i = 1; i <= 5; i++) {
      queue.add(growth(UUID.randomUUID(), A, IDLE, 1000, T0.plusSeconds(i)));
    }
    TargetSlots busy = target(A, "alpha", 4, 10000, 6000 + 6 * IDLE + IDLE);
    List<Decision> waiting = SlotAllocator.allocate(List.of(busy), queue);
    assertEquals(0, granted(waiting), "nothing passes the big one");
    assertEquals(
        "target alpha has 3104 of 10000 MB of release memory free, but 5872 MB of it go first to"
            + " what was asked before; this waits for 872",
        waiting.get(1).detail());
    TargetSlots freed = target(A, "alpha", 4, 10000, 6 * IDLE + IDLE);
    List<Decision> after = SlotAllocator.allocate(List.of(freed), queue);
    assertTrue(after.get(0).granted(), "the big one goes first");
    // 9104 free: 5872 for the big one, then 872 each for three small ones; the fourth waits.
    assertEquals(4, granted(after), "the small ones fill what is left: " + after);
  }

  @Test
  void anAskThatNeverFitsHoldsNothingBack() {
    // qits-laptop at 13000 MB: a 6000 MB step and a 1g checkout run together; a 14000 MB lease never
    // fits and holds nothing back from the ones behind it. (A growth that never fits is refused at
    // the resize door and never queued.)
    UUID preparer = UUID.randomUUID();
    UUID step = UUID.randomUUID();
    UUID huge = UUID.randomUUID();
    TargetSlots laptop = target(LAPTOP, "qits-laptop", 0, 13000, 2 * IDLE);
    List<Decision> decisions =
        SlotAllocator.allocate(
            List.of(laptop),
            List.of(
                Request.release(huge, 0, T0, LAPTOP, 14000 * MB, 14000),
                growth(step, LAPTOP, IDLE, 6000, T0.plusSeconds(1)),
                growth(preparer, LAPTOP, IDLE, 1000, T0.plusSeconds(2))));
    assertEquals(
        "target qits-laptop offers 13000 MB of release memory, less than the 14000 MB this lease"
            + " holds: it never fits there",
        decisions.get(0).detail());
    assertTrue(decisions.get(1).granted(), "the 6000 MB step runs");
    assertTrue(decisions.get(2).granted(), "and the checkout beside it");
  }

  @Test
  void anAskOnAnotherTargetIsNotHeldBack() {
    UUID big = UUID.randomUUID();
    List<Decision> decisions =
        SlotAllocator.allocate(
            List.of(target(A, "alpha", 4, 8000, 7000), target(B, "beta", 4, 8000, 0)),
            List.of(growth(big, A, 1000, 8000, T0), growth(UUID.randomUUID(), B, 0, 1000, T0.plusSeconds(1))));
    assertFalse(decisions.get(0).granted());
    assertTrue(decisions.get(1).granted(), "beta's pool is its own");
  }

  /**
   * One release run of {@link #runsInOrder}: its home target, its start, its steps ({mb, 1 for an
   * image build}), what its container holds, its running step and its image build's lease.
   */
  private static final class Run {
    final String name;
    final UUID home;
    final Instant startedAt;
    final UUID container = UUID.randomUUID();
    final java.util.ArrayDeque<int[]> todo = new java.util.ArrayDeque<>();
    int held = IDLE;
    int peak;
    UUID imageLease;
    UUID imageOn;
    int imageMb;
    int[] running; // {mb, passes left}
    int gap;
    Instant askedAt;
    // the pass its first step was granted, and the pass its last step ended (its memory free from
    // that pass on: a grant in the same pass comes after it)
    int firstPass = -1;
    int lastPass = -1;

    Run(String name, UUID home, Instant startedAt) {
      this.name = name;
      this.home = home;
      this.startedAt = startedAt;
    }

    boolean done() {
      return todo.isEmpty() && running == null;
    }

    String run() {
      return "qits-release/rel-" + name;
    }
  }

  /**
   * Release runs, in passes, as qits-release asks for their work: one step at a time, each after a
   * pass of nothing (the gap between two steps, while the next is not asked yet). A container step
   * is a growth of the run's container on its home target; an image build is a lease of its own,
   * unpinned when {@code unpinned}. Each step runs 2 passes. Every run that runs keeps what its
   * next step may need ({@code max(peak, 4000)} less what it holds at home), as {@code
   * TargetAllocation.runsInTransaction} computes it.
   */
  private static void runsInOrder(Map<UUID, Integer> pools, List<Run> runs, boolean unpinned) {
    Map<UUID, Run> byLease = new java.util.HashMap<>();
    Instant clock = T0.plusSeconds(3600);
    for (int pass = 0; pass < 1000 && !runs.stream().allMatch(Run::done); pass++) {
      for (Run run : runs) {
        if (run.running != null && --run.running[1] <= 0) {
          run.running = null;
          run.held = IDLE;
          run.imageLease = null;
          run.imageOn = null;
          run.imageMb = 0;
          run.gap = 1;
          run.lastPass = pass;
        } else if (run.running == null && run.gap > 0) {
          run.gap--;
        }
      }
      List<Request> queue = new ArrayList<>();
      for (Run run : runs) {
        if (run.running != null || run.gap > 0 || run.todo.isEmpty()) {
          continue;
        }
        if (run.askedAt == null) {
          clock = clock.plusSeconds(1);
          run.askedAt = clock;
        }
        int[] next = run.todo.peek();
        Request ask;
        if (next[1] == 1) {
          if (run.imageLease == null) {
            run.imageLease = UUID.randomUUID();
          }
          byLease.put(run.imageLease, run);
          ask =
              new Request(
                  run.imageLease, SlotType.IMAGE_BUILD, 0, run.askedAt,
                  unpinned ? null : run.home, next[0] * MB, null, false, next[0]);
        } else {
          byLease.put(run.container, run);
          ask = growth(run.container, run.home, run.held, next[0], run.askedAt);
        }
        queue.add(ask.forRun(run.run(), run.startedAt));
      }
      List<SlotAllocator.RunKeep> keeps = new ArrayList<>();
      for (Run run : runs) {
        if (!run.done()) {
          int atHome = run.held + (run.home.equals(run.imageOn) ? run.imageMb : 0);
          keeps.add(
              new SlotAllocator.RunKeep(
                  run.home, run.run(), run.startedAt, Math.max(0, Math.max(run.peak, 4000) - atHome)));
        }
      }
      List<TargetSlots> slots = new ArrayList<>();
      for (Map.Entry<UUID, Integer> pool : pools.entrySet()) {
        int used = 0;
        for (Run run : runs) {
          if (!run.done() && run.home.equals(pool.getKey())) {
            used += run.held;
          }
          if (pool.getKey().equals(run.imageOn)) {
            used += run.imageMb;
          }
        }
        assertTrue(used <= pool.getValue(), "pass " + pass + ": " + used + " MB held");
        slots.add(target(pool.getKey(), pool.getKey().toString(), 3, pool.getValue(), used));
      }
      for (Decision decision : SlotAllocator.allocate(slots, queue, keeps)) {
        Run run = byLease.get(decision.leaseId());
        if (!decision.granted()) {
          continue;
        }
        int[] step = run.todo.poll();
        if (step[1] == 1) {
          run.imageOn = decision.targetId();
          run.imageMb = step[0];
        } else {
          run.held = step[0];
        }
        run.peak = Math.max(run.peak, step[0]);
        run.running = new int[] {step[0], 2};
        run.askedAt = null;
        if (run.firstPass < 0) {
          run.firstPass = pass;
        }
      }
    }
    for (Run run : runs) {
      assertTrue(run.done(), run.name + " never ended");
    }
  }

  private static Run runOf(String name, UUID home, int startedSecond) {
    Run run = new Run(name, home, T0.plusSeconds(startedSecond));
    run.todo.add(new int[] {6000, 0}); // build and test
    run.todo.add(new int[] {6000, 1}); // image build
    run.todo.add(new int[] {6000, 0}); // publish
    return run;
  }

  @Test
  void aRunThatStartedFirstRunsToItsEndBeforeAnyRunAfterIt() {
    // qits-3950, 2026-12-15: three requests started in order on 10000 MB, each a 6000 MB build,
    // a 6000 MB image build and a 6000 MB publish. Only one 6000 MB step fits at once. Request 1
    // runs from its build to its publish with no step of 2 or 3 between its steps, even in the gaps
    // between them; then 2; then 3. The newer runs ask first, and it changes nothing.
    Run one = runOf("rr-1", A, 1);
    Run two = runOf("rr-2", A, 2);
    Run three = runOf("rr-3", A, 3);
    runsInOrder(Map.of(A, 10000), List.of(three, two, one), false);
    assertTrue(one.lastPass <= two.firstPass, "2 ran before 1 ended: " + one.lastPass + "/" + two.firstPass);
    assertTrue(two.lastPass <= three.firstPass, "3 ran before 2 ended: " + two.lastPass + "/" + three.firstPass);
  }

  @Test
  void anUnpinnedImageBuildOfAnOlderRunGoesFirstOnEveryTarget() {
    // Two targets of 8000 MB, runs 1 and 3 at home on A and run 2 on B; image builds go to any
    // target. Each run still ends before a run that started after it on the same target takes the
    // memory its next step needs, and all of it ends.
    Run one = runOf("rr-1", A, 1);
    Run two = runOf("rr-2", B, 2);
    Run three = runOf("rr-3", A, 3);
    Map<UUID, Integer> pools = new java.util.LinkedHashMap<>();
    pools.put(A, 8000);
    pools.put(B, 8000);
    runsInOrder(pools, List.of(three, two, one), true);
    assertTrue(one.lastPass <= three.firstPass, "3 ran before 1 ended: " + one.lastPass + "/" + three.firstPass);
  }

  @Test
  void aWaitingImageBuildOfAnOlderRunTakesTheNextFreeMemoryOnAnyTarget() {
    // A has 2000 MB open, B 3000. Run 2's image build (6000) was asked first, run 1's (6000) after
    // it, and run 3's (3000) last; none fits. Run 1 started first: it goes first, and what it waits
    // for on B (the most open) is held back from 2 and 3.
    Request two =
        new Request(UUID.randomUUID(), SlotType.IMAGE_BUILD, 0, T0.plusSeconds(10), null, 6000 * MB, null, false, 6000)
            .forRun("rr-2", T0.plusSeconds(2));
    Request one =
        new Request(UUID.randomUUID(), SlotType.IMAGE_BUILD, 0, T0.plusSeconds(11), null, 6000 * MB, null, false, 6000)
            .forRun("rr-1", T0.plusSeconds(1));
    Request three =
        new Request(UUID.randomUUID(), SlotType.IMAGE_BUILD, 0, T0.plusSeconds(12), null, 3000 * MB, null, false, 3000)
            .forRun("rr-3", T0.plusSeconds(3));
    List<Decision> first =
        SlotAllocator.allocate(
            List.of(target(A, "alpha", 3, 8000, 6000), target(B, "beta", 3, 8000, 5000)),
            List.of(two, three, one));
    assertEquals(List.of(one.leaseId(), two.leaseId(), three.leaseId()), first.stream().map(Decision::leaseId).toList());
    assertTrue(first.stream().noneMatch(Decision::granted), first.toString());
    // B frees: run 1's build takes it, though run 2's was asked first.
    List<Decision> next =
        SlotAllocator.allocate(
            List.of(target(A, "alpha", 3, 8000, 6000), target(B, "beta", 3, 8000, 0)),
            List.of(two, three, one));
    assertEquals(B, next.get(0).targetId());
    assertFalse(next.get(1).granted(), next.toString());
    assertFalse(next.get(2).granted(), "run 3 passed run 2, which waits for B: " + next);
  }

  /** A run's 6000 MB growth from its idle container, at {@code priority}. */
  private static Request grow(UUID lease, String run, int started, int priority, int asked) {
    return growth(lease, A, IDLE, 6000, T0.plusSeconds(100 + asked))
        .forRun(run, T0.plusSeconds(started), priority);
  }

  @Test
  void aBlockingRequestOpenedAfterThreeLowestOnesGoesNextAndTheRunningOneIsNotStopped() {
    // qits-3950: 10000 MB, three LOWEST requests (priority 0) started at 1, 2 and 3; 1 runs a
    // 6000 MB step. A BLOCKING one (5) started at 4. 2 asked for its 6000 MB step first.
    UUID two = UUID.randomUUID();
    UUID blocking = UUID.randomUUID();
    List<Request> queue =
        List.of(grow(two, "rr-2", 2, 0, 1), grow(blocking, "rr-4", 4, 5, 2));
    List<SlotAllocator.RunKeep> whileOneRuns =
        List.of(
            new SlotAllocator.RunKeep(A, "rr-1", T0.plusSeconds(1), 0, 0),
            new SlotAllocator.RunKeep(A, "rr-2", T0.plusSeconds(2), 3872, 0),
            new SlotAllocator.RunKeep(A, "rr-3", T0.plusSeconds(3), 3872, 0),
            new SlotAllocator.RunKeep(A, "rr-4", T0.plusSeconds(4), 3872, 5));
    List<Decision> running =
        SlotAllocator.allocate(
            List.of(target(A, "alpha", 3, 10000, 6000 + 3 * IDLE)), queue, whileOneRuns);
    // 1's step runs on: nobody takes its memory, and BLOCKING waits first in line.
    assertEquals(blocking, running.get(0).leaseId());
    assertTrue(running.stream().noneMatch(Decision::granted), running.toString());
    // 1's step ends. It keeps 5872 MB for its next step from 2 and 3, not from BLOCKING.
    List<SlotAllocator.RunKeep> oneBetweenSteps =
        List.of(
            new SlotAllocator.RunKeep(A, "rr-1", T0.plusSeconds(1), 5872, 0),
            new SlotAllocator.RunKeep(A, "rr-2", T0.plusSeconds(2), 3872, 0),
            new SlotAllocator.RunKeep(A, "rr-3", T0.plusSeconds(3), 3872, 0),
            new SlotAllocator.RunKeep(A, "rr-4", T0.plusSeconds(4), 3872, 5));
    List<Decision> next =
        SlotAllocator.allocate(List.of(target(A, "alpha", 3, 10000, 4 * IDLE)), queue, oneBetweenSteps);
    assertEquals(A, next.get(0).targetId(), "BLOCKING goes next: " + next);
    assertFalse(next.get(1).granted(), "2 passed BLOCKING: " + next);
  }

  @Test
  void aPriorityChangeReRanksWhatWaits() {
    // Two waiting 6000 MB steps on 10000 MB, room for one. 1 started first at MEDIUM (2), 2 later at
    // HIGH (3): 2 goes first. 1 moves to BLOCKING (5): now 1 goes first.
    UUID one = UUID.randomUUID();
    UUID two = UUID.randomUUID();
    List<TargetSlots> idle = List.of(target(A, "alpha", 3, 10000, 2 * IDLE));
    List<Decision> before =
        SlotAllocator.allocate(idle, List.of(grow(one, "rr-1", 1, 2, 1), grow(two, "rr-2", 2, 3, 2)));
    assertEquals(two, before.get(0).leaseId());
    assertTrue(before.get(0).granted() && !before.get(1).granted(), before.toString());
    List<Decision> after =
        SlotAllocator.allocate(idle, List.of(grow(one, "rr-1", 1, 5, 1), grow(two, "rr-2", 2, 3, 2)));
    assertEquals(one, after.get(0).leaseId());
    assertTrue(after.get(0).granted() && !after.get(1).granted(), after.toString());
  }

  @Test
  void whatRunsKeepOnATargetNeverExceedsWhatItOffersAndTheCapacityReadSaysSo() {
    // qits-3977: qits-laptop, 13000 MB, 1512 held. Five earlier runs keep 22792 MB between steps,
    // more than the node offers. A later run's ask sees at most the offer kept, and the capacity
    // answer holds back what the runs keep, so qits-release reads no room there.
    TargetSlots laptop = target(A, "qits-laptop", 0, 13000, 1512);
    TargetSlots proof = target(B, "ws-proof", 0, 20000, 448);
    List<SlotAllocator.RunKeep> keeps = new ArrayList<>();
    int[] keep = {5120, 5120, 4372, 4372, 3808};
    for (int i = 0; i < keep.length; i++) {
      keeps.add(new SlotAllocator.RunKeep(A, "qits-release/rel-rr-" + i, T0.plusSeconds(i), keep[i]));
    }
    List<SlotAllocator.Grantable> room =
        SlotAllocator.grantable(List.of(laptop, proof), List.of(), SlotType.RELEASE, 0, keeps);
    assertEquals(0, room.get(0).grantable(), "the laptop has no room: its runs keep it");
    assertEquals(20000 - 448, room.get(1).grantable(), "ws-proof has room");
    // without keeps (no run proceeds) the laptop's free memory is room again
    List<SlotAllocator.Grantable> free =
        SlotAllocator.grantable(List.of(laptop, proof), List.of(), SlotType.RELEASE, 0, List.of());
    assertEquals(13000 - 1512, free.get(0).grantable());
    // a growth that waits on the laptop is held back in the answer as it is in a pass
    Request waits =
        growth(UUID.randomUUID(), A, 128, 5248, T0.plusSeconds(60)).forRun("qits-release/rel-rr-9", T0.plusSeconds(60));
    List<SlotAllocator.Grantable> behind =
        SlotAllocator.grantable(List.of(laptop, proof), List.of(waits), SlotType.RELEASE, 0, keeps);
    assertEquals(0, behind.get(0).grantable());
  }

  // --- learned sizing and the CPUs (qits-3958) ---------------------------------------------------

  private static final SlotAllocator.Cpu IDLE_24 = new SlotAllocator.Cpu(24, 3.5);
  private static final SlotAllocator.Cpu BUSY_24 = new SlotAllocator.Cpu(24, 24.0);

  /** A 24-core node with {@code pool} MB of release memory, {@code used} held. */
  private static TargetSlots node(UUID id, String name, int pool, int used, SlotAllocator.Cpu cpu) {
    return new TargetSlots(id, name, 4, null, null, null, true, false, false)
        .withRelease(new ReleasePool(pool, used).withBuilder(pool * MB, 0).withCpu(cpu));
  }

  private static long grantedOf(TargetSlots node, int requests, int mb) {
    List<Request> queue = new ArrayList<>();
    for (int i = 0; i < requests; i++) {
      queue.add(build(mb));
    }
    return granted(SlotAllocator.allocate(List.of(node), queue));
  }

  @Test
  void twentyRequestsOnATwentyFourCoreNodeKeepItsCpusBusyWhenStepsHoldWhatTheyLearned() {
    // The workstation: 20000 MB of release memory, 24 cores, a load of 3.5. At the declared 6000 MB
    // three steps run and 20 cores idle; at what they learned (a 1.2 GiB peak + 25% = 1536 MB)
    // thirteen run at once, one core or more each.
    TargetSlots workstation = node(A, "workstation", 20000, 0, IDLE_24);
    assertEquals(3, grantedOf(workstation, 20, 6000));
    assertEquals(13, grantedOf(workstation, 20, 1536));
  }

  @Test
  void aNodeWhoseCoresAreAllBusyTakesNoMoreWorkWhateverItsMemory() {
    TargetSlots busy = node(A, "workstation", 20000, 0, BUSY_24);
    List<Decision> decisions = SlotAllocator.allocate(List.of(busy), List.of(build(1536)));
    assertFalse(decisions.get(0).granted());
    assertTrue(decisions.get(0).detail().contains("CPUs are busy (load 24.0 on 24 cores)"),
        decisions.get(0).detail());
    assertTrue(SlotAllocator.refusal(busy, build(1536)).contains("CPUs are busy"));
    assertEquals(0, grantedOf(busy, 20, 1536));
    // Work that adds no memory (an idle container) still goes there.
    assertNull(SlotAllocator.releaseRefusal(busy, SlotType.RELEASE, 0, 0));
  }

  @Test
  void unknownCpusNeverHoldWorkBack() {
    assertFalse(SlotAllocator.Cpu.of(null, null).busy());
    assertFalse(SlotAllocator.Cpu.of(24, null).known());
    assertEquals(13, grantedOf(node(A, "older-runner", 20000, 0, null), 20, 1536));
  }

  @Test
  void theLeastBusyNodeWithMemoryRoomTakesTheWork() {
    TargetSlots loaded = node(A, "alpha", 20000, 0, new SlotAllocator.Cpu(24, 20));
    TargetSlots idle = node(B, "beta", 10000, 0, new SlotAllocator.Cpu(24, 2));
    List<Decision> decisions = SlotAllocator.allocate(List.of(loaded, idle), List.of(build(2000)));
    assertEquals(B, decisions.get(0).targetId());
    // Without room on the idle one, the busier one with room takes it.
    TargetSlots full = node(B, "beta", 10000, 9000, new SlotAllocator.Cpu(24, 2));
    assertEquals(
        A, SlotAllocator.allocate(List.of(loaded, full), List.of(build(2000))).get(0).targetId());
  }

  @Test
  void theLiveCaseAdmitsTheThreeQueuedImageBuildsOnceStepsHoldWhatTheyLearned() {
    // 2026-12-15 20:58, the workstation: 20000 MB of release memory, 24 cores at about 3.5.
    // Declared: qplam 6000 (used 532 MiB), qlana 6000 (used 1.9 GiB), an image build 6000 (used
    // about 1 GiB): 18000 held, so three 4000-6000 MB builds waited for 2000 MB nobody used.
    TargetSlots declared =
        new TargetSlots(A, "workstation", 4, null, null, null, true, false, false)
            .withRelease(
                new ReleasePool(20000, 18000).withBuilder(20000 * MB, 6000).withCpu(IDLE_24));
    List<Request> builds = List.of(image(4000), image(6000), image(6000));
    assertEquals(0, granted(SlotAllocator.allocate(List.of(declared), builds)));
    // Learned (peak + 25%, at least 256 MB, rounded up to 64 MB): 832, 2496 and 1344 MB held; the
    // three builds at their learned 1344 MB each all start.
    TargetSlots learned =
        new TargetSlots(A, "workstation", 4, null, null, null, true, false, false)
            .withRelease(
                new ReleasePool(20000, 832 + 2496 + 1344)
                    .withBuilder(20000 * MB, 1344)
                    .withCpu(IDLE_24));
    List<Request> learnedBuilds = List.of(image(1344), image(1344), image(1344));
    assertEquals(3, granted(SlotAllocator.allocate(List.of(learned), learnedBuilds)));
  }

  /**
   * qits-4019: how many more requests a target takes is the admission check asked once more for
   * each, so it is bounded by the count, by memory and by busy CPUs exactly as a hold is.
   */
  @Test
  void requestsTakenAsksTheAdmissionCheckOnceMoreForEach() {
    SlotAllocator.Cpu laptopCpu = new SlotAllocator.Cpu(12, 0.5);
    assertEquals(3, SlotAllocator.requestsTaken(13000, laptopCpu, List.of(), 4000, 3));
    assertEquals(1, SlotAllocator.requestsTaken(13000, laptopCpu, List.of(4000, 4000), 4000, 3));
    assertEquals(0, SlotAllocator.requestsTaken(13000, laptopCpu, List.of(12000, 500), 4000, 3));
    assertEquals(4, SlotAllocator.requestsTaken(32000, IDLE_24, List.of(1000, 1000), 1000, 6));
    assertEquals(2, SlotAllocator.requestsTaken(8000, IDLE_24, List.of(), 4000, 6), "memory");
    assertEquals(0, SlotAllocator.requestsTaken(32000, BUSY_24, List.of(), 1000, 6), "busy CPUs");
    assertEquals(0, SlotAllocator.requestsTaken(0, IDLE_24, List.of(), 1000, 6), "no pool");
    assertEquals(1, SlotAllocator.requestsTaken(2000, IDLE_24, List.of(), 6000, 3), "one always");
  }

  @Test
  void aNodeTakesMoreRequestsAsTheyLearnToHoldLess() {
    List<Integer> ten = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      ten.add(1536);
    }
    assertTrue(SlotAllocator.takesAnotherRequest(20000, IDLE_24, ten, 1536), "11 × 1536 fit");
    ten.add(1536);
    ten.add(1536);
    assertTrue(SlotAllocator.takesAnotherRequest(20000, IDLE_24, ten, 1536), "13 × 1536 fit");
    ten.add(1536);
    assertFalse(SlotAllocator.takesAnotherRequest(20000, IDLE_24, ten, 1536), "14 × 1536 do not");
    assertFalse(SlotAllocator.takesAnotherRequest(20000, BUSY_24, List.of(), 1536), "busy CPUs");
    assertTrue(SlotAllocator.takesAnotherRequest(2000, IDLE_24, List.of(), 6000), "one always");
    assertFalse(SlotAllocator.takesAnotherRequest(0, IDLE_24, List.of(), 1), "no pool");
    // qits-3977: never more than the builder runs at once; memory and CPUs only lower it.
    SlotAllocator.Cpu laptopCpu = new SlotAllocator.Cpu(12, 0.5);
    assertTrue(SlotAllocator.takesAnotherRequest(13000, laptopCpu, List.of(), 1000, 1), "one");
    assertFalse(
        SlotAllocator.takesAnotherRequest(13000, laptopCpu, List.of(1000), 1000, 1),
        "a builder of one build is given one request, however little they hold");
    assertTrue(SlotAllocator.takesAnotherRequest(32000, IDLE_24, List.of(1000, 1000), 1000, 3));
    assertFalse(SlotAllocator.takesAnotherRequest(32000, IDLE_24, List.of(1000, 1000, 1000), 1000, 3));
    assertFalse(
        SlotAllocator.takesAnotherRequest(8000, IDLE_24, List.of(6000), 6000, 3),
        "memory lowers it");
    assertFalse(SlotAllocator.takesAnotherRequest(32000, BUSY_24, List.of(), 1000, 3), "busy CPUs");
    assertTrue(
        SlotAllocator.takesAnotherRequest(32000, IDLE_24, List.of(1000, 1000, 1000), 1000, null),
        "an unknown width does not bound it");
    // A request is sized by a high percentile of those that ended (qits-4016).
    assertEquals(4000, SlotAllocator.requestEstimate(List.of(128, 0), 128, 4000, 4, 75));
    assertEquals(1500, SlotAllocator.requestEstimate(List.of(900, 1500, 6000, 128), 128, 4000, 3, 50));
  }

  /**
   * qits-4016: a release request is sized by the 75th percentile of the peaks of the newest ended
   * requests, fleet-wide; while too few have ended, each missing one counts at the declared figure.
   * Live requests are not in it, so one heavy request that runs moves nothing.
   */
  @Test
  void aRequestIsSizedByAHighPercentileOfTheNewestEndedRequests() {
    // no history: the declared image-build memory
    assertEquals(4000, SlotAllocator.requestEstimate(List.of(), 128, 4000, 20, 75));
    // idle peaks (a request that ran nothing) are no history
    assertEquals(4000, SlotAllocator.requestEstimate(List.of(128, 100, 0), 128, 4000, 20, 75));
    // a few ended: the rest of the 20 still count at 4000
    assertEquals(4000, SlotAllocator.requestEstimate(List.of(1000, 1500, 2000), 128, 4000, 20, 75));
    // 20 ended (above an idle hold of 50): nearest rank, the 15th of 20
    List<Integer> twenty = new java.util.ArrayList<>();
    for (int i = 1; i <= 20; i++) {
      twenty.add(i * 100);
    }
    assertEquals(1500, SlotAllocator.requestEstimate(twenty, 50, 4000, 20, 75));
    // only the newest 20 count (newest first): an old heavy one has aged out
    List<Integer> withOld = new java.util.ArrayList<>(twenty);
    withOld.add(60000);
    assertEquals(1500, SlotAllocator.requestEstimate(withOld, 50, 4000, 20, 75));
    // one heavy request that ended moves it by one rank, not to its own figure
    List<Integer> heavy = new java.util.ArrayList<>(twenty.reversed().subList(0, 19));
    heavy.add(0, 12000);
    assertEquals(1600, SlotAllocator.requestEstimate(heavy, 50, 4000, 20, 75));
    // percentiles at the ends
    assertEquals(100, SlotAllocator.requestEstimate(twenty, 50, 4000, 20, 1));
    assertEquals(2000, SlotAllocator.requestEstimate(twenty, 50, 4000, 20, 100));
  }

  /**
   * qits-4016: qits-laptop (12 cores, 13000 MB) with the peaks of the 20 requests that ended last on
   * 2026-12-16 (most of them an image build held at its declared 4000 or 6000 MB on the shared
   * builder) is given 2 requests at once; once image builds hold their learned figure in the
   * request's container (qits-4015), 3.
   */
  @Test
  void theLaptopIsGivenAtLeastTwoRequestsWithTodaysPeaks() {
    List<Integer> today =
        List.of(
            1792, 4000, 6000, 4000, 6000, 6000, 4000, 6000, 6000, 4000, 6000, 4000, 6000, 6000,
            6000, 4000, 6000, 6000, 4000, 4000);
    int estimate = SlotAllocator.requestEstimate(today, 128, 4000, 20, 75);
    assertEquals(6000, estimate);
    assertEquals(2, SlotAllocator.buildsAtOnce(13000, 12, estimate, 4));
    List<Integer> learned =
        List.of(
            1792, 2400, 3100, 2900, 3800, 1400, 4100, 2200, 3300, 2600, 4300, 1800, 3500, 2900,
            3000, 2500, 3900, 4200, 2700, 3600);
    estimate = SlotAllocator.requestEstimate(learned, 128, 4000, 20, 75);
    assertEquals(3, SlotAllocator.buildsAtOnce(13000, 12, estimate, 4));
  }

  /**
   * qits-4005: a node builds as many requests at once as its release memory holds of a request's
   * learned peak and its cores hold of a build's cores (4), at least 1. Not its shared builder's
   * width: since qits-3959 each request builds its images in its own container.
   */
  @Test
  void aNodeBuildsAsManyRequestsAtOnceAsItsMemoryAndCoresHold() {
    // learned peaks of 3-4 GB: their median sizes a request
    int estimate = SlotAllocator.requestEstimate(List.of(3200, 3500, 3900, 128), 128, 4000, 3, 50);
    assertEquals(3500, estimate);
    assertEquals(3, SlotAllocator.buildsAtOnce(13000, 12, estimate, 4), "qits-laptop");
    assertEquals(3, SlotAllocator.buildsAtOnce(20000, 12, estimate, 4), "ws-proof: by its cores");
    assertEquals(6, SlotAllocator.buildsAtOnce(32000, 24, estimate, 4), "workstation: by its cores");
    assertEquals(1, SlotAllocator.buildsAtOnce(32000, 1, estimate, 4), "one core builds one");
    assertEquals(1, SlotAllocator.buildsAtOnce(2000, 12, estimate, 4), "a small pool still one");
    assertEquals(0, SlotAllocator.buildsAtOnce(0, 12, estimate, 4), "no pool, nothing");
    assertEquals(9, SlotAllocator.buildsAtOnce(32000, null, estimate, 4), "cores not reported");
    assertEquals(9, SlotAllocator.buildsAtOnce(32000, 24, estimate, 0), "no core figure");
    assertEquals(13000, SlotAllocator.buildsAtOnce(13000, null, 0, 4), "no estimate: 1 MB each");
    // never more than memory admits, however many cores
    for (int pool : List.of(1000, 4000, 13000, 20000, 32000, 100000)) {
      for (int cores : List.of(1, 4, 12, 24, 128)) {
        for (int each : List.of(1000, 3500, 6000, 9000)) {
          int builds = SlotAllocator.buildsAtOnce(pool, cores, each, 4);
          assertTrue(builds >= 1, "at least one");
          assertTrue(
              builds == 1 || (long) builds * each <= pool,
              builds + " × " + each + " MB fit " + pool + " MB");
          assertTrue(builds == 1 || builds <= cores / 4, builds + " builds on " + cores + " cores");
        }
      }
    }
    // the count bounds what the node is given, however small its requests learned to be
    int laptop = SlotAllocator.buildsAtOnce(13000, 12, estimate, 4);
    SlotAllocator.Cpu laptopCpu = new SlotAllocator.Cpu(12, 0.5);
    assertTrue(
        SlotAllocator.takesAnotherRequest(13000, laptopCpu, List.of(1000, 1000), 1000, laptop));
    assertFalse(
        SlotAllocator.takesAnotherRequest(
            13000, laptopCpu, List.of(1000, 1000, 1000), 1000, laptop));
  }
}
