package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.systemrunner.protocol.ImageBuild;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link TargetFrames#parseImageBuild}: the build's tags and cache options reach the runner. */
class ParseImageBuildTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static JsonNode json(String body) throws Exception {
    return JSON.readTree(body);
  }

  private static final String BASE =
      "\"worktree\":\"worktrees/fold\",\"context\":\".\",\"dockerfileDir\":\"docker\"";

  @Test
  void newFieldsAreParsed() throws Exception {
    ImageBuild build =
        TargetFrames.parseImageBuild(
            json(
                "{"
                    + BASE
                    + ",\"image\":\"registry.example/app:1\",\"push\":true,"
                    + "\"tags\":[\"registry.example/app:latest\"],"
                    + "\"cacheFrom\":\"registry.example/app:cache\",\"cacheInline\":true}"));
    assertEquals(List.of("registry.example/app:latest"), build.tags());
    assertEquals("registry.example/app:cache", build.cacheFrom());
    assertTrue(build.cacheInline());
  }

  @Test
  void absentFieldsDefault() throws Exception {
    ImageBuild build = TargetFrames.parseImageBuild(json("{" + BASE + "}"));
    assertEquals(List.of(), build.tags());
    assertNull(build.cacheFrom());
    assertFalse(build.cacheInline());
    ImageBuild nulls =
        TargetFrames.parseImageBuild(
            json("{" + BASE + ",\"tags\":null,\"cacheFrom\":null,\"cacheInline\":null}"));
    assertEquals(List.of(), nulls.tags());
    assertFalse(nulls.cacheInline());
  }

  @Test
  void tagsThatAreNotAnArrayOfStringsAreRefused() throws Exception {
    for (String tags : List.of("\"a:b\"", "{\"a\":\"b\"}", "[1]", "[null]", "[[\"a\"]]")) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> TargetFrames.parseImageBuild(json("{" + BASE + ",\"tags\":" + tags + "}")),
              tags);
      assertEquals("imageBuild.tags must be a JSON array of strings", e.getMessage());
    }
  }

  @Test
  void tagsWithoutPushAreRefusedByTheRecord() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TargetFrames.parseImageBuild(
                json(
                    "{"
                        + BASE
                        + ",\"image\":\"registry.example/app:1\",\"push\":false,"
                        + "\"tags\":[\"registry.example/app:latest\"]}")));
  }
}
