package eu.wohlben.qits.system.targets.api;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.OwnerIdentity;
import eu.wohlben.qits.system.targets.control.TargetAuditLog;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code /system/api/leases}: qits-ci, qits-workspaces, qits-projects, qits-agents and qits-release
 * ask for a slot of their type, roll its spec and end it. A RELEASE lease asks for MB of release
 * memory instead of a slot (qits-3371). The owner is the caller's application ({@link OwnerIdentity}),
 * never a body field. A {@code qits:system} caller reads its own leases; an administrator, the
 * delivery desk's administrator or an agent reads every lease. An operator ({@code qits:admin},
 * {@code qits:admin-agent}, {@code qits:desk-admin}) ends any lease, and every such end is a
 * {@code target_audit} row. An owner's {@code ?reason=} lands in the lease's detail; qits-ci's
 * {@code never-dialled-back} feeds its target's dial-back streak, and a quarantine that streak
 * begins is told to the runner here (qits-1809, {@link Leases#end(UUID, String, String)}). A
 * RUNNING lease is refreshed — its container recreated on a raised generation — by its owner or an
 * operator, audited like an operator's end (qits-2091).
 */
@Path("/leases")
@Produces(MediaType.APPLICATION_JSON)
@RegisterForReflection(
    targets = {
      TargetViews.LeaseDto.class,
      LeaseController.CreateLeaseRequest.class,
      LeaseController.RepositoryRequest.class,
      LeaseController.ReplaceSpecRequest.class,
      LeaseController.ResizeMemoryRequest.class
    })
public class LeaseController {

  static final String ADMIN = "qits:admin";
  static final String ADMIN_AGENT = "qits:admin-agent";

  /**
   * The delivery desk's administrator (epic qits-1621): an operator on {@link #end}, beside {@link
   * #ADMIN} and {@link #ADMIN_AGENT}, so a desk can clear a lease stuck in ENDING.
   */
  static final String DESK_ADMIN = "qits:desk-admin";
  static final String SYSTEM = "qits:system";
  static final String AGENT = "qits:agent";

  /** The longest {@code ?reason=} an end takes. */
  static final int REASON_MAX = 500;

  @Inject Leases leases;

  @Inject OwnerIdentity owners;

  @Inject SecurityIdentity identity;

  @Inject TargetRegistry registry;

  @Schema(name = "CreateLeaseRequest")
  public record CreateLeaseRequest(
      @Schema(description = "CI, WORKSPACE, DESK, AGENT, RELEASE or IMAGE_BUILD; must be the caller's", required = true)
          String slotType,
      @Schema(description = "The owner's own key for the work (a run id, a row id)", required = true)
          String ownerRef,
      UUID projectId,
      @Schema(
              description =
                  "ws-<rowId>, desk-<deskId>, agent-<agentId>, or rel-<request>: the work volume,"
                      + " kept between leases. Required on a RELEASE lease, and there it must start"
                      + " with rel- (qits-3408)")
          String workKey,
      @Schema(description = "Higher first; default 0") Integer priority,
      @Schema(
              description =
                  "LeaseSpec{image, env, user, limits, mountPolicy}. mountPolicy (qits-3510) is"
                      + " GIT_READ_ONLY or absent, and only a RELEASE request's own lease takes it:"
                      + " its git store, <workKey>/git, is mounted read-only at /workspace/git and"
                      + " /work/<workKey>/git. Only a runner that reports releaseIsolation is sent"
                      + " one; the lease waits QUEUED until its target's does. When the target its"
                      + " work volume or pin names is known already and its runner does not, the"
                      + " create answers 409 RELEASE_ISOLATION_UNSUPPORTED",
              required = true)
          JsonNode spec,
      @Schema(description = "Consider this target only") UUID pinTargetId,
      @Schema(description = "{container, volume} of a retired runner's work to take over")
          Map<String, String> adopt,
      @Schema(description = "Prefer any other target; this one only when no other can take the lease")
          UUID avoidTargetId,
      @Schema(
              description =
                  "The lease sends image builds to the target's shared builder (qits-2568);"
                      + " placement caps such leases per target at the builder gate's width plus"
                      + " one. Kept only on a CI lease; default false")
          Boolean builds,
      @Schema(
              description =
                  "The MB of release memory a RELEASE lease takes (qits-3371); required on one,"
                      + " refused on any other type. Its container's memory limit becomes this many"
                      + " MB. 0 is idle: it runs under the small"
                      + " qits.system.targets.release.idle-memory limit (128m) and holds that much"
                      + " of the target's release memory (qits-3950: a lease holds the larger of its"
                      + " MB and its limit); its owner grows it for each command. On an"
                      + " IMAGE_BUILD lease (qits-3886) it is what the build takes of the target's"
                      + " shared builder as well: absent or 0 is"
                      + " qits.system.targets.release.image-build-memory (4000), and the lease waits"
                      + " while the builder's image builds would exceed its memory")
          Integer releaseMemory,
      @Schema(
              description =
                  "The repository a RELEASE lease is for (qits-3545): {projectId, name}. Refused on"
                      + " any other type but IMAGE_BUILD, and unless projectId is the lease's own"
                      + " (403 REPOSITORY_NOT_IN_PROJECT). The runner then mounts that repository's"
                      + " objects from the node git mirror into the lease, read-only, at"
                      + " /qits-node-git/<projectId>/<name>.git/objects, when the mirror holds it."
                      + " On an IMAGE_BUILD lease (qits-3952) it builds from the git host: the"
                      + " spec env names QITS_IMAGE_BUILD_GIT_URL, QITS_IMAGE_BUILD_GIT_SHA and"
                      + " QITS_IMAGE_BUILD_GIT_TOKEN, imageBuild names no worktree or outputDir,"
                      + " and the work volume does not pin it: it goes to any release target with"
                      + " builder room and release memory")
          RepositoryRequest repository,
      @Schema(
              description =
                  "Structured build specification of an IMAGE_BUILD lease (qits-3379): {worktree,"
                      + " context, dockerfileDir, dockerfile, target, image, push, outputDir,"
                      + " buildArgs, tags, cacheFrom, cacheInline}. Required on IMAGE_BUILD, refused on every other type")
          JsonNode imageBuild) {}

  @Schema(name = "LeaseRepository")
  public record RepositoryRequest(
      @Schema(description = "The lease's own project", required = true) UUID projectId,
      @Schema(description = "The repository's name in that project", required = true) String name) {}

  @Schema(name = "ReplaceLeaseSpecRequest")
  public record ReplaceSpecRequest(@Schema(required = true) JsonNode spec) {}

  @Schema(name = "SetLeasePriorityRequest")
  public record SetPriorityRequest(
      @Schema(description = "The lease's priority from now on, higher first", required = true)
          Integer priority) {}

  @Schema(name = "ResizeLeaseMemoryRequest")
  public record ResizeMemoryRequest(
      @Schema(description = "The MB of release memory the lease takes from now on, 0 or more", required = true)
          Integer memoryMb) {}

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(SYSTEM)
  @Operation(operationId = "createLease", summary = "Ask for a slot of the caller's type; QUEUED until granted")
  @APIResponse(
      responseCode = "201",
      description = "The lease, QUEUED",
      content = @Content(schema = @Schema(implementation = TargetViews.LeaseDto.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "A malformed request, IMAGE_NOT_ALLOWED, NOT_A_RELEASE_WORK_KEY: a RELEASE lease's"
              + " work key does not start with rel-, or MOUNT_POLICY_NOT_ALLOWED: a mountPolicy on"
              + " a lease that is not a RELEASE request's")
  @APIResponse(
      responseCode = "403",
      description =
          "NOT_A_TENANT, SLOT_TYPE_NOT_YOURS, or REPOSITORY_NOT_IN_PROJECT: the repository is not"
              + " of the lease's own project")
  @APIResponse(
      responseCode = "409",
      description =
          "LEASE_EXISTS: a live lease for this ownerRef; WORK_VOLUME_LOST: the work's volume was"
              + " lost with its offline target (qits-3962), so purge it and hold it again first;"
              + " RELEASE_TARGET_UNAVAILABLE: a RELEASE lease of a request that counts on no target"
              + " now (it waited at a gate) while the target of its volume holds as many requests as"
              + " it builds at once (qits-4037), so move it, or purge the volume and hold it again")
  public Response create(CreateLeaseRequest request) {
    if (request == null) {
      throw TargetRefusal.badRequest("A lease needs a slotType, an ownerRef and a spec");
    }
    SlotType type = SlotType.parse(request.slotType());
    if (type == null) {
      throw TargetRefusal.badRequest(
          "A lease's slotType is CI, WORKSPACE, DESK, AGENT, RELEASE or IMAGE_BUILD");
    }
    String owner = owners.requireTenantOf(identity, type);
    Lease lease =
        leases.create(
            owner,
            new Leases.NewLease(
                type,
                request.ownerRef(),
                request.projectId(),
                request.workKey(),
                request.priority() == null ? 0 : request.priority(),
                request.spec(),
                request.pinTargetId(),
                request.adopt(),
                request.avoidTargetId(),
                Boolean.TRUE.equals(request.builds()),
                request.releaseMemory(),
                request.repository() == null
                    ? null
                    : new Leases.Repository(
                        request.repository().projectId(), request.repository().name()),
                request.imageBuild()));
    return Response.status(Response.Status.CREATED).entity(TargetViews.view(lease)).build();
  }

  @GET
  @RolesAllowed({SYSTEM, ADMIN, ADMIN_AGENT, DESK_ADMIN, AGENT})
  @Operation(
      operationId = "listLeases",
      summary = "Leases, oldest first; a service sees its own",
      description =
          "Every state but ENDED unless state=ENDED is asked for (qits-3035); an ENDED lease is"
              + " collected once its retention has passed")
  @APIResponse(responseCode = "200", description = "The leases the filter names")
  @APIResponse(responseCode = "400", description = "An unknown state or slotType")
  public List<TargetViews.LeaseDto> list(
      @QueryParam("state") String state,
      @QueryParam("slotType") String slotType,
      @QueryParam("targetId") String targetId) {
    LeaseState wantedState = state == null || state.isBlank() ? null : LeaseState.parse(state);
    if (state != null && !state.isBlank() && wantedState == null) {
      throw TargetRefusal.badRequest("No lease state " + state);
    }
    SlotType wantedType = slotType == null || slotType.isBlank() ? null : SlotType.parse(slotType);
    if (slotType != null && !slotType.isBlank() && wantedType == null) {
      throw TargetRefusal.badRequest("No slot type " + slotType);
    }
    UUID target = null;
    if (targetId != null && !targetId.isBlank()) {
      try {
        target = UUID.fromString(targetId);
      } catch (IllegalArgumentException notAUuid) {
        throw TargetRefusal.badRequest("targetId is a UUID");
      }
    }
    String owner = readsAll() ? null : ownOrNobody();
    return leases.list(new Leases.Filter(wantedState, wantedType, target, owner)).stream()
        .map(TargetViews::view)
        .toList();
  }

  @GET
  @Path("/{id}")
  @RolesAllowed({SYSTEM, ADMIN, ADMIN_AGENT, DESK_ADMIN, AGENT})
  @Operation(operationId = "getLease", summary = "One lease")
  @APIResponse(responseCode = "200", description = "The lease")
  @APIResponse(responseCode = "404", description = "No such lease, or not the caller's")
  public TargetViews.LeaseDto get(@PathParam("id") String id) {
    Lease lease = leases.get(leaseId(id));
    if (!readsAll() && !lease.ownerApp.equals(ownOrNobody())) {
      throw TargetRefusal.notFound("No lease " + id);
    }
    return TargetViews.view(lease);
  }

  @PUT
  @Path("/{id}/spec")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(SYSTEM)
  @Operation(operationId = "replaceLeaseSpec", summary = "Roll a lease: the runner recreates its container")
  @APIResponse(responseCode = "200", description = "The lease with its new spec and specHash")
  @APIResponse(
      responseCode = "400",
      description = "A malformed spec, IMAGE_NOT_ALLOWED, or MOUNT_POLICY_NOT_ALLOWED")
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE")
  @APIResponse(responseCode = "404", description = "No such lease")
  @APIResponse(
      responseCode = "409",
      description =
          "LEASE_ENDING: it is ending or ended; LEASE_IS_PREPARER; RELEASE_ISOLATION_UNSUPPORTED:"
              + " a mountPolicy on a lease whose target's runner does not report releaseIsolation")
  public TargetViews.LeaseDto replaceSpec(@PathParam("id") String id, ReplaceSpecRequest request) {
    return TargetViews.view(
        leases.replaceSpec(leaseId(id), owners.application(identity), request == null ? null : request.spec()));
  }

  @PUT
  @Path("/{id}/memory")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(SYSTEM)
  @Operation(
      operationId = "resizeLeaseMemory",
      summary =
          "Resize a RELEASE lease's memory in place, a request container's or a preparer's"
              + " (qits-3601, qits-3950): a smaller size at once; a larger"
              + " one when its target's release memory has room, in the queue with the QUEUED"
              + " RELEASE leases, oldest first, while the lease keeps RUNNING with what it holds."
              + " The runner applies the new limit to the running container; it is never"
              + " recreated for it")
  @APIResponse(
      responseCode = "200",
      description =
          "The lease: releaseMemory is what it holds now, releaseMemoryRequested a growth that"
              + " waits, memoryLimitBytes what the runner last applied",
      content = @Content(schema = @Schema(implementation = TargetViews.LeaseDto.class)))
  @APIResponse(responseCode = "400", description = "memoryMb is missing or negative")
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE")
  @APIResponse(responseCode = "404", description = "No such lease")
  @APIResponse(
      responseCode = "409",
      description =
          "NOT_A_RELEASE_LEASE; RELEASE_MEMORY_NEVER_FITS: a growth larger than its"
              + " target's whole release memory, which never runs there; LEASE_NOT_RUNNING: the"
              + " lease is past running")
  public TargetViews.LeaseDto resizeMemory(@PathParam("id") String id, ResizeMemoryRequest request) {
    return TargetViews.view(
        leases.resize(
            leaseId(id), owners.application(identity), request == null ? null : request.memoryMb()));
  }

  @PUT
  @Path("/{id}/priority")
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(SYSTEM)
  @Operation(
      operationId = "setLeasePriority",
      summary =
          "Re-rank a live release lease, and with it every live lease of its release request"
              + " (its rel- work key), as the request's priority changes (qits-3950). Queued work"
              + " and waiting growths move at once; nothing that runs is stopped, and no lease is"
              + " made")
  @APIResponse(
      responseCode = "200",
      description = "The lease, at its new priority",
      content = @Content(schema = @Schema(implementation = TargetViews.LeaseDto.class)))
  @APIResponse(responseCode = "400", description = "priority is missing")
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE")
  @APIResponse(responseCode = "404", description = "No such lease, or it is past running: nothing to re-rank")
  @APIResponse(responseCode = "409", description = "NOT_A_RELEASE_LEASE")
  public TargetViews.LeaseDto setPriority(@PathParam("id") String id, SetPriorityRequest request) {
    return TargetViews.view(
        leases.reprioritize(
            leaseId(id), owners.application(identity), request == null ? null : request.priority()));
  }

  @POST
  @Path("/{id}/refresh")
  @RolesAllowed({SYSTEM, ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(
      operationId = "refreshLease",
      summary =
          "Refresh a RUNNING lease: its generation is raised by one and the runner recreates its"
              + " container, keeping its work volume, so it picks up what the runner decides only"
              + " at create (its resolvers). Its owner refreshes its own; an operator (qits:admin,"
              + " qits:admin-agent, qits:desk-admin) any lease, audited")
  @APIResponse(
      responseCode = "200",
      description = "The lease with its new generation",
      content = @Content(schema = @Schema(implementation = TargetViews.LeaseDto.class)))
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE: a qits:system caller's refresh of another's lease")
  @APIResponse(responseCode = "404", description = "No such lease")
  @APIResponse(responseCode = "409", description = "LEASE_NOT_RUNNING: the lease is not RUNNING")
  public TargetViews.LeaseDto refresh(@PathParam("id") String id) {
    if (!operates()) {
      return TargetViews.view(leases.refresh(leaseId(id), owners.application(identity)));
    }
    UUID leaseId;
    try {
      leaseId = UUID.fromString(id);
    } catch (IllegalArgumentException | NullPointerException notAUuid) {
      leaseId = null;
    }
    Leases.Operator operator =
        new Leases.Operator(owners.clientId(identity), TargetAuditLog.roles(identity));
    return TargetViews.view(leases.refreshByOperator(leaseId, id, operator));
  }

  @DELETE
  @Path("/{id}")
  @RolesAllowed({SYSTEM, ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(
      operationId = "endLease",
      summary =
          "End a lease: ENDING, then ENDED once the runner reports it gone; a QUEUED, EXITED or"
              + " FAILED one at once, and so one on a target with no runner connected. An operator"
              + " (qits:admin, qits:admin-agent, qits:desk-admin) ends any lease, and an ENDING one"
              + " at once")
  @APIResponse(responseCode = "200", description = "The lease, ENDING or ENDED")
  @APIResponse(responseCode = "400", description = "A reason longer than " + REASON_MAX + " characters")
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE: a qits:system caller's end of another's lease")
  @APIResponse(responseCode = "404", description = "No such lease")
  public TargetViews.LeaseDto end(
      @PathParam("id") String id,
      @Parameter(
              description =
                  "Why; it lands in the lease's detail, and an operator's in the audit too. An"
                      + " owner's never-dialled-back on a RUNNING CI lease, or on an EXITED one"
                      + " that ran, counts toward its target's dial-back quarantine (qits-1809,"
                      + " qits-2382)")
          @QueryParam("reason")
          String reason) {
    if (reason != null && reason.length() > REASON_MAX) {
      throw TargetRefusal.badRequest("A reason is at most " + REASON_MAX + " characters");
    }
    if (!operates()) {
      Leases.OwnerEnd ended = leases.end(leaseId(id), owners.application(identity), reason);
      Targets.Quarantine quarantine = ended.quarantine();
      if (quarantine != null
          && quarantine.target() != null
          && (quarantine.began() || quarantine.reasonChanged())) {
        registry.quarantined(
            quarantine.target().id,
            quarantine.target().quarantineReason,
            quarantine.target().quarantinedAt);
      }
      return TargetViews.view(ended.lease());
    }
    UUID leaseId;
    try {
      leaseId = UUID.fromString(id);
    } catch (IllegalArgumentException | NullPointerException notAUuid) {
      leaseId = null;
    }
    Leases.Operator operator =
        new Leases.Operator(owners.clientId(identity), TargetAuditLog.roles(identity));
    return TargetViews.view(leases.endByOperator(leaseId, id, operator, reason));
  }

  /**
   * Whether the caller ends leases as an operator. Decided by role, and an operator role wins: a
   * caller holding one and {@code qits:system} as well is an operator.
   */
  private boolean operates() {
    return identity.hasRole(ADMIN) || identity.hasRole(ADMIN_AGENT) || identity.hasRole(DESK_ADMIN);
  }

  private boolean readsAll() {
    return identity.hasRole(ADMIN)
        || identity.hasRole(ADMIN_AGENT)
        || identity.hasRole(DESK_ADMIN)
        || identity.hasRole(AGENT);
  }

  /** The caller's application, or a name no lease has. */
  private String ownOrNobody() {
    String own = owners.application(identity);
    return own == null ? "" : own;
  }

  static UUID leaseId(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException | NullPointerException notAUuid) {
      throw TargetRefusal.notFound("No lease " + id);
    }
  }
}
