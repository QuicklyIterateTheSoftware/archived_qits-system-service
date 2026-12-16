package eu.wohlben.qits.system.contracts;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.reads.NodeReads;
import eu.wohlben.qits.system.targets.ContractBearers;
import eu.wohlben.qits.system.targets.FakeTargetRunner;
import eu.wohlben.qits.system.targets.IdpStub;
import eu.wohlben.qits.system.targets.TargetRows;
import eu.wohlben.qits.system.targets.control.TargetUsages;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.entity.TargetAudit;
import eu.wohlben.qits.system.targets.entity.WarmImage;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import eu.wohlben.qits.system.targets.runner.TargetSignIns;
import eu.wohlben.qits.system.terminal.ExecShell;
import eu.wohlben.qits.system.terminal.TerminalLaunch;
import eu.wohlben.qits.system.terminal.TerminalOutputSink;
import eu.wohlben.qits.system.terminal.TerminalSession;
import eu.wohlben.qits.system.terminal.TerminalSessions;
import eu.wohlben.qits.system.testdocker.FakeDocker;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.NodeUsage;
import eu.wohlben.qits.systemrunner.protocol.SignIn;
import eu.wohlben.qits.systemrunner.protocol.SignInState;
import io.quarkus.arc.Arc;
import io.quarkus.narayana.jta.QuarkusTransaction;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * <b>The provider states qits-system answers for</b>, shared by {@link GoldenMasterRecordingTest}
 * (which records them) and {@link ConsumerPactVerificationTest} (which replays consumers' pacts
 * against them).
 *
 * <p>The swarm state is the fake docker's captures and needs no setup. The targets states
 * (qits-1481) stand up their rows directly, with fixed, already-frozen ids ({@link
 * Freezer#frozenId}), reset the idp stub so a commission answers {@code …-1}, and arm {@link
 * ContractBearers} with the bearer a consumer sends — the target runner's registration token, or a
 * tenant service's client — so the golden master and the pact both carry the {@code Authorization}
 * header a real consumer sends.
 *
 * <p>The sign-in states (qits-1593) need a target that is CONNECTED, which only a socket makes: they
 * dial a {@link FakeTargetRunner} — the suite's real WebSocket runner — and keep it open until the
 * next state ({@link #close}), so the doors relay to a live connection exactly as in a deployment.
 */
public class ProviderStates {

  public static final String A_SINGLE_NODE_SWARM = "a single-node swarm";

  /**
   * The same swarm with no service on it: {@code docker service ls} prints nothing and exits 0, so
   * the service list is {@code []} (qits-2344, for a consumer's empty-swarm screen). Only the
   * service listing differs; the fake docker reads a {@code no-services} file beside it.
   */
  public static final String A_SWARM_RUNNING_NO_SERVICES = "a swarm running no services";

  /**
   * A manager with no node on it: {@code docker node ls} prints nothing and exits 0, so the node
   * list is {@code []}. A real manager always lists at least itself, so this never happens on a
   * live swarm — it is the defensive empty answer a consumer must still render (qits-2346). Only
   * the node listing differs; the fake docker reads a {@code no-nodes} file beside it.
   */
  public static final String A_SWARM_LISTING_NO_NODES = "a swarm listing no nodes";

  /**
   * The same swarm with no config in it: {@code docker config ls} prints nothing and exits 0, so
   * the config list is {@code []} (qits-2348, for a consumer's empty-configs screen). Only the
   * config listing differs; the fake docker reads a {@code no-configs} file beside it.
   */
  public static final String A_SWARM_HOLDING_NO_CONFIGS = "a swarm holding no configs";

  /**
   * The same swarm holding no secret: {@code docker secret ls} prints nothing and exits 0, so the
   * secret list is {@code []} and no service is read for usage (qits-2350, for a consumer's empty
   * secrets screen). Only the secret listing differs; the fake docker reads a {@code no-secrets}
   * file beside it.
   */
  public static final String A_SWARM_HOLDING_NO_SECRETS = "a swarm holding no secrets";

  /**
   * The same swarm, read for a service scaled to zero that mounts nothing: {@code service inspect
   * dev-qits-idle} answers it and {@code service ps} prints no task, so its detail carries {@code
   * tasks: []} and {@code mounts: []} (qits-2345). Param {@code serviceId}. The fake docker's
   * {@code service ls} does not list it, so the list recordings stay the other states'.
   */
  public static final String A_SWARM_SERVICE_WITH_NO_TASKS = "a swarm service with no tasks";

  /**
   * The same swarm, read for a service it does not run: {@code service inspect} exits 1 with
   * docker's "no such service", which is the door's 404 (qits-2345). Param {@code serviceId}.
   */
  public static final String NO_SUCH_SWARM_SERVICE = "no such swarm service";

  /**
   * The same swarm, read for a node swarm schedules nothing on: {@code node inspect} answers it and
   * {@code node ps} prints no task, so its task list is {@code []} (qits-2347). Param {@code
   * nodeId}. Only the task listing differs; the fake docker reads a {@code no-node-tasks} file
   * beside it.
   */
  public static final String A_SWARM_NODE_RUNNING_NO_TASKS = "a swarm node running no tasks";

  /**
   * The same swarm, read for a node it does not have: {@code node inspect} and {@code node ps} exit
   * 1 with docker's "no such node", which is both doors' 404 (qits-2347). Param {@code nodeId}.
   */
  public static final String NO_SUCH_SWARM_NODE = "no such swarm node";

  /**
   * This node, running no container: {@code docker ps} (and {@code ps -a}) prints nothing and exits
   * 0, so the container list is {@code []} (qits-2352, for a consumer's empty-containers screen). A
   * real node always runs at least qits-system itself, so this answer is defensive — it exists for
   * the consumer to render, not because a live node ever gives it. Only the container listing
   * differs; the fake docker reads a {@code no-containers} file beside it.
   */
  public static final String A_NODE_RUNNING_NO_CONTAINERS = "a node running no containers";

  /**
   * This node's docker daemon listing no network: {@code docker network ls} prints nothing and exits
   * 0, so the network list is {@code []}. A real daemon always lists at least {@code bridge}, {@code
   * host} and {@code none}, so this never happens on a live node — it is the defensive empty answer
   * a consumer must still render (qits-2354). Only the network listing differs; the fake docker
   * reads a {@code no-networks} file beside it.
   */
  public static final String A_NODE_LISTING_NO_NETWORKS = "a node listing no networks";

  /**
   * This node's docker holding no volume: {@code docker volume ls} prints nothing and exits 0, so
   * the volume list is {@code []}. A real daemon here always holds volumes — this service's own
   * deployment mounts some — so this is the defensive empty answer a consumer must still render
   * (qits-2355). Only the volume listing differs; the fake docker reads a {@code no-volumes} file
   * beside it.
   */
  public static final String A_NODE_HOLDING_NO_VOLUMES = "a node holding no volumes";

  /**
   * This node's docker holding no image: {@code docker image ls} prints nothing and exits 0, so the
   * image list is {@code []}. A real daemon here always holds at least this service's own image —
   * it is running from one — so this is the defensive empty answer a consumer must still render
   * (qits-2353). Only the image listing differs; the fake docker reads a {@code no-images} file
   * beside it.
   */
  public static final String A_SWARM_NODE_HOLDING_NO_IMAGES = "a swarm node holding no images";

  /**
   * A node-resource door addressed to a swarm node that is not the one this service runs on:
   * {@code NodeReads.requireLocal} refuses any id that is neither {@code local} nor the local
   * node's id, so the door answers 409 {@code NODE_REMOTE} without asking docker anything. No fake-docker setup.
   * Shared by the four node-resource doors — containers (qits-2352), images (qits-2353), networks
   * (qits-2354) and volumes (qits-2355); each adds its own row.
   */
  public static final String A_REMOTE_SWARM_NODE = "a swarm node this service cannot reach";

  /**
   * The same swarm, read for a config whose spec carries no data and no labels: {@code config
   * inspect qits-empty-config} answers it, so its detail carries {@code data: ""}, {@code binary:
   * false} and {@code labels: {}} (qits-2349). Param {@code configId}. The fake docker's {@code
   * config ls} does not list it, so the list recordings stay the other states'.
   */
  public static final String A_SWARM_CONFIG_HOLDING_NO_DATA = "a swarm config holding no data";

  /**
   * The same swarm, read for a config whose bytes are not UTF-8: {@code config inspect
   * qits-binary-config} answers data that does not decode as text, so its detail carries {@code
   * data: ""} and {@code binary: true} (qits-2349). Param {@code configId}. The fake docker's
   * {@code config ls} does not list it.
   */
  public static final String A_SWARM_CONFIG_HOLDING_BINARY_DATA =
      "a swarm config holding binary data";

  /**
   * The same swarm, read for a config it does not hold: {@code config inspect} exits 1 with
   * docker's "no such config", which is the door's 404 (qits-2349). Param {@code configId}.
   */
  public static final String NO_SUCH_SWARM_CONFIG = "no such swarm config";

  static final String NODE_ID = "iwbwrdui2z0n62kqcjfo1erwh";

  static final String SERVICE_ID = "dev-qits-artifacts";

  static final String UNKNOWN_NODE_ID = "no-such-node";

  static final String IDLE_SERVICE_ID = "dev-qits-idle";

  static final String UNKNOWN_SERVICE_ID = "no-such-service";

  static final String CONFIG_ID = "qits-edge-vhosts";

  static final String EMPTY_CONFIG_ID = "qits-empty-config";

  static final String BINARY_CONFIG_ID = "qits-binary-config";

  static final String UNKNOWN_CONFIG_ID = "no-such-config";

  static final String CONTAINER_ID = "dev-qits-ci.1.k4g0nn1ld7o272jl7fciatg6m";

  // --- the targets states -----------------------------------------------------------------------

  /** No target and no lease: where a create starts. */
  public static final String NO_TARGET = "no target";

  /** Target {@code lab}: registered, connected nowhere, six slots, a settled health check. */
  public static final String A_DECLARED_TARGET = "a declared target";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, but quarantined — {@code
   * quarantined=true}, {@code quarantinedAt} set, {@code quarantineReason} the text a failed health
   * check writes ({@code runner.TargetHealth}'s package-private {@code FAILED}, repeated here as the
   * literal {@code "health check failed"} since it is not reachable from this package). Param {@code
   * targetId}.
   */
  public static final String A_QUARANTINED_TARGET = "a quarantined target";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, with its own node memory reserve
   * of 9 GiB an operator set (qits-2939): its {@code memory.nodeMemoryReserveSource} is {@code
   * TARGET}. Param {@code targetId}.
   */
  public static final String A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE =
      "a target with its own memory reserve";

  /** {@link #A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE}'s reserve, 9 GiB. */
  static final long OWN_MEMORY_RESERVE_BYTES = 9L * 1024 * 1024 * 1024;

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, but reserving ci 1 and workspace
   * 1, with 32 GiB of MemTotal, an 8 GiB builder and one CI lease granted there at 6g (qits-2940):
   * its memory holds (32 − 2 − 8) / 6 = 3 leases, below the 6 its runner said, so its {@code
   * slotsTotal} is 3 and {@code slots.source} {@code MEMORY}. Param {@code targetId}.
   */
  public static final String A_TARGET_SIZED_BY_ITS_MEMORY = "a target sized by its memory";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, with a slots setting of 5 an
   * operator set (qits-2940) and no memory reported: its {@code slotsTotal} is 5 and {@code
   * slots.source} {@code SETTING}. Param {@code targetId}.
   */
  public static final String A_TARGET_WITH_A_SLOTS_SETTING = "a target with a slots setting";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, keeping a node mirror (qits-3003):
   * {@code gitMirror} true, its {@code node-mirror} client commissioned. Param {@code targetId}.
   */
  public static final String A_TARGET_KEEPING_A_NODE_MIRROR = "a target keeping a node mirror";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, keeping no node mirror
   * (qits-3003): {@code gitMirror} false, the state a {@code gitMirror: true} patch starts from.
   * Param {@code targetId}.
   */
  public static final String A_TARGET_WITHOUT_A_NODE_MIRROR = "a target without a node mirror";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, its node mirror caching artifacts
   * (qits-3004): {@code artifactsMirror} true, {@code gitMirror} false, its {@code node-mirror}
   * client commissioned. Param {@code targetId}.
   */
  public static final String A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR =
      "a target keeping an artifacts mirror";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, caching no artifacts (qits-3004):
   * {@code artifactsMirror} false, the state an {@code artifactsMirror: true} patch starts from.
   * Param {@code targetId}.
   */
  public static final String A_TARGET_WITHOUT_AN_ARTIFACTS_MIRROR =
      "a target without an artifacts mirror";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, its node mirror caching container
   * images (qits-3005): {@code imageMirror} true, {@code gitMirror} and {@code artifactsMirror}
   * false, its {@code node-mirror} client commissioned. Param {@code targetId}.
   */
  public static final String A_TARGET_KEEPING_AN_IMAGE_MIRROR = "a target keeping an image mirror";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is, caching no container images
   * (qits-3005): {@code imageMirror} false, the state an {@code imageMirror: true} patch starts from.
   * Param {@code targetId}.
   */
  public static final String A_TARGET_WITHOUT_AN_IMAGE_MIRROR = "a target without an image mirror";

  /** {@link #A_TARGET_SIZED_BY_ITS_MEMORY}'s lease, a CI lease that ran there at 6g. */
  static final String SIZING_LEASE_ID = "00000000-0000-4000-8000-0000000000c1";

  /** The toolkit's register states, which every runner host shares (qits-ci recorded them first). */
  public static final String AN_UNREGISTERED_RUNNER = "an unregistered runner";

  public static final String A_REGISTERED_RUNNER = "a registered runner";

  /**
   * Target {@code lab} registered as {@code target-runner-client-lab}, its registration token
   * rotated since: the runner installed with the new token registers again (qits-1579).
   */
  public static final String A_ROTATED_RUNNER = "a rotated runner";

  /** qits-ci's CI lease {@code run-1}, QUEUED, and the bearer qits-ci calls with. */
  public static final String A_QUEUED_LEASE = "a queued lease";

  /**
   * qits-ci's CI lease {@code run-1} RUNNING on target {@code lab}, its runner connected, and the
   * bearer qits-ci calls with: the lease whose daemon never dialled back, which qits-ci ends with
   * {@code ?reason=never-dialled-back} (qits-1809). Params {@code authorization}, {@code leaseId},
   * {@code targetId}.
   */
  public static final String A_RUNNING_CI_LEASE = "a running CI lease";

  /**
   * qits-workspaces' work volume {@code ws-17} on target {@code lab}, its last lease ENDED. The
   * same as {@link #AN_UNUSED_WORKSPACE_WORK_VOLUME}, kept by this name because qits-workspaces'
   * SystemContract pins it.
   */
  public static final String AN_UNUSED_WORK_VOLUME = "an unused work volume";

  // --- the same lease states per tenant, each recorded with its own bearer ------------------------

  /** qits-workspaces' WORKSPACE lease {@code 17} (work key {@code ws-17}), QUEUED. */
  public static final String A_QUEUED_WORKSPACE_LEASE = "a queued workspace lease";

  /**
   * The same lease RUNNING on target {@code lab}, its work volume there, and the target's runner
   * connected: an end of a RUNNING lease on a target with no runner to report it is ENDED at once
   * (qits-2227), and the consumers' pacts pin ENDING.
   */
  public static final String A_RUNNING_WORKSPACE_LEASE = "a running workspace lease";

  /** qits-workspaces' work volume {@code ws-17} on target {@code lab}, its last lease ENDED. */
  public static final String AN_UNUSED_WORKSPACE_WORK_VOLUME = "an unused workspace work volume";

  /** qits-projects' DESK lease for the front desk of project {@link #PROJECT_ID}, QUEUED. */
  public static final String A_QUEUED_DESK_LEASE = "a queued desk lease";

  /** The same lease RUNNING on target {@code lab}, its work volume there, its runner connected. */
  public static final String A_RUNNING_DESK_LEASE = "a running desk lease";

  /** qits-projects' work volume {@code desk-<project>} on target {@code lab}, its lease ENDED. */
  public static final String AN_UNUSED_DESK_WORK_VOLUME = "an unused desk work volume";

  /**
   * qits-agents' AGENT lease for agent {@link #AGENT_ID} (work key {@code agent-<agentId>}), QUEUED
   * (qits-2519).
   */
  public static final String A_QUEUED_AGENT_LEASE = "a queued agent lease";

  /** The same lease RUNNING on target {@code lab}, its work volume there, its runner connected. */
  public static final String A_RUNNING_AGENT_LEASE = "a running agent lease";

  /**
   * qits-agents' work volume {@code agent-<agentId>} on target {@code lab}, its lease ENDED, so no
   * lease holds it (qits-3212): the state the owner's purge and an operator's list and purge are
   * recorded in. Params as {@link #tenantLease}'s, plus {@code ownerApp} ({@code qits-agents}).
   */
  public static final String AN_UNUSED_AGENT_WORK_VOLUME = "an unused agent work volume";

  /**
   * qits-release's RELEASE lease {@code rr-1-build} (work key {@code rel-rr-1}, qits-3408), taking
   * 4000 MB of release memory, QUEUED (qits-3371).
   */
  public static final String A_QUEUED_RELEASE_LEASE = "a queued release lease";

  /**
   * The same lease RUNNING on target {@code lab}, which offers 8000 MB of release memory, its work
   * volume there, its runner connected; the runner starts a command it is asked to (qits-3601).
   */
  public static final String A_RUNNING_RELEASE_LEASE = "a running release lease";

  /**
   * {@link #A_RUNNING_RELEASE_LEASE} with a read-only git store (qits-3510): its spec names {@code
   * mountPolicy: GIT_READ_ONLY}, and target {@code lab}'s runner reports {@code releaseIsolation},
   * so a command started with {@code secretFiles} and another lease of the request with a mount
   * policy are relayed there. Params as {@link #tenantLease}'s.
   */
  public static final String A_RUNNING_RELEASE_LEASE_WITH_A_READ_ONLY_GIT_STORE =
      "a running release lease with a read-only git store";

  /**
   * Target {@code lab}, its runner connected, offering 8000 MB of release memory, and no work
   * volume yet (qits-3371): the state a release request's volume is first held in. Params {@code
   * authorization} (qits-release's bearer), {@code targetId} and {@code workKey} ({@code rel-rr-1}).
   */
  public static final String A_TARGET_OFFERING_RELEASE_MEMORY = "a target offering release memory";

  /**
   * {@link #A_TARGET_OFFERING_RELEASE_MEMORY} with qits-release's work volume {@code rel-rr-1} held on
   * it and no lease ever (qits-3371): the state its hold is answered as it is, and its purge.
   */
  public static final String A_HELD_RELEASE_WORK_VOLUME = "a held release work volume";

  /**
   * {@link #A_RUNNING_RELEASE_LEASE}'s lease EXITED with code 137, OOM-killed (qits-3408): its
   * container still on target {@code lab}, the runner connected and answering its docker frames
   * ({@link #dockerAnswer}), so its step log reads one page ({@link #STEP_LOG}). Params as {@link
   * #tenantLease}'s.
   */
  public static final String AN_EXITED_RELEASE_LEASE = "an exited release lease";

  /**
   * Target {@code lab}, its runner connected, offering {@link #RELEASE_POOL} MB of release memory.
   * qits-release's lease {@code rr-1-build} (work key {@code rel-rr-1}) is GRANTED there and holds
   * {@link #RELEASE_LEASE_MB} MB of it; its lease {@code rr-2-build} (work key {@code rel-rr-2})
   * waits QUEUED for {@link #QUEUED_RELEASE_LEASE_MB} MB, more than is free (qits-3532). The state
   * the landing app and the CLI show and set a target's release memory in. Param {@code targetId}.
   */
  public static final String A_TARGET_WITH_A_RELEASE_LEASE = "a target with a release lease";

  /**
   * {@link #A_TARGET_WITH_A_RELEASE_LEASE}, its runner having sent its live use (qits-3963): {@link
   * #USAGE}. The state the landing app's nodes panel and {@code qits targets usage} read every
   * node's use in. Param {@code targetId}.
   */
  public static final String A_TARGET_REPORTING_ITS_USAGE = "a target reporting its usage";

  /** {@link #A_TARGET_REPORTING_ITS_USAGE}'s sample: 16 cores 42.5% busy, 12 of 32 GiB, 200 of 512 GiB. */
  static final NodeUsage USAGE =
      new NodeUsage(42.5, 16, 32L << 30, 20L << 30, 512L << 30, 200L << 30);

  /**
   * Target {@code lab} as {@link #A_DECLARED_TARGET}, reporting {@link #LITTLE_MEMORY_GIB} GiB of
   * memory and offering no release memory (qits-3532): {@link #RELEASE_POOL} MB is more than that
   * memory less the 2g node memory reserve. Param {@code targetId}.
   */
  public static final String A_TARGET_WITH_LITTLE_MEMORY = "a target with little memory";

  /**
   * {@link #A_RUNNING_RELEASE_LEASE} running one command (qits-3601), {@code mvn -B verify} with
   * {@code MAVEN_OPTS} and the secret {@code QITS_TOKEN} in its environment, started with the key
   * {@value #EXEC_KEY} (a start with that key answers it), the runner answering its
   * exec frames: it reports the command RUNNING, cancels it (CANCELLED, exit 143), pages its log
   * ({@link #EXEC_LOG}) and starts any other. Target {@code lab} offers {@link
   * #COMMAND_RELEASE_POOL} MB here, so a growth to 9000 MB is one that may run there and waits its
   * turn; one past the whole pool is refused (qits-3950). Params as {@link #tenantLease}'s and
   * {@code execId}.
   */
  public static final String A_RELEASE_LEASE_RUNNING_A_COMMAND =
      "a release lease running a command";

  /**
   * {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND} after an earlier command of the lease, {@code true}
   * started with the key {@value #EARLIER_EXEC_KEY}, EXITED 0 (qits-3545): a listing by the key
   * {@value #EXEC_KEY} answers the running command alone. Params as that state's.
   */
  public static final String A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE =
      "a release lease running a command after an ended one";

  /**
   * qits-release's standing release preparer on target {@code lab} (qits-3601): its spec put, its
   * lease RUNNING there, the runner connected. Params {@code authorization}, {@code targetId} and
   * {@code leaseId} (the preparer's lease).
   */
  public static final String A_STANDING_RELEASE_PREPARER = "a standing release preparer";

  /** {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND}'s command. */
  static final String EXEC_ID = Freezer.frozenId(6);

  /** The key {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND}'s command was started with. */
  static final String EXEC_KEY = "verify-1";

  /** The key of {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE}'s ended command. */
  static final String EARLIER_EXEC_KEY = "verify-0";

  /** {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE}'s ended command. */
  static final String EARLIER_EXEC_ID = Freezer.frozenId(7);

  /** The preparer lease of {@link #A_STANDING_RELEASE_PREPARER}, as the reconcile made it. */
  static final String PREPARER_SPEC =
      "{\"image\":\"" + "registry.qits.wohlben.eu/qits/build-images/maven:2026.1"
          + "\",\"user\":\"1000\",\"env\":{\"QITS_TOKEN\":\"qits_tok_preparer\"}}";

  /** The one page the runner answers a command's {@code LOG_PAGE} with, its secret redacted. */
  static final String EXEC_LOG = "[INFO] Building qits-system-service\nlogin with ***\n";

  /** The one page {@link #dockerAnswer} answers a {@code LOG_PAGE} with: a step killed for memory. */
  static final String STEP_LOG =
      "2026-01-01T00:00:00.000000001Z [INFO] Building qits-system-service\n"
          + "2026-01-01T00:01:30.000000000Z Killed\n";

  /** Target {@code lab}, its runner connected and served, no sign-in running (qits-1593). */
  public static final String A_CONNECTED_TARGET = "a connected target";

  /**
   * Target {@code lab} described as {@link #A_DECLARED_TARGET} is — six slots, reservations 2/2/1,
   * a settled health check, signed in to claude — but its runner connected and served, with a
   * RUNNING CI lease ({@link #CI_LEASE_ID}, qits-ci's {@code run-1}) and a RUNNING WORKSPACE lease
   * ({@link #WORKSPACE_LEASE_ID}, qits-workspaces' {@code 17}) placed on it: param {@code targetId}.
   * The one state whose target list says {@code connected: true} with slots in use, which the
   * landing app's target overview draws (qits-1674).
   */
  public static final String A_CONNECTED_TARGET_WITH_LEASES = "a connected target with leases";

  /**
   * The same target, a claude sign-in started and its runner reporting AWAITING_CODE with the url
   * {@link #CLAUDE_SIGN_IN_URL}: param {@code signInId}.
   */
  public static final String A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE =
      "a connected target with a claude sign-in awaiting its code";

  /**
   * Target {@code lab} connected as {@link #A_CONNECTED_TARGET} is, with qits-workspaces' RUNNING
   * lease {@link #LEASE_ID} on it, the lease's container {@link #LEASE_CONTAINER} and its work volume
   * {@link #LEASE_VOLUME}, and two earlier docker calls in the target's audit (qits-1936). The runner
   * answers every {@code docker} frame as qits-system-runner's {@code DockerOperations} would for
   * that container and volume ({@link #dockerAnswer}): params {@code targetId}, {@code leaseId},
   * {@code containerName}, {@code volumeName}.
   */
  public static final String A_CONNECTED_TARGET_WITH_A_LEASE_CONTAINER =
      "a connected target with a lease container";

  /**
   * qits-workspaces' slot image {@code qits/workspace} released at {@link #WARM_VERSION}: the
   * WORKSPACE type keeps {@link #WORKSPACE_IMAGE} warm, the one {@code warm_image} row (qits-1955).
   */
  public static final String A_RELEASED_SLOT_IMAGE = "a released slot image";

  /** No terminal is open on this node: where an open starts (qits-1936). */
  public static final String NO_TERMINAL = "no terminal";

  /**
   * One EXEC terminal into {@link #CONTAINER_ID}'s container, opened by {@code an-operator} and
   * attached to by one client, so it outlives the linger window: param {@code terminalId}
   * (qits-1936).
   */
  public static final String AN_OPEN_EXEC_TERMINAL = "an open exec terminal";

  /**
   * No terminal is open, and the node holds a container that is not running: the fake docker's
   * {@code a-stopped-one}, id {@link #STOPPED_CONTAINER_ID}, which {@code container inspect}
   * reports {@code Running: false}, so an EXEC open into it answers 409 (qits-2356). A state of its
   * own rather than another row in {@link #NO_TERMINAL}, because a recording is named {@code
   * <state>/<operationId>.json} and that state already records the open's 201. No params.
   */
  public static final String A_STOPPED_CONTAINER = "a stopped container";

  /** The fake docker's stopped container, {@code a-stopped-one}: its full 64-hex id. */
  static final String STOPPED_CONTAINER_ID =
      "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899";

  /** The fake docker's stopped container's name. */
  static final String STOPPED_CONTAINER_NAME = "a-stopped-one";

  /**
   * A terminal id no state opens, so a read of it is a 404 in {@link #NO_TERMINAL} (qits-2356). It
   * is the id {@link #AN_OPEN_EXEC_TERMINAL}'s terminal freezes to, so a consumer's pact can name
   * one literal path for both answers.
   */
  static final String UNKNOWN_TERMINAL_ID = Freezer.frozenId(3);

  /** {@code qits-system-runner-lease-<leaseId>-<id8>}, as the runner's {@code TargetNames} spells it. */
  static final String LEASE_CONTAINER =
      "qits-system-runner-lease-" + Freezer.frozenId(2) + "-00000000";

  /** {@code qits-system-runner-work-<workKey>-<id8>}. */
  static final String LEASE_VOLUME = "qits-system-runner-work-ws-17-00000000";

  /** The lease container's docker id, a fixed 64-hex string. */
  static final String LEASE_CONTAINER_DOCKER_ID =
      "3f9c1a7e5b2d4c6e8a0f1b3d5c7e9a1b2c4d6e8f0a1b3c5d7e9f1a2b4c6d8e0f";

  static final String CLAUDE_SIGN_IN_URL =
      "https://claude.com/cai/oauth/authorize?code=true&client_id=contract&state=contract";

  static final String RUNNER_BEARER = "Bearer qits_tok_contract-target-runner";

  static final String RUNNER_CLIENT = "target-runner-client-lab";

  /** Not seeded into the freezer: it freezes to the next free id, in the params and the body alike. */
  static final String PROJECT_ID = Freezer.frozenId(0x10);

  static final String PROJECTS_BEARER = "Bearer qits_tok_contract-qits-projects";

  static final String WORKSPACE_IMAGE = "registry.qits.wohlben.eu/qits/workspace:2026.1";

  /** {@link #WORKSPACE_IMAGE}'s version, as {@link #A_RELEASED_SLOT_IMAGE} holds it warm. */
  static final String WARM_VERSION = "2026.1";

  static final String DESK_IMAGE = "registry.qits.wohlben.eu/qits/project-agent:2026.1";

  /** Not seeded into the freezer, like {@link #PROJECT_ID}. */
  static final String AGENT_ID = Freezer.frozenId(0x11);

  static final String AGENTS_BEARER = "Bearer qits_tok_contract-qits-agents";

  static final String AGENT_IMAGE = "registry.qits.wohlben.eu/qits/agent:2026.1";

  /** qits-release's bearer (qits-3371). */
  static final String RELEASE_BEARER = "Bearer qits_tok_contract-qits-release";

  /** A release step's image: any build image (qits-3371). */
  static final String RELEASE_IMAGE = "registry.qits.wohlben.eu/qits/build-images/maven:2026.1";

  /** The release memory the RELEASE states' target offers, in MB. */
  static final int RELEASE_POOL = 8000;

  /** The release memory the RELEASE states' lease takes, in MB. */
  static final int RELEASE_LEASE_MB = 4000;

  /** {@link #A_TARGET_WITH_A_RELEASE_LEASE}'s queued lease, and the MB it waits for. */
  static final String QUEUED_RELEASE_LEASE_ID = Freezer.frozenId(5);

  static final int QUEUED_RELEASE_LEASE_MB = 6000;

  /** The memory {@link #A_TARGET_WITH_LITTLE_MEMORY}'s target reports, in GiB. */
  static final long LITTLE_MEMORY_GIB = 8;

  /** A tenant's lease, as the per-tenant states stand it up. */
  record Tenant(
      String app, String client, String bearer, SlotType type, String image, String ownerRef,
      String workKey) {}


  static final String TARGET_ID = Freezer.frozenId(1);

  static final String LEASE_ID = Freezer.frozenId(2);

  /** {@link #A_CONNECTED_TARGET_WITH_LEASES}' CI lease. */
  static final String CI_LEASE_ID = Freezer.frozenId(3);

  /** {@link #A_CONNECTED_TARGET_WITH_LEASES}' WORKSPACE lease. */
  static final String WORKSPACE_LEASE_ID = Freezer.frozenId(4);

  static final String REGISTRATION_BEARER = "Bearer qits_tok_contract-registration";

  static final String REGISTRATION_SUBJECT = "contract-registration-subject";

  /**
   * qits-2022: target {@link #TARGET_ID} ({@code lab}), unregistered, its live registration
   * token's subject {@link #REGISTRATION_SUBJECT} — qits-network-access-service's future consumer
   * pact for {@code checkTargetRegistration}, the dossier's {@code "target <id> has registration
   * subject <s>"}. The literal below must repeat {@link #TARGET_ID} and {@link
   * #REGISTRATION_SUBJECT} rather than reference them: a {@code @State} annotation's value must be
   * a compile-time constant, and {@link Freezer#frozenId} (what builds {@code TARGET_ID}) is a
   * method call.
   */
  public static final String A_TARGET_WITH_A_LIVE_REGISTRATION_SUBJECT =
      "target 00000000-0000-4000-8000-000000000001 has registration subject"
          + " contract-registration-subject";

  static final String CI_BEARER = "Bearer qits_tok_contract-qits-ci";

  /** qits-2022: qits-network-access-service's bearer, a {@code qits:system} client like qits-ci's. */
  static final String NETWORK_ACCESS_BEARER = "Bearer qits_tok_contract-qits-network-access";

  static final String WORKSPACES_BEARER = "Bearer qits_tok_contract-qits-workspaces";

  static final String CI_IMAGE = "registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1";

  static final Tenant WORKSPACES =
      new Tenant(
          "qits-workspaces-goservice",
          "dev-qits-workspaces-goservice",
          WORKSPACES_BEARER,
          SlotType.WORKSPACE,
          WORKSPACE_IMAGE,
          "17",
          "ws-17");

  static final Tenant PROJECTS =
      new Tenant(
          "qits-projects",
          "dev-qits-projects",
          PROJECTS_BEARER,
          SlotType.DESK,
          DESK_IMAGE,
          PROJECT_ID,
          "desk-" + PROJECT_ID);

  static final Tenant AGENTS =
      new Tenant(
          "qits-agents",
          "dev-qits-agents",
          AGENTS_BEARER,
          SlotType.AGENT,
          AGENT_IMAGE,
          AGENT_ID,
          "agent-" + AGENT_ID);

  static final Tenant RELEASES =
      new Tenant(
          "qits-release",
          "dev-qits-release",
          RELEASE_BEARER,
          SlotType.RELEASE,
          RELEASE_IMAGE,
          "rr-1-build",
          "rel-rr-1");

  public record Setup(Map<String, String> params, Set<String> uniqueTokens) {
    Setup(Map<String, String> params) {
      this(params, Set.of());
    }
  }

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();

  private final ContractBearers bearers;

  /** Where a sign-in state dials its runner; null leaves those states unanswerable. */
  private final URI base;

  /** The runner a sign-in state holds connected, until the next state or {@link #close}. */
  private FakeTargetRunner runner;

  /** Whether a terminal state ran since the last {@link #close}: then close ends every terminal. */
  private boolean terminals;

  public ProviderStates(ContractBearers bearers) {
    this(bearers, null);
  }

  public ProviderStates(ContractBearers bearers, URI base) {
    this.bearers = bearers;
    this.base = base;
    states.put(A_SINGLE_NODE_SWARM, ProviderStates::aSingleNodeSwarm);
    states.put(A_SWARM_RUNNING_NO_SERVICES, ProviderStates::aSwarmRunningNoServices);
    states.put(A_SWARM_LISTING_NO_NODES, ProviderStates::aSwarmListingNoNodes);
    states.put(A_SWARM_HOLDING_NO_CONFIGS, ProviderStates::aSwarmHoldingNoConfigs);
    states.put(A_SWARM_HOLDING_NO_SECRETS, ProviderStates::aSwarmHoldingNoSecrets);
    states.put(
        A_SWARM_SERVICE_WITH_NO_TASKS, () -> new Setup(Map.of("serviceId", IDLE_SERVICE_ID)));
    states.put(NO_SUCH_SWARM_SERVICE, () -> new Setup(Map.of("serviceId", UNKNOWN_SERVICE_ID)));
    states.put(A_SWARM_NODE_RUNNING_NO_TASKS, ProviderStates::aSwarmNodeRunningNoTasks);
    states.put(NO_SUCH_SWARM_NODE, () -> new Setup(Map.of("nodeId", UNKNOWN_NODE_ID)));
    states.put(A_NODE_RUNNING_NO_CONTAINERS, ProviderStates::aNodeRunningNoContainers);
    states.put(A_NODE_LISTING_NO_NETWORKS, ProviderStates::aNodeListingNoNetworks);
    states.put(A_NODE_HOLDING_NO_VOLUMES, ProviderStates::aNodeHoldingNoVolumes);
    states.put(A_SWARM_NODE_HOLDING_NO_IMAGES, ProviderStates::aSwarmNodeHoldingNoImages);
    states.put(A_REMOTE_SWARM_NODE, () -> new Setup(Map.of()));
    states.put(
        A_SWARM_CONFIG_HOLDING_NO_DATA, () -> new Setup(Map.of("configId", EMPTY_CONFIG_ID)));
    states.put(
        A_SWARM_CONFIG_HOLDING_BINARY_DATA,
        () -> new Setup(Map.of("configId", BINARY_CONFIG_ID)));
    states.put(NO_SUCH_SWARM_CONFIG, () -> new Setup(Map.of("configId", UNKNOWN_CONFIG_ID)));
    states.put(NO_TARGET, this::noTarget);
    states.put(A_DECLARED_TARGET, this::aDeclaredTarget);
    states.put(A_QUARANTINED_TARGET, this::aQuarantinedTarget);
    states.put(A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE, this::aTargetWithItsOwnMemoryReserve);
    states.put(A_TARGET_SIZED_BY_ITS_MEMORY, this::aTargetSizedByItsMemory);
    states.put(A_TARGET_WITH_A_SLOTS_SETTING, this::aTargetWithASlotsSetting);
    states.put(A_TARGET_KEEPING_A_NODE_MIRROR, this::aTargetKeepingANodeMirror);
    states.put(A_TARGET_WITHOUT_A_NODE_MIRROR, this::aDeclaredTarget);
    states.put(A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR, this::aTargetKeepingAnArtifactsMirror);
    states.put(A_TARGET_WITHOUT_AN_ARTIFACTS_MIRROR, this::aDeclaredTarget);
    states.put(A_TARGET_KEEPING_AN_IMAGE_MIRROR, this::aTargetKeepingAnImageMirror);
    states.put(A_TARGET_WITHOUT_AN_IMAGE_MIRROR, this::aDeclaredTarget);
    states.put(AN_UNREGISTERED_RUNNER, this::anUnregisteredRunner);
    states.put(A_REGISTERED_RUNNER, this::aRegisteredRunner);
    states.put(A_ROTATED_RUNNER, this::aRotatedRunner);
    states.put(
        A_TARGET_WITH_A_LIVE_REGISTRATION_SUBJECT, this::aTargetWithALiveRegistrationSubject);
    states.put(A_QUEUED_LEASE, this::aQueuedLease);
    states.put(A_RUNNING_CI_LEASE, this::aRunningCiLease);
    states.put(AN_UNUSED_WORK_VOLUME, this::anUnusedWorkVolume);
    states.put(A_QUEUED_WORKSPACE_LEASE, () -> tenantLease(WORKSPACES, LeaseState.QUEUED));
    states.put(A_RUNNING_WORKSPACE_LEASE, () -> tenantLease(WORKSPACES, LeaseState.RUNNING));
    states.put(AN_UNUSED_WORKSPACE_WORK_VOLUME, () -> tenantLease(WORKSPACES, LeaseState.ENDED));
    states.put(A_QUEUED_DESK_LEASE, () -> tenantLease(PROJECTS, LeaseState.QUEUED));
    states.put(A_RUNNING_DESK_LEASE, () -> tenantLease(PROJECTS, LeaseState.RUNNING));
    states.put(AN_UNUSED_DESK_WORK_VOLUME, () -> tenantLease(PROJECTS, LeaseState.ENDED));
    states.put(A_QUEUED_AGENT_LEASE, () -> tenantLease(AGENTS, LeaseState.QUEUED));
    states.put(A_RUNNING_AGENT_LEASE, () -> tenantLease(AGENTS, LeaseState.RUNNING));
    states.put(AN_UNUSED_AGENT_WORK_VOLUME, this::anUnusedAgentWorkVolume);
    states.put(A_QUEUED_RELEASE_LEASE, () -> tenantLease(RELEASES, LeaseState.QUEUED));
    states.put(
        A_RUNNING_RELEASE_LEASE,
        () -> {
          Setup setup = tenantLease(RELEASES, LeaseState.RUNNING);
          runner.answeringExec(ProviderStates::execAnswer);
          return setup;
        });
    states.put(
        A_RUNNING_RELEASE_LEASE_WITH_A_READ_ONLY_GIT_STORE,
        this::aRunningReleaseLeaseWithAReadOnlyGitStore);
    states.put(A_TARGET_OFFERING_RELEASE_MEMORY, () -> aTargetOfferingReleaseMemory(false));
    states.put(A_HELD_RELEASE_WORK_VOLUME, () -> aTargetOfferingReleaseMemory(true));
    states.put(AN_EXITED_RELEASE_LEASE, this::anExitedReleaseLease);
    states.put(A_RELEASE_LEASE_RUNNING_A_COMMAND, this::aReleaseLeaseRunningACommand);
    states.put(
        A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE,
        this::aReleaseLeaseRunningACommandAfterAnEndedOne);
    states.put(A_STANDING_RELEASE_PREPARER, this::aStandingReleasePreparer);
    states.put(A_TARGET_WITH_A_RELEASE_LEASE, this::aTargetWithAReleaseLease);
    states.put(A_TARGET_REPORTING_ITS_USAGE, this::aTargetReportingItsUsage);
    states.put(A_TARGET_WITH_LITTLE_MEMORY, this::aTargetWithLittleMemory);
    states.put(A_CONNECTED_TARGET, this::aConnectedTarget);
    states.put(A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE, this::aClaudeSignInAwaitingItsCode);
    states.put(A_CONNECTED_TARGET_WITH_LEASES, this::aConnectedTargetWithLeases);
    states.put(A_CONNECTED_TARGET_WITH_A_LEASE_CONTAINER, this::aConnectedTargetWithALeaseContainer);
    states.put(A_RELEASED_SLOT_IMAGE, this::aReleasedSlotImage);
    states.put(NO_TERMINAL, this::noTerminal);
    states.put(AN_OPEN_EXEC_TERMINAL, this::anOpenExecTerminal);
    states.put(A_STOPPED_CONTAINER, this::noTerminal);
  }

  /**
   * Hangs up the runner a sign-in state dialled, if one did, and ends every terminal once a terminal
   * state ran — the one it opened and any a recorded open started — so none outlives the state.
   */
  public void close() {
    servicesRunning(true);
    nodesListed(true);
    configsHeld(true);
    secretsHeld(true);
    nodeTasksRunning(true);
    containersRunning(true);
    networksListed(true);
    volumesHeld(true);
    imagesHeld(true);
    if (runner != null) {
      runner.answering(null);
      runner.close();
      runner = null;
    }
    if (terminals) {
      endEveryTerminal();
      terminals = false;
    }
  }

  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    // Only the empty-swarm states turn their marker off; every other state starts them all on.
    servicesRunning(true);
    nodesListed(true);
    configsHeld(true);
    secretsHeld(true);
    nodeTasksRunning(true);
    containersRunning(true);
    networksListed(true);
    volumesHeld(true);
    imagesHeld(true);
    return setup.get();
  }

  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the states ------------------------------------------------------------------------------

  private static Setup aSingleNodeSwarm() {
    Map<String, String> params = new TreeMap<>();
    params.put("nodeId", NODE_ID);
    params.put("serviceId", SERVICE_ID);
    params.put("configId", CONFIG_ID);
    params.put("containerId", CONTAINER_ID);
    return new Setup(Collections.unmodifiableMap(params));
  }

  private static Setup aSwarmRunningNoServices() {
    servicesRunning(false);
    return new Setup(Map.of());
  }

  private static Setup aSwarmListingNoNodes() {
    nodesListed(false);
    return new Setup(Map.of());
  }

  private static Setup aSwarmHoldingNoConfigs() {
    configsHeld(false);
    return new Setup(Map.of());
  }

  private static Setup aSwarmHoldingNoSecrets() {
    secretsHeld(false);
    return new Setup(Map.of());
  }

  private static Setup aNodeListingNoNetworks() {
    networksListed(false);
    return new Setup(Map.of());
  }

  private static Setup aNodeHoldingNoVolumes() {
    volumesHeld(false);
    return new Setup(Map.of());
  }

  private static Setup aSwarmNodeHoldingNoImages() {
    imagesHeld(false);
    return new Setup(Map.of());
  }

  private static Setup aSwarmNodeRunningNoTasks() {
    nodeTasksRunning(false);
    return new Setup(Map.of("nodeId", NODE_ID));
  }

  private static Setup aNodeRunningNoContainers() {
    containersRunning(false);
    return new Setup(Map.of());
  }

  /**
   * Whether the fake docker's {@code service ls} prints its services, or nothing at all. The file
   * sits beside the script, which every test in the run shares, so {@link #close} turns them back
   * on.
   */
  private static void servicesRunning(boolean running) {
    marker("no-services", !running);
  }

  /**
   * Whether the fake docker's {@code node ls} prints its nodes, or nothing at all. The file sits
   * beside the script, which every test in the run shares, so {@link #close} turns them back on.
   */
  private static void nodesListed(boolean listed) {
    marker("no-nodes", !listed);
  }

  /**
   * Whether the fake docker's {@code config ls} prints its configs, or nothing at all. The file
   * sits beside the script, which every test in the run shares, so {@link #close} turns them back
   * on.
   */
  private static void configsHeld(boolean held) {
    marker("no-configs", !held);
  }

  /**
   * Whether the fake docker's {@code secret ls} prints its secrets, or nothing at all. The file sits
   * beside the script, which every test in the run shares, so {@link #close} turns them back on.
   */
  private static void secretsHeld(boolean held) {
    marker("no-secrets", !held);
  }

  /**
   * Whether the fake docker's {@code node ps} prints the node's tasks, or nothing at all. The file
   * sits beside the script, which every test in the run shares, so {@link #close} turns them back
   * on.
   */
  private static void nodeTasksRunning(boolean running) {
    marker("no-node-tasks", !running);
  }

  /**
   * Whether the fake docker's {@code ps} prints this node's containers, or nothing at all. The file
   * sits beside the script, which every test in the run shares, so {@link #close} turns them back
   * on.
   */
  private static void containersRunning(boolean running) {
    marker("no-containers", !running);
  }

  /**
   * Whether the fake docker's {@code network ls} prints this node's networks, or nothing at all. The
   * file sits beside the script, which every test in the run shares, so {@link #close} turns them
   * back on.
   */
  private static void networksListed(boolean listed) {
    marker("no-networks", !listed);
  }

  /**
   * Whether the fake docker's {@code volume ls} prints its volumes, or nothing at all. The file
   * sits beside the script, which every test in the run shares, so {@link #close} turns them back
   * on.
   */
  private static void volumesHeld(boolean held) {
    marker("no-volumes", !held);
  }

  /**
   * Whether the fake docker's {@code image ls} prints its images, or nothing at all. The file sits
   * beside the script, which every test in the run shares, so {@link #close} turns them back on.
   */
  private static void imagesHeld(boolean held) {
    marker("no-images", !held);
  }

  /**
   * Writes or removes a marker file beside the fake docker script, one of its scripted branches
   * checks for. {@code present} writes it, which is what turns the empty answer on; {@link #close}
   * and {@link #setUp} clear every marker, so a state never outlives the test that set it.
   */
  private static void marker(String name, boolean present) {
    Path marker = FakeDocker.directory().resolve(name);
    try {
      if (present) {
        Files.writeString(marker, "");
      } else {
        Files.deleteIfExists(marker);
      }
    } catch (IOException e) {
      throw new IllegalStateException("could not set the fake docker's marker: " + marker, e);
    }
  }

  /** Every targets state starts here: no runner, no sign-in, no rows, a fresh idp stub, no bearer. */
  private void fresh() {
    close();
    signIns().forget(UUID.fromString(TARGET_ID));
    TargetRows.clear();
    IdpStub.reset();
    bearers.reset();
  }

  private Setup noTarget() {
    fresh();
    bearers.grant(CI_BEARER, "dev-qits-ci", "qits:system");
    return new Setup(Map.of("authorization", CI_BEARER));
  }

  private Setup aDeclaredTarget() {
    fresh();
    UUID id = UUID.fromString(TARGET_ID);
    TargetRows.target(id, "lab", 6, "target-runner-client-lab", false);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.description = "the lab box";
              target.reservedCi = 2;
              target.reservedWorkspace = 2;
              target.reservedDesk = 1;
              target.loginClaude = LoginValue.PRESENT;
              target.loginKimi = LoginValue.ABSENT;
              target.loginCheckedAt = TargetRows.T0;
              target.credentialVolume = "qits-system-runner-dot-claude-00000000";
              target.runnerVersion = "2026.1023.1";
              target.capabilities =
                  "{\"runnerVersion\":\"2026.1023.1\",\"docker\":true,\"arch\":\"amd64\","
                      + "\"os\":\"linux\",\"slots\":6,\"engineId\":\"ENGINE-LAB\","
                      + "\"hostname\":\"lab-host\",\"credentialVolume\":"
                      + "\"qits-system-runner-dot-claude-00000000\",\"buildkit\":true}";
              target.lastSeenAt = TargetRows.T0;
              target.lastHealthCheckAt = TargetRows.T0;
              target.lastHealthCheckOk = true;
              target.health =
                  "{\"at\":\"2026-01-01T00:00:00Z\",\"ok\":true,\"detail\":\"\",\"requestId\":null,"
                      + "\"checks\":[{\"name\":\"docker\",\"ok\":true,\"detail\":null,\"data\":{}},"
                      + "{\"name\":\"login\",\"ok\":true,\"detail\":null,\"data\":"
                      + "{\"claude\":\"PRESENT\",\"kimi\":\"ABSENT\"}},"
                      + "{\"name\":\"slots\",\"ok\":true,\"detail\":null,\"data\":"
                      + "{\"reservations\":5,\"total\":6}}]}";
            });
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /**
   * {@link #aDeclaredTarget}'s row, quarantined the way a failed health check quarantines one
   * ({@code control.Targets#quarantineFor}): {@code quarantinedAt} set, {@code quarantineReason}
   * {@code "health check failed"}.
   */
  private Setup aQuarantinedTarget() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.quarantinedAt = TargetRows.T0;
              target.quarantineReason = "health check failed";
            });
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /** {@link #aDeclaredTarget}'s row with its own node memory reserve (qits-2939). */
  private Setup aTargetWithItsOwnMemoryReserve() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.nodeMemoryReserveBytes = OWN_MEMORY_RESERVE_BYTES;
            });
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /**
   * {@link #aDeclaredTarget}'s row with ci 1 and workspace 1 reserved, its memory and a 6g CI lease
   * that ran there, recalculated the way a memory report recalculates it (qits-2940).
   */
  private Setup aTargetSizedByItsMemory() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    long gib = 1024L * 1024 * 1024;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.reservedCi = 1;
              target.reservedWorkspace = 1;
              target.reservedDesk = 0;
            });
    TargetRows.memory(id, 32 * gib, 8 * gib);
    UUID lease = UUID.fromString(SIZING_LEASE_ID);
    TargetRows.lease(lease, SlotType.CI, "dev-qits-ci", "run-0", LeaseState.ENDED, id);
    TargetRows.memoryLimit(lease, "6g");
    targets().recalculateTotal(id);
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /** {@link #aDeclaredTarget}'s row with a slots setting of 5 (qits-2940). */
  private Setup aTargetWithASlotsSetting() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    QuarkusTransaction.requiringNew()
        .run(() -> Target.<Target>findById(id).slotsSetting = 5);
    targets().recalculateTotal(id);
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /** {@link #aDeclaredTarget}'s row keeping a node mirror (qits-3003). */
  private Setup aTargetKeepingANodeMirror() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.gitMirror = true;
              target.nodeMirrorClientId = "contract-node-mirror-client";
              target.nodeMirrorClientSecret = "contract-node-mirror-secret";
            });
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  private Setup aTargetKeepingAnArtifactsMirror() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.artifactsMirror = true;
              target.nodeMirrorClientId = "contract-node-mirror-client";
              target.nodeMirrorClientSecret = "contract-node-mirror-secret";
            });
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  private Setup aTargetKeepingAnImageMirror() {
    aDeclaredTarget();
    UUID id = UUID.fromString(TARGET_ID);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target target = Target.findById(id);
              target.imageMirror = true;
              target.nodeMirrorClientId = "contract-node-mirror-client";
              target.nodeMirrorClientSecret = "contract-node-mirror-secret";
            });
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  private static eu.wohlben.qits.system.targets.control.Targets targets() {
    return Arc.container().instance(eu.wohlben.qits.system.targets.control.Targets.class).get();
  }

  private Setup anUnregisteredRunner() {
    fresh();
    UUID id = UUID.fromString(TARGET_ID);
    TargetRows.target(id, "lab", 0, null, true);
    TargetRows.registrationToken(id, "tok-contract", REGISTRATION_SUBJECT);
    bearers.grant(REGISTRATION_BEARER, REGISTRATION_SUBJECT, "qits:target-runner-registration");
    return new Setup(Map.of("authorization", REGISTRATION_BEARER, "runnerId", TARGET_ID));
  }

  private Setup aRegisteredRunner() {
    fresh();
    UUID id = UUID.fromString(TARGET_ID);
    TargetRows.target(id, "lab", 0, "target-runner-client-lab", true);
    bearers.grant(REGISTRATION_BEARER, REGISTRATION_SUBJECT, "qits:target-runner-registration");
    return new Setup(Map.of("authorization", REGISTRATION_BEARER, "runnerId", TARGET_ID));
  }

  private Setup aRotatedRunner() {
    fresh();
    UUID id = UUID.fromString(TARGET_ID);
    TargetRows.target(id, "lab", 4, "target-runner-client-lab", false);
    TargetRows.registrationToken(id, "tok-contract", REGISTRATION_SUBJECT);
    bearers.grant(REGISTRATION_BEARER, REGISTRATION_SUBJECT, "qits:target-runner-registration");
    return new Setup(Map.of("authorization", REGISTRATION_BEARER, "runnerId", TARGET_ID));
  }

  /**
   * qits-2022: target {@code lab}, unregistered, its live registration token's subject {@link
   * #REGISTRATION_SUBJECT}. The caller is qits-network-access-service's own {@code qits:system}
   * client, never the runner's registration bearer: this door asks on the caller's own identity.
   */
  private Setup aTargetWithALiveRegistrationSubject() {
    fresh();
    UUID id = UUID.fromString(TARGET_ID);
    TargetRows.target(id, "lab", 0, null, true);
    TargetRows.registrationToken(id, "tok-contract", REGISTRATION_SUBJECT);
    bearers.grant(NETWORK_ACCESS_BEARER, "dev-qits-network-access", "qits:system");
    Map<String, String> params = new TreeMap<>();
    params.put("authorization", NETWORK_ACCESS_BEARER);
    params.put("targetId", TARGET_ID);
    params.put("subject", REGISTRATION_SUBJECT);
    return new Setup(Collections.unmodifiableMap(params));
  }

  private Setup aQueuedLease() {
    fresh();
    UUID id = UUID.fromString(LEASE_ID);
    TargetRows.lease(id, SlotType.CI, "qits-ci", "run-1", LeaseState.QUEUED, null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.spec =
                  "{\"env\":{\"QITS_TOKEN\":\"qits_tok_run\"},\"image\":\""
                      + CI_IMAGE
                      + "\",\"limits\":{\"memory\":\"4g\"},\"user\":\"1001\"}";
              lease.specHash = "spec-hash-1";
              lease.detail = "no target has a free CI slot";
            });
    bearers.grant(CI_BEARER, "dev-qits-ci", "qits:system");
    return new Setup(Map.of("authorization", CI_BEARER, "leaseId", LEASE_ID));
  }

  private Setup aRunningCiLease() {
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    UUID id = UUID.fromString(LEASE_ID);
    TargetRows.target(target, "lab", 6, "target-runner-client-lab", false);
    TargetRows.lease(id, SlotType.CI, "qits-ci", "run-1", LeaseState.RUNNING, target);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.spec =
                  "{\"env\":{\"QITS_TOKEN\":\"qits_tok_run\"},\"image\":\""
                      + CI_IMAGE
                      + "\",\"limits\":{\"memory\":\"4g\"},\"user\":\"1001\"}";
              lease.specHash = "spec-hash-1";
              lease.startedAt = TargetRows.T0;
            });
    bearers.grant(CI_BEARER, "dev-qits-ci", "qits:system");
    connectRunner(6);
    return new Setup(
        Map.of("authorization", CI_BEARER, "leaseId", LEASE_ID, "targetId", TARGET_ID));
  }

  private Setup anUnusedWorkVolume() {
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.target(target, "lab", 4, "target-runner-client-lab", false);
    TargetRows.lease(
        UUID.fromString(LEASE_ID),
        SlotType.WORKSPACE,
        "qits-workspaces-goservice",
        "17",
        LeaseState.ENDED,
        target);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(UUID.fromString(LEASE_ID));
              lease.workKey = "ws-17";
              WorkVolume volume = new WorkVolume();
              volume.ownerApp = "qits-workspaces-goservice";
              volume.workKey = "ws-17";
              volume.targetId = target;
              volume.volumeName = "qits-system-runner-work-ws-17-00000000";
              volume.createdAt = TargetRows.T0;
              volume.persist();
            });
    bearers.grant(WORKSPACES_BEARER, "dev-qits-workspaces-goservice", "qits:system");
    return new Setup(Map.of("authorization", WORKSPACES_BEARER, "workKey", "ws-17"));
  }

  /**
   * {@code tenant}'s lease {@link #LEASE_ID} in {@code state}: QUEUED on no target; RUNNING on
   * target {@code lab} ({@link #TARGET_ID}) with its work volume there; ENDED on {@code lab} with the
   * volume left unused. The tenant's bearer is armed; params {@code authorization}, {@code leaseId},
   * {@code workKey}, {@code ownerRef} (and {@code targetId} once placed).
   */
  private Setup tenantLease(Tenant tenant, LeaseState state) {
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    UUID id = UUID.fromString(LEASE_ID);
    boolean placed = state != LeaseState.QUEUED;
    if (placed) {
      TargetRows.target(target, "lab", 6, "target-runner-client-lab", false);
      if (tenant.type() == SlotType.RELEASE) {
        QuarkusTransaction.requiringNew()
            .run(() -> Target.<Target>findById(target).maxReleaseMemory = RELEASE_POOL);
      }
    }
    TargetRows.lease(id, tenant.type(), tenant.app(), tenant.ownerRef(), state, placed ? target : null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.workKey = tenant.workKey();
              boolean release = tenant.type() == SlotType.RELEASE;
              lease.releaseMemory = release ? RELEASE_LEASE_MB : null;
              lease.spec =
                  "{\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"},\"image\":\""
                      + tenant.image()
                      + "\",\"limits\":{\"memory\":\""
                      + (release ? RELEASE_LEASE_MB + "m" : "4g")
                      + "\"},\"user\":\"1000\"}";
              lease.specHash = "spec-hash-1";
              if (state == LeaseState.QUEUED) {
                lease.detail =
                    "target lab is not signed in: qits targets sign-in --target lab";
              }
              if (state == LeaseState.RUNNING) {
                lease.startedAt = TargetRows.T0;
              }
              if (state == LeaseState.ENDED) {
                lease.endedAt = TargetRows.T0;
              }
              if (placed) {
                WorkVolume volume = new WorkVolume();
                volume.ownerApp = tenant.app();
                volume.workKey = tenant.workKey();
                volume.targetId = target;
                volume.volumeName =
                    "qits-system-runner-work-" + tenant.workKey() + "-00000000";
                volume.createdAt = TargetRows.T0;
                volume.persist();
              }
            });
    bearers.grant(tenant.bearer(), tenant.client(), "qits:system");
    if (state == LeaseState.RUNNING) {
      connectRunner(6);
    }
    Map<String, String> params = new TreeMap<>();
    params.put("authorization", tenant.bearer());
    params.put("leaseId", LEASE_ID);
    params.put("workKey", tenant.workKey());
    params.put("ownerRef", tenant.ownerRef());
    if (placed) {
      params.put("targetId", TARGET_ID);
    }
    return new Setup(params);
  }

  /**
   * {@link #A_TARGET_OFFERING_RELEASE_MEMORY}, and {@link #A_HELD_RELEASE_WORK_VOLUME} when {@code
   * held}: target {@code lab} connected, offering {@link #RELEASE_POOL} MB, qits-release's bearer.
   */
  private Setup aTargetOfferingReleaseMemory(boolean held) {
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.target(target, "lab", 6, "target-runner-client-lab", false);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target row = Target.findById(target);
              row.maxReleaseMemory = RELEASE_POOL;
              if (held) {
                WorkVolume volume = new WorkVolume();
                volume.ownerApp = RELEASES.app();
                volume.workKey = RELEASES.workKey();
                volume.targetId = target;
                volume.volumeName = "qits-system-runner-work-" + RELEASES.workKey() + "-00000000";
                volume.createdAt = TargetRows.T0;
                volume.persist();
              }
            });
    bearers.grant(RELEASES.bearer(), RELEASES.client(), "qits:system");
    connectRunner(6);
    Map<String, String> params = new TreeMap<>();
    params.put("authorization", RELEASES.bearer());
    params.put("targetId", TARGET_ID);
    params.put("workKey", RELEASES.workKey());
    return new Setup(params);
  }

  /**
   * {@link #AN_EXITED_RELEASE_LEASE}: the RELEASE tenant's lease EXITED 137 and OOM-killed after
   * 90 s on {@code lab}, the runner dialled and answering for the lease's container.
   */
  private Setup anExitedReleaseLease() {
    Setup setup = tenantLease(RELEASES, LeaseState.EXITED);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(UUID.fromString(LEASE_ID));
              lease.startedAt = TargetRows.T0;
              lease.endedAt = TargetRows.T0.plusSeconds(90);
              lease.exitCode = 137;
              lease.oomKilled = true;
              lease.oomKills = 1L;
              lease.oomEvents = 1L;
            });
    connectRunner(6);
    runner.answering(ProviderStates::dockerAnswer);
    return setup;
  }

  /** The release memory target {@code lab} offers in {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND}. */
  static final int COMMAND_RELEASE_POOL = 16000;

  /** {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND}. */
  private Setup aReleaseLeaseRunningACommand() {
    Setup setup = tenantLease(RELEASES, LeaseState.RUNNING);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(UUID.fromString(LEASE_ID));
              Target.<Target>findById(lease.targetId).maxReleaseMemory = COMMAND_RELEASE_POOL;
              eu.wohlben.qits.system.targets.entity.LeaseExec row =
                  new eu.wohlben.qits.system.targets.entity.LeaseExec();
              row.id = UUID.fromString(EXEC_ID);
              row.leaseId = UUID.fromString(LEASE_ID);
              row.workKey = RELEASES.workKey();
              row.argv = "[\"mvn\",\"-B\",\"verify\"]";
              row.envKeys = "[\"MAVEN_OPTS\",\"QITS_TOKEN\"]";
              row.secretEnv = true;
              row.workdir = null;
              row.startKey = EXEC_KEY;
              row.state = eu.wohlben.qits.system.targets.entity.LeaseExec.RUNNING;
              row.createdAt = TargetRows.T0;
              row.startedAt = TargetRows.T0;
              row.persist();
            });
    runner.answeringExec(ProviderStates::execAnswer);
    Map<String, String> params = new TreeMap<>(setup.params());
    params.put("execId", EXEC_ID);
    return new Setup(params);
  }

  /** {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE}. */
  private Setup aReleaseLeaseRunningACommandAfterAnEndedOne() {
    Setup setup = aReleaseLeaseRunningACommand();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.system.targets.entity.LeaseExec row =
                  new eu.wohlben.qits.system.targets.entity.LeaseExec();
              row.id = UUID.fromString(EARLIER_EXEC_ID);
              row.leaseId = UUID.fromString(LEASE_ID);
              row.workKey = RELEASES.workKey();
              row.argv = "[\"true\"]";
              row.envKeys = "[]";
              row.secretEnv = false;
              row.startKey = EARLIER_EXEC_KEY;
              row.state = eu.wohlben.qits.system.targets.entity.LeaseExec.EXITED;
              row.exitCode = 0;
              row.createdAt = TargetRows.T0.minusSeconds(60);
              row.startedAt = TargetRows.T0.minusSeconds(60);
              row.endedAt = TargetRows.T0.minusSeconds(30);
              row.persist();
            });
    return setup;
  }

  /** {@link #A_RUNNING_RELEASE_LEASE_WITH_A_READ_ONLY_GIT_STORE}. */
  private Setup aRunningReleaseLeaseWithAReadOnlyGitStore() {
    Setup setup = tenantLease(RELEASES, LeaseState.RUNNING);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(UUID.fromString(LEASE_ID));
              lease.spec =
                  "{\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"},\"image\":\""
                      + RELEASES.image()
                      + "\",\"limits\":{\"memory\":\""
                      + RELEASE_LEASE_MB
                      + "m\"},\"mountPolicy\":\"GIT_READ_ONLY\",\"user\":\"1000\"}";
            });
    runner.answeringExec(ProviderStates::execAnswer);
    return setup;
  }

  /** How the fake runner answers an exec frame in {@link #A_RELEASE_LEASE_RUNNING_A_COMMAND}. */
  static eu.wohlben.qits.systemrunner.protocol.ExecResult execAnswer(
      eu.wohlben.qits.systemrunner.protocol.Exec request) {
    var ok = eu.wohlben.qits.systemrunner.protocol.DockerStatus.OK;
    return switch (request.op()) {
      case START ->
          new eu.wohlben.qits.systemrunner.protocol.ExecResult(
              request.requestId(), ok, null, "", null, false, List.of());
      case STATES ->
          new eu.wohlben.qits.systemrunner.protocol.ExecResult(
              request.requestId(),
              ok,
              null,
              "",
              null,
              false,
              request.execIds().stream()
                  .map(
                      id ->
                          new eu.wohlben.qits.systemrunner.protocol.ExecReport(
                              id,
                              eu.wohlben.qits.systemrunner.protocol.ExecState.RUNNING,
                              null,
                              null,
                              null))
                  .toList());
      case CANCEL ->
          new eu.wohlben.qits.systemrunner.protocol.ExecResult(
              request.requestId(),
              ok,
              null,
              "",
              null,
              false,
              List.of(
                  new eu.wohlben.qits.systemrunner.protocol.ExecReport(
                      request.execId(),
                      eu.wohlben.qits.systemrunner.protocol.ExecState.CANCELLED,
                      143,
                      false,
                      "cancelled")));
      case LOG_PAGE ->
          new eu.wohlben.qits.systemrunner.protocol.ExecResult(
              request.requestId(),
              ok,
              null,
              EXEC_LOG,
              (request.offset() == null ? 0 : request.offset())
                  + EXEC_LOG.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
              false,
              List.of());
    };
  }

  /** {@link #A_STANDING_RELEASE_PREPARER}. */
  private Setup aStandingReleasePreparer() {
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.target(target, "lab", 6, "target-runner-client-lab", false);
    QuarkusTransaction.requiringNew()
        .run(() -> Target.<Target>findById(target).maxReleaseMemory = RELEASE_POOL);
    bearers.grant(RELEASES.bearer(), RELEASES.client(), "qits:system");
    var preparers =
        Arc.container().instance(eu.wohlben.qits.system.targets.control.ReleasePreparers.class).get();
    try {
      preparers.put(
          RELEASES.app(), new com.fasterxml.jackson.databind.ObjectMapper().readTree(PREPARER_SPEC));
    } catch (java.io.IOException impossible) {
      throw new IllegalStateException(impossible);
    }
    UUID lease = preparers.get().leases().get(0).id;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease row = Lease.findById(lease, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
              row.state = LeaseState.RUNNING;
              row.targetId = target;
              row.requestedAt = TargetRows.T0;
              row.grantedAt = TargetRows.T0;
              row.startedAt = TargetRows.T0;
              row.detail = null;
            });
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              var spec = eu.wohlben.qits.system.targets.entity.ReleasePreparer
                  .<eu.wohlben.qits.system.targets.entity.ReleasePreparer>findById(
                      eu.wohlben.qits.system.targets.entity.ReleasePreparer.ID);
              spec.updatedAt = TargetRows.T0;
            });
    connectRunner(6);
    Map<String, String> params = new TreeMap<>();
    params.put("authorization", RELEASES.bearer());
    params.put("targetId", TARGET_ID);
    params.put("leaseId", lease.toString());
    return new Setup(params);
  }

  /**
   * {@link #A_TARGET_WITH_A_RELEASE_LEASE}. The leases go in after the estate arrived, as in {@link
   * #aConnectedTargetWithLeases}, so the connection's allocation pass never sees them.
   */
  private Setup aTargetWithAReleaseLease() {
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.target(target, "lab", 6, RUNNER_CLIENT, false);
    QuarkusTransaction.requiringNew()
        .run(() -> Target.<Target>findById(target).maxReleaseMemory = RELEASE_POOL);
    connectRunner(6);
    releaseLease(
        UUID.fromString(LEASE_ID), "rr-1-build", "rel-rr-1", RELEASE_LEASE_MB, LeaseState.GRANTED);
    releaseLease(
        UUID.fromString(QUEUED_RELEASE_LEASE_ID),
        "rr-2-build",
        "rel-rr-2",
        QUEUED_RELEASE_LEASE_MB,
        LeaseState.QUEUED);
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /**
   * {@link #A_TARGET_REPORTING_ITS_USAGE}: the release lease's state, then the runner's {@code
   * usage} frame, waited for until the service holds it.
   */
  private Setup aTargetReportingItsUsage() {
    Setup setup = aTargetWithAReleaseLease();
    runner.send(USAGE);
    TargetUsages usages = Arc.container().instance(TargetUsages.class).get();
    UUID target = UUID.fromString(TARGET_ID);
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (usages.latest(target) == null) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("the usage frame never arrived");
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(interrupted);
      }
    }
    return setup;
  }

  /**
   * A qits-release lease taking {@code mb} MB: GRANTED on target {@code lab} with its work volume
   * there, or QUEUED on no target with the allocator's detail.
   */
  private static void releaseLease(
      UUID id, String ownerRef, String workKey, int mb, LeaseState state) {
    boolean placed = state != LeaseState.QUEUED;
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.lease(id, SlotType.RELEASE, RELEASES.app(), ownerRef, state, placed ? target : null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.workKey = workKey;
              lease.releaseMemory = mb;
              lease.spec =
                  "{\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"},\"image\":\""
                      + RELEASE_IMAGE
                      + "\",\"limits\":{\"memory\":\""
                      + mb
                      + "m\"},\"user\":\"1000\"}";
              lease.specHash = "spec-hash-1";
              if (placed) {
                WorkVolume volume = new WorkVolume();
                volume.ownerApp = RELEASES.app();
                volume.workKey = workKey;
                volume.targetId = target;
                volume.volumeName = "qits-system-runner-work-" + workKey + "-00000000";
                volume.createdAt = TargetRows.T0;
                volume.persist();
              } else {
                lease.detail = "no target has " + mb + " MB of release memory free";
              }
            });
  }

  /** {@link #A_TARGET_WITH_LITTLE_MEMORY}: {@link #aDeclaredTarget}'s row with its memory. */
  private Setup aTargetWithLittleMemory() {
    aDeclaredTarget();
    long gib = 1024L * 1024 * 1024;
    TargetRows.memory(UUID.fromString(TARGET_ID), LITTLE_MEMORY_GIB * gib, null);
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /** {@link #AN_UNUSED_AGENT_WORK_VOLUME}: the AGENT tenant's ENDED lease, and its owner app as a param. */
  private Setup anUnusedAgentWorkVolume() {
    Map<String, String> params = new TreeMap<>(tenantLease(AGENTS, LeaseState.ENDED).params());
    params.put("ownerApp", AGENTS.app());
    return new Setup(params);
  }

  private Setup aConnectedTarget() {
    fresh();
    TargetRows.target(UUID.fromString(TARGET_ID), "lab", 4, RUNNER_CLIENT, false);
    connectRunner(4);
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /**
   * Dials target {@code lab}'s runner with {@code slots} and holds it until the next state: its
   * row must stand already.
   */
  private void connectRunner(int slots) {
    if (base == null) {
      throw new IllegalStateException("A connected target's state dials a runner: pass the base URI");
    }
    bearers.grant(RUNNER_BEARER, RUNNER_CLIENT, "qits:target-runner");
    runner = FakeTargetRunner.dial(base, RUNNER_BEARER);
    runner.hello(slots, "qits-system-runner-dot-claude-00000000");
    try {
      runner.await(Ack.class);
      // The estate follows the greeting: once it is here, the connection serves the target.
      runner.await(Estate.class);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  /**
   * The row is described before the runner dials, so its {@code hello} writes what a runner says
   * — slots, version, capabilities, credential volume, last seen — over a row that otherwise reads
   * as {@link #aDeclaredTarget}'s. The leases go in after the estate arrived: nothing on the
   * connection moves a RUNNING lease (an allocation pass grants QUEUED ones only, and the fake
   * runner sends no {@code inventory} unless told to), so both are still RUNNING when the list is
   * read. The pinned runner version the hello wrote is frozen by the recorder, as in every state
   * (GoldenMasterRecordingTest.PINNED_RUNNER), so a pin bump does not move the recording.
   */
  private Setup aConnectedTargetWithLeases() {
    if (base == null) {
      throw new IllegalStateException(
          "'" + A_CONNECTED_TARGET_WITH_LEASES + "' dials a runner: pass the base URI");
    }
    fresh();
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.target(target, "lab", 6, RUNNER_CLIENT, false);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target row = Target.findById(target);
              row.description = "the lab box";
              row.reservedCi = 2;
              row.reservedWorkspace = 2;
              row.reservedDesk = 1;
              row.loginClaude = LoginValue.PRESENT;
              row.loginKimi = LoginValue.ABSENT;
              row.loginCheckedAt = TargetRows.T0;
              row.lastHealthCheckAt = TargetRows.T0;
              row.lastHealthCheckOk = true;
              row.health =
                  "{\"at\":\"2026-01-01T00:00:00Z\",\"ok\":true,\"detail\":\"\",\"requestId\":null,"
                      + "\"checks\":[{\"name\":\"docker\",\"ok\":true,\"detail\":null,\"data\":{}},"
                      + "{\"name\":\"login\",\"ok\":true,\"detail\":null,\"data\":"
                      + "{\"claude\":\"PRESENT\",\"kimi\":\"ABSENT\"}},"
                      + "{\"name\":\"slots\",\"ok\":true,\"detail\":null,\"data\":"
                      + "{\"reservations\":5,\"total\":6}}]}";
            });
    bearers.grant(RUNNER_BEARER, RUNNER_CLIENT, "qits:target-runner");
    runner = FakeTargetRunner.dial(base, RUNNER_BEARER);
    runner.hello(6, "qits-system-runner-dot-claude-00000000");
    try {
      runner.await(Ack.class);
      runner.await(Estate.class);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
    runningLease(
        UUID.fromString(CI_LEASE_ID), SlotType.CI, "qits-ci", "run-1", null, CI_IMAGE, "1001");
    runningLease(
        UUID.fromString(WORKSPACE_LEASE_ID),
        WORKSPACES.type(),
        WORKSPACES.app(),
        WORKSPACES.ownerRef(),
        WORKSPACES.workKey(),
        WORKSPACES.image(),
        "1000");
    return new Setup(Map.of("targetId", TARGET_ID));
  }

  /** A RUNNING lease on target {@code lab}, filled as {@link #tenantLease} fills one, with its work volume. */
  private static void runningLease(
      UUID id, SlotType type, String app, String ownerRef, String workKey, String image, String user) {
    UUID target = UUID.fromString(TARGET_ID);
    TargetRows.lease(id, type, app, ownerRef, LeaseState.RUNNING, target);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.workKey = workKey;
              lease.spec =
                  "{\"env\":{\"QITS_TOKEN\":\"qits_tok_lease\"},\"image\":\""
                      + image
                      + "\",\"limits\":{\"memory\":\"4g\"},\"user\":\""
                      + user
                      + "\"}";
              lease.specHash = "spec-hash-1";
              lease.startedAt = TargetRows.T0;
              if (workKey != null) {
                WorkVolume volume = new WorkVolume();
                volume.ownerApp = app;
                volume.workKey = workKey;
                volume.targetId = target;
                volume.volumeName = "qits-system-runner-work-" + workKey + "-00000000";
                volume.createdAt = TargetRows.T0;
                volume.persist();
              }
            });
  }

  private Setup aClaudeSignInAwaitingItsCode() {
    aConnectedTarget();
    UUID target = UUID.fromString(TARGET_ID);
    TargetSignIns.View started = signIns().start(target, "lab", "claude");
    String id = started.signInId().toString();
    try {
      runner.await(SignIn.class, s -> s.signInId().equals(id));
      runner.signInProgress(id, "claude", SignInState.AWAITING_CODE, CLAUDE_SIGN_IN_URL, null, null);
      long deadline = System.currentTimeMillis() + 20_000;
      while (signIns().get(target, id).state() != SignInState.AWAITING_CODE) {
        if (System.currentTimeMillis() > deadline) {
          throw new IllegalStateException("sign-in " + id + " never became AWAITING_CODE");
        }
        Thread.sleep(20);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
    return new Setup(Map.of("targetId", TARGET_ID, "signInId", id));
  }

  /**
   * {@link #aConnectedTarget}'s connection, with the lease, its volume row and two audit rows
   * standing up behind it and the runner answering for its container and volume. The audit rows
   * carry fixed ids and instants; the calls the recorded doors make write rows of their own, but a
   * state runs afresh for each door, so the audit door reads only these two.
   */
  private Setup aConnectedTargetWithALeaseContainer() {
    aConnectedTarget();
    runner.answering(ProviderStates::dockerAnswer);
    UUID target = UUID.fromString(TARGET_ID);
    UUID lease = UUID.fromString(LEASE_ID);
    runningLease(
        lease,
        WORKSPACES.type(),
        WORKSPACES.app(),
        WORKSPACES.ownerRef(),
        WORKSPACES.workKey(),
        WORKSPACES.image(),
        "1000");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              auditRow(
                  Freezer.frozenId(3), TargetRows.T0.plusSeconds(60), target, lease,
                  "DOCKER_LOGS", LEASE_CONTAINER, "{\"tail\":200}", "OK", null);
              auditRow(
                  Freezer.frozenId(4), TargetRows.T0, target, null,
                  "DOCKER_LIST_CONTAINERS", null, null, "OK", null);
            });
    Map<String, String> params = new TreeMap<>();
    params.put("targetId", TARGET_ID);
    params.put("leaseId", LEASE_ID);
    params.put("containerName", LEASE_CONTAINER);
    params.put("volumeName", LEASE_VOLUME);
    return new Setup(Collections.unmodifiableMap(params));
  }

  private static void auditRow(
      String id, Instant at, UUID target, UUID lease, String operation, String resource,
      String args, String outcome, String detail) {
    TargetAudit row = new TargetAudit();
    row.id = UUID.fromString(id);
    row.at = at;
    row.actor = "an-operator";
    row.roles = "qits:admin";
    row.targetId = target;
    row.leaseId = lease;
    row.operation = operation;
    row.resource = resource;
    row.args = args;
    row.outcome = outcome;
    row.detail = detail;
    row.persist();
  }

  /**
   * What qits-system-runner's {@code DockerOperations} answers for {@link #LEASE_CONTAINER} and
   * {@link #LEASE_VOLUME} on target {@link #TARGET_ID}: docker's own shapes ({@code ps}/{@code volume
   * ls --format '{{json .}}'} rows as one array, an inspect's one object), its {@code stop}/{@code rm}
   * printing the name, and {@code NOT_FOUND} for any other name.
   */
  static DockerResult dockerAnswer(Docker request) {
    String volumeRoot = "/var/lib/docker/volumes/" + LEASE_VOLUME + "/_data";
    String name = request.name();
    boolean container = LEASE_CONTAINER.equals(name);
    return switch (request.op()) {
      case LIST_CONTAINERS ->
          ok(
              request,
              "[{\"Command\":\"\\\"sleep infinity\\\"\",\"CreatedAt\":\"2026-01-01 00:00:00 +0000 UTC\","
                  + "\"ID\":\"" + LEASE_CONTAINER_DOCKER_ID + "\",\"Image\":\"" + WORKSPACE_IMAGE + "\","
                  + "\"Labels\":\"qits.system.runner=" + TARGET_ID + ",qits.system.runner.lease=" + LEASE_ID
                  + "\",\"LocalVolumes\":\"1\",\"Mounts\":\"" + LEASE_VOLUME + "\",\"Names\":\""
                  + LEASE_CONTAINER + "\",\"Networks\":\"bridge\",\"Ports\":\"\",\"RunningFor\":"
                  + "\"2 hours ago\",\"Size\":\"0B\",\"State\":\"running\",\"Status\":\"Up 2 hours\"}]");
      case INSPECT_CONTAINER ->
          container
              ? ok(
                  request,
                  "{\"Id\":\"" + LEASE_CONTAINER_DOCKER_ID + "\",\"Created\":\"2026-01-01T00:00:00Z\","
                      + "\"Name\":\"/" + LEASE_CONTAINER + "\",\"State\":{\"Status\":\"running\","
                      + "\"Running\":true,\"OOMKilled\":false,\"ExitCode\":0,"
                      + "\"StartedAt\":\"2026-01-01T00:00:00Z\"},\"Config\":{\"Image\":\""
                      + WORKSPACE_IMAGE + "\",\"User\":\"1000\",\"Env\":[\"QITS_TOKEN=qits_tok_lease\","
                      + "\"PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\"],"
                      + "\"Labels\":{\"qits.system.runner\":\"" + TARGET_ID + "\","
                      + "\"qits.system.runner.lease\":\"" + LEASE_ID + "\"}},\"HostConfig\":"
                      + "{\"Memory\":4294967296},\"Mounts\":[{\"Type\":\"volume\",\"Name\":\""
                      + LEASE_VOLUME + "\",\"Source\":\"" + volumeRoot + "\",\"Destination\":"
                      + "\"/work\",\"Driver\":\"local\",\"Mode\":\"z\",\"RW\":true,"
                      + "\"Propagation\":\"\"}]}")
              : notFound(request, "container", name);
      case LOGS ->
          container
              ? ok(request, "starting the workspace\nready on /work\n")
              : notFound(request, "container", name);
      case EXEC ->
          container
              ? new DockerResult(request.requestId(), DockerStatus.OK, "README.md\nsrc\n", false, 0, "")
              : notFound(request, "container", name);
      case STOP, REMOVE ->
          container ? ok(request, LEASE_CONTAINER) : notFound(request, "container", name);
      case LIST_VOLUMES ->
          ok(
              request,
              "[{\"Availability\":\"N/A\",\"Driver\":\"local\",\"Group\":\"N/A\","
                  + "\"Labels\":\"qits.system.runner=" + TARGET_ID + "\",\"Links\":\"N/A\","
                  + "\"Mountpoint\":\"" + volumeRoot + "\",\"Name\":\"" + LEASE_VOLUME + "\","
                  + "\"Scope\":\"local\",\"Size\":\"N/A\",\"Status\":\"N/A\",\"ownedBy\":\"label\"}]");
      case INSPECT_VOLUME ->
          LEASE_VOLUME.equals(name)
              ? ok(
                  request,
                  "{\"CreatedAt\":\"2026-01-01T00:00:00Z\",\"Driver\":\"local\",\"Labels\":"
                      + "{\"qits.system.runner\":\"" + TARGET_ID + "\"},\"Mountpoint\":\""
                      + volumeRoot + "\",\"Name\":\"" + LEASE_VOLUME + "\",\"Options\":null,"
                      + "\"Scope\":\"local\"}")
              : notFound(request, "volume", name);
      // qits-3372's paged log read, which GET /leases/{id}/log-page asks for (qits-3408).
      case LOG_PAGE -> container ? ok(request, STEP_LOG) : notFound(request, "container", name);
      // qits-3677's `docker system df`, one row per type, GET .../docker/disk-usage.
      case DISK_USAGE ->
          ok(
              request,
              "{\"types\":[{\"Type\":\"Images\",\"TotalCount\":\"3\",\"Active\":\"1\","
                  + "\"Size\":\"2.1GB\",\"Reclaimable\":\"1.4GB (66%)\"},{\"Type\":\"Containers\","
                  + "\"TotalCount\":\"1\",\"Active\":\"1\",\"Size\":\"12kB\",\"Reclaimable\":\"0B (0%)\"},"
                  + "{\"Type\":\"Local Volumes\",\"TotalCount\":\"1\",\"Active\":\"1\","
                  + "\"Size\":\"48MB\",\"Reclaimable\":\"0B (0%)\"},{\"Type\":\"Build Cache\","
                  + "\"TotalCount\":\"0\",\"Active\":\"0\",\"Size\":\"0B\",\"Reclaimable\":\"0B\"}]}");
      // qits-3677's per-volume sizes, GET .../docker/volume-sizes.
      case VOLUME_SIZES ->
          ok(
              request,
              "{\"volumes\":[{\"name\":\"" + LEASE_VOLUME + "\",\"ownedBy\":\"label\","
                  + "\"sizeBytes\":48000000,\"links\":1}]}");
    };
  }

  private static DockerResult ok(Docker request, String body) {
    return new DockerResult(request.requestId(), DockerStatus.OK, body, false, null, null);
  }

  private static DockerResult notFound(Docker request, String what, String name) {
    return DockerResult.of(
        request.requestId(), DockerStatus.NOT_FOUND, "no " + what + " " + name + " of this target");
  }

  // --- the warm images (qits-1955) -------------------------------------------------------------

  private Setup aReleasedSlotImage() {
    fresh();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              WarmImage row = new WarmImage();
              row.slotType = SlotType.WORKSPACE;
              row.packageName = "qits/workspace";
              row.version = WARM_VERSION;
              row.image = WORKSPACE_IMAGE;
              row.updatedAt = TargetRows.T0;
              row.persist();
            });
    return new Setup(Map.of());
  }

  // --- the terminal states (qits-1936) ----------------------------------------------------------

  private Setup noTerminal() {
    terminals = true;
    endEveryTerminal();
    return new Setup(Map.of());
  }

  /**
   * Opened the way the open door opens one — the container resolved against the fake docker, the
   * operator as its creator — and attached to by a client that drops what it is sent, which cancels
   * the linger window. Its id is random; a recording freezes it (and its {@code createdAt}) by shape.
   */
  private Setup anOpenExecTerminal() {
    terminals = true;
    endEveryTerminal();
    NodeReads.ContainerTarget container =
        Arc.container().instance(NodeReads.class).get().requireRunningContainer(CONTAINER_ID);
    TerminalSession session =
        terminalSessions()
            .create(
                new TerminalLaunch.Exec(container.id(), container.name(), ExecShell.parse("sh")),
                "an-operator")
            .session();
    terminalSessions().attach(session.id(), NO_CLIENT, code -> {});
    return new Setup(Map.of("terminalId", session.id().toString()));
  }

  /** A client that keeps nothing and never goes away. */
  private static final TerminalOutputSink NO_CLIENT =
      new TerminalOutputSink() {
        @Override
        public void write(String data) {}

        @Override
        public boolean isOpen() {
          return true;
        }
      };

  private static void endEveryTerminal() {
    TerminalSessions sessions = terminalSessions();
    sessions.list().forEach(session -> sessions.terminate(session.id()));
  }

  private static TerminalSessions terminalSessions() {
    return Arc.container().instance(TerminalSessions.class).get();
  }

  private static TargetSignIns signIns() {
    return Arc.container().instance(TargetSignIns.class).get();
  }

  /** The states' fixed ids, for a recording's freezer to keep as they are. */
  static List<String> fixedIds() {
    return List.of(TARGET_ID, LEASE_ID);
  }
}
