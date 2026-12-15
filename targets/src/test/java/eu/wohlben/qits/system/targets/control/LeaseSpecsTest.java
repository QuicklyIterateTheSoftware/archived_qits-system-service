package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.system.targets.entity.SlotType;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link LeaseSpecs} and {@link OwnerIdentity#application(String, String)}: pure rules. */
class LeaseSpecsTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final Map<String, String> IMAGES =
      Map.of(
          "ci", "registry.qits.example.eu/qits/build-images/ci-slot",
          "workspace", "registry.qits.example.eu/qits/workspace",
          "desk", "registry.qits.example.eu/qits/project-agent",
          "agent", "registry.qits.example.eu/qits/agent");

  @Test
  void anImageMustBeItsTypesRepositoryNotASibling() {
    String prefix = IMAGES.get("workspace");
    assertTrue(LeaseSpecs.allowed(prefix + ":2026.1", prefix));
    assertTrue(LeaseSpecs.allowed(prefix + "@sha256:abc", prefix));
    assertTrue(LeaseSpecs.allowed(prefix, prefix));
    assertFalse(LeaseSpecs.allowed(prefix + "-editor:1", prefix));
    assertFalse(LeaseSpecs.allowed("docker.io/library/alpine:3", prefix));
  }

  @Test
  void aSpecIsCheckedAgainstItsType() throws Exception {
    LeaseSpecs.require(
        JSON.readTree("{\"image\":\"registry.qits.example.eu/qits/project-agent:1\"}"),
        SlotType.DESK,
        IMAGES);
    TargetRefusal refused =
        assertThrows(
            TargetRefusal.class,
            () ->
                LeaseSpecs.require(
                    JSON.readTree("{\"image\":\"registry.qits.example.eu/qits/workspace:1\"}"),
                    SlotType.DESK,
                    IMAGES));
    assertEquals(TargetRefusal.IMAGE_NOT_ALLOWED, refused.code());
    LeaseSpecs.require(
        JSON.readTree("{\"image\":\"registry.qits.example.eu/qits/agent:1\"}"),
        SlotType.AGENT,
        IMAGES);
    // The agent's repository is its own: a desk's image is not an agent's, nor the reverse.
    TargetRefusal deskAsAgent =
        assertThrows(
            TargetRefusal.class,
            () ->
                LeaseSpecs.require(
                    JSON.readTree("{\"image\":\"registry.qits.example.eu/qits/project-agent:1\"}"),
                    SlotType.AGENT,
                    IMAGES));
    assertEquals(TargetRefusal.IMAGE_NOT_ALLOWED, deskAsAgent.code());
    assertThrows(
        TargetRefusal.class,
        () ->
            LeaseSpecs.require(
                JSON.readTree("{\"image\":\"registry.qits.example.eu/qits/agent:1\"}"),
                SlotType.DESK,
                IMAGES));
    assertThrows(TargetRefusal.class, () -> LeaseSpecs.require(JSON.readTree("[]"), SlotType.CI, IMAGES));
    assertThrows(
        TargetRefusal.class,
        () ->
            LeaseSpecs.require(
                JSON.readTree(
                    "{\"image\":\"registry.qits.example.eu/qits/workspace:1\",\"env\":{\"A\":{}}}"),
                SlotType.WORKSPACE,
                IMAGES));
  }

  @Test
  void theHashIsTheCanonicalForms() throws Exception {
    assertEquals(
        LeaseSpecs.hash(JSON.readTree("{\"a\":1,\"b\":{\"d\":2,\"c\":3}}")),
        LeaseSpecs.hash(JSON.readTree("{\"b\":{\"c\":3,\"d\":2},\"a\":1}")));
    assertFalse(
        LeaseSpecs.hash(JSON.readTree("{\"a\":1}")).equals(LeaseSpecs.hash(JSON.readTree("{\"a\":2}"))));
  }

  @Test
  void theOwnerIsTheClientIdWithoutItsEnvironment() {
    assertEquals("qits-ci", OwnerIdentity.application("dev-qits-ci", "dev"));
    assertEquals("qits-workspaces", OwnerIdentity.application("prod-qits-workspaces", "prod"));
    assertEquals("qits-projects", OwnerIdentity.application("qits-projects", "dev"));
    assertEquals("qits-agents", OwnerIdentity.application("dev-qits-agents", "dev"));
    assertEquals("dev-", OwnerIdentity.application("dev-", "dev"));
    assertEquals(null, OwnerIdentity.application(" ", "dev"));
  }

  @Test
  void aRedactedSpecKeepsEveryEnvKeyAndNoEnvValue() throws Exception {
    String text =
        "{\"image\":\"registry.qits.example.eu/qits/workspace:1\",\"user\":\"1000:1000\","
            + "\"limits\":{\"memory\":\"4g\"},"
            + "\"env\":{\"QITS_TOKEN\":\"qits_tok_secret\",\"PORT\":8080}}";
    var spec = JSON.readTree(text);

    var redacted = LeaseSpecs.redacted(spec);

    assertEquals(LeaseSpecs.REDACTED, redacted.get("env").get("QITS_TOKEN").asText());
    assertEquals(LeaseSpecs.REDACTED, redacted.get("env").get("PORT").asText());
    assertEquals(2, redacted.get("env").size());
    assertEquals(spec.get("image"), redacted.get("image"));
    assertEquals(spec.get("user"), redacted.get("user"));
    assertEquals(spec.get("limits"), redacted.get("limits"));
    assertFalse(LeaseSpecs.text(redacted).contains("qits_tok_secret"));
    assertEquals(JSON.readTree(text), spec, "the input is not touched");
    assertEquals("qits_tok_secret", spec.get("env").get("QITS_TOKEN").asText());
  }

  @Test
  void aSpecWithoutEnvRedactsToItself() throws Exception {
    assertEquals(null, LeaseSpecs.redacted(null));
    var bare = JSON.readTree("{\"image\":\"a:1\"}");
    assertEquals(bare, LeaseSpecs.redacted(bare));
    var nullEnv = JSON.readTree("{\"image\":\"a:1\",\"env\":null}");
    assertEquals(nullEnv, LeaseSpecs.redacted(nullEnv));
  }

  // --- qits-3510: a RELEASE request's mount policy ------------------------------------------------

  private static final Map<String, String> RELEASE_IMAGES =
      Map.of(
          "release", "registry.qits.example.eu/qits/release",
          "ci", "registry.qits.example.eu/qits/build-images/ci-slot");

  private static String releaseSpec(String mountPolicy) {
    return "{\"image\":\"registry.qits.example.eu/qits/release:1\",\"env\":{\"QITS_TOKEN\":\"t\"},"
        + "\"user\":\"1000\""
        + (mountPolicy == null ? "" : ",\"mountPolicy\":" + mountPolicy)
        + "}";
  }

  @Test
  void aReleaseRequestLeaseTakesAReadOnlyGitStoreAndKeepsItInItsSpecAndHash() throws Exception {
    var spec =
        LeaseSpecs.require(
            JSON.readTree(releaseSpec("\"GIT_READ_ONLY\"")), SlotType.RELEASE, RELEASE_IMAGES);
    assertEquals("GIT_READ_ONLY", spec.get("mountPolicy").asText());
    assertEquals(
        eu.wohlben.qits.systemrunner.protocol.MountPolicy.GIT_READ_ONLY,
        ReleaseIsolation.mountPolicy(spec));
    var without = LeaseSpecs.require(JSON.readTree(releaseSpec(null)), SlotType.RELEASE, RELEASE_IMAGES);
    assertFalse(LeaseSpecs.hash(spec).equals(LeaseSpecs.hash(without)), "a policy is part of the hash");
  }

  /**
   * A spec without a mount policy hashes exactly as it did before qits-3510 (the hash is pinned
   * here), and an explicit null is no policy: the member is dropped, so its hash is the same.
   */
  @Test
  void aSpecWithoutAMountPolicyHashesAsBeforeAndANullOneIsDropped() throws Exception {
    String before = "7e9c85b509469a5d82285f2f1716a1165658e47143c8cd200bd866623e0586f9";
    var absent = LeaseSpecs.require(JSON.readTree(releaseSpec(null)), SlotType.RELEASE, RELEASE_IMAGES);
    var nulled =
        LeaseSpecs.require(JSON.readTree(releaseSpec("null")), SlotType.RELEASE, RELEASE_IMAGES);
    assertEquals(before, LeaseSpecs.hash(absent));
    assertEquals(before, LeaseSpecs.hash(nulled));
    assertFalse(nulled.has("mountPolicy"));
    assertEquals(null, ReleaseIsolation.mountPolicy(absent));
  }

  @Test
  void aMountPolicyIsRefusedOnAPreparerOnOtherTypesAndForAnUnknownValue() throws Exception {
    var policy = JSON.readTree(releaseSpec("\"GIT_READ_ONLY\""));
    TargetRefusal preparer =
        assertThrows(
            TargetRefusal.class,
            () -> LeaseSpecs.require(policy, SlotType.RELEASE, RELEASE_IMAGES, true));
    assertEquals(400, preparer.status());
    assertEquals(TargetRefusal.MOUNT_POLICY_NOT_ALLOWED, preparer.code());
    TargetRefusal ci =
        assertThrows(
            TargetRefusal.class,
            () ->
                LeaseSpecs.require(
                    JSON.readTree(
                        "{\"image\":\"registry.qits.example.eu/qits/build-images/ci-slot:1\","
                            + "\"mountPolicy\":\"GIT_READ_ONLY\"}"),
                    SlotType.CI,
                    RELEASE_IMAGES));
    assertEquals(TargetRefusal.MOUNT_POLICY_NOT_ALLOWED, ci.code());
    TargetRefusal imageBuild =
        assertThrows(
            TargetRefusal.class,
            () -> LeaseSpecs.require(policy, SlotType.IMAGE_BUILD, RELEASE_IMAGES));
    assertEquals(TargetRefusal.MOUNT_POLICY_NOT_ALLOWED, imageBuild.code());
    for (String bad : new String[] {"\"git_read_only\"", "\"RW\"", "true", "{}"}) {
      TargetRefusal refused =
          assertThrows(
              TargetRefusal.class,
              () ->
                  LeaseSpecs.require(
                      JSON.readTree(releaseSpec(bad)), SlotType.RELEASE, RELEASE_IMAGES));
      assertEquals(400, refused.status(), bad);
    }
  }
}
