package ch.chillcode.sonar.quality.mutation.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The outcomes and shapes the small real reports of {@link ToolReportsTest} do not hold. */
class ToolStatusesTest {

  private final MutationReportParser parser = new MutationReportParser();

  private NormalizedMutationReport parse(String text) throws IOException {
    return parser.parse(text.getBytes(StandardCharsets.UTF_8), "report");
  }

  private static String elements(String head, String path, String language) {
    return """
        {"schemaVersion": "2", %s "files": {"%s": {"language": "%s", "mutants": [
          {"id": "1", "mutatorName": "Equality", "replacement": "!=", "status": "Killed"}]}}}
        """
        .formatted(head, path, language);
  }

  @ParameterizedTest
  @CsvSource({
    "Stryker4s, scala, stryker4s, scala",
    "Infection, php, infection, php",
    "Mull, cpp, mull, cpp",
    "Stryker.NET, cs, stryker-net, csharp",
    "StrykerJS, typescript, stryker, typescript",
    "Somebody else, rust, stryker, typescript"
  })
  void namesTheToolOfAnElementsReportFromItsFramework(
      String framework, String fileLanguage, String tool, String language) throws IOException {
    String head = "\"framework\": {\"name\": \"%s\"},".formatted(framework);

    NormalizedMutationReport report = parse(elements(head, "src/a", fileLanguage));

    assertEquals(tool, report.getTool());
    assertEquals(language, report.getLanguage());
  }

  @ParameterizedTest
  @CsvSource({
    "/w/Clamp, /w/Clamp/Range.cs, Range.cs",
    "/w/Clamp/, /w/Clamp/Range.cs, Range.cs",
    "/w/Clamp, /w/Clamping/Range.cs, /w/Clamping/Range.cs",
    "/w/Clamp, src/Range.cs, src/Range.cs"
  })
  void listsAFileRelativeToTheProjectRoot(String projectRoot, String path, String shown)
      throws IOException {
    String head = "\"projectRoot\": \"%s\",".formatted(projectRoot);

    assertEquals(shown, parse(elements(head, path, "cs")).getFiles().get(0).getPath());
  }

  @Test
  void listsAWindowsFileRelativeToTheProjectRoot() throws IOException {
    NormalizedMutationReport report =
        parse(
            elements(
                "\"projectRoot\": \"C:\\\\w\\\\Clamp\",", "C:\\\\w\\\\Clamp\\\\Range.cs", "cs"));

    assertEquals("Range.cs", report.getFiles().get(0).getPath());
  }

  @ParameterizedTest
  @CsvSource({
    "KILLED, KILLED",
    "LIVED, SURVIVED",
    "NOT COVERED, NO_COVERAGE",
    "TIMED OUT, TIMEOUT",
    "RUN TIMED OUT, TIMEOUT",
    "NOT VIABLE, COMPILE_ERROR",
    "ERRORED, RUNTIME_ERROR",
    "SKIPPED, IGNORED",
    "FLAKY, IGNORED",
    "RUNNABLE, UNKNOWN"
  })
  void readsEveryStatusOfGremlins(String gremlins, String status) {
    assertEquals(status, GremlinsParser.statusOf(gremlins));
  }

  @Test
  void readsAGremlinsReportWithoutIdsAndEndPositions() throws IOException {
    MutationMutant mutant =
        parse(
                """
                {"go_module": "example.com/m", "files": [{"file_name": "a.go", "mutations": [
                  {"line": 10, "column": 8, "type": "CONDITIONALS_NEGATION", "status": "LIVED"}]}]}
                """)
            .getMutants()
            .get(0);

    assertEquals("a.go:10:8:CONDITIONALS_NEGATION", mutant.getId());
    assertEquals(10, mutant.getLocation().getEnd().getLine());
    assertEquals(8, mutant.getLocation().getEnd().getColumn());
  }

  @Test
  void readsEveryListOfInfection() throws IOException {
    String mutant =
        """
        [{"id": "a", "mutator": {"mutatorName": "Plus", "originalFilePath": "/w/src/A.php",
          "originalStartLine": 9}, "diff": "@@ @@\\n-a + b\\n+a - b"}]
        """;

    List<MutationMutant> mutants =
        parse(
                """
                {"stats": {"msi": 75}, "escaped": %1$s, "timeouted": %1$s, "killed": %1$s,
                 "killedByStaticAnalysis": %1$s, "errored": %1$s, "syntaxErrors": %1$s,
                 "uncovered": %1$s, "ignored": %1$s}
                """
                    .formatted(mutant))
            .getMutants();

    assertEquals(
        List.of(
            "SURVIVED:",
            "TIMEOUT:",
            "KILLED:",
            "KILLED:killed by static analysis",
            "KILLED:error",
            "KILLED:syntax error",
            "NO_COVERAGE:",
            "IGNORED:"),
        mutants.stream().map(m -> m.getStatus() + ":" + m.getStatusReason()).toList());
    assertEquals("a - b", mutants.get(0).getReplacement());
    assertEquals(9, mutants.get(0).getLocation().getEnd().getLine());
  }

  private static String cosmicRay(String result) {
    return """
        [{"job_id": "1", "mutations": [{"module_path": "pkg\\\\a.py", "operator_name": "core/Add",\
         "start_pos": [2, 4], "end_pos": [3, 6]}]}, %s]
        """
        .formatted(result);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "normal | survived | '' | SURVIVED",
        "normal | killed | F | KILLED",
        "normal | killed | timeout | TIMEOUT",
        "exception | incompetent | Traceback | RUNTIME_ERROR",
        "abnormal | incompetent | '' | RUNTIME_ERROR",
        "skipped | | '' | IGNORED",
        "no-test | | '' | IGNORED"
      })
  void readsEveryOutcomeOfCosmicRay(String worker, String test, String output, String status)
      throws IOException {
    String outcome = test == null ? "null" : "\"" + test + "\"";
    String result =
        "{\"worker_outcome\": \"%s\", \"test_outcome\": %s, \"output\": \"%s\", \"diff\": null}"
            .formatted(worker, outcome, output);

    MutationMutant mutant = parse(cosmicRay(result)).getMutants().get(0);

    assertEquals(status, mutant.getStatus());
    assertEquals("pkg/a.py", mutant.getFilePath());
    assertEquals(3, mutant.getLocation().getEnd().getLine());
    assertEquals(6, mutant.getLocation().getEnd().getColumn());
  }

  @Test
  void refusesACosmicRaySessionThatDidNotFinish() throws IOException {
    String killed = "{\"worker_outcome\": \"normal\", \"test_outcome\": \"killed\"}";
    NormalizedMutationReport report = parse(cosmicRay(killed) + "\n" + cosmicRay("null"));

    assertEquals(2, report.getSummary().getTotal());
    assertEquals(
        List.of(
            "1 mutant has a status outside the documented list (UNKNOWN 1), first in pkg/a.py:"
                + " the run did not finish or the report is not normalized"),
        MutationReportGuard.problems(report));
  }

  @ParameterizedTest
  @ValueSource(strings = {"[]", "[1, 2]", "[{\"job_id\": \"1\"}]"})
  void refusesAListThatIsNoCosmicRayDump(String json) {
    IOException ex = assertThrows(IOException.class, () -> parse(json));

    assertEquals("Unknown mutation report format", ex.getMessage());
  }

  @Test
  void refusesABlankReport() {
    assertThrows(IOException.class, () -> parse("["));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"stats\": {}, \"escaped\": []}",
        "{\"stats\": {\"msi\": 1}}",
        "{\"go_module\": \"m\"}"
      })
  void needsEveryKeyThatMarksAToolsReport(String json) {
    IOException ex = assertThrows(IOException.class, () -> parse(json));

    assertEquals("Unknown mutation report format", ex.getMessage());
  }

  @Test
  void acceptsACargoMutantsReportWithUnviableMutants() throws IOException {
    String outcome =
        """
        {"scenario": {"Mutant": {"name": "%1$s", "file": "src/a.rs", "genre": "FnValue",
          "replacement": "0", "span": {}}}, "summary": "%1$s"}
        """;
    NormalizedMutationReport report =
        parse(
            "{\"cargo_mutants_version\": \"27.0.0\", \"outcomes\": [%s, %s]}"
                .formatted(outcome.formatted("CaughtMutant"), outcome.formatted("Unviable")));

    assertEquals("COMPILE_ERROR", report.getMutants().get(1).getStatus());
    assertEquals(100.0, report.getSummary().getScore(), 1e-9);
    assertEquals(List.of(), MutationReportGuard.problems(report));
  }
}
