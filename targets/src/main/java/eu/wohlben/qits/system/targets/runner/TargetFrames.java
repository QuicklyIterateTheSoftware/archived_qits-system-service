package eu.wohlben.qits.system.targets.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.runner.protocol.RunnerCodec;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import eu.wohlben.qits.system.targets.control.LeaseSpecs;
import eu.wohlben.qits.system.targets.control.ReleaseIsolation;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.systemrunner.protocol.Adopt;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.ImageBuild;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCodec;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerMessage;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The bridge between a runner frame and its JSON text — qits-workspaces-service's {@code
 * WorkspaceRunnerMessageCodec} for this socket: qits-runner-protocol's {@link RunnerCodec} for the
 * lifecycle frames, handing every other {@code type} to qits-system-runner-protocol's {@link
 * SystemRunnerCodec}. The wire is spelled in the protocol jars and never here; this class only
 * bolts on Jackson, and turns the allocator's {@link TargetAllocation.EstateView} and a stored spec
 * into the protocol's records.
 */
@ApplicationScoped
public class TargetFrames {

  static final RunnerCodec<SystemRunnerMessage> CODEC =
      new RunnerCodec<>(SystemRunnerProtocol.VOCABULARY, new SystemRunnerCodec());

  @Inject ObjectMapper objectMapper;

  public String encode(RunnerMessage message) {
    try {
      return objectMapper.writeValueAsString(CODEC.encode(message));
    } catch (Exception e) {
      throw new IllegalStateException("Failed to encode a system-runner frame", e);
    }
  }

  /**
   * The {@code estate} frame's JSON text for an estate the allocator read: the protocol jar's own
   * encoding of {@link #estate}, {@code warmImages} (qits-1692), {@code workVolumes} and the RELEASE
   * slot type (qits-3371) included. The pinned jar spells all three (qits-3408); nothing is added
   * to its frame here.
   */
  public String encodeEstate(TargetAllocation.EstateView view) {
    return encode(estate(view));
  }

  @SuppressWarnings("unchecked")
  /**
   * A node's CPUs as an inventory frame carries them ({@code node.cpuCount}, {@code node.cpuLoad1},
   * qits-3958), each null when absent or not a number. Read from the frame itself, so a protocol
   * jar older than the runner's fields still sees them; nothing throws.
   */
  public record NodeCpu(Integer cores, Double load) {
    public static final NodeCpu NONE = new NodeCpu(null, null);
  }

  /** {@link NodeCpu} of an inventory frame. */
  public NodeCpu cpuOf(String json) {
    try {
      Object node = objectMapper.readValue(json, Map.class).get("node");
      if (!(node instanceof Map<?, ?> facts)) {
        return NodeCpu.NONE;
      }
      Integer cores =
          facts.get("cpuCount") instanceof Number n && n.intValue() > 0 ? n.intValue() : null;
      Double load =
          facts.get("cpuLoad1") instanceof Number n && n.doubleValue() >= 0
              ? n.doubleValue()
              : null;
      return new NodeCpu(cores, load);
    } catch (Exception unreadable) {
      return NodeCpu.NONE;
    }
  }

  public RunnerMessage decode(String json) {
    try {
      return CODEC.decode(objectMapper.readValue(json, Map.class));
    } catch (Exception e) {
      throw new IllegalArgumentException("Failed to decode a system-runner frame", e);
    }
  }

  /**
   * The {@code estate} frame for an estate the allocator read. {@code workVolume} is the lease's
   * WORK KEY: the runner derives {@code qits-system-runner-work-<workKey>-<id8>} itself, or mounts
   * {@code adopt.volume}, which an adopted lease carries for its whole life.
   *
   * <p>An {@code ENDED} entry carries no spec and no spec hash (qits-3371). The runner only removes
   * its container, by the lease id, and the protocol allows both to be null there. A spec can be
   * large: a release step's script is about 24 KB. Failed leases stay in the estate until their
   * owner ends them, and with their specs ten of them filled the runner's 256 KiB message limit.
   */
  public Estate estate(TargetAllocation.EstateView view) {
    List<LeaseEntry> leases = new ArrayList<>();
    for (TargetAllocation.EstateEntry entry : view.leases()) {
      JsonNode adopt = LeaseSpecs.parse(entry.adopt());
      DesiredState desired = DesiredState.valueOf(entry.desired());
      boolean running = desired == DesiredState.RUNNING;
      leases.add(
          new LeaseEntry(
              entry.leaseId().toString(),
              SlotType.valueOf(entry.slotType().name()),
              desired,
              running && entry.spec() != null ? spec(LeaseSpecs.parse(entry.spec())) : null,
              running ? entry.specHash() : null,
              entry.workKey(),
              adopt == null
                  ? null
                  : new Adopt(text(adopt, "container"), text(adopt, "volume")),
              entry.generation(),
              running ? entry.memory() : null,
              entry.role(),
              repository(entry),
              running ? imageBuild(entry) : null));
    }
    return new Estate(
        leases, view.purges(), new ArrayList<>(view.warmImages()), new ArrayList<>(view.workVolumes()));
  }

  /**
   * A RELEASE lease's repository as the protocol's {@link LeaseRepository} (qits-3545), or an image
   * build's, which the runner then builds from git (qits-3952): the lease's
   * own project and the name {@code Leases.requireRepository} checked. Null on any other type,
   * without both, or for one the protocol cannot hold: the lease then runs without the mirror's
   * objects, and the estate still goes out.
   */
  static LeaseRepository repository(TargetAllocation.EstateEntry entry) {
    if ((entry.slotType() != eu.wohlben.qits.system.targets.entity.SlotType.RELEASE
            && entry.slotType() != eu.wohlben.qits.system.targets.entity.SlotType.IMAGE_BUILD)
        || entry.projectId() == null
        || entry.repository() == null) {
      return null;
    }
    try {
      return new LeaseRepository(entry.projectId().toString(), entry.repository());
    } catch (IllegalArgumentException unheld) {
      return null;
    }
  }

  /**
   * An IMAGE_BUILD lease's build specification as the protocol's {@link ImageBuild} (qits-3379).
   */
  static ImageBuild imageBuild(TargetAllocation.EstateEntry entry) {
    if (entry.slotType() != eu.wohlben.qits.system.targets.entity.SlotType.IMAGE_BUILD
        || entry.imageBuild() == null) {
      return null;
    }
    try {
      return parseImageBuild(LeaseSpecs.parse(entry.imageBuild()));
    } catch (IllegalArgumentException unheld) {
      return null;
    }
  }

  /** Parses and validates a JSON {@code imageBuild} object into the runner protocol record. */
  public static ImageBuild parseImageBuild(JsonNode node) {
    if (node == null || !node.isObject()) {
      throw new IllegalArgumentException("imageBuild must be a JSON object");
    }
    Map<String, String> buildArgs = new LinkedHashMap<>();
    JsonNode argsNode = node.get("buildArgs");
    if (argsNode != null && !argsNode.isNull()) {
      if (!argsNode.isObject()) {
        throw new IllegalArgumentException("imageBuild.buildArgs must be a JSON object of strings");
      }
      argsNode
          .fields()
          .forEachRemaining(
              e -> {
                if (!e.getValue().isValueNode() || e.getValue().isNull()) {
                  throw new IllegalArgumentException(
                      "imageBuild.buildArgs." + e.getKey() + " must be a string");
                }
                buildArgs.put(e.getKey(), e.getValue().asText());
              });
    }
    List<String> tags = new ArrayList<>();
    JsonNode tagsNode = node.get("tags");
    if (tagsNode != null && !tagsNode.isNull()) {
      if (!tagsNode.isArray()) {
        throw new IllegalArgumentException("imageBuild.tags must be a JSON array of strings");
      }
      for (JsonNode tag : tagsNode) {
        if (!tag.isTextual()) {
          throw new IllegalArgumentException("imageBuild.tags must be a JSON array of strings");
        }
        tags.add(tag.asText());
      }
    }
    boolean push = node.hasNonNull("push") && node.get("push").asBoolean();
    boolean cacheInline = node.hasNonNull("cacheInline") && node.get("cacheInline").asBoolean();
    return new ImageBuild(
        text(node, "worktree"),
        text(node, "context"),
        text(node, "dockerfileDir"),
        text(node, "dockerfile"),
        text(node, "target"),
        text(node, "image"),
        push,
        text(node, "outputDir"),
        buildArgs,
        tags,
        text(node, "cacheFrom"),
        cacheInline);
  }

  /**
   * A stored spec as the protocol's {@link LeaseSpec}. The spec was checked into this shape at the
   * door ({@link LeaseSpecs#require}); this is the reading of it.
   */
  public static LeaseSpec spec(JsonNode spec) {
    Map<String, String> env = new LinkedHashMap<>();
    JsonNode envNode = spec.get("env");
    if (envNode != null && envNode.isObject()) {
      envNode.fields().forEachRemaining(e -> env.put(e.getKey(), e.getValue().asText()));
    }
    JsonNode user = spec.get("user");
    JsonNode limits = spec.get("limits");
    Limits bounds = Limits.NONE;
    if (limits != null && limits.isObject()) {
      bounds =
          new Limits(
              text(limits, "memory"),
              text(limits, "memorySwap"),
              limits.hasNonNull("pidsLimit") ? limits.get("pidsLimit").asLong() : null,
              text(limits, "cpus"),
              limits.hasNonNull("oomScoreAdj") ? limits.get("oomScoreAdj").asInt() : null);
    }
    // qits-3510: a RELEASE request's mount policy, checked at the door; absent is none, and the
    // pass places such a lease only where the runner reports releaseIsolation
    return new LeaseSpec(
        spec.get("image").asText(),
        env,
        user == null || user.isNull() ? null : user.asText(),
        bounds,
        ReleaseIsolation.mountPolicy(spec));
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }
}
