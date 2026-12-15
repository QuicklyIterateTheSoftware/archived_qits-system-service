package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The target rows: every read and write of {@code target}, each its own {@code requiringNew}
 * transaction, so nothing holds one across the network (qits-idp, a runner socket) and a caller
 * never needs to be inside one.
 *
 * <p><b>A new target starts quarantined</b> ({@link #AWAITING_FIRST_HEALTH_CHECK}): holding a token
 * proves nothing about running a slot. A passing health check or a greenlight reinstates it.
 *
 * <p><b>The slots total is recalculated, never written</b> (qits-2940). {@code slots_total} is the
 * effective total ({@link Target#effectiveSlots}) of the operator's setting, the memory's figure
 * ({@link SlotAllocator#slotsByMemory}) and the runner's hello, and only {@link
 * #recalculateInTransaction} writes it: a hello ({@link #recordHello}), a memory report that moved a
 * figure ({@link #recordMemory}), a patch of the slots, reservations, maximums or reserve ({@link
 * #patch}), the door ({@link #recalculateTotal}) and every boot ({@link #recalculateAll}, the global
 * reserve changes only on a deploy). A change reaches the runner and the allocator through {@link
 * TargetPresence#slotsChanged}, after the commit.
 */
@ApplicationScoped
public class Targets {

  private static final Logger LOG = Logger.getLogger(Targets.class);

  @Inject TargetsConfig config;

  @Inject TargetPresence presence;

  /** A target's name: a lower-case letter, then up to 63 lower-case letters, digits and hyphens. */
  public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}");

  public static final int DESCRIPTION_MAX = 1024;

  /** The quarantine every target is created with. */
  public static final String AWAITING_FIRST_HEALTH_CHECK = "awaiting first health check";

  /** The reservations a request sets, per type; null members leave the current value. */
  public record Reservations(Integer ci, Integer workspace, Integer desk, Integer agent) {
    public static final Reservations NONE = new Reservations(0, 0, 0, 0);
  }

  /**
   * The maximums a request changes (qits-1813). A type present with a value sets its ceiling, one
   * present with null clears it (no ceiling), an absent type keeps its current value.
   */
  public record Maximums(Map<SlotType, Integer> changes) {
    public Maximums {
      Map<SlotType, Integer> copy = new EnumMap<>(SlotType.class);
      if (changes != null) {
        copy.putAll(changes);
      }
      changes = copy;
    }
  }

  /**
   * A patch's node memory reserve (qits-2844): {@code bytes} sets the target's own, a null {@code
   * bytes} clears it back to {@code qits.system.targets.node-memory-reserve}. A patch that does not
   * name the reserve passes no {@code NodeMemoryReserve} at all.
   */
  public record NodeMemoryReserve(Long bytes) {
    public static final NodeMemoryReserve GLOBAL = new NodeMemoryReserve(null);
  }

  /**
   * A patch's slots setting (qits-2940): {@code slots} sets the operator's ceiling on the total, a
   * null {@code slots} clears it, so the memory's figure (or the runner's) is the total again. A
   * patch that does not name the slots passes no {@code SlotsSetting} at all.
   */
  public record SlotsSetting(Integer slots) {
    public static final SlotsSetting NONE = new SlotsSetting(null);
  }

  /**
   * A patch's release memory (qits-3371): {@code mb} sets what the target offers to RELEASE leases,
   * a null {@code mb} offers none. A patch that does not name it passes no {@code ReleaseMemory}.
   */
  public record ReleaseMemory(Integer mb) {
    public static final ReleaseMemory NONE = new ReleaseMemory(null);
  }

  /**
   * A patch's node mirror options (qits-3003 git, qits-3004 artifacts, qits-3005 images): each
   * {@code true}, {@code false} or null (left as it is), with the {@code node-mirror} client the
   * caller commissioned beforehand ({@code idp/TargetRunnerCommissioner#nodeMirrorClient}) when the
   * patch turns the first option on. A patch that names none passes none. The secret never prints.
   */
  public record MirrorOptions(
      Boolean git, Boolean artifacts, Boolean images, String clientId, String clientSecret) {

    /** Git and artifacts, images left as it is (the options before qits-3005). */
    public MirrorOptions(Boolean git, Boolean artifacts) {
      this(git, artifacts, null);
    }

    public MirrorOptions(Boolean git, Boolean artifacts, Boolean images) {
      this(git, artifacts, images, null, null);
    }

    /** These options with the client commissioned for them. */
    public MirrorOptions withClient(String id, String secret) {
      return new MirrorOptions(git, artifacts, images, id, secret);
    }

    /** Whether the patch turns any option on. */
    public boolean turnsOn() {
      return Boolean.TRUE.equals(git)
          || Boolean.TRUE.equals(artifacts)
          || Boolean.TRUE.equals(images);
    }

    @Override
    public String toString() {
      return "MirrorOptions[git="
          + git
          + ", artifacts="
          + artifacts
          + ", images="
          + images
          + ", clientId="
          + clientId
          + "]";
    }
  }

  /**
   * What a patch did beyond the row: whether each node mirror option moved, and the {@code
   * node-mirror} clients the caller gives back after the commit — the one the row held when every
   * option ended off, or one commissioned while the row already held one (a racing patch won).
   */
  public record Patched(
      Target target,
      boolean gitMirrorMoved,
      boolean artifactsMirrorMoved,
      boolean imageMirrorMoved,
      List<String> releasedMirrorClients) {

    /** Whether any option moved: the serving runner was acked again. */
    public boolean mirrorMoved() {
      return gitMirrorMoved || artifactsMirrorMoved || imageMirrorMoved;
    }
  }

  /** What a quarantine did: began it, or only changed the reason of one already standing. */
  public record Quarantine(Target target, boolean began, boolean reasonChanged) {}

  // --- reads ------------------------------------------------------------------------------------

  public List<Target> list() {
    return QuarkusTransaction.requiringNew()
        .call(() -> Target.<Target>find("order by name").list());
  }

  /** @throws TargetRefusal 404 */
  public Target get(UUID id) {
    Target target = id == null ? null : QuarkusTransaction.requiringNew().call(() -> Target.findById(id));
    if (target == null) {
      throw TargetRefusal.notFound("No target " + id);
    }
    return target;
  }

  public Target find(UUID id) {
    return id == null ? null : QuarkusTransaction.requiringNew().call(() -> Target.findById(id));
  }

  /** The target named {@code name}, or null. */
  public Target findByName(String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> Target.<Target>find("name", name).firstResult());
  }

  public Target findByClientId(String clientId) {
    if (clientId == null || clientId.isBlank()) {
      return null;
    }
    return QuarkusTransaction.requiringNew()
        .call(() -> Target.<Target>find("clientId", clientId).firstResult());
  }

  /** The slots each target's leases occupy now (GRANTED, RUNNING, ENDING), by type. */
  public Map<UUID, Map<SlotType, Integer>> used() {
    return QuarkusTransaction.requiringNew().call(Targets::usedInTransaction);
  }

  /** {@link #used()} inside the caller's transaction. */
  static Map<UUID, Map<SlotType, Integer>> usedInTransaction() {
    Map<UUID, Map<SlotType, Integer>> used = new HashMap<>();
    List<Object[]> rows =
        Target.getEntityManager()
            .createQuery(
                "select l.targetId, l.slotType, count(l) from Lease l where l.targetId is not null"
                    + " and l.state in :occupying group by l.targetId, l.slotType",
                Object[].class)
            .setParameter("occupying", LeaseState.OCCUPYING)
            .getResultList();
    for (Object[] row : rows) {
      used.computeIfAbsent((UUID) row[0], k -> new EnumMap<>(SlotType.class))
          .put((SlotType) row[1], ((Number) row[2]).intValue());
    }
    return used;
  }

  /** Whether any lease that is not ENDED sits on the target. */
  public boolean busy(UUID id) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Target.getEntityManager()
                        .createQuery(
                            "select count(l) from Lease l where l.targetId = :id and l.state <> :ended",
                            Long.class)
                        .setParameter("id", id)
                        .setParameter("ended", LeaseState.ENDED)
                        .getSingleResult()
                    > 0);
  }

  /** Whether the target runs a CI lease now (the {@code buildkit} check applies). */
  public boolean runsCi(UUID id) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                Target.getEntityManager()
                        .createQuery(
                            "select count(l) from Lease l where l.targetId = :id and l.slotType ="
                                + " :ci and l.state in :occupying",
                            Long.class)
                        .setParameter("id", id)
                        .setParameter("ci", SlotType.CI)
                        .setParameter("occupying", LeaseState.OCCUPYING)
                        .getSingleResult()
                    > 0);
  }

  // --- the operator's writes --------------------------------------------------------------------

  /** The most slots an install line may name. */
  public static final int SLOTS_MAX = 1024;

  /**
   * 400 unless {@code slots} — the total an install line carries, and the slots setting the create
   * or the rotation records (qits-3696) — is absent, or within 0..{@value #SLOTS_MAX} and at least
   * {@code reservationsSum}. Asked before anything is commissioned.
   */
  public static void requireInstallSlots(Integer slots, int reservationsSum) {
    if (slots == null) {
      return;
    }
    if (slots < 0 || slots > SLOTS_MAX) {
      throw TargetRefusal.badRequest(
          "A slots total is between 0 and " + SLOTS_MAX + ", not " + slots);
    }
    if (slots < reservationsSum) {
      throw TargetRefusal.badRequest(
          "A slots total of "
              + slots
              + " is below the reservations, which reserve "
              + reservationsSum
              + " slot(s)");
    }
  }

  /** The sum of the reservations a request sets, absent members counted 0. */
  public static int sum(Reservations reservations) {
    return reservations == null
        ? 0
        : orZero(reservations.ci())
            + orZero(reservations.workspace())
            + orZero(reservations.desk())
            + orZero(reservations.agent());
  }

  /** 400 or 409 for a create that could not be written; asked before anything is commissioned. */
  public void requireCreatable(String name, String description, Reservations reservations) {
    requireName(name);
    requireDescription(description);
    requireReservations(reservations);
    boolean taken =
        QuarkusTransaction.requiringNew().call(() -> Target.count("name", name) > 0);
    if (taken) {
      throw nameTaken(name);
    }
  }

  /** {@link #create(UUID, String, String, Reservations, Integer, String, String)} naming no slots. */
  public Target create(
      UUID id,
      String name,
      String description,
      Reservations reservations,
      String registrationTokenId,
      String registrationTokenSubject) {
    return create(
        id, name, description, reservations, null, registrationTokenId, registrationTokenSubject);
  }

  /**
   * Writes a new target's row. {@code slots}, the total the create's install line carries, is
   * recorded as its slots setting (qits-2940's operator ceiling) when the operator named one, and
   * the effective total is calculated from it in the same transaction (qits-3696): a target
   * installed with {@code slots: 0} for release leases only is never sized by its memory into slots
   * it was not meant to run, nor warms their images. Null — the create named none — writes no
   * setting, so the memory decides. The caller has judged it ({@link #requireInstallSlots}).
   */
  public Target create(
      UUID id,
      String name,
      String description,
      Reservations reservations,
      Integer slots,
      String registrationTokenId,
      String registrationTokenSubject) {
    Reservations given = reservations == null ? Reservations.NONE : reservations;
    long globalReserve = TargetAllocation.nodeMemoryReserve(config);
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () -> {
                Target target = new Target();
                Instant now = Instant.now();
                target.id = id;
                target.name = name;
                target.description = blankToNull(description);
                target.reservedCi = orZero(given.ci());
                target.reservedWorkspace = orZero(given.workspace());
                target.reservedDesk = orZero(given.desk());
                target.reservedAgent = orZero(given.agent());
                target.registrationTokenId = registrationTokenId;
                target.registrationTokenSubject = registrationTokenSubject;
                target.loginClaude = LoginValue.UNKNOWN;
                target.loginKimi = LoginValue.UNKNOWN;
                target.quarantinedAt = now;
                target.quarantineReason = AWAITING_FIRST_HEALTH_CHECK;
                target.createdAt = now;
                target.slotsSetting = slots;
                recalculateInTransaction(target, globalReserve);
                target.persistAndFlush();
                return target;
              });
    } catch (PersistenceException duplicate) {
      throw nameTaken(name);
    }
  }

  /** {@link #patch(UUID, String, Reservations, Maximums)} leaving the maximums as they are. */
  public Target patch(UUID id, String description, Reservations reservations) {
    return patch(id, description, reservations, null);
  }

  /**
   * A new description, reservations and maximums, each merged over the current values. 409 {@link
   * TargetRefusal#RESERVATIONS_EXCEED_TOTAL} when the reservations' sum is above the effective total
   * the patch results in ({@code slotsTotal > 0}, qits-2940); before any total any sum goes. 409 {@link
   * TargetRefusal#MAXIMUM_BELOW_RESERVATION} when a resulting maximum is below its type's resulting
   * reservation. A maximum above the total is kept: it is harmless. 400 {@link
   * TargetRefusal#SLOTS_EXCEED_MEMORY} when the target has reported its memory and the resulting
   * maximums or reservations can never fit it (qits-2581, {@link SlotAllocator#settingsRefusal});
   * a target that has not is held to its slots alone, and a description-only patch is never judged.
   */
  public Target patch(UUID id, String description, Reservations reservations, Maximums maximums) {
    return patch(id, description, reservations, maximums, null);
  }

  /**
   * {@link #patch(UUID, String, Reservations, Maximums)} and the target's own node memory reserve
   * (qits-2844): null leaves it, {@link NodeMemoryReserve#GLOBAL} clears it. A reserve is the
   * operator's statement about the node and is never refused for the slots it leaves; a patch that
   * also carries reservations or maximums is judged against the reserve it results in.
   */
  public Target patch(
      UUID id,
      String description,
      Reservations reservations,
      Maximums maximums,
      NodeMemoryReserve reserve) {
    return patch(id, description, reservations, maximums, reserve, null);
  }

  /**
   * {@link #patch(UUID, String, Reservations, Maximums, NodeMemoryReserve)} and the operator's slots
   * setting (qits-2940): null leaves it, {@link SlotsSetting#NONE} clears it. Every change but the
   * description recalculates the effective total ({@link #recalculateInTransaction}) before anything
   * is judged, so {@link TargetRefusal#RESERVATIONS_EXCEED_TOTAL} and {@link
   * TargetRefusal#SLOTS_EXCEED_MEMORY} judge the total the patch results in, for every patch that
   * carries slots — reservations, maximums or the setting: a setting below the reservations is
   * refused like reservations above it. A reserve alone is never refused. A moved total is
   * announced ({@link TargetPresence#slotsChanged}) after the commit.
   */
  public Target patch(
      UUID id,
      String description,
      Reservations reservations,
      Maximums maximums,
      NodeMemoryReserve reserve,
      SlotsSetting setting) {
    return patch(id, description, reservations, maximums, reserve, setting, null).target();
  }

  /**
   * {@link #patch(UUID, String, Reservations, Maximums, NodeMemoryReserve, SlotsSetting)} and the
   * node mirror options (qits-3003, qits-3004, qits-3005): null leaves all. Turning the first option on keeps
   * the client {@code mirrors} carries; turning the last one off clears the row's client and
   * answers it in {@link Patched#releasedMirrorClients()}, as it does a client commissioned while
   * the row already held one. Never refused by itself. A moved option is announced ({@link
   * TargetPresence#nodeMirrorChanged}) after the commit, so the serving runner is acked again with
   * it.
   */
  public Patched patch(
      UUID id,
      String description,
      Reservations reservations,
      Maximums maximums,
      NodeMemoryReserve reserve,
      SlotsSetting setting,
      MirrorOptions mirrors) {
    return patch(id, description, reservations, maximums, reserve, setting, mirrors, null);
  }

  /**
   * {@link #patch(UUID, String, Reservations, Maximums, NodeMemoryReserve, SlotsSetting,
   * MirrorOptions)} and the release memory (qits-3371): null leaves it. A new release memory is held
   * back from the target's memory, so it recalculates the total and is judged like a reserve: 400
   * {@link TargetRefusal#RELEASE_MEMORY_EXCEEDS_MEMORY} above the memory less the reserve, and 400
   * {@link TargetRefusal#SLOTS_EXCEED_MEMORY} when what is left can no longer hold the slot settings.
   */
  public Patched patch(
      UUID id,
      String description,
      Reservations reservations,
      Maximums maximums,
      NodeMemoryReserve reserve,
      SlotsSetting setting,
      MirrorOptions mirrors,
      ReleaseMemory release) {
    requireDescription(description);
    requireNodeMemoryReserve(reserve);
    requireReservations(reservations);
    requireMaximums(maximums);
    requireSlotsSetting(setting);
    long globalReserve = TargetAllocation.nodeMemoryReserve(config);
    boolean[] moved = {false};
    boolean[] mirrorMoved = {false, false, false};
    List<String> released = new ArrayList<>();
    Target patched =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Target target = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (target == null) {
                    return null;
                  }
                  released.clear();
                  mirrorMoved[0] = false;
                  mirrorMoved[1] = false;
                  mirrorMoved[2] = false;
                  if (mirrors != null) {
                    boolean git = target.gitMirror;
                    boolean artifacts = target.artifactsMirror;
                    boolean images = target.imageMirror;
                    setMirrors(target, mirrors, released);
                    mirrorMoved[0] = git != target.gitMirror;
                    mirrorMoved[1] = artifacts != target.artifactsMirror;
                    mirrorMoved[2] = images != target.imageMirror;
                  }
                  if (description != null) {
                    target.description = blankToNull(description);
                  }
                  if (reservations != null) {
                    target.reservedCi =
                        reservations.ci() == null ? target.reservedCi : reservations.ci();
                    target.reservedWorkspace =
                        reservations.workspace() == null
                            ? target.reservedWorkspace
                            : reservations.workspace();
                    target.reservedDesk =
                        reservations.desk() == null ? target.reservedDesk : reservations.desk();
                    target.reservedAgent =
                        reservations.agent() == null ? target.reservedAgent : reservations.agent();
                  }
                  if (maximums != null) {
                    Map<SlotType, Integer> changes = maximums.changes();
                    if (changes.containsKey(SlotType.CI)) {
                      target.maxCi = changes.get(SlotType.CI);
                    }
                    if (changes.containsKey(SlotType.WORKSPACE)) {
                      target.maxWorkspace = changes.get(SlotType.WORKSPACE);
                    }
                    if (changes.containsKey(SlotType.DESK)) {
                      target.maxDesk = changes.get(SlotType.DESK);
                    }
                    if (changes.containsKey(SlotType.AGENT)) {
                      target.maxAgent = changes.get(SlotType.AGENT);
                    }
                  }
                  if (reserve != null) {
                    target.nodeMemoryReserveBytes = reserve.bytes();
                  }
                  if (setting != null) {
                    target.slotsSetting = setting.slots();
                  }
                  boolean offeredBefore = target.releaseMemoryBytes() > 0;
                  if (release != null) {
                    // qits-3957: the runner's builder follows it, so a new figure re-acks
                    if (!java.util.Objects.equals(target.maxReleaseMemory, release.mb())) {
                      moved[0] = true;
                    }
                    target.maxReleaseMemory = release.mb();
                    requireReleaseMemoryFits(target, globalReserve);
                  }
                  requireMirrorsForRelease(target, mirrors, release, offeredBefore);
                  if (reservations != null
                      || maximums != null
                      || reserve != null
                      || setting != null
                      || release != null) {
                    moved[0] = recalculateInTransaction(target, globalReserve) || moved[0];
                  }
                  if (reservations != null || maximums != null || setting != null || release != null) {
                    requireReservationsWithinTotal(target);
                    requireMaximumsCoverReservations(target);
                    requireMemoryHoldsSlots(target, globalReserve);
                  }
                  return target;
                });
    if (patched == null) {
      throw TargetRefusal.notFound("No target " + id);
    }
    if (moved[0]) {
      presence.slotsChanged(id);
    }
    if (mirrorMoved[0] || mirrorMoved[1] || mirrorMoved[2]) {
      presence.nodeMirrorChanged(id);
    }
    return new Patched(
        patched, mirrorMoved[0], mirrorMoved[1], mirrorMoved[2], List.copyOf(released));
  }

  /**
   * Sets the node mirror options on the locked row (qits-3003, qits-3004, qits-3005). The row keeps
   * its {@code node-mirror} client while any option ends on — the one it held, else {@code
   * wanted}'s (a client {@code wanted} carries that the row does not take goes to {@code released})
   * — and clears it into {@code released} when all end off. Holds the invariant ({@link
   * Target#gitMirror}, {@link Target#artifactsMirror} or {@link Target#imageMirror}) ⇔ {@link
   * Target#nodeMirrorClientId} set.
   */
  static void setMirrors(Target target, MirrorOptions wanted, List<String> released) {
    boolean git = wanted.git() == null ? target.gitMirror : wanted.git();
    boolean artifacts = wanted.artifacts() == null ? target.artifactsMirror : wanted.artifacts();
    boolean images = wanted.images() == null ? target.imageMirror : wanted.images();
    if (git || artifacts || images) {
      if (target.nodeMirrorClientId != null && target.nodeMirrorClientSecret != null) {
        if (wanted.clientId() != null && !wanted.clientId().equals(target.nodeMirrorClientId)) {
          released.add(wanted.clientId());
        }
      } else {
        if (wanted.clientId() == null || wanted.clientSecret() == null) {
          throw new IllegalArgumentException("A node mirror is turned on with its client");
        }
        if (target.nodeMirrorClientId != null) {
          released.add(target.nodeMirrorClientId);
        }
        target.nodeMirrorClientId = wanted.clientId();
        target.nodeMirrorClientSecret = wanted.clientSecret();
      }
      target.gitMirror = git;
      target.artifactsMirror = artifacts;
      target.imageMirror = images;
      return;
    }
    if (target.nodeMirrorClientId != null) {
      released.add(target.nodeMirrorClientId);
    }
    if (wanted.clientId() != null && !wanted.clientId().equals(target.nodeMirrorClientId)) {
      released.add(wanted.clientId());
    }
    target.gitMirror = false;
    target.artifactsMirror = false;
    target.imageMirror = false;
    target.nodeMirrorClientId = null;
    target.nodeMirrorClientSecret = null;
  }

  // --- the slots total --------------------------------------------------------------------------

  /**
   * Recalculates the target's effective total now (qits-2940, {@code POST
   * /targets/{id}/slots/recalculate}): the memory's figure from its row and the leases' prices as
   * they stand, then {@link Target#effectiveSlots}. Locks the row, as a memory report does. A moved
   * total is announced ({@link TargetPresence#slotsChanged}). 404 when there is no such target.
   */
  /**
   * A reset of the target's node mirror {@code mirror} asked (qits-3021): the option's generation
   * raised and stamped, then announced ({@link TargetPresence#nodeMirrorChanged}), which re-acks
   * the serving runner; an offline one learns it from its next ack. Always allowed, the option on or
   * off.
   *
   * @throws TargetRefusal 400 {@code UNKNOWN_MIRROR} for an option there is no reset of, 404 for no
   *     such target
   */
  public Target resetNodeMirror(UUID id, String mirror) {
    if (mirror == null || !NODE_MIRRORS.contains(mirror)) {
      throw TargetRefusal.badRequest(
          TargetRefusal.UNKNOWN_MIRROR,
          "There is no node mirror "
              + (mirror == null ? "named" : "'" + mirror + "'")
              + " to reset; the ones there are: "
              + String.join(", ", NODE_MIRRORS));
    }
    Target reset =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Target target = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (target == null) {
                    return null;
                  }
                  switch (mirror) {
                    case NODE_MIRROR_GIT -> {
                      target.nodeMirrorGitResetGeneration++;
                      target.nodeMirrorGitResetAt = Instant.now();
                    }
                    case NODE_MIRROR_ARTIFACTS -> {
                      target.nodeMirrorArtifactsResetGeneration++;
                      target.nodeMirrorArtifactsResetAt = Instant.now();
                    }
                    default -> {
                      target.nodeMirrorImagesResetGeneration++;
                      target.nodeMirrorImagesResetAt = Instant.now();
                    }
                  }
                  return target;
                });
    if (reset == null) {
      throw TargetRefusal.notFound("No target " + id);
    }
    presence.nodeMirrorChanged(id);
    return reset;
  }

  /** The git mirror's name in a reset (qits-3021), the {@code mirror} of the request. */
  public static final String NODE_MIRROR_GIT = "git";

  /** The artifacts cache's name in a reset (qits-3004), the {@code mirror} of the request. */
  public static final String NODE_MIRROR_ARTIFACTS = "artifacts";

  /** The image cache's name in a reset (qits-3005), the {@code mirror} of the request. */
  public static final String NODE_MIRROR_IMAGES = "images";

  /** Every option there is a reset of, in the order a refusal and the view name them. */
  public static final List<String> NODE_MIRRORS =
      List.of(NODE_MIRROR_GIT, NODE_MIRROR_ARTIFACTS, NODE_MIRROR_IMAGES);

  /** A reset target's generation of {@code mirror} (one of {@link #NODE_MIRRORS}). */
  public static long resetGeneration(Target target, String mirror) {
    return switch (mirror) {
      case NODE_MIRROR_ARTIFACTS -> target.nodeMirrorArtifactsResetGeneration;
      case NODE_MIRROR_IMAGES -> target.nodeMirrorImagesResetGeneration;
      default -> target.nodeMirrorGitResetGeneration;
    };
  }

  public Target recalculateTotal(UUID id) {
    Target target = recalculate(id);
    if (target == null) {
      throw TargetRefusal.notFound("No target " + id);
    }
    return target;
  }

  /**
   * Every target's total, recalculated at boot: {@code qits.system.targets.node-memory-reserve}
   * changes only on a deploy, and every target sized by it moves with it. Never throws; a target that
   * could not be recalculated keeps its total until its next memory report.
   */
  void onStart(@Observes StartupEvent event) {
    recalculateAll();
  }

  /** {@link #recalculateTotal} of every target, each in its own transaction. Never throws. */
  public void recalculateAll() {
    List<UUID> ids;
    try {
      ids =
          QuarkusTransaction.requiringNew()
              .call(() -> Target.<Target>listAll().stream().map(t -> t.id).toList());
    } catch (RuntimeException e) {
      LOG.warnf("The targets' slots totals were not recalculated: %s", e.toString());
      return;
    }
    for (UUID id : ids) {
      try {
        recalculate(id);
      } catch (RuntimeException e) {
        LOG.warnf("Target %s's slots total was not recalculated: %s", id, e.toString());
      }
    }
  }

  /** {@link #recalculateTotal} answering null for a target that is gone. */
  private Target recalculate(UUID id) {
    if (id == null) {
      return null;
    }
    long globalReserve = TargetAllocation.nodeMemoryReserve(config);
    boolean[] moved = {false};
    Target target =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Target row = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (row != null) {
                    moved[0] = recalculateInTransaction(row, globalReserve);
                  }
                  return row;
                });
    if (moved[0]) {
      LOG.infof(
          "Target %s's slots total is now %d (%s)",
          target.name, target.slotsTotal, target.slotsSource());
      presence.slotsChanged(id);
    }
    return target;
  }

  /**
   * Writes {@code target}'s memory figure ({@link TargetAllocation#slotsByMemoryInTransaction}) and
   * its effective total ({@link Target#effectiveSlots}) inside the caller's transaction; answers
   * whether the effective total moved. Never refuses: a total the memory drops below the
   * reservations is reported by the {@code slots} health check, and the allocator ignores
   * reservations that do not fit.
   */
  static boolean recalculateInTransaction(Target target, long globalReserveBytes) {
    int before = target.slotsTotal;
    target.slotsByMemory = TargetAllocation.slotsByMemoryInTransaction(target, globalReserveBytes);
    target.slotsTotal =
        Target.effectiveSlots(target.slotsSetting, target.slotsByMemory, target.slotsReported);
    return target.slotsTotal != before;
  }

  /**
   * Deletes the row and its work-volume rows. 409 {@link TargetRefusal#TARGET_BUSY} while any lease
   * that is not ENDED sits on it. Answers the row as it was, for the caller to give its credentials
   * back and retire its runner.
   */
  public Target delete(UUID id) {
    Target gone =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Target target = Target.findById(id);
                  if (target == null) {
                    return null;
                  }
                  long live =
                      Target.getEntityManager()
                          .createQuery(
                              "select count(l) from Lease l where l.targetId = :id and l.state <>"
                                  + " :ended",
                              Long.class)
                          .setParameter("id", id)
                          .setParameter("ended", LeaseState.ENDED)
                          .getSingleResult();
                  if (live > 0) {
                    throw TargetRefusal.conflict(
                        TargetRefusal.TARGET_BUSY,
                        "Target "
                            + target.name
                            + " holds "
                            + live
                            + " lease(s) that have not ended; end them first");
                  }
                  WorkVolume.delete("targetId", id);
                  target.delete();
                  return target;
                });
    if (gone == null) {
      throw TargetRefusal.notFound("No target " + id);
    }
    return gone;
  }

  /**
   * Swaps in a new registration token; answers the replaced one's id, for the caller to delete. A
   * registered target keeps its client meanwhile: its runner keeps working until the one installed
   * with the new token registers (qits-1579).
   */
  public String replaceRegistrationToken(UUID id, String tokenId, String subject) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id);
              if (target == null) {
                throw TargetRefusal.notFound("No target " + id);
              }
              String previous = target.registrationTokenId;
              target.registrationTokenId = tokenId;
              target.registrationTokenSubject = subject;
              return previous;
            });
  }

  /**
   * 409 when registered and holding no pending registration token (its token was spent, so nothing
   * else can be checked against it); 403 unless {@code subject} is the target's registration token.
   * A registered target whose token was rotated registers again with the new one (qits-1579).
   */
  public Target requireRegistrable(UUID id, String subject) {
    Target target = get(id);
    if (target.registered() && target.registrationTokenSubject == null) {
      throw registeredAlready(target);
    }
    if (!subjectIsLive(target, subject)) {
      throw new TargetRefusal(403, null, "This registration token is not this target's");
    }
    return target;
  }

  /**
   * qits-2022: 404 unknown target; 403 unless {@code subject} is {@code id}'s live registration
   * token's subject — the same comparison {@link #requireRegistrable} makes, for qits-network-access
   * to ask without attempting a registration itself. Never answers what the stored subject is.
   */
  public Target requireLiveRegistrationSubject(UUID id, String subject) {
    Target target = get(id);
    if (!subjectIsLive(target, subject)) {
      throw new TargetRefusal(403, null, "This registration token is not this target's");
    }
    return target;
  }

  /** Whether {@code subject} is {@code target}'s live registration token's subject. */
  private static boolean subjectIsLive(Target target, String subject) {
    return subject != null
        && !subject.isBlank()
        && subject.equals(target.registrationTokenSubject);
  }

  /** What a registration did: the target as it now is, and the client it replaced (null if none). */
  public record Registered(Target target, String previousClientId) {}

  /**
   * Records the runner's client; the registration token is spent and forgotten. Inside the write the
   * token {@code subject} registered with must still be the pending one, so of two registrations on
   * one token only the first wins and the other is 409 {@link TargetRefusal#ALREADY_REGISTERED}.
   * Answers the client it replaced, which the caller gives back to qits-idp.
   */
  public Registered markRegistered(UUID id, String subject, String clientId, String capabilities) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id);
              if (target == null) {
                throw TargetRefusal.notFound("No target " + id);
              }
              if (subject == null || !subject.equals(target.registrationTokenSubject)) {
                // Spent by a racer on the same token, or rotated away since requireRegistrable.
                throw target.registered()
                    ? registeredAlready(target)
                    : new TargetRefusal(403, null, "This registration token is not this target's");
              }
              String previous = target.clientId;
              Instant now = Instant.now();
              target.clientId = clientId;
              target.registeredAt = now;
              target.registrationTokenId = null;
              target.registrationTokenSubject = null;
              if (capabilities != null) {
                target.capabilities = capabilities;
              }
              if (!target.quarantined()) {
                target.quarantinedAt = now;
                target.quarantineReason = AWAITING_FIRST_HEALTH_CHECK;
              }
              return new Registered(target, previous);
            });
  }

  // --- the runner's reports ---------------------------------------------------------------------

  /**
   * What a {@code hello} said: the reported total, the version and the capabilities. The reported
   * total is one of three figures (qits-2940): the effective total is recalculated from it, and is
   * the runner's figure only while neither a setting nor the memory gives one. Announces nothing —
   * the hello's own ack carries the total. Null when gone.
   */
  public Target recordHello(
      UUID id, int slots, String runnerVersion, String capabilities, String credentialVolume) {
    long globalReserve = TargetAllocation.nodeMemoryReserve(config);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
              if (target == null) {
                return null;
              }
              Instant now = Instant.now();
              target.slotsReported = Math.max(0, slots);
              recalculateInTransaction(target, globalReserve);
              target.runnerVersion = runnerVersion;
              if (capabilities != null) {
                target.capabilities = capabilities;
              }
              if (credentialVolume != null && !credentialVolume.isBlank()) {
                target.credentialVolume = credentialVolume;
              }
              target.lastSeenAt = now;
              return target;
            });
  }

  public void touchSeen(UUID id) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              if (target != null) {
                target.lastSeenAt = Instant.now();
              }
            });
  }

  /** What a login probe read. */
  public record LoginRecorded(Target target, boolean changed) {}

  /** Writes the login state; {@code changed} when either harness's value moved. Null when gone. */
  public LoginRecorded recordLogin(
      UUID id, LoginValue claude, LoginValue kimi, Instant checkedAt, String volume) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id);
              if (target == null) {
                return null;
              }
              boolean changed =
                  !Objects.equals(target.loginClaude, claude)
                      || !Objects.equals(target.loginKimi, kimi);
              target.loginClaude = claude;
              target.loginKimi = kimi;
              target.loginCheckedAt = checkedAt;
              if (volume != null && !volume.isBlank()) {
                target.credentialVolume = volume;
              }
              return new LoginRecorded(target, changed);
            });
  }

  /**
   * What a node's memory report did (qits-1818): {@code delta} is by how much its OOM counter rose,
   * 0 when it did not, and {@code projectIds} the projects of the leases then occupying it — read
   * only when it rose.
   */
  public record MemoryRecorded(Target target, long delta, List<UUID> projectIds) {
    public boolean killed() {
      return delta > 0;
    }
  }

  /**
   * Writes the node's memory facts as its runner reported them, and stamps when. The OOM counter
   * compared is {@code nodeOomKills}, or {@code kernelOomKills} when the report has no node counter;
   * it rose when the stored value of that same counter was known and the new one is higher. A first
   * value only sets the baseline, a lower one (the host rebooted) replaces it; neither is a kill.
   * A report that moved {@code memoryMaxBytes}, {@code memoryTotalBytes} or {@code
   * builderMemoryBytes} recalculates the slots total (qits-2940, {@link #recalculateInTransaction}),
   * and a moved total is announced after the commit. Null when the target is gone.
   */
  public MemoryRecorded recordMemory(
      UUID id,
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes) {
    return recordMemory(
        id, nodeOomKills, kernelOomKills, memoryMaxBytes, memoryTotalBytes, builderMemoryBytes, null);
  }

  /**
   * {@link #recordMemory(UUID, Long, Long, Long, Long, Long)} with the builder gate's width
   * (qits-2568, {@code node.builderConcurrentBuilds}): null from a runner too old to report it.
   */
  public MemoryRecorded recordMemory(
      UUID id,
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes,
      Integer builderConcurrentBuilds) {
    return recordMemory(
        id,
        nodeOomKills,
        kernelOomKills,
        memoryMaxBytes,
        memoryTotalBytes,
        builderMemoryBytes,
        builderConcurrentBuilds,
        null,
        null,
        null,
        null);
  }

  /**
   * {@link #recordMemory(UUID, Long, Long, Long, Long, Long, Integer)} with the host's available
   * memory, swap and memory pressure (qits-2844, {@code node.memoryAvailableBytes},
   * {@code swapTotalBytes}, {@code swapFreeBytes}, {@code memoryPressureFullAvg300}): null from a
   * runner too old to report them. Shown only; placement does not read them.
   */
  public MemoryRecorded recordMemory(
      UUID id,
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes,
      Integer builderConcurrentBuilds,
      Long memoryAvailableBytes,
      Long swapTotalBytes,
      Long swapFreeBytes,
      Double memoryPressureFullAvg300) {
    long globalReserve = TargetAllocation.nodeMemoryReserve(config);
    boolean[] moved = {false};
    MemoryRecorded recorded =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Target target = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  if (target == null) {
                    return null;
                  }
                  Long before = nodeOomKills != null ? target.nodeOomKills : target.kernelOomKills;
                  Long after = nodeOomKills != null ? nodeOomKills : kernelOomKills;
                  boolean sized =
                      !Objects.equals(target.memoryMaxBytes, memoryMaxBytes)
                          || !Objects.equals(target.memoryTotalBytes, memoryTotalBytes)
                          || !Objects.equals(target.builderMemoryBytes, builderMemoryBytes);
                  target.nodeOomKills = nodeOomKills;
                  target.kernelOomKills = kernelOomKills;
                  target.memoryMaxBytes = memoryMaxBytes;
                  target.memoryTotalBytes = memoryTotalBytes;
                  target.builderMemoryBytes = builderMemoryBytes;
                  target.builderConcurrentBuilds = builderConcurrentBuilds;
                  target.memoryAvailableBytes = memoryAvailableBytes;
                  target.swapTotalBytes = swapTotalBytes;
                  target.swapFreeBytes = swapFreeBytes;
                  target.memoryPressureFullAvg300 = memoryPressureFullAvg300;
                  target.memoryReportedAt = Instant.now();
                  if (sized) {
                    moved[0] = recalculateInTransaction(target, globalReserve);
                  }
                  if (before == null || after == null || after <= before) {
                    return new MemoryRecorded(target, 0, List.of());
                  }
                  List<UUID> projects =
                      Lease.<Lease>find(
                              "targetId = ?1 and state in ?2 and projectId is not null",
                              id,
                              LeaseState.OCCUPYING)
                          .stream()
                          .map(lease -> lease.projectId)
                          .distinct()
                          .sorted()
                          .toList();
                  return new MemoryRecorded(target, after - before, projects);
                });
    if (moved[0]) {
      LOG.infof(
          "Target %s's memory moved its slots total to %d (%s)",
          recorded.target().name,
          recorded.target().slotsTotal,
          recorded.target().slotsSource());
      presence.slotsChanged(id);
    }
    return recorded;
  }

  /**
   * Records a target's CPUs (qits-3958): {@code cores} online and the 1-minute {@code load}, null
   * when its runner reports none. True when that moved whether its CPUs are busy, so a pass places
   * what waited for them.
   */
  public boolean recordCpu(UUID id, Integer cores, Double load) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
              if (target == null
                  || Objects.equals(target.cpuCount, cores) && Objects.equals(target.cpuLoad, load)) {
                return false;
              }
              boolean before = SlotAllocator.Cpu.of(target.cpuCount, target.cpuLoad).busy();
              target.cpuCount = cores;
              target.cpuLoad = load;
              return before != SlotAllocator.Cpu.of(cores, load).busy();
            });
  }

  /** Quarantines a target that is not; null when it already was or is gone. */
  public Target quarantine(UUID id, String reason) {
    Quarantine out = quarantineFor(id, reason);
    return out.began() ? out.target() : null;
  }

  /** Quarantines it, or gives a standing quarantine the newer reason. */
  public Quarantine quarantineFor(UUID id, String reason) {
    return quarantineFor(id, reason, null);
  }

  /**
   * A lease whose runner did not start it (qits-3565): its id, when it was granted, and when it was
   * settled. The {@code starts} health check reads it off the target's row.
   */
  public record Unstarted(UUID leaseId, Instant grantedAt, Instant settledAt) {}

  /**
   * {@link #quarantineFor(UUID, String)}, recording {@code unstarted} (when not null) on the row in
   * the same transaction, so the quarantine and the {@code starts} check that keeps it never
   * disagree (qits-3565).
   */
  public Quarantine quarantineFor(UUID id, String reason, Unstarted unstarted) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id);
              if (target == null) {
                return new Quarantine(null, false, false);
              }
              if (unstarted != null) {
                target.unstartedLeaseId = unstarted.leaseId();
                target.unstartedLeaseGrantedAt = unstarted.grantedAt();
                target.unstartedLeaseAt = unstarted.settledAt();
              }
              if (target.quarantined()) {
                boolean changed = !Objects.equals(target.quarantineReason, reason);
                target.quarantineReason = reason;
                return new Quarantine(target, false, changed);
              }
              target.quarantinedAt = Instant.now();
              target.quarantineReason = reason;
              return new Quarantine(target, true, true);
            });
  }

  /**
   * Lifts a quarantine (a no-op on a target that has none), and resets its dial-back count
   * (qits-1809): whether a passing check or an operator lifted it, the target starts its streak
   * again from 0.
   */
  public Target greenlight(UUID id) {
    Target lifted =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Target target = Target.findById(id);
                  if (target != null) {
                    target.quarantinedAt = null;
                    target.quarantineReason = null;
                    target.dialbackFailures = 0;
                  }
                  return target;
                });
    if (lifted == null) {
      throw TargetRefusal.notFound("No target " + id);
    }
    return lifted;
  }

  /**
   * One more failure in the dial-back streak ({@code neverDialled}), stamped {@code at} — a RUNNING
   * CI lease that never dialled back (qits-1809), or a GRANTED CI lease its runner failed to start
   * (qits-525) — or a RUNNING CI lease that did dial back, which resets the count to 0 for both
   * causes. The row is locked, so two counts at once both land. Answers the count as it now is, or
   * null when the target is gone.
   */
  public Integer recordDialback(UUID id, boolean neverDialled, Instant at) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id, LockModeType.PESSIMISTIC_WRITE);
              if (target == null) {
                return null;
              }
              if (neverDialled) {
                target.dialbackFailures++;
                target.dialbackFailedAt = at;
              } else {
                target.dialbackFailures = 0;
              }
              return target.dialbackFailures;
            });
  }

  /** A settled check's verdict and report. Null when gone. */
  public Target recordHealthCheck(UUID id, boolean ok, Instant at, String report) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Target target = Target.findById(id);
              if (target == null) {
                return null;
              }
              target.lastHealthCheckAt = at;
              target.lastHealthCheckOk = ok;
              target.health = report;
              return target;
            });
  }

  // --- rules ------------------------------------------------------------------------------------

  public static void requireName(String name) {
    if (name == null || !NAME.matcher(name).matches()) {
      throw TargetRefusal.badRequest(
          "A target's name is a lower-case letter, then up to 63 lower-case letters, digits and"
              + " hyphens; not '"
              + name
              + "'");
    }
  }

  static void requireDescription(String description) {
    if (description != null && description.length() > DESCRIPTION_MAX) {
      throw TargetRefusal.badRequest(
          "A target's description is at most " + DESCRIPTION_MAX + " characters");
    }
  }

  static void requireReservations(Reservations reservations) {
    if (reservations == null) {
      return;
    }
    for (Integer value :
        new Integer[] {
          reservations.ci(), reservations.workspace(), reservations.desk(), reservations.agent()
        }) {
      if (value != null && (value < 0 || value > 1024)) {
        throw TargetRefusal.badRequest("A reservation is between 0 and 1024, not " + value);
      }
    }
  }

  static void requireMaximums(Maximums maximums) {
    if (maximums == null) {
      return;
    }
    for (Integer value : maximums.changes().values()) {
      if (value != null && (value < 0 || value > 1024)) {
        throw TargetRefusal.badRequest("A maximum is between 0 and 1024, or null for none, not " + value);
      }
    }
  }

  /** 409 {@link TargetRefusal#MAXIMUM_BELOW_RESERVATION} for the first type whose ceiling is below its reservation. */
  static void requireMaximumsCoverReservations(Target target) {
    Map<SlotType, Integer> reserved = target.reservations();
    for (Map.Entry<SlotType, Integer> maximum : target.maximums().entrySet()) {
      Integer ceiling = maximum.getValue();
      int reservation = reserved.getOrDefault(maximum.getKey(), 0);
      if (ceiling != null && ceiling < reservation) {
        throw TargetRefusal.conflict(
            TargetRefusal.MAXIMUM_BELOW_RESERVATION,
            "The "
                + maximum.getKey().name()
                + " maximum of "
                + ceiling
                + " is below its reservation of "
                + reservation
                + " on target "
                + target.name);
      }
    }
  }

  /** 400 unless a slots setting to set is within 0..{@value #SLOTS_MAX}. */
  static void requireSlotsSetting(SlotsSetting setting) {
    Integer slots = setting == null ? null : setting.slots();
    if (slots != null && (slots < 0 || slots > SLOTS_MAX)) {
      throw TargetRefusal.badRequest(
          "A slots setting is between 0 and " + SLOTS_MAX + ", or null for none, not " + slots);
    }
  }

  /**
   * 409 {@link TargetRefusal#RESERVATIONS_EXCEED_TOTAL} when the reservations' sum is above the
   * target's effective total ({@code slotsTotal > 0}); before the first {@code hello}, with no
   * setting and no memory, any sum goes.
   */
  static void requireReservationsWithinTotal(Target target) {
    int sum = target.reservationsSum();
    if (target.slotsTotal > 0 && sum > target.slotsTotal) {
      throw TargetRefusal.conflict(
          TargetRefusal.RESERVATIONS_EXCEED_TOTAL,
          "The reservations sum to "
              + sum
              + ", above the "
              + target.slotsTotal
              + " slot(s) of target "
              + target.name
              + "'s total");
    }
  }

  /**
   * 400 {@link TargetRefusal#RELEASE_MEMORY_EXCEEDS_MEMORY} when {@code target}'s release memory is
   * above its memory less its node memory reserve (qits-3371). A target that reports no memory is
   * not checked.
   */
  /**
   * A target that offers release memory keeps its git and artifacts node mirrors (qits-3377). The
   * controller turns both on in the patch that starts offering it ({@code
   * TargetController#patch}); this refuses, 409 {@link TargetRefusal#RELEASE_NEEDS_MIRRORS}, a
   * patch that turns either off while release memory is offered after it, and one that starts
   * offering release memory with either turned off. A patch that names neither leaves a target as
   * it was, so an older row offering release memory without its mirrors is not refused for an
   * unrelated change.
   */
  static void requireMirrorsForRelease(
      Target target, MirrorOptions mirrors, ReleaseMemory release, boolean offeredBefore) {
    if (target.releaseMemoryBytes() <= 0 || (target.gitMirror && target.artifactsMirror)) {
      return;
    }
    boolean turnedOff =
        mirrors != null
            && (Boolean.FALSE.equals(mirrors.git()) || Boolean.FALSE.equals(mirrors.artifacts()));
    if (turnedOff || (release != null && !offeredBefore)) {
      throw TargetRefusal.conflict(
          TargetRefusal.RELEASE_NEEDS_MIRRORS,
          "Target "
              + target.name
              + " offers release memory, so it keeps its git and artifacts node mirrors: a release"
              + " step reads dependencies only through the artifacts mirror and fetches"
              + " repositories through the git mirror. Offer no release memory first");
    }
  }

  static void requireReleaseMemoryFits(Target target, long reserveBytes) {
    Long capacity = TargetAllocation.capacityBeforeReleaseOf(target, reserveBytes);
    if (capacity != null && target.releaseMemoryBytes() > capacity) {
      throw TargetRefusal.badRequest(
          TargetRefusal.RELEASE_MEMORY_EXCEEDS_MEMORY,
          "Target "
              + target.name
              + " holds at most "
              + capacity / eu.wohlben.qits.system.targets.entity.Lease.MB
              + " MB of release memory (its memory less its node memory reserve), not "
              + target.maxReleaseMemory);
    }
  }

  /** 400 unless a reserve to set is at least 0 bytes. */
  static void requireNodeMemoryReserve(NodeMemoryReserve reserve) {
    if (reserve != null && reserve.bytes() != null && reserve.bytes() < 0) {
      throw TargetRefusal.badRequest(
          "A node memory reserve is at least 0 bytes, not " + reserve.bytes());
    }
  }

  /**
   * 400 {@link TargetRefusal#SLOTS_EXCEED_MEMORY} when {@code target}'s memory can never hold its
   * slot settings, with placement's figures: its capacity less its reserve (its own when set, else
   * {@code reserveBytes}, the global — qits-2844), its builder and the last charge of each type
   * granted there.
   */
  static void requireMemoryHoldsSlots(Target target, long reserveBytes) {
    String refusal =
        SlotAllocator.settingsRefusal(
            new SlotAllocator.TargetSlots(
                target.id,
                target.name,
                target.slotsTotal,
                target.reservations(),
                target.maximums(),
                null,
                true,
                false,
                true,
                new SlotAllocator.Memory(
                    TargetAllocation.capacityOf(target, reserveBytes),
                    0,
                    TargetAllocation.lastChargesInTransaction(target.id),
                    TargetAllocation.builderChargeOf(target))));
    if (refusal != null) {
      throw TargetRefusal.badRequest(TargetRefusal.SLOTS_EXCEED_MEMORY, refusal);
    }
  }

  private static TargetRefusal nameTaken(String name) {
    return TargetRefusal.conflict(TargetRefusal.TARGET_NAME_TAKEN, "Target name " + name + " is taken");
  }

  private static TargetRefusal registeredAlready(Target target) {
    return TargetRefusal.conflict(
        TargetRefusal.ALREADY_REGISTERED,
        "Target "
            + target.name
            + " is registered already; rotate its registration token to reinstall it");
  }

  private static int orZero(Integer value) {
    return value == null ? 0 : value;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
