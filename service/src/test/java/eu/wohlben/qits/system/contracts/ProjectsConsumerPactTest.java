package eu.wohlben.qits.system.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import eu.wohlben.qits.system.targets.projects.HttpProjectListing;
import eu.wohlben.qits.system.targets.projects.ProjectListing;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The pact against qits-projects-goservice, {@code
 * pacts/qits-system-service_qits-projects-goservice.json} (qits-2907): the project listing {@link
 * HttpProjectListing} reads so a lease's {@code TargetLeaseChanged} names its project by slug. It
 * binds only each entry's {@code project.id} and {@code project.slug}, the same row
 * qits-deployments-service's egress grants read.
 */
class ProjectsConsumerPactTest {

  static final String CONSUMER = IdpConsumerPactTest.CONSUMER;

  static final GoldenMasters PROJECTS = GoldenMasters.of("qits-projects-goservice", "qits-projects");

  static final String TWO_PROJECTS = "two projects exist";

  /** The listing is read when a lease of a project changes and its slug is not known yet. */
  static final Trigger LEASE_CHANGED =
      Trigger.of("call", "call", "TargetEvents.leaseChanged (a lease of a project changed)");

  static final GoldenInteraction LIST_PROJECTS =
      GoldenInteraction.of(LEASE_CHANGED, TWO_PROJECTS, "listProjects")
          .consumes("entries[].project.id", "entries[].project.slug")
          .anyLength("entries");

  static final ConsumerPact PACT = ConsumerPact.of(CONSUMER, PROJECTS, LIST_PROJECTS);

  @Test
  void theListingNamesEveryProjectByIdAndSlug() {
    PACT.run(
        LIST_PROJECTS,
        (url, recorded) -> {
          List<ProjectListing.Project> projects =
              new HttpProjectListing(
                      QitsHttpClients.of(OpenTelemetry.noop(), CONSUMER),
                      () -> "Bearer contract",
                      url + "/projects/api")
                  .projects();
          assertFalse(projects.isEmpty(), "the listing is read");
          for (ProjectListing.Project project : projects) {
            assertNotNull(project.id(), "id");
            assertNotNull(project.slug(), "slug");
          }
        });
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  @Test
  void everyRowIsRecordedAndReferenced() {
    assertEquals(List.of(LIST_PROJECTS), PACT.recorded());
    PACT.assertEveryInteractionCarriesBothReferences();
  }
}
