package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.entity.SlotType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * <b>Which queued lease goes to which target</b> (qits-1481, dossier "Allocation"). Pure: no
 * database, no clock, no CDI — {@link TargetAllocation} reads the rows, calls {@link #allocate} and
 * writes what it answers, and {@code TargetAllocatorTest} drives it as a table.
 *
 * <p><b>The rule.</b> For a target with total {@code T}, reservations {@code r[u]}, optional
 * maximums {@code m[u]} and used counts {@code n[u]} (GRANTED, RUNNING or ENDING), a lease of type
 * {@code t} fits when
 *
 * <pre>
 *   n_total &lt; T  and  n_total + 1 + Σ_{u ≠ t} max(0, r[u] − n[u]) ≤ T  and  (m[t] unset or n[t] &lt; m[t])
 * </pre>
 *
 * — what is reserved for the other types and not yet used by them stays free for them. A
 * reservation is not a limit: a type may use more than its reservation while shared (unreserved)
 * slots are free, so ci 3 used over 1 reserved is valid when 2 shared slots were free. When {@code
 * Σ r > T} (the runner reported a smaller total than the reservations were set against) the
 * reservations are ignored and only {@code n_total < T} holds; the {@code slots} health check
 * reports that case.
 *
 * <p><b>A maximum is the limit</b> (qits-1813): a type at its maximum is granted nothing more on
 * that target however many shared slots are free, so one type cannot borrow every free slot (four
 * concurrent native CI builds took a node's memory). Unset is no ceiling, today's rule unchanged.
 * It holds whether or not the reservations are ignored, and it never reserves anything: slots a
 * type may not take stay shared for the others. The door keeps {@code m[t] ≥ r[t]}; one above
 * {@code T} is harmless.
 *
 * <p><b>Memory is one more conjunct</b> (qits-2362). A target that reports its memory has a capacity
 * {@code C} — the smaller of its {@code memory_max_bytes} and {@code memory_total_bytes} less {@code
 * qits.system.targets.node-memory-reserve} — and every lease is charged its {@code
 * spec.limits.memory} ({@link DockerSizes#charge}). With {@code M} the charges of the target's GRANTED, RUNNING and ENDING leases of every type, and {@code c[u]}
 * the charge of the most recently granted lease of type {@code u} there (0 if none ever was), a
 * lease of type {@code t} charged {@code c} also needs
 *
 * <pre>
 *   C unknown  or  M + Σ_{u ≠ t} max(0, r[u] − n[u]) × c[u] + c ≤ C
 * </pre>
 *
 * — the memory the other types' unused reservations would need stays free for them, priced at what
 * their last lease here asked for. That term is ignored when the reservations are ignored in slots
 * ({@code Σ r > T}). A target that reports no memory is held to the slot rule alone. A lease the
 * slots of some target would take but whose memory none can hold waits with {@code no target has
 * memory for a 6g WORKSPACE lease}.
 *
 * <p><b>The builder is charged on a target that takes CI</b> (qits-2503). An image build a CI lease
 * sends to the target's shared buildkitd runs in the builder's cgroup, outside the lease's own
 * {@code limits.memory}, and the runner caps that builder and reports the cap as {@code
 * builder_memory_bytes} ({@code B}, 0 when unreported — an older runner). Since qits-3957 the cap
 * is the target's release memory {@code P}, which qits-system names in the {@code Ack} ({@code
 * builderMemory}): one budget, already held back from {@code C} and charged by the MB to each image
 * build, so only {@code max(0, B − P)} is charged here ({@code TargetAllocation.builderChargeOf});
 * on a target that offers none, {@code B} is the runner's own {@code 8 GiB} builder. It is charged once per target, and only when the target takes CI: {@code r[CI] > 0}, or
 * {@code n[CI] > 0}, or the candidate is a CI lease. A workspace-, desk- or agent-only target never starts
 * the builder and is not charged it.
 *
 * <p><b>Memory honours the reservations in priority order, CI first</b> (qits-2515). Reservations
 * the memory cannot meet are not dropped but honoured as far as it reaches: with {@code A = C −
 * [takes CI] × B}, for {@code u} in CI, WORKSPACE, DESK, AGENT, {@code h[u] = min(r[u], ⌊A / c[u]⌋)}
 * ({@code r[u]} when {@code c[u] = 0}) and {@code A −= h[u] × c[u]} ({@link #honouredReservations}).
 * So the memory conjunct is
 *
 * <pre>
 *   C unknown  or  M + Σ_{u ≠ t} max(0, h[u] − n[u]) × c[u] + [takes CI] × B + c ≤ C
 * </pre>
 *
 * When they fit ({@code Σ_u r[u] × c[u] ≤ A}) {@code h = r} and nothing changes. Dropping them
 * whole, as qits-2362 did once they did not fit, let a workspace take ws-proof's only lease-sized
 * memory and starved CI for hours: ws-proof (14 GiB, an 8 GiB builder, ci 2 and workspace 1 at 6g)
 * honours ci 1 and workspace 0, so it always keeps one 6g CI lease ({@code 0 + 8 + 6 = 14}) and takes
 * no workspace ({@code 0 + 6 + 8 + 6 = 20 > 14}); at 32 GiB it honours ci 2 and workspace 1, and a
 * workspace fits while {@code M + 12 + 8 + 6 ≤ 32}.
 *
 * <p><b>Image-building CI leases are capped at the builder's width plus one</b> (qits-2568). A CI
 * lease whose run sends image builds to the target's shared buildkitd ({@link Request#builds()},
 * qits-ci's {@code build: true}) passes qits-ci-daemon's target-wide build gate (qits-1807) only
 * {@code W} at a time, {@code W} the gate's width as the runner reports it ({@code
 * builder_concurrent_builds}). A lease past that waits at the gate holding its whole charge while
 * its step's clock is stopped: on 2026-11-22 four release runs held the workstation's memory for half
 * an hour, one building, and runs of seconds waited behind them. So with {@code b} the target's
 * GRANTED, RUNNING and ENDING leases that build, a lease that builds also needs
 *
 * <pre>
 *   W unknown  or  b &lt; W + {@value #BUILDER_HEADROOM}
 * </pre>
 *
 * — the one past {@code W} keeps the builder fed, its build already queued when one ends. A lease
 * that builds nothing is never held by it, so the memory the capped ones would have held goes to
 * them. A capped lease waits with {@code target workstation runs 2 image-building CI lease(s) for a
 * builder of 1 build(s) at a time} when pinned, else {@value #NO_BUILDER_ROOM}.
 *
 * <p><b>RELEASE is counted in MB, not slots</b> (qits-3371). A target offers release memory {@code
 * P} in MB ({@code max_release_memory}, null is 0). A lease of a type that uses it (RELEASE and
 * IMAGE_BUILD, {@link SlotType#usesReleaseMemory}) holds {@code h = max(u, ⌈l⌉)} MB of it ({@link
 * ReleasePool#hold}, qits-3950): {@code u} the MB it asks for, {@code l} its container's memory
 * limit in MB. A 0 MB request container or preparer under the 128m idle limit holds 128; a
 * container grown to 3000 MB holds 3000. With {@code U} the MB its GRANTED, RUNNING
 * and ENDING leases of those types hold, a lease fits when
 *
 * <pre>
 *   P &gt; 0  and  U + h ≤ P
 * </pre>
 *
 * whatever the number of leases: a 4000 MB lease on an 8000 MB target leaves 4000. A request
 * container or a preparer at 0 MB runs under the small idle limit ({@code release.idle-memory},
 * 128m) and holds that; its owner grows it for each command and gives the memory back after
 * (qits-3950), so the pool holds what runs, never what waits. These leases
 * take no slot: they are left out of {@code n_total} and of the slot rule, and the slot rule never
 * grants one. There is no reservation, maximum or sign-in for them. A lease that holds more than
 * {@code P} never fits there, and says so.
 *
 * <p><b>The pool is held back from the memory, so nothing is charged twice</b>. {@code P × 1 MB} is
 * taken off the target's capacity {@code C} before any other lease is placed ({@code
 * TargetAllocation.capacityOf}), as the node reserve is: the other types never use it. A lease of a
 * release type is charged to the pool only, never to {@code M}, whatever its {@code u}. Before
 * qits-3950 a 0 MB lease took nothing from the pool and was charged to {@code M}: the pool read 0
 * used while 22 request containers and a preparer filled the memory kept for every other lease, and
 * every placement went to the biggest pool. A lease is placed on the available target with room
 * that is least loaded: the largest share of its pool open (held, waited for and bound for it taken
 * off), so work spreads over every release target in proportion to what each offers.
 *
 * <p><b>The order.</b> One queue across types, {@code priority desc, requested_at asc} (the lease id
 * breaks a tie, so a pass is deterministic). Each lease is considered on its own: one that cannot be
 * placed does not hold back the ones behind it — except in a release pool (qits-3950). There a
 * lease or a growth bound to a target (pinned, by its volume, or a growth of a lease placed there)
 * that waits for pool memory keeps what it asks for: the MB it waits for are held back from every
 * ask behind it on that target ({@link ReleasePool#reserved}) in that pass. So each pool is served
 * oldest first: memory that frees goes to the oldest ask, a small ask never passes a big one that
 * waits on the same target, and a big one never starves. This costs some idle memory while a big
 * ask waits for running commands to end; it never deadlocks, as a waiting ask holds nothing and
 * every running command ends. An ask that never fits (more than the pool) holds nothing back. A lease pinned to a target — by {@code
 * pin_target_id} or by its work volume — is considered on that target only; any other goes to the
 * target with the most free slots, ties broken by name. An unpinned lease that avoids a target
 * ({@code avoid_target_id}, qits-2382) is chosen by that rule among every other target first, and
 * goes to the avoided one only when none of them can take it; a pinned lease ignores its avoidance.
 * Avoidance never reorders the queue. Every grant counts at once — its slot, its charge and its
 * type's last charge — so one pass never over-fills a target.
 *
 * <p><b>Who gets nothing.</b> A target that is not available (quarantined, or no connection) is never
 * granted anything. A WORKSPACE, DESK or AGENT lease is granted only on a target that is signed in (either
 * harness PRESENT): an agent slot on a signed-out target only produces refusals. CI is never gated.
 * A lease that waits is answered a {@link Decision#detail()} saying why, in the words an owner shows.
 */
public final class SlotAllocator {

  private SlotAllocator() {}

  /**
   * How many image-building leases a target holds beyond its builder's width (qits-2568): one, so
   * the next build is already queued at the gate when one ends.
   */
  public static final int BUILDER_HEADROOM = 1;

  /** The detail of an unpinned lease that builds when every target that would take it is full. */
  public static final String NO_BUILDER_ROOM =
      "no target has builder room for an image-building CI lease";

  /**
   * A target's builder as this pass sees it (qits-2568): {@code width}, how many image builds its
   * gate lets onto its buildkitd at once, null when the runner reports none (then nothing is
   * capped); {@code building}, its GRANTED, RUNNING and ENDING leases that build.
   */
  public record Builder(Integer width, int building) {

    /** No width reported: nothing capped. */
    public static final Builder UNKNOWN = new Builder(null, 0);

    public Builder {
      width = width == null ? null : Math.max(0, width);
      building = Math.max(0, building);
    }

    /** {@code W} known and {@code b ≥ W + 1}: no more leases that build. */
    public boolean full() {
      return width != null && building >= width + BUILDER_HEADROOM;
    }

    Builder plusOne() {
      return new Builder(width, building + 1);
    }
  }

  /**
   * A target's release memory as this pass sees it (qits-3371): {@code total}, the MB it offers (0:
   * none); {@code used}, the MB its GRANTED, RUNNING and ENDING RELEASE and IMAGE_BUILD leases hold
   * ({@link #hold}, qits-3950).
   *
   * <p>{@code builder} and {@code building} (qits-3886): the MB of the target's shared buildkitd
   * ({@code builder_memory_bytes} in MB; 0 when the runner reports none, then nothing is checked)
   * and the MB its occupying IMAGE_BUILD leases take. Every IMAGE_BUILD lease's build runs in that
   * one builder's cgroup, so the pool alone let six 4000 MB builds into an 8 GiB builder.
   */
  public record ReleasePool(
      int total, int used, int builder, int building, int reserved, Cpu cpu) {

    /** No release memory offered. */
    public static final ReleasePool NONE = new ReleasePool(0, 0);

    public ReleasePool {
      total = Math.max(0, total);
      used = Math.max(0, used);
      builder = Math.max(0, builder);
      building = Math.max(0, building);
      reserved = Math.max(0, reserved);
      cpu = cpu == null ? Cpu.UNKNOWN : cpu;
    }

    /** A pool on a target whose CPUs are not known. */
    public ReleasePool(int total, int used, int builder, int building, int reserved) {
      this(total, used, builder, building, reserved, Cpu.UNKNOWN);
    }

    /** The same pool on a target with {@code cpu} (qits-3958). */
    public ReleasePool withCpu(Cpu cpu) {
      return new ReleasePool(total, used, builder, building, reserved, cpu);
    }

    /**
     * Whether a lease that holds {@code hold} more MB is held back by the target's CPUs
     * (qits-3958): they are busy, and it would add work.
     */
    public boolean cpuBusy(int hold) {
      return hold > 0 && cpu.busy();
    }

    /** A pool with nothing held back for asks before this one. */
    public ReleasePool(int total, int used, int builder, int building) {
      this(total, used, builder, building, 0);
    }

    /** A pool on a target whose builder is not known: no IMAGE_BUILD is held by the builder. */
    public ReleasePool(int total, int used) {
      this(total, used, 0, 0);
    }

    /** {@code total} as the row holds it: null is none. */
    public static ReleasePool of(Integer total, int used) {
      return new ReleasePool(total == null ? 0 : total, used);
    }

    /**
     * The same pool with its builder (qits-3886): {@code builderBytes} as the row holds it (null,
     * from an older runner, is unknown) and {@code building} the MB its IMAGE_BUILD leases take.
     */
    public ReleasePool withBuilder(Long builderBytes, int building) {
      return new ReleasePool(total, used, builderMb(builderBytes), building, reserved, cpu);
    }

    /** {@code builder_memory_bytes} as the row holds it, in MB; null (an older runner) is 0. */
    public static int builderMb(Long builderBytes) {
      return builderBytes == null || builderBytes <= 0
          ? 0
          : (int) Math.min(Integer.MAX_VALUE, builderBytes / (1024L * 1024L));
    }

    /** Whether the builder is known, and so holds IMAGE_BUILD leases. */
    public boolean builderKnown() {
      return builder > 0;
    }

    /** The builder's MB still free for image builds, never below 0. */
    public int builderFree() {
      return Math.max(0, builder - building);
    }

    /**
     * Whether an IMAGE_BUILD lease of {@code units} MB fits the builder (qits-3886): an unknown
     * builder holds nothing back, and a builder that runs no image build takes one of any size (a
     * build declared above the builder's cap runs alone rather than waiting for ever).
     */
    public boolean builderFits(int units) {
      return !builderKnown() || building == 0 || building + units <= builder;
    }

    /** Whether the target offers any release memory. */
    public boolean offered() {
      return total > 0;
    }

    /**
     * The MB a lease of a release type holds of the pool (qits-3950): the larger of the {@code
     * units} it asks for and its container's memory limit {@code limitBytes}, rounded up to whole
     * MB. A 0 MB lease under the 128m idle limit holds 128; one grown to 3000 MB holds 3000.
     */
    public static int hold(int units, long limitBytes) {
      long limitMb = limitBytes <= 0 ? 0 : (limitBytes + MB_BYTES - 1) / MB_BYTES;
      return (int) Math.min(Integer.MAX_VALUE, Math.max(Math.max(0, units), limitMb));
    }

    /** The MB still free, never below 0. */
    public int free() {
      return Math.max(0, total - used);
    }

    /**
     * The MB free that no ask before this one waits for (qits-3950): {@link #free()} less {@code
     * reserved}, never below 0. What a lease may take now.
     */
    public int open() {
      return Math.max(0, free() - reserved);
    }

    /** The same pool with {@code mb} more held back for an ask that waits (qits-3950). */
    ReleasePool reserving(int mb) {
      return new ReleasePool(total, used, builder, building, reserved + Math.max(0, mb), cpu);
    }

    ReleasePool plus(int held) {
      return plus(held, 0);
    }

    /**
     * One more lease that holds {@code held} MB of the pool and sends {@code building} MB of image
     * builds to the builder (0 for a lease that builds nothing).
     */
    ReleasePool plus(int held, int building) {
      return new ReleasePool(
          total,
          used + Math.max(0, held),
          builder,
          this.building + Math.max(0, building),
          reserved,
          cpu);
    }
  }

  /**
   * A target's CPUs as its runner last reported them (qits-3958): {@code cores} online and {@code
   * load}, the 1-minute load average; 0 cores or a load below 0 is not known. Release work never
   * waits for an unknown figure.
   *
   * <p>A node takes release work while memory allows (each step held at what it learned it needs)
   * and is held back only when its CPUs are busy: a load of at least one per core. So idle cores
   * take more work, and work queues when they are all busy. No other per-node figure bounds it.
   */
  public record Cpu(int cores, double load) {

    /** CPUs not reported (a runner before qits-3958). */
    public static final Cpu UNKNOWN = new Cpu(0, -1);

    /** {@code cores} and {@code load} as the row holds them: null is unknown. */
    public static Cpu of(Integer cores, Double load) {
      return cores == null || load == null || cores <= 0 || load < 0 || load.isNaN()
          ? UNKNOWN
          : new Cpu(cores, load);
    }

    public boolean known() {
      return cores > 0 && load >= 0;
    }

    /** Every core busy: a load of at least one per core. */
    public boolean busy() {
      return known() && load >= cores;
    }

    /** The share of the cores not busy, in tenths (0–10); 10 when not known. */
    int idleTenths() {
      if (!known()) {
        return 10;
      }
      return (int) Math.max(0, Math.min(10, Math.floor((cores - load) * 10 / cores)));
    }
  }

  /** One MB in bytes: docker's {@code m}. */
  private static final long MB_BYTES = 1024L * 1024L;

  /** What a target offers, as of this pass. */
  public record TargetSlots(
      UUID id,
      String name,
      int total,
      Map<SlotType, Integer> reservations,
      Map<SlotType, Integer> maximums,
      Map<SlotType, Integer> used,
      boolean connected,
      boolean quarantined,
      boolean signedIn,
      Memory memory,
      Builder builder,
      ReleasePool release) {

    public TargetSlots {
      reservations = counts(reservations);
      maximums = ceilings(maximums);
      used = counts(used);
      memory = memory == null ? Memory.UNKNOWN : memory;
      builder = builder == null ? Builder.UNKNOWN : builder;
      release = release == null ? ReleasePool.NONE : release;
    }

    /** A target that offers no release memory (qits-3371). */
    public TargetSlots(
        UUID id,
        String name,
        int total,
        Map<SlotType, Integer> reservations,
        Map<SlotType, Integer> maximums,
        Map<SlotType, Integer> used,
        boolean connected,
        boolean quarantined,
        boolean signedIn,
        Memory memory,
        Builder builder) {
      this(
          id, name, total, reservations, maximums, used, connected, quarantined, signedIn, memory,
          builder, null);
    }

    /** A target whose builder reports no width (qits-2568): no lease that builds is capped. */
    public TargetSlots(
        UUID id,
        String name,
        int total,
        Map<SlotType, Integer> reservations,
        Map<SlotType, Integer> maximums,
        Map<SlotType, Integer> used,
        boolean connected,
        boolean quarantined,
        boolean signedIn,
        Memory memory) {
      this(
          id, name, total, reservations, maximums, used, connected, quarantined, signedIn, memory,
          null);
    }

    /** A target that reports no memory: the slot rule alone. */
    public TargetSlots(
        UUID id,
        String name,
        int total,
        Map<SlotType, Integer> reservations,
        Map<SlotType, Integer> maximums,
        Map<SlotType, Integer> used,
        boolean connected,
        boolean quarantined,
        boolean signedIn) {
      this(
          id, name, total, reservations, maximums, used, connected, quarantined, signedIn,
          (Memory) null);
    }

    /** A target with no maximums. */
    public TargetSlots(
        UUID id,
        String name,
        int total,
        Map<SlotType, Integer> reservations,
        Map<SlotType, Integer> used,
        boolean connected,
        boolean quarantined,
        boolean signedIn) {
      this(
          id, name, total, reservations, null, used, connected, quarantined, signedIn, (Memory) null);
    }

    /** The same target with {@code memory}. */
    public TargetSlots withMemory(Memory memory) {
      return new TargetSlots(
          id, name, total, reservations, maximums, used, connected, quarantined, signedIn, memory,
          builder, release);
    }

    /** The same target with {@code builder} (qits-2568). */
    public TargetSlots withBuilder(Builder builder) {
      return new TargetSlots(
          id, name, total, reservations, maximums, used, connected, quarantined, signedIn, memory,
          builder, release);
    }

    /** The same target with {@code release} (qits-3371). */
    public TargetSlots withRelease(ReleasePool release) {
      return new TargetSlots(
          id, name, total, reservations, maximums, used, connected, quarantined, signedIn, memory,
          builder, release);
    }

    /** The slots its leases take: every type but RELEASE (qits-3371). */
    public int usedTotal() {
      int sum = 0;
      for (Map.Entry<SlotType, Integer> entry : used.entrySet()) {
        if (entry.getKey().countsSlots()) {
          sum += entry.getValue();
        }
      }
      return sum;
    }

    public int free() {
      return Math.max(0, total - usedTotal());
    }

    public boolean available() {
      return connected && !quarantined;
    }

    TargetSlots plus(SlotType type, long chargeBytes) {
      return plus(type, chargeBytes, false);
    }

    /** One more lease of {@code type}; one more that builds when {@code builds} (qits-2568). */
    TargetSlots plus(SlotType type, long chargeBytes, boolean builds) {
      Map<SlotType, Integer> next = new EnumMap<>(used);
      next.merge(type, 1, Integer::sum);
      return new TargetSlots(
          id,
          name,
          total,
          reservations,
          maximums,
          next,
          connected,
          quarantined,
          signedIn,
          memory.plus(type, chargeBytes),
          builds ? builder.plusOne() : builder,
          release);
    }

    /**
     * One more lease as {@code request} asks: a lease of a release type counts in the pool at what it
     * holds ({@link Request#poolHold}, qits-3950) and never in the memory; any other as {@link
     * #plus(SlotType, long, boolean)}.
     */
    TargetSlots plus(Request request) {
      if (!request.type().usesReleaseMemory()) {
        return plus(request.type(), request.chargeBytes(), request.builds());
      }
      Map<SlotType, Integer> next = new EnumMap<>(used);
      next.merge(request.type(), 1, Integer::sum);
      return new TargetSlots(
          id,
          name,
          total,
          reservations,
          maximums,
          next,
          connected,
          quarantined,
          signedIn,
          memory,
          builder,
          release.plus(
              request.poolHold(),
              request.type() == SlotType.IMAGE_BUILD ? request.releaseUnits() : 0));
    }
  }

  /**
   * A target's memory as this pass sees it (qits-2362). {@code capacityBytes} is null when the
   * target reports none — no memory check at all; {@code committedBytes} the charges of its
   * GRANTED, RUNNING and ENDING leases; {@code lastCharge} the charge of the most recently granted
   * lease of each type there, 0 for a type never granted; {@code builderBytes} the memory cap of its
   * shared buildkitd (qits-2503), charged only while the target takes CI, 0 when unreported.
   */
  public record Memory(
      Long capacityBytes, long committedBytes, Map<SlotType, Long> lastCharge, long builderBytes) {

    /** No memory reported: the slot rule alone. */
    public static final Memory UNKNOWN = new Memory(null, 0, null);

    public Memory {
      committedBytes = Math.max(0, committedBytes);
      builderBytes = Math.max(0, builderBytes);
      Map<SlotType, Long> charges = new EnumMap<>(SlotType.class);
      for (SlotType type : SlotType.values()) {
        Long value = lastCharge == null ? null : lastCharge.get(type);
        charges.put(type, value == null ? 0L : Math.max(0L, value));
      }
      lastCharge = charges;
    }

    /** A target whose builder reports no cap (an older runner): nothing charged for it. */
    public Memory(Long capacityBytes, long committedBytes, Map<SlotType, Long> lastCharge) {
      this(capacityBytes, committedBytes, lastCharge, 0);
    }

    /** {@code builder_memory_bytes} as the row holds it: null, from an older runner, is 0. */
    public static long builderOf(Long reported) {
      return reported == null ? 0L : Math.max(0L, reported);
    }

    /**
     * The capacity of a node whose figures are {@code figures}: the smallest that is known, less
     * {@code reserveBytes}, never below 0; null when none is known. The figures are {@code
     * memory_max_bytes} (the node's root {@code memory.max}) and {@code memory_total_bytes} (its
     * {@code /proc/meminfo} MemTotal), so a root without a limit is sized by its MemTotal.
     */
    public static Long capacity(long reserveBytes, Long... figures) {
      Long smallest = null;
      for (Long figure : figures) {
        if (figure != null && (smallest == null || figure < smallest)) {
          smallest = figure;
        }
      }
      return smallest == null ? null : Math.max(0L, smallest - Math.max(0L, reserveBytes));
    }

    Memory plus(SlotType type, long chargeBytes) {
      Map<SlotType, Long> next = new EnumMap<>(lastCharge);
      next.put(type, Math.max(0L, chargeBytes));
      return new Memory(
          capacityBytes, committedBytes + Math.max(0L, chargeBytes), next, builderBytes);
    }
  }

  /**
   * A queued lease. {@code pinnedTo} is its pin or its work volume's target, else null; {@code
   * chargeBytes} its {@code spec.limits.memory} ({@link DockerSizes#charge}); {@code avoiding} the
   * target it would rather not land on, else null — ignored when it is pinned; {@code releaseUnits}
   * the MB of release memory a RELEASE lease takes (qits-3371), 0 on any other. {@code run} names
   * the release request a release-type ask works for, and {@code runStartedAt} when that request
   * started (qits-3950): its order key. Both null for any other ask.
   */
  public record Request(
      UUID leaseId,
      SlotType type,
      int priority,
      Instant requestedAt,
      UUID pinnedTo,
      long chargeBytes,
      UUID avoiding,
      boolean builds,
      int releaseUnits,
      String run,
      Instant runStartedAt) {

    public Request {
      releaseUnits = Math.max(0, releaseUnits);
    }

    /** A request of no release run. */
    public Request(
        UUID leaseId,
        SlotType type,
        int priority,
        Instant requestedAt,
        UUID pinnedTo,
        long chargeBytes,
        UUID avoiding,
        boolean builds,
        int releaseUnits) {
      this(
          leaseId, type, priority, requestedAt, pinnedTo, chargeBytes, avoiding, builds,
          releaseUnits, null, null);
    }

    /** This request, as work of the release run {@code run} that started at {@code startedAt}. */
    public Request forRun(String run, Instant startedAt) {
      return forRun(run, startedAt, priority);
    }

    /**
     * This request, as work of the release run {@code run} that started at {@code startedAt}, at
     * the run's {@code priority} (qits-3950: every ask of a run goes at its request's priority).
     */
    public Request forRun(String run, Instant startedAt, int priority) {
      return new Request(
          leaseId, type, priority, requestedAt, pinnedTo, chargeBytes, avoiding, builds,
          releaseUnits, run, startedAt);
    }

    /** Whether this ask goes before {@code run} in the queue: higher priority, then started first. */
    boolean after(RunKeep run) {
      if (run.priority() != priority) {
        return run.priority() > priority;
      }
      return runStartedAt != null && run.startedAt() != null && run.startedAt().isBefore(runStartedAt);
    }

    /** When it goes in the queue: its run's start, else when it was asked. */
    public Instant orderedAt() {
      return runStartedAt != null ? runStartedAt : requestedAt;
    }

    /**
     * The MB this lease would hold of a target's release memory (qits-3950): {@link
     * ReleasePool#hold} of its MB and its limit for a release type, 0 for any other.
     */
    public int poolHold() {
      return type.usesReleaseMemory() ? ReleasePool.hold(releaseUnits, chargeBytes) : 0;
    }

    /** A lease that takes no release memory. */
    public Request(
        UUID leaseId,
        SlotType type,
        int priority,
        Instant requestedAt,
        UUID pinnedTo,
        long chargeBytes,
        UUID avoiding,
        boolean builds) {
      this(leaseId, type, priority, requestedAt, pinnedTo, chargeBytes, avoiding, builds, 0);
    }

    /** A RELEASE lease that takes {@code units} MB of release memory (qits-3371). */
    public static Request release(
        UUID leaseId, int priority, Instant requestedAt, UUID pinnedTo, long chargeBytes, int units) {
      return new Request(
          leaseId, SlotType.RELEASE, priority, requestedAt, pinnedTo, chargeBytes, null, false, units);
    }

    /** A lease that builds no image (qits-2568). */
    public Request(
        UUID leaseId,
        SlotType type,
        int priority,
        Instant requestedAt,
        UUID pinnedTo,
        long chargeBytes,
        UUID avoiding) {
      this(leaseId, type, priority, requestedAt, pinnedTo, chargeBytes, avoiding, false);
    }

    /** A lease that avoids no target. */
    public Request(
        UUID leaseId,
        SlotType type,
        int priority,
        Instant requestedAt,
        UUID pinnedTo,
        long chargeBytes) {
      this(leaseId, type, priority, requestedAt, pinnedTo, chargeBytes, null);
    }

    /** A lease charged nothing. */
    public Request(UUID leaseId, SlotType type, int priority, Instant requestedAt, UUID pinnedTo) {
      this(leaseId, type, priority, requestedAt, pinnedTo, 0);
    }
  }

  /** What became of one request: a target, or null and why it waits. */
  public record Decision(UUID leaseId, UUID targetId, String detail) {
    public boolean granted() {
      return targetId != null;
    }
  }

  /**
   * The queue's order: priority desc, then the order key (qits-3950: a release run's start, so
   * every ask of a run that started earlier goes first, whenever it was asked; else
   * requested_at), then requested_at, then the lease id.
   */
  public static final Comparator<Request> QUEUE_ORDER =
      Comparator.comparingInt((Request r) -> -r.priority())
          .thenComparing(Request::orderedAt, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(Request::requestedAt, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(Request::leaseId);

  /**
   * A release run that runs on {@code target}, its work volume's (qits-3950): it started at {@code
   * startedAt} and keeps {@code keepMb} more of the target's release memory for its next step than
   * it holds now. No ask of a run that started after it may take that.
   */
  public record RunKeep(UUID target, String run, Instant startedAt, int keepMb, int priority) {

    /** A run at priority 0. */
    public RunKeep(UUID target, String run, Instant startedAt, int keepMb) {
      this(target, run, startedAt, keepMb, 0);
    }
  }

  /**
   * One pass over {@code queue}, in {@link #QUEUE_ORDER}: a decision per request, in that order.
   */
  public static List<Decision> allocate(List<TargetSlots> targets, List<Request> queue) {
    return allocate(targets, queue, List.of());
  }

  /**
   * {@link #allocate} with the release runs that run now (qits-3950): an ask of a run sees, on each
   * target, the release memory less what every run that goes before it keeps there ({@link
   * RunKeep}): one of a higher priority, or of the same that started first. A run's own asks use
   * what it keeps; a run of a higher priority does not see what a lower one keeps, and takes what
   * it frees, though it never stops a step that runs.
   */
  public static List<Decision> allocate(
      List<TargetSlots> targets, List<Request> queue, List<RunKeep> runs) {
    return place(stateOf(targets), queue, runs);
  }

  /** The targets by id, in their order: the state a pass grants into. */
  private static Map<UUID, TargetSlots> stateOf(List<TargetSlots> targets) {
    Map<UUID, TargetSlots> state = new LinkedHashMap<>();
    for (TargetSlots target : targets) {
      state.put(target.id(), target);
    }
    return state;
  }

  /** {@link #allocate}'s pass over {@code state}, which each grant updates in place. */
  private static List<Decision> place(Map<UUID, TargetSlots> state, List<Request> queue) {
    return place(state, queue, List.of());
  }

  private static List<Decision> place(
      Map<UUID, TargetSlots> state, List<Request> queue, List<RunKeep> runs) {
    return place(state, queue, runs, new HashMap<>());
  }

  /**
   * {@link #place(Map, List, List)} that leaves in {@code keeps}, by target and run, what each run
   * still keeps once the pass placed the queue: what a new request, behind every run, sees held back.
   */
  private static List<Decision> place(
      Map<UUID, TargetSlots> state,
      List<Request> queue,
      List<RunKeep> runs,
      Map<UUID, Map<String, int[]>> keeps) {
    List<Request> ordered = new ArrayList<>(queue);
    ordered.sort(QUEUE_ORDER);
    // What each run still keeps, by target and run: its own grants this pass use it up.
    Map<UUID, Map<String, RunKeep>> starts = new HashMap<>();
    for (RunKeep run : runs) {
      if (run.keepMb() > 0 && run.target() != null && run.run() != null) {
        keeps.computeIfAbsent(run.target(), t -> new HashMap<>())
            .put(run.run(), new int[] {run.keepMb()});
        starts.computeIfAbsent(run.target(), t -> new HashMap<>()).put(run.run(), run);
      }
    }
    List<Decision> decisions = new ArrayList<>();
    for (Request request : ordered) {
      Map<UUID, TargetSlots> view = viewFor(state, request, keeps, starts);
      Decision decision = decide(view, request);
      if (decision.granted()) {
        state.computeIfPresent(decision.targetId(), (id, target) -> target.plus(request));
        int[] own =
            request.run() == null
                ? null
                : keeps.getOrDefault(decision.targetId(), Map.of()).get(request.run());
        if (own != null) {
          own[0] = Math.max(0, own[0] - request.poolHold());
        }
      } else {
        UUID waitsOn = waitsOn(view, request);
        if (waitsOn != null) {
          // qits-3950: what it waits for is held back from every ask behind it on that target.
          state.computeIfPresent(
              waitsOn,
              (id, target) -> target.withRelease(target.release().reserving(request.poolHold())));
        }
      }
      decisions.add(decision);
    }
    return decisions;
  }

  /**
   * The targets as {@code request} sees them (qits-3950): an ask of a release run sees on each
   * target its release memory less what every run that started before it keeps there. Any other
   * ask sees the targets as they are. The preparer's asks name no run: they see what is there.
   */
  private static Map<UUID, TargetSlots> viewFor(
      Map<UUID, TargetSlots> state,
      Request request,
      Map<UUID, Map<String, int[]>> keeps,
      Map<UUID, Map<String, RunKeep>> starts) {
    if (!request.type().usesReleaseMemory() || request.run() == null || keeps.isEmpty()) {
      return state;
    }
    Map<UUID, TargetSlots> view = null;
    for (Map.Entry<UUID, Map<String, int[]>> on : keeps.entrySet()) {
      int older = 0;
      for (Map.Entry<String, int[]> run : on.getValue().entrySet()) {
        RunKeep other = starts.get(on.getKey()).get(run.getKey());
        if (!run.getKey().equals(request.run()) && other != null && request.after(other)) {
          older += run.getValue()[0];
        }
      }
      TargetSlots target = state.get(on.getKey());
      if (target != null) {
        // qits-3977: what runs keep is never more than the target offers.
        older = Math.min(older, target.release().total());
      }
      if (older > 0 && target != null) {
        if (view == null) {
          view = new LinkedHashMap<>(state);
        }
        view.put(on.getKey(), target.withRelease(target.release().reserving(older)));
      }
    }
    return view == null ? state : view;
  }

  /**
   * Where {@code request}, which was not granted, waits for release memory alone (qits-3950): its
   * pin or volume's target; for an unpinned ask of a release run, the target where the most is
   * open, so a run's image build that waits holds its turn on every target's next free memory
   * against the runs after it. Null when it waits for nothing it could hold back.
   */
  private static UUID waitsOn(Map<UUID, TargetSlots> view, Request request) {
    if (request.pinnedTo() != null) {
      return waitsForPool(view.get(request.pinnedTo()), request) ? request.pinnedTo() : null;
    }
    if (request.run() == null || !request.type().usesReleaseMemory()) {
      return null;
    }
    TargetSlots best = null;
    for (TargetSlots target : view.values()) {
      if (target.id().equals(request.avoiding())
          || !waitsForPool(target, request)) {
        continue;
      }
      if (best == null || target.release().open() > best.release().open()) {
        best = target;
      }
    }
    return best == null ? null : best.id();
  }

  /**
   * Whether {@code request}, bound to {@code target}, waits there for pool memory alone (qits-3950):
   * the target is available and offers it, the ask fits the whole pool, and only the MB free (less
   * what older asks wait for) are short. Such an ask holds back what it waits for. An ask that never
   * fits, or waits for the builder or a target that is away, holds back nothing.
   */
  static boolean waitsForPool(TargetSlots target, Request request) {
    if (target == null || !request.type().usesReleaseMemory() || !target.available()) {
      return false;
    }
    ReleasePool pool = target.release();
    int hold = request.poolHold();
    return pool.offered() && hold <= pool.total() && hold > pool.open();
  }

  /**
   * What one target could still grant of a type (qits-2573): {@code held}, its GRANTED, RUNNING and
   * ENDING leases of that type now; {@code grantable}, how many more the rule would grant there
   * once the queue is placed; {@code detail}, the refusal that stopped the count, null while it
   * stopped at nothing (never: the slot rule always ends it).
   */
  public record Grantable(UUID targetId, String name, int held, int grantable, String detail) {}

  /**
   * <b>How many more leases of {@code type} the targets can grant right now</b> (qits-2573), by
   * this rule and no other. The real {@code queue} is placed first, exactly as a pass would place
   * it ({@link #allocate}), so a lease already waiting takes its place before any new one. Then, on
   * that state, each target is given one more lease of {@code type} at a time while {@link
   * #refusal} answers nothing — the slots, the maximum, the memory with its builder and honoured
   * reservations, connection, quarantine and sign-in — each counted at once ({@link
   * TargetSlots#plus}). A new lease is unpinned, avoids nothing and builds nothing.
   *
   * <p>Each one is charged {@code type}'s last charge on that target ({@link Memory#lastCharge}),
   * else {@code fallbackCharge}: the estate's newest charge of {@code type} (a target that never ran
   * one is priced like the last one granted anywhere), else 0. The targets are counted
   * independently, so the sum is what a burst of new leases could take.
   *
   * @return one entry per target, in {@code targets}' order
   */
  public static List<Grantable> grantable(
      List<TargetSlots> targets, List<Request> queue, SlotType type, long fallbackCharge) {
    return grantable(targets, queue, type, fallbackCharge, List.of());
  }

  /**
   * {@link #grantable(List, List, SlotType, long)} with the release runs that run now (qits-3977):
   * the queue is placed as a pass places it, with what each run keeps, and a new release ask, behind
   * every run, sees on each target what the runs there still keep held back, never more than the
   * target offers. So the release room it answers is the room a pass would really grant: a request
   * whose step waits on a full target reads no room there, and moves where there is (qits-3964).
   */
  public static List<Grantable> grantable(
      List<TargetSlots> targets,
      List<Request> queue,
      SlotType type,
      long fallbackCharge,
      List<RunKeep> runs) {
    Map<UUID, TargetSlots> state = stateOf(targets);
    Map<UUID, Map<String, int[]>> keeps = new HashMap<>();
    place(state, queue, runs, keeps);
    if (type.usesReleaseMemory()) {
      keeps.forEach(
          (id, on) -> {
            int kept = on.values().stream().mapToInt(k -> k[0]).sum();
            state.computeIfPresent(
                id,
                (key, target) ->
                    target.withRelease(
                        target.release().reserving(Math.min(kept, target.release().total()))));
          });
      return grantableRelease(targets, state, type);
    }
    long fallback = Math.max(0, fallbackCharge);
    List<Grantable> out = new ArrayList<>();
    for (TargetSlots before : targets) {
      TargetSlots target = state.get(before.id());
      long last = target.memory().lastCharge().getOrDefault(type, 0L);
      long charge = last > 0 ? last : fallback;
      TargetSlots next = target;
      int count = 0;
      String stoppedBy = null;
      // The slot rule refuses once n_total reaches T; the bound only guards a total gone negative.
      for (int guard = Math.max(0, target.total()); guard >= 0; guard--) {
        stoppedBy = refusal(next, type, charge, false);
        if (stoppedBy != null) {
          break;
        }
        next = next.plus(type, charge);
        count++;
      }
      out.add(
          new Grantable(
              target.id(),
              target.name(),
              before.used().getOrDefault(type, 0),
              count,
              stoppedBy));
    }
    return out;
  }

  /**
   * {@link #grantable} for RELEASE (qits-3371), counted in MB, not leases: {@code held} is the MB the
   * target's RELEASE and IMAGE_BUILD leases hold now ({@link ReleasePool#hold}, qits-3950), {@code grantable} the MB still free once the queue is placed
   * (0 on a target that is not available or offers none), {@code detail} why it is 0. For
   * IMAGE_BUILD (qits-3886) the MB free is also bounded by its builder's free MB while an image
   * build runs there.
   */
  private static List<Grantable> grantableRelease(
      List<TargetSlots> targets, Map<UUID, TargetSlots> state, SlotType type) {
    List<Grantable> out = new ArrayList<>();
    for (TargetSlots before : targets) {
      TargetSlots target = state.get(before.id());
      String stoppedBy = releaseRefusal(target, type, 1, 0);
      int free = stoppedBy == null ? target.release().open() : 0;
      if (stoppedBy == null
          && type == SlotType.IMAGE_BUILD
          && target.release().builderKnown()
          && target.release().building() > 0) {
        free = Math.min(free, target.release().builderFree());
        if (free == 0) {
          stoppedBy = builderShort(target, 1);
        }
      }
      out.add(
          new Grantable(
              target.id(), target.name(), before.release().used(), free, free > 0 ? null : stoppedBy));
    }
    return out;
  }

  private static Decision decide(Map<UUID, TargetSlots> state, Request request) {
    if (request.pinnedTo() != null) {
      TargetSlots pinned = state.get(request.pinnedTo());
      if (pinned == null) {
        return new Decision(request.leaseId(), null, "the target it is pinned to is gone");
      }
      String refusal = refusal(pinned, request);
      return refusal == null
          ? new Decision(request.leaseId(), pinned.id(), null)
          : new Decision(request.leaseId(), null, refusal);
    }
    if (request.avoiding() != null) {
      List<TargetSlots> others =
          state.values().stream().filter(t -> !t.id().equals(request.avoiding())).toList();
      Decision elsewhere = choose(others, request);
      if (elsewhere.granted()) {
        return elsewhere;
      }
    }
    return choose(state.values(), request);
  }

  /** The unpinned rule over {@code candidates}: the most free slots, then the name; else why not. */
  private static Decision choose(Iterable<TargetSlots> candidates, Request request) {
    if (request.type().usesReleaseMemory()) {
      return chooseRelease(candidates, request);
    }
    TargetSlots best = null;
    TargetSlots signedOut = null;
    boolean memoryShort = false;
    boolean builderFull = false;
    for (TargetSlots target : candidates) {
      if (!target.available() || !slotsFit(target, request.type())) {
        continue;
      }
      if (request.builds() && target.builder().full()) {
        builderFull = true;
        continue;
      }
      if (!memoryFits(target, request.type(), request.chargeBytes())) {
        memoryShort = true;
        continue;
      }
      if (request.type().needsSignIn() && !target.signedIn()) {
        if (signedOut == null || better(target, signedOut)) {
          signedOut = target;
        }
        continue;
      }
      if (best == null || better(target, best)) {
        best = target;
      }
    }
    if (best != null) {
      return new Decision(request.leaseId(), best.id(), null);
    }
    if (signedOut != null) {
      return new Decision(request.leaseId(), null, notSignedIn(signedOut.name()));
    }
    if (builderFull) {
      return new Decision(request.leaseId(), null, NO_BUILDER_ROOM);
    }
    if (memoryShort) {
      return new Decision(
          request.leaseId(),
          null,
          "no target has memory for " + sized(request.type(), request.chargeBytes()));
    }
    return new Decision(
        request.leaseId(), null, "no target has a free " + request.type().name() + " slot");
  }

  /**
   * The unpinned rule for a lease of a release type (qits-3371) over {@code candidates}: of those
   * with room, the least loaded ({@link #morePoolFree}); else why not. Only the pool and, for IMAGE_BUILD, the builder are
   * asked: the lease is charged to nothing else (qits-3950).
   */
  private static Decision chooseRelease(Iterable<TargetSlots> candidates, Request request) {
    int hold = request.poolHold();
    TargetSlots best = null;
    boolean offered = false;
    boolean poolShort = false;
    boolean builderShort = false;
    TargetSlots cpuShort = null;
    for (TargetSlots target : candidates) {
      if (!target.available() || !target.release().offered()) {
        continue;
      }
      offered = true;
      if (target.release().cpuBusy(hold) && hold <= target.release().open()) {
        cpuShort = target;
        continue;
      }
      if (hold > target.release().open()) {
        poolShort = true;
        continue;
      }
      if (request.type() == SlotType.IMAGE_BUILD
          && !target.release().builderFits(request.releaseUnits())) {
        builderShort = true;
        continue;
      }
      if (best == null || morePoolFree(target, 0, best, 0)) {
        best = target;
      }
    }
    if (best != null) {
      return new Decision(request.leaseId(), best.id(), null);
    }
    String detail;
    if (!offered) {
      detail = NO_RELEASE_TARGET;
    } else if (cpuShort != null && !poolShort && !builderShort) {
      detail = cpuBusy(cpuShort);
    } else if (poolShort) {
      detail = "no target has " + hold + " MB of release memory free";
    } else {
      detail = "no target's builder has " + request.releaseUnits() + " MB free for an image build";
    }
    return new Decision(request.leaseId(), null, detail);
  }

  /**
   * Whether {@code a}, with {@code aPending} MB already bound for it, is less loaded than {@code b}
   * with {@code bPending} (qits-3950): the larger share of its pool still open once what is held,
   * what older asks wait for and what is bound for it are taken off. Shares, not MB, so a burst
   * spreads over every release target in proportion to what each offers, instead of filling the
   * biggest first. More MB open, then the name, break a tie.
   */
  private static boolean morePoolFree(TargetSlots a, long aPending, TargetSlots b, long bPending) {
    // qits-3958: the target whose CPUs are least busy first, by tenths, so close loads rank by
    // memory.
    int idleA = a.release().cpu().idleTenths();
    int idleB = b.release().cpu().idleTenths();
    if (idleA != idleB) {
      return idleA > idleB;
    }
    long freeA = a.release().open() - aPending;
    long freeB = b.release().open() - bPending;
    long totalA = Math.max(1, a.release().total());
    long totalB = Math.max(1, b.release().total());
    long shareA = freeA * totalB;
    long shareB = freeB * totalA;
    if (shareA != shareB) {
      return shareA > shareB;
    }
    return freeA > freeB || (freeA == freeB && a.name().compareTo(b.name()) < 0);
  }

  /**
   * Where a release request's work volume is commissioned before any lease mounts it (qits-3371):
   * the available target that offers release memory and is least loaded ({@link #morePoolFree});
   * null when none. Every later lease of that work is pinned there by the volume.
   */
  public static UUID volumeTarget(List<TargetSlots> targets) {
    return volumeTarget(targets, Map.of());
  }

  /**
   * {@link #volumeTarget(List)} with {@code pending}: per target, the MB already bound for its pool
   * but not yet held — its QUEUED leases pinned there and the volumes it holds that no lease runs on
   * yet (qits-3950, {@code TargetAllocation.volumeTargetInTransaction}). Its free MB less that is
   * what ranks it, so a burst of requests opened before their first container runs spreads across
   * the targets instead of landing on one. It may go below 0; it only ranks, it never refuses.
   */
  public static UUID volumeTarget(List<TargetSlots> targets, Map<UUID, Long> pending) {
    return volumeTarget(targets, pending, Map.of(), Map.of());
  }

  /**
   * {@link #volumeTarget(List, Map)} bounded by what each target runs at once (qits-3950): a target
   * that already holds {@code concurrency} provisioned requests ({@code provisioned}) takes no more.
   * A target missing from {@code concurrency} is not bounded. Null when every target is full: the
   * request waits unprovisioned and is placed once a provisioned one ends.
   */
  public static UUID volumeTarget(
      List<TargetSlots> targets,
      Map<UUID, Long> pending,
      Map<UUID, Integer> provisioned,
      Map<UUID, Integer> concurrency) {
    TargetSlots best = null;
    for (TargetSlots target : targets) {
      if (!target.available() || !target.release().offered()) {
        continue;
      }
      Integer bound = concurrency.get(target.id());
      if (bound != null && provisioned.getOrDefault(target.id(), 0) >= bound) {
        continue;
      }
      if (best == null
          || morePoolFree(
              target,
              pending.getOrDefault(target.id(), 0L),
              best,
              pending.getOrDefault(best.id(), 0L))) {
        best = target;
      }
    }
    return best == null ? null : best.id();
  }

  /**
   * How many release requests {@code target} runs at once (qits-3950), so how many it is given
   * ahead: its release memory in requests of {@code requestMb} (a request's build,
   * {@code release.image-build-memory}), bounded by what its builder holds of them when it reports
   * its memory, {@code builderMb} (every request's image builds go through that one builder; 0 is
   * unknown). The same figure {@link ReleasePool#builderFits} admits builds by (qits-3957), not the
   * CI gate's width, which counts 8 GiB builds. At least 1 while it offers any.
   *
   * <p>Since qits-3958 placement does not use it: {@link #takesAnotherRequest} sizes each request
   * by what it learned to hold. It is what that gives when every request holds {@code requestMb}
   * and the builder bounds them, which the replay tests use.
   */
  public static int releaseConcurrency(int poolMb, int builderMb, int requestMb) {
    if (poolMb <= 0) {
      return 0;
    }
    int byMemory = requestMb <= 0 ? Integer.MAX_VALUE : poolMb / requestMb;
    int byBuilder =
        builderMb <= 0 || requestMb <= 0 ? Integer.MAX_VALUE : builderMb / requestMb;
    return Math.max(1, Math.min(byMemory, byBuilder));
  }

  /**
   * Whether a target takes one more release request (qits-3958): it offers release memory, its CPUs
   * are not busy ({@link Cpu#busy}), and the requests it holds, each at {@code held} MB, and one more
   * at {@code estimate} MB fit its {@code poolMb}. A target that holds none takes one whatever its
   * size. No fixed count: as steps learn to hold less, a target runs more requests.
   */
  public static boolean takesAnotherRequest(
      int poolMb, Cpu cpu, List<Integer> held, int estimate, Integer builds) {
    // qits-3977, owner ruling: a node that runs one build at once is given one request, one that
    // runs six is given six. Memory and CPUs may only lower that, never raise it. qits-4005: builds
    // is buildsAtOnce, not the shared builder's width.
    if (builds != null && builds > 0 && held.size() >= builds) {
      return false;
    }
    return takesAnotherRequest(poolMb, cpu, held, estimate);
  }

  /**
   * How many more release requests a target takes now (qits-4019): {@link
   * #takesAnotherRequest(int, Cpu, List, int, Integer)} asked again with one more request at {@code
   * estimate} MB each time it says yes. The figure a reader such as qits-maintenance's bump dispatch
   * takes room by, so it never counts room placement would not give.
   */
  public static int requestsTaken(
      int poolMb, Cpu cpu, List<Integer> held, int estimate, Integer builds) {
    List<Integer> more = new ArrayList<>(held);
    int taken = 0;
    // A bound for a check that never says no (no count, nothing to fill the pool): not reached by
    // any target with a requestsAtOnce.
    while (taken < 1000 && takesAnotherRequest(poolMb, cpu, more, estimate, builds)) {
      more.add(Math.max(0, estimate));
      taken++;
    }
    return taken;
  }

  /**
   * How many release requests a node builds at once, so how many it is given (qits-4005). Since
   * qits-3959 each request builds its images in its own container, so the shared builder's width
   * does not bound this: memory and cores do. It is {@code poolMb} over {@code estimateMb} (a
   * request's biggest step, {@link #requestEstimate}; qits-4016: from the requests that ended, not
   * the live ones), bounded by {@code cores} over {@code
   * coresPerBuild}, and at least 1. 0 when the node offers no release memory. Cores not reported
   * (null or not positive) or a {@code coresPerBuild} not positive do not bound it.
   */
  public static int buildsAtOnce(int poolMb, Integer cores, int estimateMb, int coresPerBuild) {
    if (poolMb <= 0) {
      return 0;
    }
    int byMemory = poolMb / Math.max(1, estimateMb);
    int byCores =
        cores == null || cores <= 0 || coresPerBuild <= 0
            ? Integer.MAX_VALUE
            : cores / coresPerBuild;
    return Math.max(1, Math.min(byMemory, byCores));
  }

  /**
   * {@link #takesAnotherRequest(int, Cpu, List, int, Integer)} with no count: memory and CPUs alone
   * bound it.
   */
  public static boolean takesAnotherRequest(
      int poolMb, Cpu cpu, List<Integer> held, int estimate) {
    if (poolMb <= 0 || cpu != null && cpu.busy()) {
      return false;
    }
    long sum = Math.max(0, estimate);
    for (int mb : held) {
      sum += Math.max(0, mb);
    }
    return held.isEmpty() || sum <= poolMb;
  }

  /**
   * What a release request is expected to hold at its biggest step (qits-3958, qits-4016): the
   * {@code percentile} (nearest rank) of the {@code peaks} of the newest {@code count} requests that
   * ended, each above {@code idle} (the idle container's hold), so the estate's own history sizes
   * it. A request that is missing from the {@code count}, as too few have ended yet, counts at
   * {@code fallback}: with no history the estimate is {@code fallback}, and it moves to the history
   * as requests end. A heavy request moves it only once it ended, and only by one of {@code count}.
   */
  public static int requestEstimate(
      List<Integer> peaks, int idle, int fallback, int count, int percentile) {
    List<Integer> known =
        new ArrayList<>(peaks.stream().filter(p -> p > idle).limit(Math.max(1, count)).toList());
    while (known.size() < Math.max(1, count)) {
      known.add(Math.max(0, fallback));
    }
    known.sort(null);
    int p = Math.min(100, Math.max(1, percentile));
    int rank = (int) Math.ceil(p / 100.0 * known.size());
    return known.get(Math.max(0, rank - 1));
  }

  /** The detail of a RELEASE lease when no available target offers release memory (qits-3371). */
  public static final String NO_RELEASE_TARGET = "no target offers release memory";

  /**
   * Why {@code target} would not take a RELEASE lease of {@code units} MB under a {@code
   * chargeBytes} limit now (qits-3371); null when it would.
   */
  static String releaseRefusal(TargetSlots target, int units, long chargeBytes) {
    return releaseRefusal(target, SlotType.RELEASE, units, chargeBytes);
  }

  /**
   * Why {@code target} would not take a lease of the release type {@code type} that asks {@code
   * units} MB under a {@code chargeBytes} limit now; null when it would. The lease holds {@link
   * ReleasePool#hold} MB of the pool and is asked against the pool alone (qits-3950); an IMAGE_BUILD
   * lease must also fit the target's builder (qits-3886, {@link ReleasePool#builderFits}).
   */
  static String releaseRefusal(TargetSlots target, SlotType type, int units, long chargeBytes) {
    if (target.quarantined()) {
      return "target " + target.name() + " is quarantined";
    }
    if (!target.connected()) {
      return "target " + target.name() + " is not connected";
    }
    if (!target.release().offered()) {
      return "target " + target.name() + " offers no release memory";
    }
    int hold = ReleasePool.hold(units, chargeBytes);
    if (hold > target.release().total()) {
      return "target "
          + target.name()
          + " offers "
          + target.release().total()
          + " MB of release memory, less than the "
          + hold
          + " MB this lease holds: it never fits there";
    }
    if (target.release().cpuBusy(hold)) {
      return cpuBusy(target);
    }
    if (hold > target.release().free()) {
      return "target "
          + target.name()
          + " has "
          + target.release().free()
          + " of "
          + target.release().total()
          + " MB of release memory free, not "
          + hold;
    }
    if (hold > target.release().open()) {
      return "target "
          + target.name()
          + " has "
          + target.release().free()
          + " of "
          + target.release().total()
          + " MB of release memory free, but "
          + target.release().reserved()
          + " MB of it go first to what was asked before; this waits for "
          + hold;
    }
    if (type == SlotType.IMAGE_BUILD && !target.release().builderFits(units)) {
      return builderShort(target, units);
    }
    return null;
  }

  /** The detail of a release ask held back by its target's busy CPUs (qits-3958). */
  static String cpuBusy(TargetSlots target) {
    Cpu cpu = target.release().cpu();
    return "target "
        + target.name()
        + "'s CPUs are busy (load "
        + String.format(java.util.Locale.ROOT, "%.1f", cpu.load())
        + " on "
        + cpu.cores()
        + " cores); this waits for one to be free";
  }

  /** The detail of an IMAGE_BUILD lease its target's builder cannot take now (qits-3886). */
  static String builderShort(TargetSlots target, int units) {
    return "target "
        + target.name()
        + "'s builder has "
        + target.release().builderFree()
        + " of "
        + target.release().builder()
        + " MB free for image builds, not "
        + units;
  }

  /** Why {@code target} would not take {@code request} now; null when it would. */
  static String refusal(TargetSlots target, Request request) {
    if (request.type().usesReleaseMemory()) {
      return releaseRefusal(
          target, request.type(), request.releaseUnits(), request.chargeBytes());
    }
    return refusal(target, request.type(), request.chargeBytes(), request.builds());
  }

  /**
   * Why {@code target} would not take a lease of {@code type} charged {@code chargeBytes} now; null
   * when it would.
   */
  static String refusal(TargetSlots target, SlotType type, long chargeBytes) {
    return refusal(target, type, chargeBytes, false);
  }

  /**
   * {@link #refusal(TargetSlots, SlotType, long)} for a lease that builds when {@code builds}. A
   * lease of a release type is asked as one of 0 MB under {@code chargeBytes} ({@link
   * #releaseRefusal}).
   */
  static String refusal(TargetSlots target, SlotType type, long chargeBytes, boolean builds) {
    if (type.usesReleaseMemory()) {
      return releaseRefusal(target, type, 0, chargeBytes);
    }
    if (target.quarantined()) {
      return "target " + target.name() + " is quarantined";
    }
    if (!target.connected()) {
      return "target " + target.name() + " is not connected";
    }
    if (atMaximum(target.maximums(), target.used(), type)) {
      return "target "
          + target.name()
          + " runs its maximum of "
          + target.maximums().get(type)
          + " "
          + type.name()
          + " lease(s)";
    }
    if (!slotsFit(target, type)) {
      return "target " + target.name() + " has no free " + type.name() + " slot";
    }
    if (builds && target.builder().full()) {
      return builderFull(target);
    }
    if (!memoryFits(target, type, chargeBytes)) {
      return "target " + target.name() + " has no memory for " + sized(type, chargeBytes);
    }
    if (type.needsSignIn() && !target.signedIn()) {
      return notSignedIn(target.name());
    }
    return null;
  }

  /** The detail of a lease that builds on a target whose builder is full (qits-2568). */
  static String builderFull(TargetSlots target) {
    return "target "
        + target.name()
        + " runs "
        + target.builder().building()
        + " image-building CI lease(s) for a builder of "
        + target.builder().width()
        + " build(s) at a time";
  }

  /** The queued lease's detail on a signed-out target, naming the command that fixes it. */
  public static String notSignedIn(String targetName) {
    return "target "
        + targetName
        + " is not signed in: qits targets sign-in --target "
        + targetName;
  }

  /** {@code a 6g WORKSPACE lease}, or {@code a WORKSPACE lease} when it is charged nothing. */
  private static String sized(SlotType type, long chargeBytes) {
    return chargeBytes > 0
        ? "a " + DockerSizes.format(chargeBytes) + " " + type.name() + " lease"
        : "a " + type.name() + " lease";
  }

  /** The whole rule, see the class javadoc, for a lease charged {@code chargeBytes}. */
  public static boolean fits(TargetSlots target, SlotType type, long chargeBytes) {
    return slotsFit(target, type) && memoryFits(target, type, chargeBytes);
  }

  /** The whole rule for a lease charged nothing. */
  public static boolean fits(TargetSlots target, SlotType type) {
    return fits(target, type, 0);
  }

  /** The slot rule alone. */
  public static boolean slotsFit(TargetSlots target, SlotType type) {
    return fits(target.total(), target.reservations(), target.maximums(), target.used(), type);
  }

  /**
   * The memory conjunct (qits-2362): {@code C} unknown, or {@code M + Σ_{u≠t} max(0, h[u] − n[u]) ×
   * c[u] + [takes CI] × B + c ≤ C}, with {@code h} the reservations memory honours ({@link
   * #honouredReservations}, qits-2515) and the reserved term dropped when the reservations are
   * ignored in slots ({@code Σ r > T}); the builder {@code B} charged when {@link #takesCi}
   * (qits-2503).
   */
  public static boolean memoryFits(TargetSlots target, SlotType type, long chargeBytes) {
    Memory memory = target.memory();
    if (memory.capacityBytes() == null) {
      return true;
    }
    long needed = memory.committedBytes() + Math.max(0L, chargeBytes);
    if (takesCi(target, type)) {
      needed += memory.builderBytes();
    }
    Map<SlotType, Integer> honoured = honouredReservations(target, type);
    for (SlotType u : SlotType.values()) {
      if (u != type && u.countsSlots()) {
        int unused = Math.max(0, honoured.get(u) - target.used().getOrDefault(u, 0));
        needed += unused * memory.lastCharge().getOrDefault(u, 0L);
      }
    }
    return needed <= memory.capacityBytes();
  }

  /**
   * {@code h[u]}, the reservations {@code target}'s memory honours when it is asked for a lease of
   * {@code type} (qits-2515): with {@code A = C − [takes CI] × B}, in {@link SlotType} order — CI
   * first — {@code h[u] = r[u]} when {@code c[u] = 0}, else {@code min(r[u], ⌊A / c[u]⌋)}, and
   * {@code A} drops by {@code h[u] × c[u]}. Reservations the memory can meet ({@code Σ_u r[u] × c[u]
   * ≤ A}) are honoured whole; ones it cannot are honoured in priority order rather than dropped, so
   * ws-proof (14 GiB, an 8 GiB builder, ci 2 and workspace 1 at 6g) honours ci 1 and workspace 0 and
   * always keeps one 6g CI lease's memory free. Every {@code h[u]} is 0 when the reservations are
   * ignored in slots ({@code Σ r > T}); {@code h = r} when the capacity is unknown. RELEASE has no
   * reservation and no key (qits-3371).
   */
  public static Map<SlotType, Integer> honouredReservations(TargetSlots target, SlotType type) {
    Map<SlotType, Integer> honoured = new EnumMap<>(SlotType.class);
    Memory memory = target.memory();
    boolean ignored = reservationsExceedTotal(target.total(), target.reservations());
    long available =
        memory.capacityBytes() == null
            ? 0
            : Math.max(
                0L,
                memory.capacityBytes() - (takesCi(target, type) ? memory.builderBytes() : 0L));
    for (SlotType u : SlotType.values()) {
      if (!u.countsSlots()) {
        continue;
      }
      int reserved = target.reservations().getOrDefault(u, 0);
      long price = memory.lastCharge().getOrDefault(u, 0L);
      int h;
      if (ignored) {
        h = 0;
      } else if (memory.capacityBytes() == null || price == 0) {
        h = reserved;
      } else {
        h = (int) Math.min(reserved, available / price);
      }
      honoured.put(u, h);
      available = Math.max(0L, available - h * price);
    }
    return honoured;
  }

  /**
   * Why {@code target}'s slot settings can never be met by its memory (qits-2581), or null when they
   * can: the sentence the patch door answers 400 {@code SLOTS_EXCEED_MEMORY} with. The figures are
   * placement's own, on the target with nothing used: {@code C}, {@code B} and {@code c[u]} from
   * {@link TargetSlots#memory()}.
   *
   * <ul>
   *   <li>{@code C} unknown: null — a target that reports no memory is held to its slots alone.
   *   <li>A maximum {@code m[t]} that can never be reached even alone: with {@code c[t] > 0}, {@code
   *       m[t] > ⌊(C − [t = CI or r[CI] > 0] × B) / c[t]⌋}. An unset maximum is not checked.
   *   <li>Reservations that cannot all be honoured at once: {@code h[u] < r[u]} for some {@code u},
   *       {@code h} as {@link #honouredReservations} computes it on the empty target, the builder
   *       charged iff {@code r[CI] > 0}. Skipped when {@code Σ r > T}, which the slots already ignore.
   * </ul>
   *
   * A type never granted there ({@code c[u] = 0}) is priced at nothing, as placement prices it, so it
   * is never checked.
   */
  public static String settingsRefusal(TargetSlots target) {
    Memory memory = target.memory();
    Long capacity = memory.capacityBytes();
    if (capacity == null) {
      return null;
    }
    boolean reservesCi = target.reservations().getOrDefault(SlotType.CI, 0) > 0;
    for (SlotType type : SlotType.values()) {
      Integer maximum = target.maximums().get(type);
      long price = memory.lastCharge().getOrDefault(type, 0L);
      if (maximum == null || price == 0) {
        continue;
      }
      boolean builder = (type == SlotType.CI || reservesCi) && memory.builderBytes() > 0;
      long available = Math.max(0L, capacity - (builder ? memory.builderBytes() : 0L));
      long limit = available / price;
      if (maximum > limit) {
        return "target "
            + target.name()
            + " holds at most "
            + limit
            + " "
            + type.name()
            + " lease(s) of "
            + gib(price)
            + " "
            + capacityOf(capacity, builder ? memory.builderBytes() : 0L)
            + ", not "
            + maximum;
      }
    }
    if (reservationsExceedTotal(target.total(), target.reservations())) {
      return null;
    }
    TargetSlots empty =
        new TargetSlots(
            target.id(),
            target.name(),
            target.total(),
            target.reservations(),
            target.maximums(),
            null,
            true,
            false,
            true,
            memory);
    Map<SlotType, Integer> honoured =
        honouredReservations(empty, reservesCi ? SlotType.CI : SlotType.WORKSPACE);
    List<SlotType> counted = new ArrayList<>();
    boolean shortfall = false;
    for (SlotType u : SlotType.values()) {
      if (target.reservations().getOrDefault(u, 0) > 0
          && memory.lastCharge().getOrDefault(u, 0L) > 0) {
        counted.add(u);
        shortfall |= honoured.get(u) < target.reservations().get(u);
      }
    }
    if (!shortfall) {
      return null;
    }
    boolean onePrice =
        counted.stream().map(u -> memory.lastCharge().get(u)).distinct().count() == 1;
    List<String> can = new ArrayList<>();
    List<String> asked = new ArrayList<>();
    for (SlotType u : counted) {
      String each = onePrice ? "" : " of " + gib(memory.lastCharge().get(u));
      can.add(honoured.get(u) + " " + u.name() + each);
      asked.add(target.reservations().get(u) + " " + u.name());
    }
    boolean builder = reservesCi && memory.builderBytes() > 0;
    return "target "
        + target.name()
        + " can honour at most "
        + joined(can)
        + " reserved lease(s)"
        + (onePrice ? " of " + gib(memory.lastCharge().get(counted.get(0))) : "")
        + " "
        + capacityOf(capacity, builder ? memory.builderBytes() : 0L)
        + ", not "
        + joined(asked);
  }

  /**
   * <b>The most leases of one type a target's memory holds</b> (qits-2940): what its slots total
   * becomes when the memory is the smaller figure. With {@code C} its capacity ({@link
   * Memory#capacity}, its reserve already off), {@code B} its builder's cap ({@link
   * Memory#builderOf}) and {@code c[t]} the price of type {@code t}, for every type the target may
   * take — its maximum unset or above 0 — with a known price {@code c[t] > 0}:
   *
   * <pre>
   *   fit[t] = ⌊max(0, C − [t = CI or r[CI] > 0] × B) / c[t]⌋
   * </pre>
   *
   * and the answer is the largest {@code fit[t]}: the total bounds every type at once, so it is the
   * one the memory lets furthest. Null when {@code C} is unknown or no type it may take has a price.
   * The builder is charged as {@link #settingsRefusal} charges it: for CI, and for every type once CI
   * is reserved, since the runner then keeps it up. The workstation (29.2 GiB, an 8 GiB builder, CI
   * only at 6g) holds 3; ws-proof (40 GiB, the same builder, CI and WORKSPACE at 6g, ci 2 reserved)
   * holds 5.
   *
   * @param prices the price of each type: the target's own last charge of it, else the estate's
   *     newest ({@link TargetAllocation#pricesInTransaction}); a missing or non-positive one is
   *     unknown
   */
  public static Integer slotsByMemory(
      Long capacityBytes,
      long builderBytes,
      Map<SlotType, Integer> reservations,
      Map<SlotType, Integer> maximums,
      Map<SlotType, Long> prices) {
    if (capacityBytes == null) {
      return null;
    }
    boolean reservesCi = reservations != null && reservations.getOrDefault(SlotType.CI, 0) > 0;
    long builder = Math.max(0L, builderBytes);
    Integer most = null;
    for (SlotType type : SlotType.values()) {
      Integer maximum = maximums == null ? null : maximums.get(type);
      Long price = prices == null ? null : prices.get(type);
      if (!type.countsSlots() || (maximum != null && maximum <= 0) || price == null || price <= 0) {
        continue;
      }
      boolean charged = type == SlotType.CI || reservesCi;
      long available = Math.max(0L, capacityBytes - (charged ? builder : 0L));
      long fit = available / price;
      int fits = (int) Math.min(fit, Integer.MAX_VALUE);
      if (most == null || fits > most) {
        most = fits;
      }
    }
    return most;
  }

  private static final double GIB = 1024d * 1024 * 1024;

  /** {@code 29.2 GiB}: one decimal, a trailing {@code .0} dropped. */
  static String gib(long bytes) {
    String text = String.format(Locale.ROOT, "%.1f", bytes / GIB);
    return (text.endsWith(".0") ? text.substring(0, text.length() - 2) : text) + " GiB";
  }

  /** {@code (29.2 GiB less the 8 GiB builder)}, or {@code (29.2 GiB)} with no builder charged. */
  private static String capacityOf(long capacity, long builder) {
    return builder > 0
        ? "(" + gib(capacity) + " less the " + gib(builder) + " builder)"
        : "(" + gib(capacity) + ")";
  }

  /** {@code a}, {@code a and b}, {@code a, b and c}. */
  private static String joined(List<String> parts) {
    if (parts.size() <= 1) {
      return String.join("", parts);
    }
    return String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.get(parts.size() - 1);
  }

  /**
   * Whether {@code target}, granted a lease of {@code type}, runs the shared buildkitd and so is
   * charged its memory (qits-2503): CI is reserved there ({@code r[CI] > 0}), a CI lease occupies it
   * ({@code n[CI] > 0}: GRANTED, RUNNING or ENDING), or the candidate is CI. The reservation counts
   * even when ignored in slots or only partly honoured in memory: the runner starts the builder for a
   * target that may take CI, whether or not it runs a CI lease right now.
   */
  static boolean takesCi(TargetSlots target, SlotType type) {
    return type == SlotType.CI
        || target.reservations().getOrDefault(SlotType.CI, 0) > 0
        || target.used().getOrDefault(SlotType.CI, 0) > 0;
  }

  /** The rule over bare numbers, with no maximums. */
  public static boolean fits(
      int total, Map<SlotType, Integer> reservations, Map<SlotType, Integer> used, SlotType type) {
    return fits(total, reservations, null, used, type);
  }

  /**
   * The rule over bare numbers; a null map or a null value in {@code maximums} is no ceiling. A
   * RELEASE lease never fits it: it takes release memory, not a slot (qits-3371).
   */
  public static boolean fits(
      int total,
      Map<SlotType, Integer> reservations,
      Map<SlotType, Integer> maximums,
      Map<SlotType, Integer> used,
      SlotType type) {
    if (!type.countsSlots() || atMaximum(maximums, used, type)) {
      return false;
    }
    int usedTotal = 0;
    for (SlotType u : SlotType.values()) {
      if (u.countsSlots()) {
        usedTotal += used.getOrDefault(u, 0);
      }
    }
    if (usedTotal >= total) {
      return false;
    }
    if (reservationsExceedTotal(total, reservations)) {
      return true;
    }
    int reserved = 0;
    for (SlotType u : SlotType.values()) {
      if (u != type) {
        reserved += Math.max(0, reservations.getOrDefault(u, 0) - used.getOrDefault(u, 0));
      }
    }
    return usedTotal + 1 + reserved <= total;
  }

  /**
   * Whether a target could ever be granted a lease of {@code type}: the rule on an empty target,
   * {@code T − Σ_{u≠t} r[u] > 0} (and {@code T > 0} alone when {@code Σ r > T}). What decides which
   * warm images its estate carries (qits-1692): a ci-only target is never asked to pull the
   * workspace image.
   */
  public static boolean canEverRun(int total, Map<SlotType, Integer> reservations, SlotType type) {
    return canEverRun(total, reservations, null, type);
  }

  /**
   * {@link #canEverRun(int, Map, SlotType)} with the target's maximums (qits-3696): a type whose
   * maximum is 0 can never run, whatever the slots. A null map or a null value is no ceiling.
   */
  public static boolean canEverRun(
      int total,
      Map<SlotType, Integer> reservations,
      Map<SlotType, Integer> maximums,
      SlotType type) {
    return fits(total, reservations, maximums, Map.of(), type);
  }

  /** {@code Σ r > T}: the reservations are ignored, and the {@code slots} check fails. */
  public static boolean reservationsExceedTotal(int total, Map<SlotType, Integer> reservations) {
    int sum = 0;
    for (SlotType u : SlotType.values()) {
      sum += reservations.getOrDefault(u, 0);
    }
    return sum > total;
  }

  /** {@code m[t]} is set and {@code n[t] ≥ m[t]}: the type may take no more on this target. */
  static boolean atMaximum(
      Map<SlotType, Integer> maximums, Map<SlotType, Integer> used, SlotType type) {
    Integer maximum = maximums == null ? null : maximums.get(type);
    return maximum != null && used.getOrDefault(type, 0) >= maximum;
  }

  /** More free slots first, then the name. */
  private static boolean better(TargetSlots candidate, TargetSlots incumbent) {
    if (candidate.free() != incumbent.free()) {
      return candidate.free() > incumbent.free();
    }
    return candidate.name().compareTo(incumbent.name()) < 0;
  }

  /** Every type as a key; a null value is no ceiling, a negative one is 0. */
  private static Map<SlotType, Integer> ceilings(Map<SlotType, Integer> given) {
    Map<SlotType, Integer> ceilings = new EnumMap<>(SlotType.class);
    for (SlotType type : SlotType.values()) {
      Integer value = given == null ? null : given.get(type);
      ceilings.put(type, value == null ? null : Math.max(0, value));
    }
    return ceilings;
  }

  private static Map<SlotType, Integer> counts(Map<SlotType, Integer> given) {
    Map<SlotType, Integer> counts = new EnumMap<>(SlotType.class);
    for (SlotType type : SlotType.values()) {
      Integer value = given == null ? null : given.get(type);
      counts.put(type, value == null ? 0 : Math.max(0, value));
    }
    return counts;
  }
}
