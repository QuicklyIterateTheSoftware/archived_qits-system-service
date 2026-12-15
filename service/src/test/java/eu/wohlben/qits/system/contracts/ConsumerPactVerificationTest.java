package eu.wohlben.qits.system.contracts;

import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.core.model.Interaction;
import au.com.dius.pact.core.model.Pact;
import au.com.dius.pact.core.model.ProviderState;
import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactSource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Map;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * <b>Verifies every consumer's pact against the running service</b>, the way qits-projects-service
 * and qits-edge-service do.
 *
 * <p>The pacts come off the test classpath: each consumer publishes its pact as a jar holding
 * {@code pacts/<consumer>_qits-system-service.json} (repository names on both sides), this repo pins
 * that jar as a test dependency, and qits-maintenance bumps the pin when the consumer releases a
 * changed pact. {@link ClasspathPactLoader} finds them all.
 *
 * <p><b>qits-landing-app pins its pact</b> (qits-1674: the target overview's {@code GET
 * /system/api/targets}), the first consumer to, so finding no pact is an error now: there is no
 * {@code @IgnoreNoPactsToVerify} and {@link ClasspathPactLoader#REQUIRED} is true. A provider whose
 * pinned pacts vanished has lost a dependency, and a green run with nothing verified would claim
 * the opposite. Every other pact that turns up on the classpath is verified the same way.
 *
 * <p>Each interaction runs against this {@code @QuarkusTest} application over real HTTP, with the
 * fake docker script behind it. Every {@code @State} method delegates to {@link ProviderStates};
 * {@link #target} fails an unknown state, and an interaction without {@code
 * comments.references.qits-call} or {@code qits-trigger}.
 *
 * <p><b>A pinned, deployed or rollback consumer pact that is wrong is named in {@link
 * #KNOWN_WRONG}, by its jar's version</b> (qits-maintenance-service's and qits-projects-service's
 * pattern), and its interaction is reported as skipped with the reason — never answered by
 * bending the provider to it. The entry is for that version alone: the bump that carries the
 * consumer's fix verifies the interaction for real, and a bump that does not fix it goes red
 * here.
 */
@QuarkusTest
@Provider(ConsumerPactVerificationTest.PROVIDER)
@PactSource(ClasspathPactLoader.class)
class ConsumerPactVerificationTest {

  /** The provider's name in a pact: the repository name, not the application name. */
  static final String PROVIDER = "qits-system-service";

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  /**
   * A pinned, deployed or rollback consumer pact interaction this provider cannot honour, and why:
   * the consumer must fix it. {@code state}, when not null, narrows the entry to the interaction
   * set up in that provider state — for a description a consumer reuses across several
   * interactions. {@code version} is matched against the pact's source ({@link Pact#getSource()}),
   * whose string names the jar or file it was read from — the pinned jar's maven path carries
   * {@code /<version>/}, same as the deployed-pacts layout's {@code
   * <consumer-repo>/<pactVersion>/} directory, so the one check covers both.
   */
  record KnownWrong(String consumer, String version, String description, String state, String reason) {

    KnownWrong(String consumer, String version, String description, String reason) {
      this(consumer, version, description, null, reason);
    }

    boolean names(Pact pact, Interaction interaction) {
      return consumer.equals(pact.getConsumer().getName())
          && (description == null || description.equals(interaction.getDescription()))
          && String.valueOf(pact.getSource()).contains("/" + version + "/")
          && (state == null
              || interaction.getProviderStates().stream()
                  .anyMatch(each -> state.equals(each.getName())));
    }
  }

  /**
   * The pinned, deployed or rollback consumer pact interactions this provider cannot honour. Empty
   * when every consumer version the gate verifies holds; an entry stays only while its version is
   * pinned, deployed or a rollback target of its consumer.
   */
  static final List<KnownWrong> KNOWN_WRONG =
      List.of(
          // qits-workspaces-goservice 2026.1207.165027 and 2026.1207.141742 (the pact of the rollback
          // target 2026.1207.162006) ask for an empty detail on a lease ended with a
          // reason. This provider answers the reason as the detail. The consumer fixed its
          // pact in 2026.1207.175525 (qits-3341), which is released but held from deployment for
          // the host swap of epic qits-3328. Remove both entries once that version is pinned.
          new KnownWrong(
              "qits-workspaces-goservice",
              "2026.1207.165027",
              "deleteWorkspaceContainer: endLease",
              "the pact asks for a null detail, but the sent reason is answered as the detail;"
                  + " fixed by the consumer in 2026.1207.175525"),
          new KnownWrong(
              "qits-workspaces-goservice",
              "2026.1207.165027",
              "stopWorkspaceContainer: endLease",
              "the pact asks for a null detail, but the sent reason is answered as the detail;"
                  + " fixed by the consumer in 2026.1207.175525"),
          new KnownWrong(
              "qits-workspaces-goservice",
              "2026.1207.141742",
              "deleteWorkspaceContainer: endLease",
              "the pact asks for a null detail, but the sent reason is answered as the detail;"
                  + " fixed by the consumer in 2026.1207.175525"),
          new KnownWrong(
              "qits-workspaces-goservice",
              "2026.1207.141742",
              "stopWorkspaceContainer: endLease",
              "the pact asks for a null detail, but the sent reason is answered as the detail;"
                  + " fixed by the consumer in 2026.1207.175525"));

  @jakarta.inject.Inject eu.wohlben.qits.system.targets.ContractBearers bearers;

  private ProviderStates states;

  @TestHTTPResource("/")
  URL base;

  @BeforeEach
  void target(PactVerificationContext context, Pact pact, Interaction interaction) {
    states = new ProviderStates(bearers, URI.create(base.toString()));
    String consumer = pact.getConsumer().getName();
    // First, so a known-wrong interaction is skipped for its reason rather than failed on
    // something else below.
    for (KnownWrong wrong : KNOWN_WRONG) {
      if (wrong.names(pact, interaction)) {
        Assumptions.abort(
            consumer
                + " "
                + wrong.version()
                + " '"
                + interaction.getDescription()
                + "': "
                + wrong.reason());
      }
    }
    for (ProviderState state : interaction.getProviderStates()) {
      if (!states.names().contains(state.getName())) {
        fail(
            "Consumer '"
                + consumer
                + "' needs the provider state '"
                + state.getName()
                + "' (interaction '"
                + interaction.getDescription()
                + "'), which qits-system does not answer for — it answers for "
                + states.names());
      }
    }
    var references = interaction.getComments().get("references");
    for (String key : List.of("qits-call", "qits-trigger")) {
      if (references == null || !references.isObject() || !references.asObject().has(key)) {
        fail(
            "Consumer '"
                + consumer
                + "' interaction '"
                + interaction.getDescription()
                + "' carries no comments.references."
                + key);
      }
    }
    context.setTarget(new HttpTestTarget(base.getHost(), base.getPort()));
  }

  @AfterEach
  void hangUp() {
    if (states != null) {
      states.close();
    }
  }

  @TestTemplate
  @ExtendWith(PactVerificationInvocationContextProvider.class)
  void consumerPactHolds(PactVerificationContext context, ClassicHttpRequest request) {
    if (!request.containsHeader("Authorization")) {
      // An interaction without a bearer is a signed-in operator's (the landing app, the CLI). The
      // suite names that caller rather than leaning on a forward-auth dev user (epic qits-543).
      request.setHeader(
          "Authorization",
          eu.wohlben.qits.system.targets.ContractBearers.bearer("an-operator", "qits:admin"));
    }
    context.verifyInteraction();
  }

  // --- the states: each one line into the registry -------------------------------------------

  @State(ProviderStates.A_SINGLE_NODE_SWARM)
  Map<String, String> aSingleNodeSwarm() {
    return states.params(ProviderStates.A_SINGLE_NODE_SWARM);
  }

  @State(ProviderStates.A_SWARM_RUNNING_NO_SERVICES)
  Map<String, String> aSwarmRunningNoServices() {
    return states.params(ProviderStates.A_SWARM_RUNNING_NO_SERVICES);
  }

  @State(ProviderStates.A_SWARM_LISTING_NO_NODES)
  Map<String, String> aSwarmListingNoNodes() {
    return states.params(ProviderStates.A_SWARM_LISTING_NO_NODES);
  }

  @State(ProviderStates.A_SWARM_HOLDING_NO_CONFIGS)
  Map<String, String> aSwarmHoldingNoConfigs() {
    return states.params(ProviderStates.A_SWARM_HOLDING_NO_CONFIGS);
  }

  @State(ProviderStates.A_SWARM_HOLDING_NO_SECRETS)
  Map<String, String> aSwarmHoldingNoSecrets() {
    return states.params(ProviderStates.A_SWARM_HOLDING_NO_SECRETS);
  }

  @State(ProviderStates.A_SWARM_SERVICE_WITH_NO_TASKS)
  Map<String, String> aSwarmServiceWithNoTasks() {
    return states.params(ProviderStates.A_SWARM_SERVICE_WITH_NO_TASKS);
  }

  @State(ProviderStates.NO_SUCH_SWARM_SERVICE)
  Map<String, String> noSuchSwarmService() {
    return states.params(ProviderStates.NO_SUCH_SWARM_SERVICE);
  }

  @State(ProviderStates.A_SWARM_NODE_RUNNING_NO_TASKS)
  Map<String, String> aSwarmNodeRunningNoTasks() {
    return states.params(ProviderStates.A_SWARM_NODE_RUNNING_NO_TASKS);
  }

  @State(ProviderStates.A_NODE_LISTING_NO_NETWORKS)
  Map<String, String> aNodeListingNoNetworks() {
    return states.params(ProviderStates.A_NODE_LISTING_NO_NETWORKS);
  }

  @State(ProviderStates.A_NODE_HOLDING_NO_VOLUMES)
  Map<String, String> aNodeHoldingNoVolumes() {
    return states.params(ProviderStates.A_NODE_HOLDING_NO_VOLUMES);
  }

  @State(ProviderStates.A_SWARM_NODE_HOLDING_NO_IMAGES)
  Map<String, String> aSwarmNodeHoldingNoImages() {
    return states.params(ProviderStates.A_SWARM_NODE_HOLDING_NO_IMAGES);
  }

  @State(ProviderStates.A_REMOTE_SWARM_NODE)
  Map<String, String> aRemoteSwarmNode() {
    return states.params(ProviderStates.A_REMOTE_SWARM_NODE);
  }

  @State(ProviderStates.NO_SUCH_SWARM_NODE)
  Map<String, String> noSuchSwarmNode() {
    return states.params(ProviderStates.NO_SUCH_SWARM_NODE);
  }

  @State(ProviderStates.A_NODE_RUNNING_NO_CONTAINERS)
  Map<String, String> aNodeRunningNoContainers() {
    return states.params(ProviderStates.A_NODE_RUNNING_NO_CONTAINERS);
  }

  @State(ProviderStates.A_SWARM_CONFIG_HOLDING_NO_DATA)
  Map<String, String> aSwarmConfigHoldingNoData() {
    return states.params(ProviderStates.A_SWARM_CONFIG_HOLDING_NO_DATA);
  }

  @State(ProviderStates.A_SWARM_CONFIG_HOLDING_BINARY_DATA)
  Map<String, String> aSwarmConfigHoldingBinaryData() {
    return states.params(ProviderStates.A_SWARM_CONFIG_HOLDING_BINARY_DATA);
  }

  @State(ProviderStates.NO_SUCH_SWARM_CONFIG)
  Map<String, String> noSuchSwarmConfig() {
    return states.params(ProviderStates.NO_SUCH_SWARM_CONFIG);
  }

  @State(ProviderStates.NO_TARGET)
  Map<String, String> noTarget() {
    return states.params(ProviderStates.NO_TARGET);
  }

  @State(ProviderStates.A_DECLARED_TARGET)
  Map<String, String> aDeclaredTarget() {
    return states.params(ProviderStates.A_DECLARED_TARGET);
  }

  @State(ProviderStates.A_QUARANTINED_TARGET)
  Map<String, String> aQuarantinedTarget() {
    return states.params(ProviderStates.A_QUARANTINED_TARGET);
  }

  @State(ProviderStates.A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE)
  Map<String, String> aTargetWithItsOwnMemoryReserve() {
    return states.params(ProviderStates.A_TARGET_WITH_ITS_OWN_MEMORY_RESERVE);
  }

  @State(ProviderStates.A_TARGET_SIZED_BY_ITS_MEMORY)
  Map<String, String> aTargetSizedByItsMemory() {
    return states.params(ProviderStates.A_TARGET_SIZED_BY_ITS_MEMORY);
  }

  @State(ProviderStates.A_TARGET_WITH_A_SLOTS_SETTING)
  Map<String, String> aTargetWithASlotsSetting() {
    return states.params(ProviderStates.A_TARGET_WITH_A_SLOTS_SETTING);
  }

  @State(ProviderStates.A_TARGET_KEEPING_A_NODE_MIRROR)
  Map<String, String> aTargetKeepingANodeMirror() {
    return states.params(ProviderStates.A_TARGET_KEEPING_A_NODE_MIRROR);
  }

  @State(ProviderStates.A_TARGET_WITHOUT_A_NODE_MIRROR)
  Map<String, String> aTargetWithoutANodeMirror() {
    return states.params(ProviderStates.A_TARGET_WITHOUT_A_NODE_MIRROR);
  }

  @State(ProviderStates.A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR)
  Map<String, String> aTargetKeepingAnArtifactsMirror() {
    return states.params(ProviderStates.A_TARGET_KEEPING_AN_ARTIFACTS_MIRROR);
  }

  @State(ProviderStates.A_TARGET_WITHOUT_AN_ARTIFACTS_MIRROR)
  Map<String, String> aTargetWithoutAnArtifactsMirror() {
    return states.params(ProviderStates.A_TARGET_WITHOUT_AN_ARTIFACTS_MIRROR);
  }

  @State(ProviderStates.A_TARGET_KEEPING_AN_IMAGE_MIRROR)
  Map<String, String> aTargetKeepingAnImageMirror() {
    return states.params(ProviderStates.A_TARGET_KEEPING_AN_IMAGE_MIRROR);
  }

  @State(ProviderStates.A_TARGET_WITHOUT_AN_IMAGE_MIRROR)
  Map<String, String> aTargetWithoutAnImageMirror() {
    return states.params(ProviderStates.A_TARGET_WITHOUT_AN_IMAGE_MIRROR);
  }

  @State(ProviderStates.AN_UNREGISTERED_RUNNER)
  Map<String, String> anUnregisteredRunner() {
    return states.params(ProviderStates.AN_UNREGISTERED_RUNNER);
  }

  @State(ProviderStates.A_REGISTERED_RUNNER)
  Map<String, String> aRegisteredRunner() {
    return states.params(ProviderStates.A_REGISTERED_RUNNER);
  }

  @State(ProviderStates.A_ROTATED_RUNNER)
  Map<String, String> aRotatedRunner() {
    return states.params(ProviderStates.A_ROTATED_RUNNER);
  }

  @State(ProviderStates.A_TARGET_WITH_A_LIVE_REGISTRATION_SUBJECT)
  Map<String, String> aTargetWithALiveRegistrationSubject() {
    return states.params(ProviderStates.A_TARGET_WITH_A_LIVE_REGISTRATION_SUBJECT);
  }

  @State(ProviderStates.A_QUEUED_LEASE)
  Map<String, String> aQueuedLease() {
    return states.params(ProviderStates.A_QUEUED_LEASE);
  }

  @State(ProviderStates.A_RUNNING_CI_LEASE)
  Map<String, String> aRunningCiLease() {
    return states.params(ProviderStates.A_RUNNING_CI_LEASE);
  }

  @State(ProviderStates.AN_UNUSED_WORK_VOLUME)
  Map<String, String> anUnusedWorkVolume() {
    return states.params(ProviderStates.AN_UNUSED_WORK_VOLUME);
  }

  @State(ProviderStates.A_QUEUED_WORKSPACE_LEASE)
  Map<String, String> aQueuedWorkspaceLease() {
    return states.params(ProviderStates.A_QUEUED_WORKSPACE_LEASE);
  }

  @State(ProviderStates.A_RUNNING_WORKSPACE_LEASE)
  Map<String, String> aRunningWorkspaceLease() {
    return states.params(ProviderStates.A_RUNNING_WORKSPACE_LEASE);
  }

  @State(ProviderStates.AN_UNUSED_WORKSPACE_WORK_VOLUME)
  Map<String, String> anUnusedWorkspaceWorkVolume() {
    return states.params(ProviderStates.AN_UNUSED_WORKSPACE_WORK_VOLUME);
  }

  @State(ProviderStates.A_QUEUED_DESK_LEASE)
  Map<String, String> aQueuedDeskLease() {
    return states.params(ProviderStates.A_QUEUED_DESK_LEASE);
  }

  @State(ProviderStates.A_RUNNING_DESK_LEASE)
  Map<String, String> aRunningDeskLease() {
    return states.params(ProviderStates.A_RUNNING_DESK_LEASE);
  }

  @State(ProviderStates.AN_UNUSED_DESK_WORK_VOLUME)
  Map<String, String> anUnusedDeskWorkVolume() {
    return states.params(ProviderStates.AN_UNUSED_DESK_WORK_VOLUME);
  }

  @State(ProviderStates.A_QUEUED_AGENT_LEASE)
  Map<String, String> aQueuedAgentLease() {
    return states.params(ProviderStates.A_QUEUED_AGENT_LEASE);
  }

  @State(ProviderStates.A_RUNNING_AGENT_LEASE)
  Map<String, String> aRunningAgentLease() {
    return states.params(ProviderStates.A_RUNNING_AGENT_LEASE);
  }

  @State(ProviderStates.AN_UNUSED_AGENT_WORK_VOLUME)
  Map<String, String> anUnusedAgentWorkVolume() {
    return states.params(ProviderStates.AN_UNUSED_AGENT_WORK_VOLUME);
  }

  @State(ProviderStates.A_QUEUED_RELEASE_LEASE)
  Map<String, String> aQueuedReleaseLease() {
    return states.params(ProviderStates.A_QUEUED_RELEASE_LEASE);
  }

  @State(ProviderStates.A_RUNNING_RELEASE_LEASE)
  Map<String, String> aRunningReleaseLease() {
    return states.params(ProviderStates.A_RUNNING_RELEASE_LEASE);
  }

  @State(ProviderStates.A_RUNNING_RELEASE_LEASE_WITH_A_READ_ONLY_GIT_STORE)
  Map<String, String> aRunningReleaseLeaseWithAReadOnlyGitStore() {
    return states.params(ProviderStates.A_RUNNING_RELEASE_LEASE_WITH_A_READ_ONLY_GIT_STORE);
  }

  @State(ProviderStates.A_TARGET_OFFERING_RELEASE_MEMORY)
  Map<String, String> aTargetOfferingReleaseMemory() {
    return states.params(ProviderStates.A_TARGET_OFFERING_RELEASE_MEMORY);
  }

  @State(ProviderStates.A_HELD_RELEASE_WORK_VOLUME)
  Map<String, String> aHeldReleaseWorkVolume() {
    return states.params(ProviderStates.A_HELD_RELEASE_WORK_VOLUME);
  }

  @State(ProviderStates.AN_EXITED_RELEASE_LEASE)
  Map<String, String> anExitedReleaseLease() {
    return states.params(ProviderStates.AN_EXITED_RELEASE_LEASE);
  }

  @State(ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND)
  Map<String, String> aReleaseLeaseRunningACommand() {
    return states.params(ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND);
  }

  @State(ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE)
  Map<String, String> aReleaseLeaseRunningACommandAfterAnEndedOne() {
    return states.params(ProviderStates.A_RELEASE_LEASE_RUNNING_A_COMMAND_AFTER_AN_ENDED_ONE);
  }

  @State(ProviderStates.A_STANDING_RELEASE_PREPARER)
  Map<String, String> aStandingReleasePreparer() {
    return states.params(ProviderStates.A_STANDING_RELEASE_PREPARER);
  }

  @State(ProviderStates.A_TARGET_WITH_A_RELEASE_LEASE)
  Map<String, String> aTargetWithAReleaseLease() {
    return states.params(ProviderStates.A_TARGET_WITH_A_RELEASE_LEASE);
  }

  @State(ProviderStates.A_TARGET_REPORTING_ITS_USAGE)
  Map<String, String> aTargetReportingItsUsage() {
    return states.params(ProviderStates.A_TARGET_REPORTING_ITS_USAGE);
  }

  @State(ProviderStates.A_TARGET_WITH_LITTLE_MEMORY)
  Map<String, String> aTargetWithLittleMemory() {
    return states.params(ProviderStates.A_TARGET_WITH_LITTLE_MEMORY);
  }

  @State(ProviderStates.A_CONNECTED_TARGET)
  Map<String, String> aConnectedTarget() {
    return states.params(ProviderStates.A_CONNECTED_TARGET);
  }

  @State(ProviderStates.A_CONNECTED_TARGET_WITH_LEASES)
  Map<String, String> aConnectedTargetWithLeases() {
    return states.params(ProviderStates.A_CONNECTED_TARGET_WITH_LEASES);
  }

  @State(ProviderStates.A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE)
  Map<String, String> aClaudeSignInAwaitingItsCode() {
    return states.params(ProviderStates.A_CLAUDE_SIGN_IN_AWAITING_ITS_CODE);
  }

  @State(ProviderStates.A_CONNECTED_TARGET_WITH_A_LEASE_CONTAINER)
  Map<String, String> aConnectedTargetWithALeaseContainer() {
    return states.params(ProviderStates.A_CONNECTED_TARGET_WITH_A_LEASE_CONTAINER);
  }

  @State(ProviderStates.A_RELEASED_SLOT_IMAGE)
  Map<String, String> aReleasedSlotImage() {
    return states.params(ProviderStates.A_RELEASED_SLOT_IMAGE);
  }

  @State(ProviderStates.NO_TERMINAL)
  Map<String, String> noTerminal() {
    return states.params(ProviderStates.NO_TERMINAL);
  }

  @State(ProviderStates.AN_OPEN_EXEC_TERMINAL)
  Map<String, String> anOpenExecTerminal() {
    return states.params(ProviderStates.AN_OPEN_EXEC_TERMINAL);
  }

  @State(ProviderStates.A_STOPPED_CONTAINER)
  Map<String, String> aStoppedContainer() {
    return states.params(ProviderStates.A_STOPPED_CONTAINER);
  }
}
