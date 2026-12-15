package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** qits-3958: a node's CPUs, read from the inventory frame itself. */
class NodeCpuFrameTest {

  private static TargetFrames frames() {
    TargetFrames frames = new TargetFrames();
    frames.objectMapper = new ObjectMapper();
    return frames;
  }

  @Test
  void theCpusAreReadFromTheNodeFacts() {
    assertEquals(
        new TargetFrames.NodeCpu(24, 3.5),
        frames()
            .cpuOf(
                "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
                    + "\"node\":{\"memoryTotalBytes\":1,\"cpuCount\":24,\"cpuLoad1\":3.5}}"));
    assertEquals(
        new TargetFrames.NodeCpu(8, 0.0),
        frames().cpuOf("{\"node\":{\"cpuCount\":8,\"cpuLoad1\":0}}"));
  }

  @Test
  void aRunnerWithoutThemOrAnUnreadableFrameReportsNone() {
    assertEquals(TargetFrames.NodeCpu.NONE, frames().cpuOf("{\"node\":{\"memoryTotalBytes\":1}}"));
    assertEquals(TargetFrames.NodeCpu.NONE, frames().cpuOf("{\"leases\":[]}"));
    assertEquals(TargetFrames.NodeCpu.NONE, frames().cpuOf("not json"));
    assertEquals(
        new TargetFrames.NodeCpu(null, null),
        frames().cpuOf("{\"node\":{\"cpuCount\":0,\"cpuLoad1\":\"high\"}}"));
  }
}
