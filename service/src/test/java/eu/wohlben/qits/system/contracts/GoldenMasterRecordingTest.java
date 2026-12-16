package eu.wohlben.qits.system.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import eu.wohlben.qits.eventstream.contracts.PublishedEvents;
import eu.wohlben.qits.system.targets.ContractBearers;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>Records qits-system's provider golden masters</b> — {@code golden-masters/} at the repository
 * root, the source of the published golden-master packages consumers write their pacts against.
 *
 * <p>For each (state, operation) pair in {@link #INTERACTIONS} it runs the state ({@link
 * ProviderStates}), asks the service and renders {@code
 * golden-masters/<state-slug>/<operationId>.json}; then it renders {@code golden-masters/index.json}
 * in the format qits-projects-service set (format version 1).
 *
 * <p><b>The swarm reads are not frozen</b>: the fake docker prints the same captures every run. <b>The
 * targets doors are</b> (qits-1481): ids and instants by shape ({@link Freezer}), seeded with the
 * states' fixed ids so a path's {@code {targetId}} is the body's; the pinned runner version
 * wherever it appears, in every state ({@link #PINNED_RUNNER}). A door that takes a body records it
 * as the index's {@code body}, a door whose answer depends on the caller's bearer records {@code Authorization: {authorization}} as its {@code
 * headers}, and its path keeps its {@code {param}}s — the shape qits-ci set, and the one
 * qits-runner-toolkit's register rows read. An answer with no body (a 204) is recorded as JSON
 * {@code null}, a text answer ({@code install.sh}) as one JSON string.
 *
 * <p><b>Terminals are recorded</b> (qits-1936) from states that first end every live session, so
 * a list holds only the state's own; a terminal's random id and its {@code createdAt} are frozen by
 * shape like a target's.
 *
 * <p>It <b>compares by default</b> and fails with a unified diff per differing file — including a
 * committed {@code .json} no interaction produces any more. {@code -Dgolden.update=true} (or {@code
 * QITS_GOLDEN_UPDATE=true}) rewrites instead, and deletes such stale files; see {@link
 * GoldenFiles}.
 *
 * <p><b>Each operation's entry names the events its request published</b> (qits-3410): {@code
 * "publishes"}, the sorted distinct {@code QitsEvent.name()}s {@link PublishedEvents} saw between
 * the state being set up and the response being read, so nothing the state does counts. Written
 * only where the list is not empty; {@code "publishesRecorded": true} at the top says the index
 * carries the key at all. {@code TargetEvents} hands every event to a publisher thread of its own,
 * so the window opens and closes on {@link TargetEventQueues#settle}. The suite's {@code
 * RecordingEventBus} hands every event on to the shipped {@code publish}, and the bus, dark in
 * {@code %test}, tells its observers before the enabled check. {@link #OFF_REQUEST_THREAD} are
 * never named.
 */
@QuarkusTest
class GoldenMasterRecordingTest {

  static final int FORMAT_VERSION = 1;

  /** The application name, as every provider's index names itself. */
  static final String PROVIDER = "qits-system";

  /**
   * One recorded interaction. {@code path} may carry {@code {param}}s of its state and an optional
   * {@code ?query}, which the index records apart as {@code query} — the shape the consumers'
   * pacts build a request from; {@code body} likewise carries {@code {param}}s; {@code headers} are
   * recorded unexpanded and sent expanded. The request sent is {@code path} expanded whole,
   * query included.
   */
  record Interaction(
      String state,
      String operationId,
      String method,
      String path,
      int status,
      String body,
      Map<String, String> headers) {}

  private static final String STATE = ProviderStates.A_SINGLE_NODE_SWARM;
  private static final String API = "/system/api";
  private static final String CONTAINER =
      API + "/nodes/local/containers/" + ProviderStates.CONTAINER_ID;
  /** Who a recorded call without a bearer stands for: a signed-in operator. */
  private static final String OPERATOR = "an-operator";

  private static final Map<String, String> BEARER = Map.of("Authorization", "{authorization}");

  /**
   * The pinned runner version — the protocol jar's, which the fake runner's {@code hello} says and
   * an install line names — is frozen as a unique token in every targets state, never opted into
   * per state (qits-2977). qits-maintenance moves the pin in a routine bump; a state that recorded
   * it literally (qits-2844's {@code patchTarget} on {@code a connected target}) went stale with
   * every bump and failed the release request's gate on a line no response change moved. Frozen,
   * it reads {@code frozen-token-N} and its path is in the index's {@code frozen.strings}, so a
   * consumer type-matches it. A token the answer never shows takes no number ({@link Freezer}).
   */
  static final Set<String> PINNED_RUNNER = Set.of(SystemRunnerBinary.VERSION);

  private static final String TARGET = API + "/targets/{targetId}";
  private static final String RUNNER = API + "/targets/{runnerId}";
  private static final String LEASE = API + "/leases/{leaseId}";
  private static final String SIGN_IN = TARGET + "/sign-ins/{signInId}";
  private static final String DOCKER = TARGET + "/docker";
  private static final String TERMINAL = API + "/terminals/{terminalId}";

  /**
   * Every row's operationId is its door's {@code @Operation} — the swarm, node and overview reads
   * took the names this table had given them (qits-1936). Renaming one is a contract change.
   */

  private static List<Interaction> interactions() {
    List<Interaction> all = new java.util.ArrayList<>(BASE);
    all.addAll(
        tenant(
            ProviderStates.A_QUEUED_WORKSPACE_LEASE,
            ProviderStates.A_RUNNING_WORKSPACE_LEASE,
            ProviderStates.AN_UNUSED_WORKSPACE_WORK_VOLUME,
            "WORKSPACE",
            "18",
            "ws-18",
            ProviderStates.WORKSPACE_IMAGE));
    all.addAll(
        tenant(
            ProviderStates.A_QUEUED_DESK_LEASE,
            ProviderStates.A_RUNNING_DESK_LEASE,
            ProviderStates.AN_UNUSED_DESK_WORK_VOLUME,
            "DESK",
            "00000000-0000-4000-8000-000000000004",
            "desk-00000000-0000-4000-8000-000000000004",
            ProviderStates.DESK_IMAGE));
    // qits-agents' AGENT leases (qits-2519) and, since qits-3212, its unused work volume's purge.
    all.addAll(
        tenant(
            ProviderStates.A_QUEUED_AGENT_LEASE,
            ProviderStates.A_RUNNING_AGENT_LEASE,
            ProviderStates.AN_UNUSED_AGENT_WORK_VOLUME,
            "AGENT",
            "00000000-0000-4000-8000-000000000004",
            "agent-00000000-0000-4000-8000-000000000004",
            ProviderStates.AGENT_IMAGE));
    // qits-release's RELEASE leases (qits-3371): MB of release memory, and a volume held with no
    // lease for a release request's whole life, then purged.
    all.addAll(
        tenant(
            ProviderStates.A_QUEUED_RELEASE_LEASE,
            ProviderStates.A_RUNNING_RELEASE_LEASE,
            ProviderStates.A_HELD_RELEASE_WORK_VOLUME,
            "RELEASE",
            "rr-1-checkout",
            "rel-rr-1",
            ProviderStates.RELEASE_IMAGE,
            ",\"releaseMemory\":0"));
    all.add(
        call(
            ProviderStates.A_TARGET_OFFERING_RELEASE_MEMORY,
            "holdWorkVolume",
            "PUT",
            API + "/work-volumes/{workKey}",
            201,
            null,
            BEARER));
    all.add(
        call(
            ProviderStates.A_HELD_RELEASE_WORK_VOLUME,
            "holdWorkVolume",
            "PUT",
            API + "/work-volumes/{workKey}",
            200,
            null,
            BEARER));
    // An exited step (qits-3408): its exit code and OOM kill on the lease and on its end, and its
    // log read by its owner, page by page.
    all.add(call(ProviderStates.AN_EXITED_RELEASE_LEASE, "getLease", "GET", LEASE, 200, null, BEARER));
    all.add(
        call(ProviderStates.AN_EXITED_RELEASE_LEASE, "endLease", "DELETE", LEASE, 200, null, BEARER));
    all.add(
        call(
            ProviderStates.AN_EXITED_RELEASE_LEASE,
            "leaseLogPage",
            "GET",
            LEASE + "/log-page",
            200,
            null,
            BEARER));
    all.add(
        call(
            ProviderStates.A_RUNNING_RELEASE_LEASE,
            "getTargetCapacity",
            "GET",
            API + "/targets/capacity?slotType=RELEASE",
            200,
            null,
            BEARER));
    // qits-3601: commands in a running RELEASE lease, its memory resized in place, and the standing
    // release preparer.
    String command = ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND;
    String exec = LEASE + "/execs/{execId}";
    // A start with a key: a new command in a lease without it, and in the lease whose command holds
    // it, that command (200), nothing started.
    String keyedStart =
        "{\"script\":\"mvn -B verify\",\"env\":{\"MAVEN_OPTS\":\"-Xmx2g\"},"
            + "\"key\":\"" + ProviderStates.EXEC_KEY + "\"}";
    all.add(
        call(
            ProviderStates.A_RUNNING_RELEASE_LEASE,
            "startLeaseExec",
            "POST",
            LEASE + "/execs",
            201,
            keyedStart,
            BEARER));
    all.add(call(command, "startLeaseExec", "POST", LEASE + "/execs", 200, keyedStart, BEARER));
    all.add(call(command, "listLeaseExecs", "GET", LEASE + "/execs", 200, null, BEARER));
    // qits-3545: by its key, the one command that holds it, and not the lease's others.
    all.add(
        call(
            ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE,
            "listLeaseExecs",
            "GET",
            LEASE + "/execs?key=" + ProviderStates.EXEC_KEY,
            200,
            null,
            BEARER));
    all.add(call(command, "getLeaseExec", "GET", exec, 200, null, BEARER));
    all.add(call(command, "cancelLeaseExec", "POST", exec + "/cancel", 200, null, BEARER));
    all.add(call(command, "leaseExecLogPage", "GET", exec + "/log-page?cursor=0", 200, null, BEARER));
    all.add(
        call(
            ProviderStates.A_RUNNING_RELEASE_LEASE,
            "resizeLeaseMemory",
            "PUT",
            LEASE + "/memory",
            200,
            "{\"memoryMb\":0}",
            BEARER));
    all.add(
        call(
            ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND,
            "resizeLeaseMemory",
            "PUT",
            LEASE + "/memory",
            200,
            "{\"memoryMb\":9000}",
            BEARER));
    // qits-3510: a release request's lease with a read-only git store, read; a command in it whose
    // secrets reach it as files; and another lease of the request asking for the same policy, on
    // the target its work volume is held on, whose runner reports releaseIsolation.
    String isolated = ProviderStates.A_RUNNING_RELEASE_LEASE_WITH_A_READ_ONLY_GIT_STORE;
    all.add(call(isolated, "getLease", "GET", LEASE, 200, null, BEARER));
    all.add(
        call(
            isolated,
            "startLeaseExec",
            "POST",
            LEASE + "/execs",
            201,
            "{\"script\":\"./gradlew build\",\"env\":{\"QITS_TOKEN\":\"qits_tok_step\"},"
                + "\"secretFiles\":true}",
            BEARER));
    all.add(
        call(
            isolated,
            "createLease",
            "POST",
            API + "/leases",
            201,
            "{\"slotType\":\"RELEASE\",\"ownerRef\":\"rr-1-test\",\"workKey\":\"rel-rr-1\","
                + "\"releaseMemory\":0,\"priority\":0,\"spec\":{\"image\":\""
                + ProviderStates.RELEASE_IMAGE
                + "\",\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"},\"user\":\"1000\","
                + "\"mountPolicy\":\"GIT_READ_ONLY\"}}",
            BEARER));
    String preparer = ProviderStates.A_STANDING_RELEASE_PREPARER;
    all.add(
        call(
            preparer,
            "putReleasePreparer",
            "PUT",
            API + "/release-preparer",
            200,
            "{\"spec\":" + ProviderStates.PREPARER_SPEC + "}",
            BEARER));
    all.add(call(preparer, "getReleasePreparer", "GET", API + "/release-preparer", 200, null, BEARER));
    all.add(
        call(preparer, "deleteReleasePreparer", "DELETE", API + "/release-preparer", 200, null, BEARER));
    // qits-3532: a target's release memory as the landing app and the CLI show and set it, as the
    // operator: offered, part of it leased, one lease waiting; set, cleared and refused. The set
    // stays below what the waiting lease needs, so no allocation pass grants it after the answer.
    String leased = ProviderStates.A_TARGET_WITH_A_RELEASE_LEASE;
    all.add(call(leased, "listTargets", "GET", API + "/targets", 200, null, Map.of()));
    all.add(call(leased, "getTarget", "GET", TARGET, 200, null, Map.of()));
    all.add(
        call(leased, "listLeases", "GET", API + "/leases?targetId={targetId}", 200, null, Map.of()));
    all.add(
        call(
            leased,
            "getTargetCapacity",
            "GET",
            API + "/targets/capacity?slotType=RELEASE",
            200,
            null,
            Map.of()));
    all.add(
        call(leased, "patchTarget", "PATCH", TARGET, 200, "{\"releaseMemory\":9000}", Map.of()));
    // qits-3963: every node's live use, online state and leases, as the landing app's nodes panel
    // and `qits targets usage` read it.
    all.add(
        call(
            ProviderStates.A_TARGET_REPORTING_ITS_USAGE,
            "getTargetsUsage",
            "GET",
            API + "/targets/usage",
            200,
            null,
            Map.of()));
    all.add(
        call(
            ProviderStates.A_TARGET_OFFERING_RELEASE_MEMORY,
            "patchTarget",
            "PATCH",
            TARGET,
            200,
            "{\"releaseMemory\":null}",
            Map.of()));
    all.add(
        call(
            ProviderStates.A_TARGET_WITH_LITTLE_MEMORY,
            "patchTarget",
            "PATCH",
            TARGET,
            400,
            "{\"releaseMemory\":8000}",
            Map.of()));
    return List.copyOf(all);
  }

  /**
   * One tenant's lease doors over its three states, every call with its bearer: a create (beside
   * the queued lease, for another ownerRef), the reads, a roll and an end of the queued and of the
   * running lease, the running lease's refresh, and the purge of the unused work volume when the
   * tenant records one ({@code unused} null records none).
   */
  private static List<Interaction> tenant(
      String queued,
      String running,
      String unused,
      String type,
      String newRef,
      String newWorkKey,
      String image) {
    return tenant(queued, running, unused, type, newRef, newWorkKey, image, "");
  }

  /** {@link #tenant} with {@code extra} members in the create's body, such as a RELEASE lease's MB. */
  private static List<Interaction> tenant(
      String queued,
      String running,
      String unused,
      String type,
      String newRef,
      String newWorkKey,
      String image,
      String extra) {
    String spec =
        "{\"image\":\""
            + image
            + "\",\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"},\"user\":\"1000\","
            + "\"limits\":{\"memory\":\"8g\"}}";
    List<Interaction> rows = new java.util.ArrayList<>();
    rows.add(
        call(
            queued,
            "createLease",
            "POST",
            API + "/leases",
            201,
            "{\"slotType\":\""
                + type
                + "\",\"ownerRef\":\""
                + newRef
                + "\",\"workKey\":\""
                + newWorkKey
                + "\",\"priority\":0,\"spec\":"
                + spec
                + extra
                + "}",
            BEARER));
    for (String state : List.of(queued, running)) {
      rows.add(call(state, "getLease", "GET", LEASE, 200, null, BEARER));
      rows.add(call(state, "listLeases", "GET", API + "/leases", 200, null, BEARER));
      rows.add(
          call(state, "replaceLeaseSpec", "PUT", LEASE + "/spec", 200, "{\"spec\":" + spec + "}", BEARER));
      rows.add(call(state, "endLease", "DELETE", LEASE, 200, null, BEARER));
    }
    // A running lease's refresh (qits-2091): its generation raised, its container recreated.
    rows.add(call(running, "refreshLease", "POST", LEASE + "/refresh", 200, null, BEARER));
    if (unused != null) {
      rows.add(
          call(unused, "purgeWorkVolume", "DELETE", API + "/work-volumes/{workKey}", 202, null, BEARER));
    }
    return rows;
  }

  private static final List<Interaction> BASE =
      List.of(
          get("getOverview", API + "/overview"),
          get("listSwarmNodes", API + "/swarm/nodes"),
          call(
              ProviderStates.A_SWARM_LISTING_NO_NODES,
              "listSwarmNodes",
              "GET",
              API + "/swarm/nodes",
              200,
              null,
              Map.of()),
          get("getSwarmNode", API + "/swarm/nodes/" + ProviderStates.NODE_ID),
          get("listSwarmNodeTasks", API + "/swarm/nodes/" + ProviderStates.NODE_ID + "/tasks"),
          call(
              ProviderStates.A_SWARM_NODE_RUNNING_NO_TASKS,
              "getSwarmNode",
              "GET",
              API + "/swarm/nodes/{nodeId}",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_SWARM_NODE_RUNNING_NO_TASKS,
              "listSwarmNodeTasks",
              "GET",
              API + "/swarm/nodes/{nodeId}/tasks",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.NO_SUCH_SWARM_NODE,
              "getSwarmNode",
              "GET",
              API + "/swarm/nodes/{nodeId}",
              404,
              null,
              Map.of()),
          call(
              ProviderStates.NO_SUCH_SWARM_NODE,
              "listSwarmNodeTasks",
              "GET",
              API + "/swarm/nodes/{nodeId}/tasks",
              404,
              null,
              Map.of()),
          get("listSwarmServices", API + "/swarm/services"),
          call(
              ProviderStates.A_SWARM_RUNNING_NO_SERVICES,
              "listSwarmServices",
              "GET",
              API + "/swarm/services",
              200,
              null,
              Map.of()),
          get("getSwarmService", API + "/swarm/services/" + ProviderStates.SERVICE_ID),
          call(
              ProviderStates.A_SWARM_SERVICE_WITH_NO_TASKS,
              "getSwarmService",
              "GET",
              API + "/swarm/services/{serviceId}",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.NO_SUCH_SWARM_SERVICE,
              "getSwarmService",
              "GET",
              API + "/swarm/services/{serviceId}",
              404,
              null,
              Map.of()),
          get("listSwarmConfigs", API + "/swarm/configs"),
          call(
              ProviderStates.A_SWARM_HOLDING_NO_CONFIGS,
              "listSwarmConfigs",
              "GET",
              API + "/swarm/configs",
              200,
              null,
              Map.of()),
          get("getSwarmConfig", API + "/swarm/configs/" + ProviderStates.CONFIG_ID),
          call(
              ProviderStates.A_SWARM_CONFIG_HOLDING_NO_DATA,
              "getSwarmConfig",
              "GET",
              API + "/swarm/configs/{configId}",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_SWARM_CONFIG_HOLDING_BINARY_DATA,
              "getSwarmConfig",
              "GET",
              API + "/swarm/configs/{configId}",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.NO_SUCH_SWARM_CONFIG,
              "getSwarmConfig",
              "GET",
              API + "/swarm/configs/{configId}",
              404,
              null,
              Map.of()),
          get("listSwarmSecrets", API + "/swarm/secrets"),
          call(
              ProviderStates.A_SWARM_HOLDING_NO_SECRETS,
              "listSwarmSecrets",
              "GET",
              API + "/swarm/secrets",
              200,
              null,
              Map.of()),
          get("listNodeContainers", API + "/nodes/local/containers?all=true"),
          call(
              ProviderStates.A_NODE_RUNNING_NO_CONTAINERS,
              "listNodeContainers",
              "GET",
              API + "/nodes/local/containers?all=true",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_REMOTE_SWARM_NODE,
              "listNodeContainers",
              "GET",
              API + "/nodes/no-such-node/containers?all=true",
              409,
              null,
              Map.of()),
          get("getNodeContainer", CONTAINER),
          get("getContainerLogs", CONTAINER + "/logs?tail=200"),
          get("listNodeImages", API + "/nodes/local/images"),
          call(
              ProviderStates.A_SWARM_NODE_HOLDING_NO_IMAGES,
              "listNodeImages",
              "GET",
              API + "/nodes/local/images",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_REMOTE_SWARM_NODE,
              "listNodeImages",
              "GET",
              API + "/nodes/no-such-node/images",
              409,
              null,
              Map.of()),
          get("listNodeVolumes", API + "/nodes/local/volumes"),
          call(
              ProviderStates.A_NODE_HOLDING_NO_VOLUMES,
              "listNodeVolumes",
              "GET",
              API + "/nodes/local/volumes",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_REMOTE_SWARM_NODE,
              "listNodeVolumes",
              "GET",
              API + "/nodes/no-such-node/volumes",
              409,
              null,
              Map.of()),
          get("listNodeNetworks", API + "/nodes/local/networks"),
          call(
              ProviderStates.A_NODE_LISTING_NO_NETWORKS,
              "listNodeNetworks",
              "GET",
              API + "/nodes/local/networks",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_REMOTE_SWARM_NODE,
              "listNodeNetworks",
              "GET",
              API + "/nodes/no-such-node/networks",
              409,
              null,
              Map.of()),
          // --- the targets doors (qits-1481) ---
          call(
              ProviderStates.NO_TARGET,
              "createTarget",
              "POST",
              API + "/targets",
              201,
              "{\"name\":\"lab\",\"description\":\"the lab box\","
                  + "\"reservations\":{\"ci\":2,\"workspace\":2,\"desk\":1}}",
              Map.of()),
          call(
              ProviderStates.NO_TARGET,
              "getTargetInstallScript",
              "GET",
              API + "/targets/install.sh",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.NO_TARGET,
              "createLease",
              "POST",
              API + "/leases",
              201,
              "{\"slotType\":\"CI\",\"ownerRef\":\"run-1\",\"priority\":0,\"spec\":{\"image\":\""
                  + ProviderStates.CI_IMAGE
                  + "\",\"env\":{\"QITS_TOKEN\":\"qits_tok_run\"},\"user\":\"1001\","
                  + "\"limits\":{\"memory\":\"4g\",\"pidsLimit\":4096}}}",
              BEARER),
          call(ProviderStates.NO_TARGET, "listTargets", "GET", API + "/targets", 200, null, Map.of()),
          call(ProviderStates.A_DECLARED_TARGET, "listTargets", "GET", API + "/targets", 200, null, Map.of()),
          call(
              ProviderStates.A_QUARANTINED_TARGET, "listTargets", "GET", API + "/targets", 200, null, Map.of()),
          call(
              ProviderStates.A_CONNECTED_TARGET_WITH_LEASES,
              "listTargets",
              "GET",
              API + "/targets",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_CONNECTED_TARGET_WITH_LEASES,
              "listLeases",
              "GET",
              API + "/leases?targetId={targetId}",
              200,
              null,
              Map.of()),
          // qits-2573: what the targets can still grant, qits-projects' delivery-desk slots.
          call(
              ProviderStates.A_CONNECTED_TARGET_WITH_LEASES,
              "getTargetCapacity",
              "GET",
              API + "/targets/capacity?slotType=WORKSPACE",
              200,
              null,
              Map.of()),
          call(ProviderStates.A_DECLARED_TARGET, "getTarget", "GET", TARGET, 200, null, Map.of()),
          call(
              ProviderStates.A_DECLARED_TARGET,
              "getTargetHealth",
              "GET",
              TARGET + "/health",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_DECLARED_TARGET,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"description\":\"the lab box, rebuilt\",\"reservations\":{\"desk\":0}}",
              Map.of()),
          // qits-2939: where the node memory reserve comes from, set and cleared.
          call(
              ProviderStates.A_CONNECTED_TARGET,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"nodeMemoryReserve\":\"9g\"}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE,
              "listTargets",
              "GET",
              API + "/targets",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"nodeMemoryReserve\":null}",
              Map.of()),
          // qits-2940: the slots total sized by the memory, an operator's setting set and cleared,
          // and the recalculation door.
          call(ProviderStates.A_TARGET_SIZED_BY_ITS_MEMORY, "getTarget", "GET", TARGET, 200, null, Map.of()),
          call(
              ProviderStates.A_TARGET_SIZED_BY_ITS_MEMORY,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"slots\":2}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_SIZED_BY_ITS_MEMORY,
              "recalculateTargetSlots",
              "POST",
              TARGET + "/slots/recalculate",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_TARGET_WITH_A_SLOTS_SETTING,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"slots\":null}",
              Map.of()),
          // qits-3003: the node mirror option turned on and off.
          call(
              ProviderStates.A_TARGET_WITHOUT_A_NODE_MIRROR,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"gitMirror\":true}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_A_NODE_MIRROR,
              "getTarget",
              "GET",
              TARGET,
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_A_NODE_MIRROR,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"gitMirror\":false}",
              Map.of()),
          // qits-3004: the artifacts option turned on and off, beside git's.
          call(
              ProviderStates.A_TARGET_WITHOUT_AN_ARTIFACTS_MIRROR,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"artifactsMirror\":true}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR,
              "getTarget",
              "GET",
              TARGET,
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"artifactsMirror\":false}",
              Map.of()),
          // qits-3005: the images option turned on and off, beside the others.
          call(
              ProviderStates.A_TARGET_WITHOUT_AN_IMAGE_MIRROR,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"imageMirror\":true}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_AN_IMAGE_MIRROR,
              "getTarget",
              "GET",
              TARGET,
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_AN_IMAGE_MIRROR,
              "patchTarget",
              "PATCH",
              TARGET,
              200,
              "{\"imageMirror\":false}",
              Map.of()),
          // qits-3021: a node mirror reset, asked with the option on and with it off, and refused
          // for an option there is no reset of (qits-3004: artifacts is one now, qits-3005 images).
          call(
              ProviderStates.A_TARGET_KEEPING_A_NODE_MIRROR,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              202,
              "{\"mirror\":\"git\"}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_WITHOUT_A_NODE_MIRROR,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              202,
              "{\"mirror\":\"git\"}",
              Map.of()),
          call(
              ProviderStates.A_DECLARED_TARGET,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              400,
              "{\"mirror\":\"image\"}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              202,
              "{\"mirror\":\"artifacts\"}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_WITHOUT_AN_ARTIFACTS_MIRROR,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              202,
              "{\"mirror\":\"artifacts\"}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_KEEPING_AN_IMAGE_MIRROR,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              202,
              "{\"mirror\":\"images\"}",
              Map.of()),
          call(
              ProviderStates.A_TARGET_WITHOUT_AN_IMAGE_MIRROR,
              "resetTargetNodeMirror",
              "POST",
              TARGET + "/node-mirror/reset",
              202,
              "{\"mirror\":\"images\"}",
              Map.of()),
          call(
              ProviderStates.A_DECLARED_TARGET,
              "greenlightTarget",
              "POST",
              TARGET + "/greenlight",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_QUARANTINED_TARGET,
              "greenlightTarget",
              "POST",
              TARGET + "/greenlight",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_DECLARED_TARGET,
              "requestTargetHealthCheck",
              "POST",
              TARGET + "/healthcheck",
              409,
              null,
              Map.of()),
          call(
              ProviderStates.A_DECLARED_TARGET,
              "requestTargetLoginCheck",
              "POST",
              TARGET + "/login-check",
              409,
              null,
              Map.of()),
          call(ProviderStates.A_DECLARED_TARGET, "deleteTarget", "DELETE", TARGET, 204, null, Map.of()),
          // --- the registration check (qits-2022) ---
          call(
              ProviderStates.A_TARGET_WITH_A_LIVE_REGISTRATION_SUBJECT,
              "checkTargetRegistration",
              "POST",
              TARGET + "/registration-check",
              200,
              "{\"subject\":\"{subject}\"}",
              BEARER),
          // --- the sign-in doors (qits-1593) ---
          call(
              ProviderStates.A_CONNECTED_TARGET,
              "startTargetSignIn",
              "POST",
              TARGET + "/sign-ins",
              202,
              "{\"harness\":\"claude\"}",
              Map.of()),
          call(
              ProviderStates.A_CONNECTED_TARGET,
              "requestTargetHealthCheck",
              "POST",
              TARGET + "/healthcheck",
              202,
              null,
              Map.of()),
          call(
              ProviderStates.A_CONNECTED_TARGET,
              "requestTargetLoginCheck",
              "POST",
              TARGET + "/login-check",
              202,
              null,
              Map.of()),
          call(
              ProviderStates.A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE,
              "getTargetSignIn",
              "GET",
              SIGN_IN,
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE,
              "submitTargetSignInCode",
              "POST",
              SIGN_IN + "/code",
              202,
              "{\"code\":\"contract-code#contract\"}",
              Map.of()),
          call(
              ProviderStates.A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE,
              "cancelTargetSignIn",
              "DELETE",
              SIGN_IN,
              202,
              null,
              Map.of()),
          call(
              ProviderStates.AN_UNREGISTERED_RUNNER,
              "registerTarget",
              "POST",
              RUNNER + "/register",
              200,
              "{\"capabilities\":{\"docker\":true,\"arch\":\"amd64\",\"os\":\"linux\",\"labels\":{}}}",
              BEARER),
          call(
              ProviderStates.AN_UNREGISTERED_RUNNER,
              "rotateTargetRegistrationToken",
              "POST",
              RUNNER + "/registration-token",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.A_REGISTERED_RUNNER,
              "registerTarget",
              "POST",
              RUNNER + "/register",
              409,
              "{\"capabilities\":{\"docker\":true,\"arch\":\"amd64\",\"os\":\"linux\",\"labels\":{}}}",
              BEARER),
          call(
              ProviderStates.A_REGISTERED_RUNNER,
              "rotateTargetRegistrationToken",
              "POST",
              RUNNER + "/registration-token",
              200,
              "{\"slots\":2}",
              Map.of()),
          call(
              ProviderStates.A_ROTATED_RUNNER,
              "registerTarget",
              "POST",
              RUNNER + "/register",
              200,
              "{\"capabilities\":{\"docker\":true,\"arch\":\"amd64\",\"os\":\"linux\",\"labels\":{}}}",
              BEARER),
          call(ProviderStates.A_QUEUED_LEASE, "listLeases", "GET", API + "/leases", 200, null, BEARER),
          call(ProviderStates.A_QUEUED_LEASE, "getLease", "GET", LEASE, 200, null, BEARER),
          call(
              ProviderStates.A_QUEUED_LEASE,
              "replaceLeaseSpec",
              "PUT",
              LEASE + "/spec",
              200,
              "{\"spec\":{\"image\":\""
                  + ProviderStates.CI_IMAGE
                  + "\",\"env\":{\"QITS_TOKEN\":\"qits_tok_run\"},\"user\":\"1001\","
                  + "\"limits\":{\"memory\":\"8g\"}}}",
              BEARER),
          call(ProviderStates.A_QUEUED_LEASE, "endLease", "DELETE", LEASE, 200, null, BEARER),
          // qits-ci ends the RUNNING lease of a run whose daemon never dialled back (qits-1809).
          call(
              ProviderStates.A_RUNNING_CI_LEASE,
              "endLease",
              "DELETE",
              LEASE + "?reason=never-dialled-back",
              200,
              null,
              BEARER),
          call(
              ProviderStates.AN_UNUSED_WORK_VOLUME,
              "purgeWorkVolume",
              "DELETE",
              API + "/work-volumes/{workKey}",
              202,
              null,
              BEARER),
          // --- the work volumes, as the operator (qits-3212): every one, and any owner's purge ---
          call(
              ProviderStates.AN_UNUSED_AGENT_WORK_VOLUME,
              "listWorkVolumes",
              "GET",
              API + "/work-volumes",
              200,
              null,
              Map.of()),
          call(
              ProviderStates.AN_UNUSED_AGENT_WORK_VOLUME,
              "purgeWorkVolumeAsOperator",
              "DELETE",
              API + "/work-volumes/{ownerApp}/{workKey}",
              202,
              null,
              Map.of()),
          // --- the docker doors and a lease's log (qits-1936), as the operator ---
          lease("leaseLogs", "GET", LEASE + "/logs", null),
          lease("targetAudit", "GET", DOCKER + "/audit", null),
          lease("listTargetContainers", "GET", DOCKER + "/containers", null),
          lease("inspectTargetContainer", "GET", DOCKER + "/containers/{containerName}", null),
          lease("targetContainerLogs", "GET", DOCKER + "/containers/{containerName}/logs", null),
          lease(
              "execInTargetContainer",
              "POST",
              DOCKER + "/containers/{containerName}/exec",
              "{\"argv\":[\"ls\"]}"),
          lease("stopTargetContainer", "POST", DOCKER + "/containers/{containerName}/stop", null),
          lease("removeTargetContainer", "DELETE", DOCKER + "/containers/{containerName}", null),
          lease("listTargetVolumes", "GET", DOCKER + "/volumes", null),
          lease("inspectTargetVolume", "GET", DOCKER + "/volumes/{volumeName}", null),
          lease("targetDiskUsage", "GET", DOCKER + "/disk-usage", null),
          lease("targetVolumeSizes", "GET", DOCKER + "/volume-sizes", null),
          // --- the warm images (qits-1955), as the operator ---
          call(
              ProviderStates.A_RELEASED_SLOT_IMAGE,
              "listWarmImages",
              "GET",
              API + "/targets/warm-images",
              200,
              null,
              Map.of()),
          // --- the terminals (qits-1936) ---
          call(
              ProviderStates.NO_TERMINAL,
              "openTerminal",
              "POST",
              API + "/terminals",
              201,
              "{\"kind\":\"EXEC\",\"container\":\""
                  + ProviderStates.CONTAINER_ID
                  + "\",\"shell\":\"sh\"}",
              Map.of()),
          call(
              ProviderStates.AN_OPEN_EXEC_TERMINAL,
              "listTerminals",
              "GET",
              API + "/terminals",
              200,
              null,
              Map.of()),
          // A stopped container cannot be exec'd into (qits-2356): the open answers 409.
          call(
              ProviderStates.A_STOPPED_CONTAINER,
              "openTerminal",
              "POST",
              API + "/terminals",
              409,
              "{\"kind\":\"EXEC\",\"container\":\""
                  + ProviderStates.STOPPED_CONTAINER_ID
                  + "\",\"shell\":\"sh\"}",
              Map.of()),
          // A terminal nobody opened (qits-2356): the literal id the open terminal freezes to.
          call(
              ProviderStates.NO_TERMINAL,
              "getTerminal",
              "GET",
              API + "/terminals/" + ProviderStates.UNKNOWN_TERMINAL_ID,
              404,
              null,
              Map.of()),
          call(ProviderStates.AN_OPEN_EXEC_TERMINAL, "getTerminal", "GET", TERMINAL, 200, null, Map.of()),
          call(
              ProviderStates.AN_OPEN_EXEC_TERMINAL,
              "closeTerminal",
              "DELETE",
              TERMINAL,
              204,
              null,
              Map.of()));

  static final List<Interaction> INTERACTIONS = interactions();

  private static Interaction get(String operationId, String path) {
    return new Interaction(STATE, operationId, "GET", path, 200, null, Map.of());
  }

  /** A 200 in {@link ProviderStates#A_CONNECTED_TARGET_WITH_A_LEASE_CONTAINER}, as the operator. */
  private static Interaction lease(String operationId, String method, String path, String body) {
    return call(
        ProviderStates.A_CONNECTED_TARGET_WITH_A_LEASE_CONTAINER,
        operationId,
        method,
        path,
        200,
        body,
        Map.of());
  }

  private static Interaction call(
      String state,
      String operationId,
      String method,
      String path,
      int status,
      String body,
      Map<String, String> headers) {
    return new Interaction(state, operationId, method, path, status, body, headers);
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  @Inject ContractBearers bearers;

  /** The bus's test observer: which events one recorded request published (qits-3410). */
  @Inject PublishedEvents published;

  /**
   * The events no {@code publishes} names, because what announces them runs on a target socket's
   * thread, whenever a runner's frame gets there, not on any request's. {@code
   * TargetConnectionChanged} is said when a session comes, goes or is handed over ({@code
   * TargetRegistry}); a state's fake runner connects as the state is set up, and its hello or
   * close landed inside the window of a later read ({@code getLease}, {@code listLeases}) on some
   * runs and not on others. A delete or re-registration of a connected target says it on the
   * request's thread too, but no recorded call does either. {@code TargetLoginChanged} ({@code
   * LoginState}), {@code TargetOomKilled} ({@code Inventory}) and {@code TargetUsageChanged}
   * ({@code NodeUsage}) are only ever said for a runner's frame.
   *
   * <p>Not excluded, and the same on every run with {@link TargetEventQueues#settle} closing the
   * window: {@code TargetLeaseChanged} and {@code TargetDeleted}, said on the request's thread, and
   * the lease changes of the allocation pass a request asks for ({@code replaceLeaseSpec} of a
   * queued lease); {@code TargetExecChanged}, said on the request's thread by {@code
   * cancelLeaseExec} and otherwise only for a runner's {@code ExecExited}, which the suite's fake
   * runner never sends.
   */
  static final Set<String> OFF_REQUEST_THREAD =
      Set.of(
          "TargetConnectionChanged", "TargetLoginChanged", "TargetOomKilled", "TargetUsageChanged");

  @TestHTTPResource("/")
  URL base;

  private ProviderStates states;

  @AfterEach
  void disarm() {
    if (states != null) {
      states.close();
    }
    bearers.reset();
  }

  /** One interaction as recorded: the frozen answer, the frozen params, the freezer's paths. */
  record Recorded(
      JsonNode body, Map<String, String> params, Freezer freezer, List<String> publishes) {}

  @Test
  void goldenMastersMatchTheProvider() throws Exception {
    states = new ProviderStates(bearers, URI.create(base.toString()));
    Path dir = GoldenFiles.repositoryRoot().resolve("golden-masters");
    boolean update = GoldenFiles.updating();
    List<String> failures = new ArrayList<>();
    Set<String> written = new TreeSet<>();

    Map<String, ObjectNode> indexStates = new TreeMap<>();
    Map<String, Map<String, ObjectNode>> indexOperations = new TreeMap<>();

    for (Interaction interaction : INTERACTIONS) {
      ProviderStates.Setup setup = states.setUp(interaction.state());
      Recorded recorded = record(interaction, setup);
      String slug = ProviderStates.slug(interaction.state());
      String file = slug + "/" + interaction.operationId() + ".json";

      ObjectNode frozenParams = JsonNodeFactory.instance.objectNode();
      new TreeMap<>(recorded.params()).forEach(frozenParams::put);
      ObjectNode state = indexStates.get(slug);
      if (state == null) {
        state = JsonNodeFactory.instance.objectNode();
        state.put("name", interaction.state());
        state.put("slug", slug);
        state.set("params", frozenParams);
        state.set("dependsOn", JsonNodeFactory.instance.arrayNode());
        indexStates.put(slug, state);
      } else if (!state.get("params").equals(frozenParams)) {
        failures.add("State '" + interaction.state() + "' gave different params per operation");
      }

      ObjectNode operation = JsonNodeFactory.instance.objectNode();
      operation.put("operationId", interaction.operationId());
      operation.put("method", interaction.method());
      // The path is the route alone and the query its own object, as the consumers' pacts send it.
      int queryAt = interaction.path().indexOf('?');
      operation.put(
          "path", queryAt < 0 ? interaction.path() : interaction.path().substring(0, queryAt));
      if (queryAt >= 0) {
        operation.set("query", query(interaction.path().substring(queryAt + 1)));
      }
      if (!interaction.headers().isEmpty()) {
        ObjectNode headers = operation.putObject("headers");
        new TreeMap<>(interaction.headers()).forEach(headers::put);
      }
      if (interaction.body() != null) {
        operation.set("body", JSON.readTree(interaction.body()));
      }
      operation.put("status", interaction.status());
      operation.put("file", file);
      ObjectNode frozen = operation.putObject("frozen");
      frozen.set("ids", strings(recorded.freezer().idPaths()));
      frozen.set("instants", strings(recorded.freezer().instantPaths()));
      frozen.set("strings", strings(recorded.freezer().stringPaths()));
      frozen.putNull("listFilteredTo");
      putPublishes(operation, recorded.publishes());
      if (indexOperations
              .computeIfAbsent(slug, k -> new TreeMap<>())
              .put(interaction.operationId(), operation)
          != null) {
        failures.add("Duplicate interaction " + file);
      }

      written.add(file);
      check(dir.resolve(file), GoldenJson.render(recorded.body()), update, failures);
    }

    ObjectNode index = JsonNodeFactory.instance.objectNode();
    index.put("formatVersion", FORMAT_VERSION);
    index.put("provider", PROVIDER);
    index.put("publishesRecorded", true);
    ArrayNode stateArray = index.putArray("states");
    indexStates.forEach(
        (slug, state) -> {
          ArrayNode operations = state.putArray("operations");
          indexOperations.get(slug).values().forEach(operations::add);
          stateArray.add(state);
        });
    written.add("index.json");
    check(dir.resolve("index.json"), GoldenJson.render(index), update, failures);

    for (String stale : committedJson(dir)) {
      if (written.contains(stale)) {
        continue;
      }
      if (update) {
        Files.delete(dir.resolve(stale));
      } else {
        failures.add(
            dir.resolve(stale)
                + " is committed but no interaction records it any more — rerun with"
                + " -Dgolden.update=true to delete it.");
      }
    }

    if (!failures.isEmpty()) {
      throw new AssertionError(String.join("\n\n", failures));
    }
  }

  private Recorded record(Interaction interaction, ProviderStates.Setup setup) throws Exception {
    Map<String, String> params = setup.params();
    HttpRequest.Builder request =
        HttpRequest.newBuilder(
                URI.create(base.toString()).resolve(expand(interaction.path(), params)))
            .header("Accept", "application/json, text/plain");
    for (Map.Entry<String, String> header : interaction.headers().entrySet()) {
      request.header(header.getKey(), expand(header.getValue(), params));
    }
    if (!interaction.headers().containsKey("Authorization")) {
      // A recorded call without a bearer is a signed-in operator's (the landing app, the CLI). The
      // suite names that caller rather than leaning on a forward-auth dev user (epic qits-543); the
      // header is sent, not recorded, so the golden master stays the consumer's shape.
      request.header("Authorization", ContractBearers.bearer(OPERATOR, "qits:admin"));
    }
    if (interaction.body() != null) {
      request
          .header("Content-Type", "application/json")
          .method(
              interaction.method(),
              HttpRequest.BodyPublishers.ofString(expand(interaction.body(), params)));
    } else {
      request.method(interaction.method(), HttpRequest.BodyPublishers.noBody());
    }
    HttpResponse<String> response;
    List<String> publishes;
    // The window is this one request: opened once what the state set going has gone out, so
    // nothing it published counts, and closed once the answer is read and what the request handed
    // the allocator and the publisher has gone out too.
    TargetEventQueues.settle();
    published.start();
    try (HttpClient client = HttpClient.newHttpClient()) {
      response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    } finally {
      try {
        TargetEventQueues.settle();
      } finally {
        publishes = published.stop();
      }
    }
    if (response.statusCode() != interaction.status()) {
      throw new AssertionError(
          interaction.method()
              + " "
              + interaction.path()
              + " in state '"
              + interaction.state()
              + "' answered "
              + response.statusCode()
              + ", expected "
              + interaction.status()
              + ": "
              + response.body());
    }
    JsonNode body;
    String text = response.body();
    String type = response.headers().firstValue("Content-Type").orElse("");
    if (text == null || text.isEmpty()) {
      body = NullNode.getInstance();
    } else if (type.startsWith("text/")) {
      body = TextNode.valueOf(text);
    } else {
      body = JSON.readTree(text);
    }
    if (interaction.state().equals(STATE)
        || interaction.state().equals(ProviderStates.A_SWARM_RUNNING_NO_SERVICES)
        || interaction.state().equals(ProviderStates.A_SWARM_LISTING_NO_NODES)
        || interaction.state().equals(ProviderStates.A_SWARM_HOLDING_NO_CONFIGS)
        || interaction.state().equals(ProviderStates.A_SWARM_HOLDING_NO_SECRETS)
        || interaction.state().equals(ProviderStates.A_SWARM_SERVICE_WITH_NO_TASKS)
        || interaction.state().equals(ProviderStates.NO_SUCH_SWARM_SERVICE)
        || interaction.state().equals(ProviderStates.A_SWARM_NODE_RUNNING_NO_TASKS)
        || interaction.state().equals(ProviderStates.NO_SUCH_SWARM_NODE)
        || interaction.state().equals(ProviderStates.A_NODE_LISTING_NO_NETWORKS)
        || interaction.state().equals(ProviderStates.A_SWARM_CONFIG_HOLDING_NO_DATA)
        || interaction.state().equals(ProviderStates.A_SWARM_CONFIG_HOLDING_BINARY_DATA)
        || interaction.state().equals(ProviderStates.NO_SUCH_SWARM_CONFIG)
        || interaction.state().equals(ProviderStates.A_NODE_RUNNING_NO_CONTAINERS)
        || interaction.state().equals(ProviderStates.A_NODE_HOLDING_NO_VOLUMES)
        || interaction.state().equals(ProviderStates.A_SWARM_NODE_HOLDING_NO_IMAGES)
        || interaction.state().equals(ProviderStates.A_REMOTE_SWARM_NODE)) {
      // The swarm reads are the fake docker's captures, the same every run: nothing to freeze.
      return new Recorded(body, params, new Freezer(), publishes);
    }
    Freezer freezer =
        new Freezer()
            .seed(ProviderStates.fixedIds())
            .uniqueTokens(PINNED_RUNNER)
            .uniqueTokens(setup.uniqueTokens());
    Map<String, String> frozenParams = new LinkedHashMap<>();
    params.forEach((k, v) -> frozenParams.put(k, freezer.freezeParam(v)));
    return new Recorded(freezer.freeze(body), frozenParams, freezer, publishes);
  }

  /**
   * An operation's {@code publishes}: the sorted distinct event names its request published, less
   * {@link #OFF_REQUEST_THREAD}, and no key at all when that leaves none. Package-private for
   * {@link GoldenMasterPublishesTest}.
   */
  static void putPublishes(ObjectNode operation, List<String> publishes) {
    List<String> names =
        new TreeSet<>(publishes).stream().filter(n -> !OFF_REQUEST_THREAD.contains(n)).toList();
    if (!names.isEmpty()) {
      operation.set("publishes", strings(names));
    }
  }

  private static String expand(String template, Map<String, String> params) {
    String out = template;
    for (Map.Entry<String, String> param : params.entrySet()) {
      out = out.replace("{" + param.getKey() + "}", param.getValue());
    }
    return out;
  }

  /** A query string as an object, names and values decoded; a {@code {param}} is kept unexpanded. */
  private static ObjectNode query(String raw) {
    ObjectNode query = JsonNodeFactory.instance.objectNode();
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      query.put(
          URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8),
          eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
    }
    return query;
  }

  private static ArrayNode strings(List<String> values) {
    ArrayNode array = JsonNodeFactory.instance.arrayNode();
    values.forEach(array::add);
    return array;
  }

  private static void check(Path golden, String actual, boolean update, List<String> failures) {
    String failure = GoldenFiles.check(golden, actual, update, UnaryOperator.identity());
    if (failure != null) {
      failures.add(failure);
    }
  }

  /** Every committed {@code .json} under the directory, relative and {@code /}-separated. */
  private static List<String> committedJson(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .map(p -> dir.relativize(p).toString().replace('\\', '/'))
          .sorted()
          .toList();
    }
  }
}
