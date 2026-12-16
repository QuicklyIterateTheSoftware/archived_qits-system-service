package eu.wohlben.qits.system.targets.api;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.auth.MachineAuth;
import eu.wohlben.qits.auth.MachineIdentity;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.system.targets.control.DockerSizes;
import eu.wohlben.qits.system.targets.control.LeaseSpecs;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.TargetEvents;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.control.WarmImages;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.idp.TargetRunnerCommissioner;
import eu.wohlben.qits.system.targets.runner.TargetAddresses;
import eu.wohlben.qits.system.targets.runner.TargetHealth;
import eu.wohlben.qits.system.targets.runner.TargetInstallScript;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import eu.wohlben.qits.system.targets.runner.TargetSignIns;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.logging.Logger;

/**
 * {@code /system/api/targets}: an operator declares the machines a qits-system-runner runs on,
 * reads them, sets their reservations, gates them, and a runner registers with its one-use token. The
 * roles are the dossier's table ("Targets in qits-system: data, doors, allocation").
 *
 * <p><b>A registration is rotated, never redeclared</b> (qits-1579): a registered target's token may
 * be rotated, and a runner installed with the new one registers again — the target keeps its id,
 * name, reservations, leases and work volumes, the old client is given back to qits-idp and the old
 * runner's connections are closed {@link TargetRegistry#REREGISTERED}. Until then the old runner
 * keeps working.
 */
@Path("/targets")
@Produces(MediaType.APPLICATION_JSON)
@RegisterForReflection(
    targets = {
      TargetViews.TargetDto.class,
      TargetViews.SlotCounts.class,
      TargetViews.Login.class,
      TargetViews.Memory.class,
      TargetViews.ReleaseMemory.class,
      TargetViews.Slots.class,
      TargetViews.TargetRegistrationDto.class,
      TargetViews.RegisteredTarget.class,
      TargetViews.HealthCheckRequested.class,
      TargetViews.SignInView.class,
      TargetViews.WarmImageDto.class,
      TargetViews.CapacityDto.class,
      TargetViews.TargetCapacityDto.class,
      TargetController.StartSignInRequest.class,
      TargetController.SignInCodeRequest.class,
      TargetController.CreateTargetRequest.class,
      TargetController.PatchTargetRequest.class,
      TargetController.RegisterTargetRequest.class,
      TargetController.RotateTargetRegistrationTokenRequest.class,
      TargetController.RegistrationCheckRequest.class,
      TargetViews.RegistrationCheck.class,
      TargetUsageViews.UsageDto.class,
      TargetUsageViews.TargetUsageDto.class,
      TargetUsageViews.Cpu.class,
      TargetUsageViews.Bytes.class,
      TargetUsageViews.Leases.class
    })
public class TargetController {

  private static final Logger LOG = Logger.getLogger(TargetController.class);

  static final String ADMIN = "qits:admin";
  static final String ADMIN_AGENT = "qits:admin-agent";

  /**
   * A project's delivery desk (qits-1596): admitted outright beside {@link #ADMIN_AGENT} wherever
   * it is admitted here. A target is platform infrastructure with no project of its own to bind a
   * desk's access to, and none of these doors write a git ref or touch the desk's own credentials
   * — a registration token mints a runner's client, never the desk's.
   */
  static final String DESK = "qits:desk";

  /**
   * The delivery desk's administrator (epic qits-1621): admitted beside {@link #ADMIN_AGENT}
   * wherever it is admitted here, including the sign-in doors. A target is platform infrastructure
   * with no project of its own to bind a desk's access to, and none of these doors write a git ref
   * or touch the desk's own credentials — a registration token mints a runner's client, never the
   * desk's.
   */
  static final String DESK_ADMIN = "qits:desk-admin";

  static final String SYSTEM = "qits:system";
  static final String AGENT = "qits:agent";
  static final String REGISTRATION = "qits:target-runner-registration";

  @Inject Targets targets;

  @Inject TargetViews views;

  @Inject TargetUsageViews usageViews;

  @Inject TargetRegistry registry;

  @Inject TargetAllocation allocation;

  @Inject TargetHealth health;

  @Inject TargetSignIns signIns;

  @Inject TargetRunnerCommissioner idp;

  @Inject TargetAddresses addresses;

  @Inject TargetInstallScript installScript;

  @Inject WarmImages warmImages;

  @Inject TargetEvents events;

  @Inject MachineAuth machineAuth;

  @Inject SecurityIdentity identity;

  @Schema(name = "CreateTargetRequest")
  public record CreateTargetRequest(
      @Schema(description = "[a-z][a-z0-9-]{0,63}, unique", required = true) String name,
      @Schema(description = "Free text, at most 1024 characters") String description,
      @Schema(
              description =
                  "Slots reserved per type; absent is 0. Not a limit: a type may use more while"
                      + " shared slots are free")
          TargetViews.SlotCounts reservations,
      @Schema(
              description =
                  "The slots total the install line carries, 0..1024 and at least the reservations'"
                      + " sum, recorded as the target's slots setting (qits-3696): the operator's"
                      + " ceiling, which the memory may only lower. Absent writes no setting, so the"
                      + " memory decides, and the line carries the reservations' sum")
          Integer slots) {}

  @Schema(name = "PatchTargetRequest")
  public record PatchTargetRequest(
      @Schema(description = "Blank clears it; absent leaves it") String description,
      @Schema(description = "Slots reserved per type; absent members leave theirs")
          TargetViews.SlotCounts reservations,
      @Schema(
              implementation = TargetViews.SlotCounts.class,
              description =
                  "The most leases per type the target runs at once, 0..1024 and at least that"
                      + " type's reservation; absent members leave theirs, an explicit null clears"
                      + " one (no ceiling). 0 is a ceiling: that type never runs here")
          JsonNode maximums,
      @Schema(
              implementation = String.class,
              description =
                  "The memory placement holds back on this target for the node's own processes, a"
                      + " docker size (plain bytes, or b/k/m/g in any case, binary multiples) or a"
                      + " whole number of bytes; absent leaves it, an explicit null clears it back to"
                      + " the global qits.system.targets.node-memory-reserve. For a node that runs"
                      + " more than leases, such as the platform host and its swarm services")
          JsonNode nodeMemoryReserve,
      @Schema(
              implementation = Integer.class,
              description =
                  "The operator's ceiling on the slots total (qits-2940), 0..1024: the total is the"
                      + " smaller of this and what the target's memory holds. Absent leaves it, an"
                      + " explicit null clears it, so the memory's figure (or, with no memory, the"
                      + " runner's hello) is the total again")
          JsonNode slots,
      @Schema(
              description =
                  "Whether the target keeps a node mirror (qits-3003): a read-only git mirror its"
                      + " runner runs beside the leases, which workspaces there clone and fetch"
                      + " from instead of qits-githost. Turning it on commissions the mirror's"
                      + " client at qits-idp, turning it off gives it back; the runner is acked"
                      + " again either way and starts or stops the mirror without a reinstall."
                      + " Absent or null leaves it")
          Boolean gitMirror,
      @Schema(
              description =
                  "Whether the target's node mirror caches artifacts (qits-3004): the same mirror"
                      + " keeps a read-through cache of qits-artifacts' registry and qits-mirror,"
                      + " and the runner routes its leases' maven, npm and go reads through it"
                      + " while it is healthy. One client serves both options: the first option on"
                      + " commissions it, the last one off gives it back; the runner is acked again"
                      + " either way. Absent or null leaves it")
          Boolean artifactsMirror,
      @Schema(
              description =
                  "Whether the target's node mirror caches container images (qits-3005): the same"
                      + " mirror keeps a pull-through cache of qits-artifacts' registry and"
                      + " qits-mirror's image mirror, and the node's builder pulls through it first"
                      + " (reads only; pushes still go to the registry). One client serves every"
                      + " option: the first option on commissions it, the last one off gives it"
                      + " back; the runner is acked again either way. Absent or null leaves it")
          Boolean imageMirror,
      @Schema(
              implementation = Integer.class,
              description =
                  "The release memory the target offers to RELEASE leases, in MB (qits-3371): a"
                      + " whole number, at most the target's memory less its node memory reserve."
                      + " Held back from the memory of every other lease. Absent leaves it, an"
                      + " explicit null or 0 offers none. A target that starts offering it turns"
                      + " its git and artifacts node mirrors on in the same patch, unless the"
                      + " patch turns one off, which is refused (qits-3377); the answer shows"
                      + " both on")
          JsonNode releaseMemory) {}

  @Schema(name = "ResetTargetNodeMirrorRequest")
  public record ResetNodeMirrorRequest(
      @Schema(
              description =
                  "The node mirror option whose cache to reset: git (qits-3021), artifacts"
                      + " (qits-3004) or images (qits-3005)")
          String mirror) {}

  @Schema(name = "RotateTargetRegistrationTokenRequest")
  public record RotateTargetRegistrationTokenRequest(
      @Schema(
              description =
                  "The slots total the new install line carries, 0..1024 and at least the reservations'"
                      + " sum, recorded as the target's slots setting (qits-3696) as a patch's slots"
                      + " would be. Absent leaves the setting as it is, and the line carries the"
                      + " effective total, or the reservations' sum when that is more")
          Integer slots) {}

  @Schema(name = "StartTargetSignInRequest")
  public record StartSignInRequest(
      @Schema(description = "claude or kimi", required = true) String harness) {}

  @Schema(name = "TargetSignInCodeRequest")
  public record SignInCodeRequest(
      @Schema(description = "The code the browser showed after the sign-in", required = true)
          String code) {
    @Override
    public String toString() {
      return "SignInCodeRequest[code=<redacted>]";
    }
  }

  @Schema(name = "RegisterTargetRequest")
  public record RegisterTargetRequest(
      @Schema(description = "What the runner says about itself: a JSON object") JsonNode capabilities) {}

  @Schema(name = "TargetRegistrationCheckRequest")
  public record RegistrationCheckRequest(
      @Schema(description = "Compared to the target's live registration token's subject", required = true)
          String subject) {
    @Override
    public String toString() {
      return "RegistrationCheckRequest[subject=<redacted>]";
    }
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(operationId = "createTarget", summary = "Declare a target; answers its install line, once")
  @APIResponse(
      responseCode = "201",
      description = "The target, its registration token and the install line carrying it",
      content = @Content(schema = @Schema(implementation = TargetViews.TargetRegistrationDto.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "A malformed name, description or reservation, or slots outside 0..1024 or below the"
              + " reservations' sum")
  @APIResponse(responseCode = "409", description = "TARGET_NAME_TAKEN")
  @APIResponse(responseCode = "502", description = "qits-idp refused the registration token")
  @APIResponse(
      responseCode = "503",
      description = "Commissioning is off, RUNNER_PLANE_UNCONFIGURED, or no runner version is pinned")
  public Response create(CreateTargetRequest request) {
    requireMachineAudience();
    if (request == null) {
      throw TargetRefusal.badRequest("A target needs a name");
    }
    Targets.Reservations reservations =
        request.reservations() == null ? null : request.reservations().reservations();
    targets.requireCreatable(request.name(), request.description(), reservations);
    Targets.requireInstallSlots(request.slots(), Targets.sum(reservations));
    requireCommissioning();
    installScript.requireRenderable();
    UUID id = Ids.newId();
    TargetRunnerCommissioner.IssuedToken token = commissionRegistrationToken(id);
    Target target;
    try {
      target =
          targets.create(
              id,
              request.name(),
              request.description(),
              reservations,
              request.slots(),
              token.tokenId(),
              token.subject());
    } catch (RuntimeException refused) {
      idp.deleteToken(token.tokenId());
      throw refused;
    }
    LOG.infof("Target %s (%s) declared; its registration token is %s", target.name, id, token.tokenId());
    return Response.status(Response.Status.CREATED)
        .entity(registration(target, token.token(), request.slots()))
        .build();
  }

  @GET
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(operationId = "listTargets", summary = "Every target, by name")
  @APIResponse(responseCode = "200", description = "Every target, by name")
  public List<TargetViews.TargetDto> list() {
    Map<UUID, Map<SlotType, Integer>> used = targets.used();
    return targets.list().stream()
        .map(t -> views.view(t, used.getOrDefault(t.id, Map.of())))
        .toList();
  }

  /**
   * Every node's live use at a glance (qits-3963): CPU, memory and storage as its runner last sent
   * them, whether it is online, and its running and queued leases. {@code TargetUsageChanged},
   * {@code TargetLeaseChanged} and {@code TargetConnectionChanged} say when it moved.
   */
  @GET
  @Path("/usage")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(
      operationId = "getTargetsUsage",
      summary = "Every target's live CPU, memory and storage use, online state and leases")
  @APIResponse(responseCode = "200", description = "Every target, by name, and the unplaced queue")
  public TargetUsageViews.UsageDto usage() {
    return usageViews.usage();
  }

  @GET
  @Path("/install.sh")
  @Produces(MediaType.TEXT_PLAIN)
  @RolesAllowed({REGISTRATION, ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(operationId = "getTargetInstallScript", summary = "The generic install script the install line pipes to sh")
  @APIResponse(responseCode = "200", description = "A POSIX sh script, carrying no secret")
  @APIResponse(
      responseCode = "503",
      description = "RUNNER_PLANE_UNCONFIGURED, no runner version pinned, or unrenderable")
  public String installScript() {
    installScript.requireRenderable();
    return installScript.script();
  }

  @GET
  @Path("/warm-images")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(operationId = "listWarmImages", summary = "The image each slot type keeps warm, by slot type")
  @APIResponse(
      responseCode = "200",
      description = "One per slot type a slot image was released for, in slot type order; empty when none")
  public List<TargetViews.WarmImageDto> warmImages() {
    return warmImages.rows().stream().map(TargetViews::view).toList();
  }

  /**
   * How many leases of {@code slotType} the targets can still grant now (qits-2573): the
   * allocator's own rule ({@code SlotAllocator.grantable}), with the queue placed first. qits-projects
   * reads it for its delivery desk's slots.
   */
  @GET
  @Path("/capacity")
  @RolesAllowed({SYSTEM, ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, AGENT})
  @Operation(
      operationId = "getTargetCapacity",
      summary = "How many more leases of a slot type the targets can grant now",
      description =
          "For RELEASE (qits-3371) the figures are MB of release memory, not leases: held is the MB"
              + " its leases take, grantable the MB still free once the queue is placed; queued"
              + " still counts leases")
  @APIResponse(responseCode = "200", description = "The held, queued and grantable counts, per target")
  @APIResponse(responseCode = "400", description = "No slotType, or an unknown one")
  public TargetViews.CapacityDto capacity(@QueryParam("slotType") String slotType) {
    SlotType type = SlotType.parse(slotType);
    if (type == null) {
      throw TargetRefusal.badRequest(
          "slotType is one of ci, workspace, desk, agent or release, not " + slotType);
    }
    TargetAllocation.Capacity capacity = allocation.capacity(type);
    return new TargetViews.CapacityDto(
        type,
        capacity.held(),
        capacity.queued(),
        capacity.grantable(),
        capacity.targets().stream()
            .map(
                t ->
                    new TargetViews.TargetCapacityDto(
                        t.targetId(), t.name(), t.held(), t.grantable(), t.detail()))
            .toList());
  }

  @GET
  @Path("/{id}")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(operationId = "getTarget", summary = "One target")
  @APIResponse(responseCode = "200", description = "The target")
  @APIResponse(responseCode = "404", description = "No such target")
  public TargetViews.TargetDto get(@PathParam("id") String id) {
    return views.view(targets.get(targetId(id)));
  }

  @GET
  @Path("/{id}/health")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(operationId = "getTargetHealth", summary = "A target's newest settled health check")
  @APIResponse(responseCode = "200", description = "{at, ok, detail, requestId, checks[]}")
  @APIResponse(responseCode = "204", description = "No health check has settled yet")
  @APIResponse(responseCode = "404", description = "No such target")
  public Response health(@PathParam("id") String id) {
    Target target = targets.get(targetId(id));
    JsonNode report = LeaseSpecs.parse(target.health);
    return report == null ? Response.noContent().build() : Response.ok(report).build();
  }

  @PATCH
  @Path("/{id}")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(
      operationId = "patchTarget",
      summary =
          "Change a target's description, reservations, maximums, node memory reserve, slots"
              + " setting, node mirror or release memory")
  @APIResponse(responseCode = "200", description = "The target as it now is")
  @APIResponse(
      responseCode = "400",
      description =
          "A malformed description, reservation, maximum, node memory reserve, slots setting or"
              + " release memory; SLOTS_EXCEED_MEMORY: the target's"
              + " reported memory can never hold the maximum or the reservations, and the message"
              + " names the limit; RELEASE_MEMORY_EXCEEDS_MEMORY: the release memory is above the"
              + " target's memory less its node memory reserve")
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(
      responseCode = "409",
      description =
          "RESERVATIONS_EXCEED_TOTAL: their sum is above the target's effective slots total as"
              + " the patch leaves it; MAXIMUM_BELOW_RESERVATION: a type's maximum is below its"
              + " reservation; RELEASE_NEEDS_MIRRORS: the patch turns the git or artifacts node"
              + " mirror off while the target offers release memory")
  @APIResponse(
      responseCode = "502",
      description = "IDP_REFUSED: qits-idp did not commission the node mirror's client")
  @APIResponse(
      responseCode = "503",
      description =
          "COMMISSIONING_OFF: gitMirror, artifactsMirror or imageMirror turned on, and this service"
              + " commissions nothing")
  public TargetViews.TargetDto patch(@PathParam("id") String id, PatchTargetRequest request) {
    requireMachineAudience();
    PatchTargetRequest change =
        request == null
            ? new PatchTargetRequest(null, null, null, null, null, null, null, null, null)
            : request;
    UUID targetId = targetId(id);
    Targets.Maximums maximums = maximums(change.maximums());
    Targets.NodeMemoryReserve reserve = nodeMemoryReserve(change.nodeMemoryReserve());
    Targets.SlotsSetting setting = slotsSetting(change.slots());
    Targets.ReleaseMemory release = releaseMemory(change.releaseMemory());
    Boolean gitMirror = change.gitMirror();
    Boolean artifactsMirror = change.artifactsMirror();
    if (release != null
        && release.mb() != null
        && release.mb() > 0
        && targets.get(targetId).releaseMemoryBytes() == 0) {
      // qits-3377: a target that starts offering release memory keeps both mirrors. A patch that
      // names one off is refused in Targets.patch.
      gitMirror = gitMirror == null ? Boolean.TRUE : gitMirror;
      artifactsMirror = artifactsMirror == null ? Boolean.TRUE : artifactsMirror;
    }
    Targets.MirrorOptions mirrors =
        mirrorOptions(targetId, gitMirror, artifactsMirror, change.imageMirror());
    Targets.Patched outcome;
    try {
      outcome =
          targets.patch(
              targetId,
              change.description(),
              change.reservations() == null ? null : change.reservations().reservations(),
              maximums,
              reserve,
              setting,
              mirrors,
              release);
    } catch (RuntimeException refused) {
      if (mirrors != null && mirrors.clientId() != null) {
        idp.decommissionNodeMirrorClient(mirrors.clientId());
      }
      throw refused;
    } finally {
      if (mirrors != null && mirrors.clientId() != null) {
        idp.nodeMirrorSettled(targetId);
      }
    }
    Target patched = outcome.target();
    for (String released : outcome.releasedMirrorClients()) {
      if (!idp.decommissionNodeMirrorClient(released)) {
        LOG.warnf(
            "Target %s's node mirror client %s is still live at qits-idp; the commission"
                + " reconcile reaps it",
            targetId, released);
      }
    }
    if (outcome.gitMirrorMoved()) {
      LOG.infof(
          "Target %s (%s) %s its git node mirror, set by %s",
          patched.name, targetId, patched.gitMirror ? "keeps" : "no longer keeps", by());
    }
    if (outcome.artifactsMirrorMoved()) {
      LOG.infof(
          "Target %s (%s) %s its artifacts node mirror, set by %s",
          patched.name, targetId, patched.artifactsMirror ? "keeps" : "no longer keeps", by());
    }
    if (outcome.imageMirrorMoved()) {
      LOG.infof(
          "Target %s (%s) %s its images node mirror, set by %s",
          patched.name, targetId, patched.imageMirror ? "keeps" : "no longer keeps", by());
    }
    if (change.reservations() != null || maximums != null) {
      // Both decide which warm images the estate names: a type that can no longer run stops
      // warming now, not at the next estate interval (qits-3696).
      registry.estateChanged(targetId);
    }
    if (change.reservations() != null
        || maximums != null
        || reserve != null
        || setting != null
        || release != null) {
      // A lowered reservation, a raised or cleared maximum, a lowered reserve, a raised total or a
      // raised release memory may admit a queued lease now. A moved total also re-acks the runner
      // (Targets.patch).
      allocation.requestPass();
    }
    return views.view(patched);
  }

  /**
   * The patch's node mirror options (qits-3003 git, qits-3004 artifacts, qits-3005 images): null
   * when the request names none. Turning one on while the target holds no mirror client — every
   * option off —
   * commissions it first (patiently; 502 when qits-idp refuses, 503 when this service commissions
   * nothing), outside any transaction; the row decides in the patch's own, and a client it does not
   * keep is given back.
   */
  private Targets.MirrorOptions mirrorOptions(
      UUID targetId, Boolean git, Boolean artifacts, Boolean images) {
    if (git == null && artifacts == null && images == null) {
      return null;
    }
    Targets.MirrorOptions options = new Targets.MirrorOptions(git, artifacts, images);
    if (!options.turnsOn()) {
      return options;
    }
    Target current = targets.get(targetId);
    if ((current.gitMirror || current.artifactsMirror || current.imageMirror)
        && current.nodeMirrorClientId != null
        && current.nodeMirrorClientSecret != null) {
      return options;
    }
    requireCommissioning();
    TargetRunnerCommissioner.RunnerClient client;
    try {
      client = idp.nodeMirrorClient(targetId);
    } catch (TargetRunnerCommissioner.CommissionFailedException failed) {
      throw new TargetRefusal(
          502,
          TargetRefusal.IDP_REFUSED,
          "qits-idp did not commission the node mirror's client: " + failed.getMessage());
    }
    return options.withClient(client.clientId(), client.secret());
  }

  @POST
  @Path("/{id}/node-mirror/reset")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(
      operationId = "resetTargetNodeMirror",
      summary =
          "Reset a target's node mirror cache: its runner drops it, and clones afresh while the"
              + " option is on")
  @APIResponse(
      responseCode = "202",
      description =
          "Asked: the target as it now is, its mirrorResets raised. The serving runner is acked at"
              + " once; an offline one resets at its next ack",
      content = @Content(schema = @Schema(implementation = TargetViews.TargetDto.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "UNKNOWN_MIRROR: the body names no option there is a reset of (git, artifacts,"
              + " images)")
  @APIResponse(responseCode = "404", description = "No such target")
  public Response resetNodeMirror(@PathParam("id") String id, ResetNodeMirrorRequest request) {
    requireMachineAudience();
    UUID targetId = targetId(id);
    String mirror = request == null ? null : request.mirror();
    Target reset = targets.resetNodeMirror(targetId, mirror);
    LOG.infof(
        "Target %s (%s): reset of its %s node mirror asked (generation %d) by %s",
        reset.name, targetId, mirror, Targets.resetGeneration(reset, mirror), by());
    return Response.accepted(views.view(reset)).build();
  }

  @POST
  @Path("/{id}/slots/recalculate")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(
      operationId = "recalculateTargetSlots",
      summary =
          "Recalculate a target's slots total from its memory, its setting and its runner's hello")
  @APIResponse(
      responseCode = "200",
      description =
          "The target as it now is. A moved total is acked to its runner and may grant queued"
              + " leases")
  @APIResponse(responseCode = "404", description = "No such target")
  public TargetViews.TargetDto recalculateSlots(@PathParam("id") String id) {
    requireMachineAudience();
    return views.view(targets.recalculateTotal(targetId(id)));
  }

  @DELETE
  @Path("/{id}")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(operationId = "deleteTarget", summary = "Decommission a target: retire its runner, give its credentials back")
  @APIResponse(responseCode = "204", description = "Gone")
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(responseCode = "409", description = "TARGET_BUSY: it holds a lease that has not ended")
  public Response delete(@PathParam("id") String id) {
    requireMachineAudience();
    Target gone = targets.delete(targetId(id));
    registry.deleted(gone.id);
    if (gone.clientId != null) {
      idp.decommissionClient(gone.clientId);
    }
    if (gone.registrationTokenId != null) {
      idp.deleteToken(gone.registrationTokenId);
    }
    if (gone.nodeMirrorClientId != null) {
      idp.decommissionNodeMirrorClient(gone.nodeMirrorClientId);
    }
    events.targetDeleted(gone.id, gone.name);
    LOG.infof("Target %s (%s) decommissioned", gone.name, gone.id);
    return Response.noContent().build();
  }

  @POST
  @Path("/{id}/registration-check")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(SYSTEM)
  @Operation(
      operationId = "checkTargetRegistration",
      summary = "Whether subject is target id's live registration token's subject",
      description =
          "For a service with its own idp client (qits-network-access) to ask without attempting a"
              + " registration itself. Never answers what the stored subject is.")
  @APIResponse(
      responseCode = "200",
      description = "subject is this target's live registration token's subject",
      content = @Content(schema = @Schema(implementation = TargetViews.RegistrationCheck.class)))
  @APIResponse(responseCode = "403", description = "subject differs, or no token is live")
  @APIResponse(responseCode = "404", description = "No such target")
  public TargetViews.RegistrationCheck checkRegistration(
      @PathParam("id") String id, RegistrationCheckRequest request) {
    UUID targetId = targetId(id);
    String subject = request == null ? null : request.subject();
    Target target = targets.requireLiveRegistrationSubject(targetId, subject);
    return new TargetViews.RegistrationCheck(target.id, target.name);
  }

  @POST
  @Path("/{id}/registration-token")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(
      operationId = "rotateTargetRegistrationToken",
      summary = "Replace a target's registration token; answers a new install line",
      description =
          "Registered or not: a registered target keeps its client, and its runner keeps working,"
              + " until a runner installed with the new token registers. The body is optional.")
  @APIResponse(
      responseCode = "200",
      description = "The target, its new registration token and the install line carrying it",
      content = @Content(schema = @Schema(implementation = TargetViews.TargetRegistrationDto.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "slots outside 0..1024 or below the target's reservations' sum, or SLOTS_EXCEED_MEMORY:"
              + " the target's memory can never hold its slot settings with them")
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(
      responseCode = "409",
      description =
          "RESERVATIONS_EXCEED_TOTAL: the reservations' sum is above the effective total the"
              + " slots result in")
  @APIResponse(responseCode = "502", description = "qits-idp refused the registration token")
  @APIResponse(responseCode = "503", description = "Commissioning is off, or RUNNER_PLANE_UNCONFIGURED")
  public TargetViews.TargetRegistrationDto rotateRegistrationToken(
      @PathParam("id") String id,
      // Read as text, with no @Consumes: the body is optional, and the console and the CLI send
      // none and no content type, which a record parameter answers 415.
      @RequestBody(
              required = false,
              content =
                  @Content(
                      mediaType = MediaType.APPLICATION_JSON,
                      schema = @Schema(implementation = RotateTargetRegistrationTokenRequest.class)))
          String body) {
    requireMachineAudience();
    UUID targetId = targetId(id);
    Integer slots = rotateSlots(body);
    Targets.requireInstallSlots(slots, targets.get(targetId).reservationsSum());
    requireCommissioning();
    installScript.requireRenderable();
    if (slots != null) {
      // qits-3696: the named total is the target's slots setting, as a patch's slots would be, so
      // a runner installed with slots: 0 is not sized by its memory into slots it was not meant to
      // run. Written before the token is minted, so a refusal leaves the old token live; the patch
      // recalculates the total and re-sends the estate when it moved.
      targets.patch(targetId, null, null, null, null, new Targets.SlotsSetting(slots));
    }
    TargetRunnerCommissioner.IssuedToken token = commissionRegistrationToken(targetId);
    String previous;
    try {
      previous = targets.replaceRegistrationToken(targetId, token.tokenId(), token.subject());
    } catch (RuntimeException refused) {
      idp.deleteToken(token.tokenId());
      throw refused;
    }
    if (previous != null && !idp.deleteToken(previous)) {
      LOG.warnf(
          "Target %s's replaced registration token %s is still live at qits-idp; the commission"
              + " reconcile reaps it",
          targetId, previous);
    }
    return registration(targets.get(targetId), token.token(), slots);
  }

  @POST
  @Path("/{id}/greenlight")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK, SYSTEM})
  @Operation(operationId = "greenlightTarget", summary = "Lift a target's quarantine")
  @APIResponse(responseCode = "200", description = "The target as it now is")
  @APIResponse(responseCode = "404", description = "No such target")
  public TargetViews.TargetDto greenlight(@PathParam("id") String id) {
    UUID targetId = targetId(id);
    boolean wasQuarantined = targets.get(targetId).quarantined();
    Target lifted = targets.greenlight(targetId);
    if (wasQuarantined) {
      registry.reinstated(targetId, by());
    }
    return views.view(lifted);
  }

  @POST
  @Path("/{id}/healthcheck")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, SYSTEM, AGENT})
  @Operation(operationId = "requestTargetHealthCheck", summary = "Ask a connected target for a health check")
  @APIResponse(
      responseCode = "202",
      description = "Sent, or one is pending already; its requestId",
      content = @Content(schema = @Schema(implementation = TargetViews.HealthCheckRequested.class)))
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(responseCode = "409", description = "TARGET_UNAVAILABLE: the target is not connected")
  public Response healthcheck(@PathParam("id") String id) {
    Target target = targets.get(targetId(id));
    String requestId = health.request(target.id);
    if (requestId == null) {
      throw unavailable(target, "run a health check");
    }
    return Response.accepted(new TargetViews.HealthCheckRequested(requestId)).build();
  }

  @POST
  @Path("/{id}/login-check")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN, DESK})
  @Operation(operationId = "requestTargetLoginCheck", summary = "Ask a connected target to probe its sign-in now")
  @APIResponse(responseCode = "202", description = "Sent")
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(responseCode = "409", description = "TARGET_UNAVAILABLE: the target is not connected")
  public Response loginCheck(@PathParam("id") String id) {
    Target target = targets.get(targetId(id));
    if (!registry.probeLogin(target.id)) {
      throw unavailable(target, "check its sign-in");
    }
    return Response.accepted().build();
  }

  // --- sign-in (qits-1593): the runner runs the harness login, these doors relay it -------------

  @POST
  @Path("/{id}/sign-ins")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(
      operationId = "startTargetSignIn",
      summary = "Sign a connected target in to a harness: its runner runs the harness's own login",
      description =
          "Poll the sign-in until it is AWAITING_CODE (claude: open its url, then post the code the"
              + " browser shows) or AWAITING_BROWSER (kimi: open its url and approve its userCode),"
              + " and then until it settles. It expires after 10 minutes.")
  @APIResponse(
      responseCode = "202",
      description = "Started: the sign-in, STARTING",
      content = @Content(schema = @Schema(implementation = TargetViews.SignInView.class)))
  @APIResponse(responseCode = "400", description = "A harness other than claude or kimi")
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(
      responseCode = "409",
      description =
          "TARGET_UNAVAILABLE: the target is not connected; SIGN_IN_RUNNING: a sign-in for that"
              + " harness has not settled, and the message names it")
  public Response startSignIn(@PathParam("id") String id, StartSignInRequest request) {
    Target target = targets.get(targetId(id));
    TargetSignIns.View started =
        signIns.start(target.id, target.name, request == null ? null : request.harness());
    return Response.accepted(TargetViews.view(started)).build();
  }

  @GET
  @Path("/{id}/sign-ins/{signInId}")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(operationId = "getTargetSignIn", summary = "One sign-in, while it runs and ~15 minutes after")
  @APIResponse(
      responseCode = "200",
      description = "The sign-in",
      content = @Content(schema = @Schema(implementation = TargetViews.SignInView.class)))
  @APIResponse(responseCode = "404", description = "No such target, or SIGN_IN_NOT_FOUND")
  public TargetViews.SignInView getSignIn(
      @PathParam("id") String id, @PathParam("signInId") String signInId) {
    Target target = targets.get(targetId(id));
    return TargetViews.view(signIns.get(target.id, signInId));
  }

  @POST
  @Path("/{id}/sign-ins/{signInId}/code")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(
      operationId = "submitTargetSignInCode",
      summary = "Hand an AWAITING_CODE sign-in the code the browser showed")
  @APIResponse(
      responseCode = "202",
      description = "Relayed to the runner: the sign-in, which moves once the CLI took it",
      content = @Content(schema = @Schema(implementation = TargetViews.SignInView.class)))
  @APIResponse(responseCode = "400", description = "A blank code")
  @APIResponse(responseCode = "404", description = "No such target, or SIGN_IN_NOT_FOUND")
  @APIResponse(
      responseCode = "409",
      description =
          "SIGN_IN_NOT_AWAITING_CODE: the sign-in is not AWAITING_CODE; TARGET_UNAVAILABLE: its"
              + " runner is gone")
  public Response submitSignInCode(
      @PathParam("id") String id,
      @PathParam("signInId") String signInId,
      SignInCodeRequest request) {
    Target target = targets.get(targetId(id));
    TargetSignIns.View view =
        signIns.code(target.id, target.name, signInId, request == null ? null : request.code());
    return Response.accepted(TargetViews.view(view)).build();
  }

  @DELETE
  @Path("/{id}/sign-ins/{signInId}")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(operationId = "cancelTargetSignIn", summary = "Stop a sign-in")
  @APIResponse(
      responseCode = "202",
      description = "The sign-in, CANCELLED; one that had settled, as it settled",
      content = @Content(schema = @Schema(implementation = TargetViews.SignInView.class)))
  @APIResponse(responseCode = "404", description = "No such target, or SIGN_IN_NOT_FOUND")
  public Response cancelSignIn(@PathParam("id") String id, @PathParam("signInId") String signInId) {
    Target target = targets.get(targetId(id));
    return Response.accepted(TargetViews.view(signIns.cancel(target.id, target.name, signInId)))
        .build();
  }

  @POST
  @Path("/{id}/register")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(REGISTRATION)
  @Operation(
      operationId = "registerTarget",
      summary = "Register a target's runner with its registration token; answers its client")
  @APIResponse(
      responseCode = "200",
      description = "The runner's own client and where to use it",
      content = @Content(schema = @Schema(implementation = TargetViews.RegisteredTarget.class)))
  @APIResponse(responseCode = "400", description = "Capabilities that are not a JSON object")
  @APIResponse(responseCode = "403", description = "The token is not this target's")
  @APIResponse(responseCode = "404", description = "No such target")
  @APIResponse(
      responseCode = "409",
      description =
          "ALREADY_REGISTERED: registered, and its token spent; rotate it to register again")
  @APIResponse(responseCode = "502", description = "qits-idp refused the runner's client")
  @APIResponse(responseCode = "503", description = "Commissioning is off, or RUNNER_PLANE_UNCONFIGURED")
  public TargetViews.RegisteredTarget register(
      @PathParam("id") String id, RegisterTargetRequest request) {
    machineAuth.require();
    UUID targetId = targetId(id);
    JsonNode capabilities = request == null ? null : request.capabilities();
    if (capabilities != null && !capabilities.isNull() && !capabilities.isObject()) {
      throw TargetRefusal.badRequest("A runner's capabilities are a JSON object");
    }
    String subject = MachineIdentity.claim(identity, "sub").orElse(null);
    Target target = targets.requireRegistrable(targetId, subject);
    requireCommissioning();
    String tokenUrl = addresses.tokenUrl();
    String socketUrl = addresses.socketUrl();
    TargetRunnerCommissioner.RunnerClient client;
    try {
      client = idp.runnerClient(targetId);
    } catch (TargetRunnerCommissioner.CommissionFailedException failed) {
      throw new TargetRefusal(
          502,
          TargetRefusal.IDP_REFUSED,
          "qits-idp did not commission the runner's client: " + failed.getMessage());
    }
    Targets.Registered registered;
    try {
      registered =
          targets.markRegistered(
              targetId,
              subject,
              client.clientId(),
              capabilities == null || capabilities.isNull() ? null : LeaseSpecs.text(capabilities));
    } catch (RuntimeException refused) {
      idp.decommissionClient(client.clientId());
      throw refused;
    }
    String previous = registered.previousClientId();
    if (previous != null) {
      LOG.infof(
          "Target %s (%s) registered again as %s; giving back its previous client %s",
          target.name, targetId, client.clientId(), previous);
      registry.reregistered(targetId, previous);
      if (!idp.decommissionClient(previous)) {
        LOG.warnf(
            "Target %s's replaced runner client %s is still live at qits-idp; the commission"
                + " reconcile reaps it",
            targetId, previous);
      }
    }
    if (target.registrationTokenId != null && !idp.deleteToken(target.registrationTokenId)) {
      LOG.warnf(
          "Target %s registered, and its spent registration token %s is still live at qits-idp;"
              + " the reconcile reaps it",
          targetId, target.registrationTokenId);
    }
    LOG.infof(
        "Target %s (%s) registered as %s; quarantined until its first health check",
        target.name, targetId, client.clientId());
    return new TargetViews.RegisteredTarget(
        client.clientId(), client.secret(), tokenUrl, addresses.audience(), socketUrl);
  }

  // --- internals --------------------------------------------------------------------------------

  /**
   * A patch's {@code maximums}: absent or null changes none; a member left out keeps its value, an
   * explicit null clears it, a whole number sets it. Members other than ci, workspace, desk and agent are
   * ignored, as for the reservations.
   */
  static Targets.Maximums maximums(JsonNode given) {
    if (given == null || given.isMissingNode() || given.isNull()) {
      return null;
    }
    if (!given.isObject()) {
      throw TargetRefusal.badRequest("A target's maximums are a JSON object, not " + given);
    }
    Map<SlotType, Integer> changes = new EnumMap<>(SlotType.class);
    for (SlotType type : SlotType.values()) {
      String member = type.key();
      JsonNode value = given.get(member);
      if (value == null) {
        continue;
      }
      if (value.isNull()) {
        changes.put(type, null);
      } else if (value.isInt()) {
        changes.put(type, value.intValue());
      } else {
        throw TargetRefusal.badRequest(
            "A maximum is a whole number, or null for none; " + member + " is " + value);
      }
    }
    return new Targets.Maximums(changes);
  }

  /**
   * A patch's {@code nodeMemoryReserve} (qits-2844): absent changes nothing, an explicit null clears
   * it back to the global, a docker size ({@link DockerSizes#parse}) or a whole number of bytes sets
   * it. Anything else is a 400.
   */
  static Targets.NodeMemoryReserve nodeMemoryReserve(JsonNode given) {
    if (given == null || given.isMissingNode()) {
      return null;
    }
    if (given.isNull()) {
      return Targets.NodeMemoryReserve.GLOBAL;
    }
    OptionalLong bytes = OptionalLong.empty();
    if (given.isTextual()) {
      bytes = DockerSizes.parse(given.textValue());
    } else if (given.isIntegralNumber() && given.canConvertToLong() && given.longValue() >= 0) {
      bytes = OptionalLong.of(given.longValue());
    }
    if (bytes.isEmpty()) {
      throw TargetRefusal.badRequest(
          "A node memory reserve is a docker size (plain bytes, or b/k/m/g in any case, such as"
              + " 10g), or null for the global reserve; not "
              + given);
    }
    return new Targets.NodeMemoryReserve(bytes.getAsLong());
  }

  /**
   * A patch's {@code releaseMemory} (qits-3371): absent changes nothing, an explicit null or 0 offers
   * none, a whole number of MB sets it. Anything else is a 400.
   */
  static Targets.ReleaseMemory releaseMemory(JsonNode given) {
    if (given == null || given.isMissingNode()) {
      return null;
    }
    if (given.isNull()) {
      return Targets.ReleaseMemory.NONE;
    }
    if (!given.isInt() || given.intValue() < 0) {
      throw TargetRefusal.badRequest(
          "A release memory is a whole number of MB, or null for none; not " + given);
    }
    return given.intValue() == 0
        ? Targets.ReleaseMemory.NONE
        : new Targets.ReleaseMemory(given.intValue());
  }

  /**
   * A patch's {@code slots} (qits-2940): absent changes nothing, an explicit null clears the
   * setting, a whole number sets it (0..1024, {@link Targets#requireSlotsSetting}). Anything else is
   * a 400.
   */
  static Targets.SlotsSetting slotsSetting(JsonNode given) {
    if (given == null || given.isMissingNode()) {
      return null;
    }
    if (given.isNull()) {
      return Targets.SlotsSetting.NONE;
    }
    if (!given.isInt()) {
      throw TargetRefusal.badRequest(
          "A slots setting is a whole number between 0 and "
              + Targets.SLOTS_MAX
              + ", or null for none; not "
              + given);
    }
    return new Targets.SlotsSetting(given.intValue());
  }

  /** The {@code slots} of an optional rotate body: absent, empty, {@code {}} or null is none. */
  static Integer rotateSlots(String body) {
    if (body == null || body.isBlank()) {
      return null;
    }
    JsonNode parsed = LeaseSpecs.parse(body);
    if (parsed == null || !(parsed.isObject() || parsed.isNull())) {
      throw TargetRefusal.badRequest("A rotation's body is a JSON object");
    }
    JsonNode slots = parsed.path("slots");
    if (slots.isMissingNode() || slots.isNull()) {
      return null;
    }
    if (!slots.isInt()) {
      throw TargetRefusal.badRequest("A slots total is a whole number, not " + slots);
    }
    return slots.intValue();
  }

  private TargetViews.TargetRegistrationDto registration(
      Target target, String token, Integer slots) {
    return new TargetViews.TargetRegistrationDto(
        views.view(target),
        token,
        installScript.line(
            target, token, slots == null ? TargetInstallScript.defaultSlots(target) : slots));
  }

  private TargetRunnerCommissioner.IssuedToken commissionRegistrationToken(UUID targetId) {
    TargetRunnerCommissioner.IssuedToken token;
    try {
      token = idp.registrationToken(targetId);
    } catch (TargetRunnerCommissioner.CommissionFailedException failed) {
      throw new TargetRefusal(
          502,
          TargetRefusal.IDP_REFUSED,
          "qits-idp did not commission the registration token: " + failed.getMessage());
    }
    try {
      TargetInstallScript.requireCarriable(token.token());
    } catch (IllegalArgumentException uncarriable) {
      idp.deleteToken(token.tokenId());
      throw new TargetRefusal(502, TargetRefusal.IDP_REFUSED, uncarriable.getMessage());
    }
    return token;
  }

  private static TargetRefusal unavailable(Target target, String what) {
    return TargetRefusal.conflict(
        TargetRefusal.TARGET_UNAVAILABLE,
        "Target " + target.name + " is not connected, so it cannot " + what + " now");
  }

  private String by() {
    return identity == null || identity.isAnonymous()
        ? "an administrator"
        : identity.getPrincipal().getName();
  }

  private void requireMachineAudience() {
    if (MachineIdentity.isMachine(identity)
        && !identity.hasRole(ADMIN)
        && !identity.hasRole(ADMIN_AGENT)
        && !identity.hasRole(DESK_ADMIN)) {
      machineAuth.require();
    }
  }

  private void requireCommissioning() {
    if (!idp.enabled()) {
      throw new TargetRefusal(
          503,
          TargetRefusal.COMMISSIONING_OFF,
          "This qits-system commissions no credentials (no idp client secret), so it cannot mint a"
              + " target runner's");
    }
  }

  static UUID targetId(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException | NullPointerException notAUuid) {
      throw TargetRefusal.notFound("No target " + id);
    }
  }
}
