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

    // Every pool ends within one container of the others, as the most-free rule spreads them.
    int workstationFree = 24000 - 6144 - containers.get(WORKSTATION) * 1024;
    int laptopFree = 6000 - containers.get(LAPTOP) * 1024;
    int wsProofFree = 12000 - 6144 - containers.get(WS_PROOF) * 1024;
    int most = Math.max(workstationFree, Math.max(laptopFree, wsProofFree));
    int least = Math.min(workstationFree, Math.min(laptopFree, wsProofFree));
    assertTrue(most - least <= 1024, "free " + workstationFree + "/" + laptopFree + "/" + wsProofFree);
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
}
