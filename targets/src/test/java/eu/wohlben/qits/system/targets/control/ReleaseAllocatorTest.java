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
  void aCheckoutTakesNothingFromThePoolButItsLimitFromTheMemory() {
    TargetSlots poolFull =
        target(A, "alpha", 4, 8000, 8000).withMemory(new Memory(6 * GIB, 0, null));
    assertNull(SlotAllocator.refusal(poolFull, checkout(GIB)), "a full pool holds no checkout back");
    TargetSlots after = poolFull.plus(checkout(GIB));
    assertEquals(8000, after.release().used(), "the pool is untouched");
    assertEquals(GIB, after.memory().committedBytes(), "its fixed limit is charged to M");

    TargetSlots memoryFull =
        target(A, "alpha", 4, 8000, 0).withMemory(new Memory(6 * GIB, 6 * GIB, null));
    assertEquals(
        "target alpha has no memory for a 1g RELEASE lease",
        SlotAllocator.refusal(memoryFull, checkout(GIB)));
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
