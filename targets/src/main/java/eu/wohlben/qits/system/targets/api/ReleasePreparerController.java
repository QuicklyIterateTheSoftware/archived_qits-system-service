package eu.wohlben.qits.system.targets.api;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.system.targets.control.OwnerIdentity;
import eu.wohlben.qits.system.targets.control.ReleasePreparers;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.entity.SlotType;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code /system/api/release-preparer} (qits-3601): the spec of the standing release preparer on
 * every target that offers release memory ({@link ReleasePreparers}). The application that holds
 * RELEASE puts and removes it; its owner and an operator or agent read it.
 */
@Path("/release-preparer")
@Produces(MediaType.APPLICATION_JSON)
@RegisterForReflection(
    targets = {
      TargetViews.ReleasePreparerDto.class,
      ReleasePreparerController.PutPreparerRequest.class
    })
public class ReleasePreparerController {

  @Inject ReleasePreparers preparers;

  @Inject OwnerIdentity owners;

  @Inject SecurityIdentity identity;

  @Schema(name = "PutReleasePreparerRequest")
  public record PutPreparerRequest(
      @Schema(
              description =
                  "LeaseSpec{image, env, user, limits} as a RELEASE lease's; its memory limit is"
                      + " replaced by qits.system.targets.release.idle-memory (128m), and its owner"
                      + " grows it for each command with PUT /leases/{id}/memory (qits-3950)."
                      + " Without QITS_RELEASE_STEP the preparer is held open for commands",
              required = true)
          JsonNode spec) {}

  @PUT
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(LeaseController.SYSTEM)
  @Operation(
      operationId = "putReleasePreparer",
      summary =
          "Keep a standing release preparer with this spec on every target that offers release"
              + " memory; preparers of another spec are replaced")
  @APIResponse(
      responseCode = "200",
      description = "The spec and the preparers",
      content = @Content(schema = @Schema(implementation = TargetViews.ReleasePreparerDto.class)))
  @APIResponse(responseCode = "400", description = "A spec a RELEASE lease cannot have")
  @APIResponse(
      responseCode = "403",
      description = "NOT_A_TENANT, SLOT_TYPE_NOT_YOURS, or NOT_YOUR_LEASE: another owns them")
  public TargetViews.ReleasePreparerDto put(PutPreparerRequest request) {
    if (request == null || request.spec() == null) {
      throw TargetRefusal.badRequest("A release preparer needs a spec");
    }
    String owner = owners.requireTenantOf(identity, SlotType.RELEASE);
    return TargetViews.view(preparers.put(owner, request.spec()));
  }

  @GET
  @RolesAllowed({
    LeaseController.SYSTEM,
    LeaseController.ADMIN,
    LeaseController.ADMIN_AGENT,
    LeaseController.DESK_ADMIN,
    LeaseController.AGENT
  })
  @Operation(operationId = "getReleasePreparer", summary = "The release preparers' spec and leases")
  @APIResponse(
      responseCode = "200",
      description = "The spec (null fields when none was put) and the preparers",
      content = @Content(schema = @Schema(implementation = TargetViews.ReleasePreparerDto.class)))
  public TargetViews.ReleasePreparerDto get() {
    return TargetViews.view(preparers.get());
  }

  @DELETE
  @RolesAllowed(LeaseController.SYSTEM)
  @Operation(
      operationId = "deleteReleasePreparer",
      summary = "No release preparers any more: the spec is removed and every preparer ended")
  @APIResponse(
      responseCode = "200",
      description = "What is left: no spec, the preparers ENDING",
      content = @Content(schema = @Schema(implementation = TargetViews.ReleasePreparerDto.class)))
  @APIResponse(responseCode = "403", description = "NOT_A_TENANT, SLOT_TYPE_NOT_YOURS, or NOT_YOUR_LEASE")
  public TargetViews.ReleasePreparerDto delete() {
    String owner = owners.requireTenantOf(identity, SlotType.RELEASE);
    return TargetViews.view(preparers.delete(owner));
  }
}
