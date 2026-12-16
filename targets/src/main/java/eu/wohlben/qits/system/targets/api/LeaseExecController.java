package eu.wohlben.qits.system.targets.api;

import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.OwnerIdentity;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.runner.LeaseCommands;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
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
 * {@code /system/api/leases/{id}/execs} (qits-3601): commands in a RUNNING RELEASE lease. qits-release
 * runs a request's steps one after another in one container, and the work every request shares in
 * its targets' preparers ({@link LeaseCommands}). Its owner starts and cancels them; its owner and
 * an operator read them. Another application's lease reads as no lease at all.
 */
@Path("/leases/{id}/execs")
@Produces(MediaType.APPLICATION_JSON)
@RegisterForReflection(
    targets = {
      TargetViews.ExecDto.class,
      TargetViews.ExecLogPageDto.class,
      LeaseExecController.StartExecRequest.class
    })
public class LeaseExecController {

  @Inject LeaseCommands commands;

  @Inject Leases leases;

  @Inject OwnerIdentity owners;

  @Inject SecurityIdentity identity;

  @Schema(name = "StartExecRequest")
  public record StartExecRequest(
      @Schema(description = "The command, as an argv; not with script") List<String> argv,
      @Schema(
              description =
                  "The command, as a shell script: run by bash where the image has it, else sh;"
                      + " not with argv")
          String script,
      @Schema(
              description =
                  "The environment of this command alone. Never stored, logged or shown: reads"
                      + " answer its keys. A secret variable's value is redacted from the log")
          Map<String, String> env,
      @Schema(
              description =
                  "Where it runs; default /work/<workKey>, the same directory in a request's lease"
                      + " and in a preparer (a request's lease sees it at /workspace too); /tmp in"
                      + " a preparer for no request")
          String workdir,
      @Schema(
              description =
                  "In a preparer: the request it works for, rel-<request>; it runs in"
                      + " /work/<workKey> by default, one at a time for each request. Absent: a"
                      + " command for no request, in /tmp. In a request's lease: absent or that"
                      + " lease's own")
          String workKey,
      @Schema(
              description =
                  "The caller's key for this start, 1 to 128 of [A-Za-z0-9._-], unique in the"
                      + " lease. A start with a key a command holds already starts nothing and"
                      + " answers that command (200), whatever it asks; one that never reached its"
                      + " runner (FAILED, no startedAt) gives the key up. Absent: always a new"
                      + " command")
          String key,
      @Schema(
              description =
                  "qits-3510: the variables the runner names secret (QITS_TOKEN and the like) reach"
                      + " the command as files, never in its environment: each is written to"
                      + " /dev/shm/qits-exec.<execId>/<KEY> (0400) and the command gets <KEY>_FILE"
                      + " naming it. Only a runner that reports releaseIsolation is sent one."
                      + " Absent or false: every variable in the environment")
          Boolean secretFiles) {}

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed(LeaseController.SYSTEM)
  @Operation(
      operationId = "startLeaseExec",
      summary = "Start a command in a RUNNING RELEASE lease; it runs on in the background")
  @APIResponse(
      responseCode = "201",
      description = "The command, RUNNING",
      content = @Content(schema = @Schema(implementation = TargetViews.ExecDto.class)))
  @APIResponse(
      responseCode = "200",
      description = "The command a start with the same key made already, in its current state",
      content = @Content(schema = @Schema(implementation = TargetViews.ExecDto.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "Neither or both of argv and script, a bad environment key or value, a relative workdir,"
              + " a workKey that is not rel-…, or a key that is not a short token")
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE")
  @APIResponse(responseCode = "404", description = "No such lease")
  @APIResponse(
      responseCode = "409",
      description =
          "NOT_A_RELEASE_LEASE; LEASE_NOT_RUNNING; EXEC_LIMIT: 4 run already (a preparer:"
              + " release.preparer-concurrency); EXEC_BUSY: in a"
              + " preparer, one for the same request runs; EXEC_REFUSED: the runner refused it;"
              + " TARGET_UNAVAILABLE: the runner is not connected; RELEASE_ISOLATION_UNSUPPORTED:"
              + " secretFiles, and the lease's runner does not report releaseIsolation")
  @APIResponse(responseCode = "502", description = "DOCKER_FAILED: the runner could not start it")
  @APIResponse(
      responseCode = "504",
      description = "DOCKER_TIMEOUT: the runner did not answer; the command may run, read the list")
  public Response start(@PathParam("id") String id, StartExecRequest request) {
    if (request == null) {
      throw TargetRefusal.badRequest("A command is an argv or a script");
    }
    var started =
        commands.start(
            LeaseController.leaseId(id),
            owners.application(identity),
            new LeaseCommands.Start(
                request.argv(),
                request.script(),
                request.env(),
                request.workdir(),
                request.workKey(),
                request.key(),
                Boolean.TRUE.equals(request.secretFiles())));
    return Response.status(started.existing() ? Response.Status.OK : Response.Status.CREATED)
        .entity(TargetViews.view(started.exec()))
        .build();
  }

  @GET
  @RolesAllowed({
    LeaseController.SYSTEM,
    LeaseController.ADMIN,
    LeaseController.ADMIN_AGENT,
    LeaseController.DESK_ADMIN
  })
  @Operation(
      operationId = "listLeaseExecs",
      summary =
          "The lease's commands, oldest first, their states read from the runner; with `key`, only"
              + " the command started with that key")
  @APIResponse(
      responseCode = "200",
      description = "The commands: with `key`, the one that holds it, or none")
  @APIResponse(responseCode = "400", description = "A key that is not a short token")
  @APIResponse(responseCode = "404", description = "No such lease, or not the caller's")
  public List<TargetViews.ExecDto> list(
      @PathParam("id") String id,
      @Parameter(
              description =
                  "A start's key (qits-3545): answers only the command that holds it, at most one."
                      + " A preparer runs thousands of commands, and a caller that looks for one"
                      + " must not read them all")
          @QueryParam("key")
          String key) {
    UUID leaseId = readable(id);
    return commands.list(leaseId, key).stream().map(TargetViews::view).toList();
  }

  @GET
  @Path("/{execId}")
  @RolesAllowed({
    LeaseController.SYSTEM,
    LeaseController.ADMIN,
    LeaseController.ADMIN_AGENT,
    LeaseController.DESK_ADMIN
  })
  @Operation(operationId = "getLeaseExec", summary = "One command, its state read from the runner")
  @APIResponse(
      responseCode = "200",
      description = "The command",
      content = @Content(schema = @Schema(implementation = TargetViews.ExecDto.class)))
  @APIResponse(responseCode = "404", description = "NO_SUCH_EXEC, or no such lease of the caller's")
  public TargetViews.ExecDto get(@PathParam("id") String id, @PathParam("execId") String execId) {
    return TargetViews.view(commands.get(readable(id), execId(execId)));
  }

  @POST
  @Path("/{execId}/cancel")
  @RolesAllowed(LeaseController.SYSTEM)
  @Operation(
      operationId = "cancelLeaseExec",
      summary =
          "Cancel a command: TERM to its process group, KILL 10 s later. One that ended is"
              + " answered as it is")
  @APIResponse(
      responseCode = "200",
      description = "The command",
      content = @Content(schema = @Schema(implementation = TargetViews.ExecDto.class)))
  @APIResponse(responseCode = "403", description = "NOT_YOUR_LEASE")
  @APIResponse(responseCode = "404", description = "NO_SUCH_EXEC, or no such lease")
  @APIResponse(responseCode = "409", description = "TARGET_UNAVAILABLE")
  @APIResponse(responseCode = "502", description = "DOCKER_FAILED")
  @APIResponse(responseCode = "504", description = "DOCKER_TIMEOUT")
  public TargetViews.ExecDto cancel(
      @PathParam("id") String id, @PathParam("execId") String execId) {
    return TargetViews.view(
        commands.cancel(LeaseController.leaseId(id), owners.application(identity), execId(execId)));
  }

  @GET
  @Path("/{execId}/log-page")
  @RolesAllowed({
    LeaseController.SYSTEM,
    LeaseController.ADMIN,
    LeaseController.ADMIN_AGENT,
    LeaseController.DESK_ADMIN
  })
  @Operation(
      operationId = "leaseExecLogPage",
      summary =
          "One page of a command's log from byte `cursor`: at most 256 KiB, secrets redacted."
              + " Read while the lease runs")
  @APIResponse(
      responseCode = "200",
      description = "The page",
      content = @Content(schema = @Schema(implementation = TargetViews.ExecLogPageDto.class)))
  @APIResponse(responseCode = "400", description = "cursor is not a byte offset")
  @APIResponse(
      responseCode = "404",
      description =
          "NO_SUCH_EXEC: no such command in the lease, or no such lease of the caller's. Never for"
              + " a command the lease ran, ended or not")
  @APIResponse(
      responseCode = "409",
      description =
          "LEASE_NOT_RUNNING: the log went with the container; EXEC_LOG_WITHHELD: started with a"
              + " secret its runner no longer holds (it restarted), so it cannot be redacted;"
              + " EXEC_LOG_GONE: its runner holds no log for it, its container was recreated;"
              + " TARGET_UNAVAILABLE: the runner is not connected, or does not hold the lease"
              + " running now")
  @APIResponse(responseCode = "502", description = "DOCKER_FAILED")
  @APIResponse(responseCode = "504", description = "DOCKER_TIMEOUT")
  public TargetViews.ExecLogPageDto page(
      @PathParam("id") String id,
      @PathParam("execId") String execId,
      @Parameter(description = "The `cursor` of the page before; absent reads from the start")
          @QueryParam("cursor")
          String cursor) {
    long from;
    try {
      from = cursor == null || cursor.isBlank() ? 0 : Long.parseLong(cursor.strip());
    } catch (NumberFormatException notANumber) {
      throw TargetRefusal.badRequest("A cursor is a byte offset, 0 or more");
    }
    UUID exec = execId(execId);
    LeaseCommands.Page page = commands.page(readable(id), exec, from);
    return new TargetViews.ExecLogPageDto(exec, page.text(), page.cursor(), page.more());
  }

  /** The lease's id when the caller reads it: its owner or an operator; else a 404. */
  private UUID readable(String id) {
    UUID leaseId = LeaseController.leaseId(id);
    Lease lease = leases.find(leaseId);
    boolean operator =
        identity.hasRole(LeaseController.ADMIN)
            || identity.hasRole(LeaseController.ADMIN_AGENT)
            || identity.hasRole(LeaseController.DESK_ADMIN);
    String own = owners.application(identity);
    if (lease == null || !(operator || (own != null && own.equals(lease.ownerApp)))) {
      throw TargetRefusal.notFound(TargetRefusal.NO_SUCH_LEASE, "No lease " + id);
    }
    return leaseId;
  }

  private static UUID execId(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException | NullPointerException notAUuid) {
      throw TargetRefusal.notFound(TargetRefusal.NO_SUCH_EXEC, "No command " + id);
    }
  }
}
