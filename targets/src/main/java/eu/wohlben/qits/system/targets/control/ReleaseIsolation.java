package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;

/**
 * <b>Release isolation</b> (qits-3510): a RELEASE request's lease that sees its git store
 * read-only ({@code spec.mountPolicy: GIT_READ_ONLY}) and a command whose secrets reach it as files
 * ({@code secretFiles}). Pure.
 *
 * <p>Both are honoured only by a runner that reports the capability {@code releaseIsolation} in its
 * {@code hello}. A runner before it would ignore either and run the step with less isolation than
 * its owner asked for, so neither is ever sent to one: a door that knows the target refuses 409
 * {@link TargetRefusal#RELEASE_ISOLATION_UNSUPPORTED}, and an allocation pass leaves such a lease
 * QUEUED with {@link #WAITS_FOR_ISOLATION} until its target's runner reports it.
 */
public final class ReleaseIsolation {

  /** The spec member. */
  public static final String MOUNT_POLICY = "mountPolicy";

  /** The capability a runner reports it with: the protocol's own key. */
  public static final String CAPABILITY = SystemRunnerProtocol.Field.RELEASE_ISOLATION;

  /** The queued detail of a lease with a mount policy whose target's runner cannot honour it. */
  static final String WAITS_FOR_ISOLATION = "its runner does not report releaseIsolation yet";

  private ReleaseIsolation() {}

  /** The spec's mount policy, or null for none. The spec was checked at the door. */
  public static MountPolicy mountPolicy(JsonNode spec) {
    JsonNode value = spec == null ? null : spec.get(MOUNT_POLICY);
    if (value == null || value.isNull() || !value.isTextual()) {
      return null;
    }
    try {
      return MountPolicy.valueOf(value.asText());
    } catch (IllegalArgumentException unknown) {
      return null;
    }
  }

  /** {@link #mountPolicy(JsonNode)} of a stored spec's text. */
  public static MountPolicy mountPolicy(String spec) {
    return spec == null ? null : mountPolicy(LeaseSpecs.parse(spec));
  }

  /** Whether {@code target}'s runner reported {@code releaseIsolation: true} in its last hello. */
  public static boolean supported(Target target) {
    if (target == null) {
      return false;
    }
    JsonNode capabilities = LeaseSpecs.parse(target.capabilities);
    JsonNode value = capabilities == null ? null : capabilities.get(CAPABILITY);
    return value != null && value.isBoolean() && value.booleanValue();
  }

  /**
   * 409 {@link TargetRefusal#RELEASE_ISOLATION_UNSUPPORTED} unless {@code target}'s runner reports
   * the capability. {@code what} names what was asked, for the message.
   */
  public static void require(Target target, String what) {
    if (!supported(target)) {
      throw TargetRefusal.conflict(
          TargetRefusal.RELEASE_ISOLATION_UNSUPPORTED,
          what
              + " needs a runner that reports releaseIsolation, and target "
              + (target == null ? "(gone)" : target.name)
              + "'s does not"
              + (target == null || target.runnerVersion == null
                  ? ""
                  : " (it runs " + target.runnerVersion + ")")
              + "; it is never sent to a runner that would ignore it");
    }
  }
}
