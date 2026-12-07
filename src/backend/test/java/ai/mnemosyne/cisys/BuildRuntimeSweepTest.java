/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Labels on created images and the startup sweep of labelled leftovers. */
class BuildRuntimeSweepTest {
  private final List<List<String>> commands = new ArrayList<>();

  private BuildRuntime runtime(String images, String ps) {
    return new BuildRuntime(
        "podman",
        (args, timeout, limit) -> {
          commands.add(List.copyOf(args));
          String joined = String.join(" ", args);
          if (joined.contains("name=^cisys-build-")) {
            return new BuildRuntime.Result(0, false, "c1\n");
          }
          if (joined.contains("label=cisys.build=")) {
            return new BuildRuntime.Result(0, false, "sha256:aaa\n");
          }
          if (joined.contains(" images ")) {
            return new BuildRuntime.Result(0, false, images);
          }
          if (joined.contains(" ps ")) {
            return new BuildRuntime.Result(0, false, ps);
          }
          return new BuildRuntime.Result(0, false, "");
        });
  }

  @Test
  void everyBuildImageCarriesTheBuildAndBuilderLabels() {
    BuildRuntime runtime = runtime("", "");
    List<String> build = runtime.buildCommand(Path.of("Dockerfile"), "tag", new int[6], 7, 42L);
    assertTrue(build.contains("--label=cisys.build=7"), build.toString());
    assertTrue(build.contains("--label=cisys.builder=42"), build.toString());

    List<String> local = runtime.buildCommand(Path.of("Dockerfile"), "tag", new int[6], 7, null);
    assertTrue(local.contains("--label=cisys.build=7"), local.toString());
    assertTrue(
        local.stream().noneMatch(s -> s.contains("cisys.builder")),
        "a local build has no builder identity");
  }

  @Test
  void sweepRemovesOnlyLeftoversOutsideTheRunningSet() {
    String images = "localhost/cisys-build-7:latest\r\nlocalhost/cisys-build-8:latest\r\n";
    String ps = "cisys-build-7-working-container\r\ncisys-build-8-working-container\r\n";
    BuildRuntime runtime = runtime(images, ps);

    runtime.sweep(42L, Set.of(8L));

    String all = commands.toString();
    assertTrue(all.contains("label=cisys.builder=42"), all);
    assertTrue(all.contains("[podman, rmi, -f, localhost/cisys-build-7:latest]"), all);
    assertTrue(all.contains("[podman, rm, -f, cisys-build-7-working-container]"), all);
    assertTrue(
        !all.contains("cisys-build-8:latest"), "an image of a running build must survive: " + all);
    assertTrue(
        !all.contains("[podman, rm, -f, cisys-build-8-working-container]"),
        "a container of a running build survives");
  }

  @Test
  void killRemovesTheBuildByAnchoredNameAndLabel() {
    BuildRuntime runtime =
        new BuildRuntime(
            "podman",
            (args, timeout, limit) -> {
              commands.add(List.copyOf(args));
              String joined = String.join(" ", args);
              if (joined.contains("images")) {
                return new BuildRuntime.Result(0, false, "sha256:ccc\n");
              }
              if (joined.contains(" ps ")) {
                // Defensive check: even if the runtime ignored the anchored filter and listed a
                // different build whose id starts with 9, kill must not remove it.
                return new BuildRuntime.Result(
                    0,
                    false,
                    "cisys-build-9-working-container\ncisys-build-90-working-container\n");
              }
              return new BuildRuntime.Result(0, false, "");
            });

    runtime.kill(9L);

    String all = commands.toString();
    assertTrue(all.contains("name=^cisys-build-9(-|$)"), all);
    assertTrue(all.contains("[podman, rm, -f, cisys-build-9-working-container]"), all);
    assertTrue(
        !all.contains("cisys-build-90-working-container"),
        "a build whose id starts with 9 must not be killed: " + all);
    assertTrue(all.contains("[podman, rmi, -f, sha256:ccc]"), all);
    assertEquals(5, commands.size(), all);
  }

  @Test
  void sweepRemovesContainersBeforeImages() {
    String images = "localhost/cisys-build-7:latest\n";
    String ps = "cisys-build-7-working-container\n";
    BuildRuntime runtime = runtime(images, ps);

    runtime.sweep(42L, Set.of());

    int rmIndex = -1;
    int imagesIndex = -1;
    for (int i = 0; i < commands.size(); i++) {
      String joined = String.join(" ", commands.get(i));
      if (rmIndex < 0 && joined.startsWith("podman rm ")) {
        rmIndex = i;
      }
      if (imagesIndex < 0 && joined.contains(" images ")) {
        imagesIndex = i;
      }
    }
    assertTrue(rmIndex >= 0, commands.toString());
    assertTrue(imagesIndex > rmIndex, "sweep must remove containers before images: " + commands);
  }
}
