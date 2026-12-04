package kvstore.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pipe each tests/<name>.in to stdin and check that the program's stdout matches tests<name>.out
 * exactly.
 *
 * <p>The test runner automagically provides a temp dir to run the test in, so each has a separate
 * data.db.
 */
class StdioTest {
  private static final Path CASES = Path.of("tests");

  @TestFactory
  List<DynamicTest> cases(@TempDir Path tmp) throws Exception {
    try (Stream<Path> files = Files.list(CASES)) {
      return files
          .map(f -> f.getFileName().toString())
          .filter(f -> f.endsWith(".in"))
          .map(f -> f.substring(0, f.length() - ".in".length()))
          .map(name -> DynamicTest.dynamicTest(name, () -> check(tmp.resolve(name), name)))
          .toList();
    }
  }

  private static void check(Path dir, String name) throws Exception {
    Process p =
        new ProcessBuilder(
                ProcessHandle.current().info().command().orElseThrow(),
                "-cp",
                Path.of("target", "classes").toAbsolutePath().toString(),
                Main.class.getName())
            .directory(Files.createDirectory(dir).toFile())
            .redirectInput(CASES.resolve(name + ".in").toFile())
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start();
    String expected = new String(p.getInputStream().readAllBytes());
    assertEquals(Files.readString(CASES.resolve(name + ".out")), expected);
  }
}
