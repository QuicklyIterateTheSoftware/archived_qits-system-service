package eu.wohlben.qits.system.targets.api;

import eu.wohlben.qits.system.targets.control.OwnerIdentity;
import eu.wohlben.qits.system.targets.control.TargetAuditLog;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.WorkVolumes;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import eu.wohlben.qits.system.targets.entity.SlotType;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code /system/api/work-volumes}: the owner is done with a piece of work for good ({@code DELETE
 * /{workKey}}, its own volume), and an operator ({@code qits:admin}, {@code qits:admin-agent},
 * {@code qits:desk-admin}) reads every volume and purges any owner's ({@code GET}, {@code DELETE
 * /{ownerApp}/{workKey}}, qits-3212), each operator purge a {@code target_audit} row. A purge is
 * refused while a lease of that work is GRANTED, RUNNING, EXITED, FAILED or ENDING; a QUEUED one
 * waits for the purge to finish and is then placed afresh. A purge is the un-pin: there is no
 * re-pin door.
 *
 * <p>A RELEASE tenant holds its request's volume before any lease mounts it ({@code PUT
 * /{workKey}}, qits-3371): the volume is placed on a target that offers release memory, and every
 * lease of that work goes there. It ends with the owner's purge.
 */
@Path("/work-volumes")
@Produces(MediaType.APPLICATION_JSON)
@RegisterForReflection(targets = TargetViews.WorkVolumeDto.class)
public class WorkVolumeController {

  static final String ADMIN = "qits:admin";
  static final String ADMIN_AGENT = "qits:admin-agent";

  /** The delivery desk's administrator (epic qits-1621): an operator here like {@link #ADMIN_AGENT}. */
  static final String DESK_ADMIN = "qits:desk-admin";

  static final String SYSTEM = "qits:system";

  @Inject WorkVolumes volumes;

  @Inject OwnerIdentity owners;

  @Inject SecurityIdentity identity;

  @PUT
  @Path("/{workKey}")
  @RolesAllowed(SYSTEM)
  @Operation(
      operationId = "holdWorkVolume",
      summary =
          "Hold the caller's work volume with no lease (qits-3371): a RELEASE tenant's volume for a"
              + " release request, kept until the caller purges it. Placed on the available target"
              + " with the most free release memory; every lease of that work is pinned there. An"
              + " existing volume is answered as it is. With targetId (qits-3964) a new volume goes on"
              + " that target: the owner moves its work to a target with room. The target takes it"
              + " only while it takes one more request, the bound a new request is placed by"
              + " (qits-4022); with force as well, whatever its load: a person chose it")
  @APIResponse(
      responseCode = "201",
      description = "Held; the target's runner makes it with its next estate",
      content = @Content(schema = @Schema(implementation = TargetViews.WorkVolumeDto.class)))
  @APIResponse(
      responseCode = "200",
      description = "Already held",
      content = @Content(schema = @Schema(implementation = TargetViews.WorkVolumeDto.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "A malformed work key, or NOT_A_RELEASE_WORK_KEY: it does not start with rel- (qits-3408);"
              + " a targetId that is not a UUID")
  @APIResponse(responseCode = "403", description = "NOT_A_TENANT, or SLOT_TYPE_NOT_YOURS: not a RELEASE tenant")
  @APIResponse(
      responseCode = "409",
      description =
          "WORK_VOLUME_PURGING: the volume is being purged; WORK_VOLUME_LOST: it was lost with its"
              + " offline target (qits-3962), so purge it and hold it again; NO_RELEASE_TARGET: no"
              + " available target"
              + " offers release memory; RELEASE_TARGETS_BUSY: every release target holds as many"
              + " requests as it runs at once, so ask again later; RELEASE_TARGET_UNAVAILABLE: the"
              + " target named is unknown, not available, offers no release memory or still holds"
              + " the request's lost volume (qits-3964), or, without force, holds as many requests"
              + " as it builds at once (qits-4022)")
  public Response hold(
      @PathParam("workKey") String workKey,
      @Parameter(
              description =
                  "The target a new volume goes on (its UUID, qits-3964); none places it on the"
                      + " least loaded one")
          @QueryParam("targetId")
          String targetId,
      @Parameter(
              description =
                  "With targetId: hold it there even when the target holds as many requests as it"
                      + " builds at once (qits-4022), a move a person asked for by name")
          @QueryParam("force")
          boolean force) {
    String owner = owners.requireTenantOf(identity, SlotType.RELEASE);
    UUID target = null;
    if (targetId != null && !targetId.isBlank()) {
      try {
        target = UUID.fromString(targetId.strip());
      } catch (IllegalArgumentException notAUuid) {
        throw TargetRefusal.badRequest("targetId is a UUID");
      }
    }
    WorkVolumes.Commissioned held = volumes.commission(owner, workKey, target, force);
    return Response.status(held.created() ? Response.Status.CREATED : Response.Status.OK)
        .entity(view(held.volume()))
        .build();
  }

  @DELETE
  @Path("/{workKey}")
  @RolesAllowed(SYSTEM)
  @Operation(operationId = "purgeWorkVolume", summary = "Purge the caller's work volume on its target")
  @APIResponse(
      responseCode = "202",
      description =
          "Marked; the runner removes it with the next estate. A lost volume's row goes at once"
              + " (qits-3962): its work may be held again",
      content = @Content(schema = @Schema(implementation = TargetViews.WorkVolumeDto.class)))
  @APIResponse(responseCode = "403", description = "NOT_A_TENANT")
  @APIResponse(responseCode = "404", description = "The caller has no such work volume")
  @APIResponse(
      responseCode = "409",
      description =
          "WORK_VOLUME_IN_USE: a lease of that work is GRANTED, RUNNING, EXITED, FAILED or ENDING;"
              + " a QUEUED one does not hold it")
  public Response purge(@PathParam("workKey") String workKey) {
    String owner = owners.requireTenantOf(identity, null);
    if (workKey == null || workKey.isBlank()) {
      throw TargetRefusal.notFound("No work volume");
    }
    return Response.accepted(view(volumes.purge(owner, workKey))).build();
  }

  @GET
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(
      operationId = "listWorkVolumes",
      summary =
          "Every work volume, ordered by owner then work key; an operator's read (qits:admin,"
              + " qits:admin-agent, qits:desk-admin)")
  @APIResponse(responseCode = "200", description = "The work volumes the filter names")
  @APIResponse(responseCode = "400", description = "targetId is not a UUID")
  public List<TargetViews.WorkVolumeDto> list(
      @Parameter(description = "Only this owner's volumes (qits-workspaces, qits-projects, qits-agents)")
          @QueryParam("ownerApp")
          String ownerApp,
      @Parameter(description = "Only the volumes on this target (its UUID)") @QueryParam("targetId")
          String targetId) {
    UUID target = null;
    if (targetId != null && !targetId.isBlank()) {
      try {
        target = UUID.fromString(targetId);
      } catch (IllegalArgumentException notAUuid) {
        throw TargetRefusal.badRequest("targetId is a UUID");
      }
    }
    String owner = ownerApp == null || ownerApp.isBlank() ? null : ownerApp.strip();
    return volumes.list(owner, target).stream().map(WorkVolumeController::view).toList();
  }

  @DELETE
  @Path("/{ownerApp}/{workKey}")
  @RolesAllowed({ADMIN, ADMIN_AGENT, DESK_ADMIN})
  @Operation(
      operationId = "purgeWorkVolumeAsOperator",
      summary =
          "Purge any owner's work volume: the same mark and refusals as the owner's purge, and a"
              + " target_audit row (WORK_VOLUME_PURGE) for every call. An operator's door"
              + " (qits:admin, qits:admin-agent, qits:desk-admin); there is no re-pin, a purge is"
              + " the un-pin")
  @APIResponse(
      responseCode = "202",
      description =
          "Marked; the runner removes it with the next estate. A volume on an offline target stays"
              + " marked until its runner reports",
      content = @Content(schema = @Schema(implementation = TargetViews.WorkVolumeDto.class)))
  @APIResponse(responseCode = "404", description = "That owner has no such work volume")
  @APIResponse(
      responseCode = "409",
      description =
          "WORK_VOLUME_IN_USE: a lease of that work is GRANTED, RUNNING, EXITED, FAILED or ENDING;"
              + " a QUEUED one does not hold it")
  public Response purgeAsOperator(
      @PathParam("ownerApp") String ownerApp, @PathParam("workKey") String workKey) {
    WorkVolume marked =
        volumes.purgeByOperator(
            ownerApp, workKey, owners.clientId(identity), TargetAuditLog.roles(identity));
    return Response.accepted(view(marked)).build();
  }

  static TargetViews.WorkVolumeDto view(WorkVolume volume) {
    return new TargetViews.WorkVolumeDto(
        volume.ownerApp,
        volume.workKey,
        volume.targetId,
        volume.volumeName,
        volume.purgeRequestedAt,
        volume.lostAt,
        volume.lostDetail);
  }
}
