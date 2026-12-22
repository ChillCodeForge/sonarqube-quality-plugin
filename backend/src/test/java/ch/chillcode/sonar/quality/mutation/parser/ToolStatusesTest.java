package ch.chillcode.sonar.quality.mutation.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
  @CsvSource(
      delimiter = '|',
      value = {
        "Mull | RuntimeError | KILLED | crashed",
        "Mull | Killed | KILLED | ''",
        "Mull | Survived | SURVIVED | ''",
        "StrykerJS | RuntimeError | RUNTIME_ERROR | ''"
      })
  void readsACrashAsAKillForMullOnly(
      String framework, String elementsStatus, String status, String reason) throws IOException {
    String head = "\"framework\": {\"name\": \"%s\"},".formatted(framework);
    String report = elements(head, "src/a.cpp", "cpp").replace("Killed", elementsStatus);

    MutationMutant mutant = parse(report).getMutants().get(0);

    assertEquals(status, mutant.getStatus());
    assertEquals(reason, mutant.getStatusReason());
  }

  @Test
  void scoresAndAcceptsAMullReportWithManyCrashes() throws IOException {
    String mutant = "{\"id\": \"1\", \"mutatorName\": \"M\", \"status\": \"%s\"}";
    List<String> mutants = new ArrayList<>();
    mutants.addAll(Collections.nCopies(14, mutant.formatted("Killed")));
    mutants.addAll(Collections.nCopies(3, mutant.formatted("RuntimeError")));
    mutants.addAll(Collections.nCopies(3, mutant.formatted("Survived")));

    NormalizedMutationReport report =
        parse(
            """
            {"schemaVersion": "2", "framework": {"name": "Mull"}, "files": {"a.cpp": {
              "language": "cpp", "mutants": [%s]}}}
            """
                .formatted(String.join(",", mutants)));

    assertEquals(85.0, report.getSummary().getScore(), 1e-9);
    assertEquals(List.of(), MutationReportGuard.problems(report));
  }

  @ParameterizedTest
  @CsvSource({"bin/a.sh, shell", "lib/b.dart, dart", "bin/run, unknown"})
  void namesTheLanguageOfAnElementsReportOfMutationTestByItsFiles(String path, String language)
      throws IOException {
    NormalizedMutationReport report =
        parse(elements("\"framework\": {\"name\": \"mutation-test\"},", path, "any"));

    assertEquals("mutation-test", report.getTool());
    assertEquals(language, report.getLanguage());
    assertEquals(language, report.getFiles().get(0).getLanguage());
  }

  @Test
  void readsAnElementsReportOfMutationTestWithoutFiles() throws IOException {
    NormalizedMutationReport report =
        parse(
            "{\"schemaVersion\": \"2\", \"framework\": {\"name\": \"mutation-test\"}, \"files\": {}}");

    assertEquals("unknown", report.getLanguage());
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
  void readsBothPositionsOfGremlins() throws IOException {
    MutationMutant mutant =
        parse(
                """
                {"go_module": "example.com/m", "files": [{"file_name": "a.go", "mutations": [
                  {"line": 10, "column": 8, "end_line": 12, "end_column": 3, "type": "X",
                   "status": "LIVED"}]}]}
                """)
            .getMutants()
            .get(0);

    assertEquals(10, mutant.getLocation().getStart().getLine());
    assertEquals(8, mutant.getLocation().getStart().getColumn());
    assertEquals(12, mutant.getLocation().getEnd().getLine());
    assertEquals(3, mutant.getLocation().getEnd().getColumn());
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
    assertEquals(2, mutant.getLocation().getStart().getLine());
    assertEquals(5, mutant.getLocation().getStart().getColumn());
    assertEquals(3, mutant.getLocation().getEnd().getLine());
    assertEquals(7, mutant.getLocation().getEnd().getColumn());
  }

  @Test
  void keepsAMissingCosmicRayColumnMissing() throws IOException {
    String killed = "{\"worker_outcome\": \"normal\", \"test_outcome\": \"killed\"}";
    MutationMutant mutant =
        parse(cosmicRay(killed).replace("[2, 4]", "[2]").replace("[3, 6]", "[3]"))
            .getMutants()
            .get(0);

    assertEquals(0, mutant.getLocation().getStart().getColumn());
    assertEquals(0, mutant.getLocation().getEnd().getColumn());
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

  private static String mutationTest(String cases) {
    return """
        <?xml version="1.0"?>
        <testsuites><testsuite id="0" name="and"><properties>
          <property name="version" value="mutation-test version: 1.8.1"/>
          <property name="test_runner" value="mutation_test"/></properties>
          %s
        </testsuite></testsuites>
        """
        .formatted(cases);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "'' | KILLED | ''",
        "<failure type='undetected'>&#10;Line: 7&#10;Mutation:   a -o b&#10;</failure> | SURVIVED | a -o b",
        "<error type='timeout'>&#10;Mutation: c&#10;</error> | TIMEOUT | c",
        "<error type='not covered by tests'>&#10;Mutation: d&#10;</error> | NO_COVERAGE | d",
        "<error type='crash'>no label</error> | UNKNOWN | ''"
      })
  void readsEveryOutcomeOfMutationTest(String outcome, String status, String replacement)
      throws IOException {
    MutationMutant mutant =
        parse(
                mutationTest(
                    "<testcase name=\"Line7_and_then_0\" classname=\"bin\\a.sh\">%s</testcase>"
                        .formatted(outcome)))
            .getMutants()
            .get(0);

    assertEquals(status, mutant.getStatus());
    assertEquals(replacement, mutant.getReplacement());
    assertEquals("and_then", mutant.getMutatorName());
    assertEquals("bin/a.sh", mutant.getFilePath());
    assertEquals(7, mutant.getLocation().getStart().getLine());
  }

  @Test
  void namesTheLanguageOfEveryFileOfMutationTest() throws IOException {
    NormalizedMutationReport report =
        parse(
            mutationTest(
                """
                <testcase name="Line1_and_0" classname="bin/a.bash"/>
                <testcase name="Line2_and_0" classname="lib/b.dart"/>
                <testcase name="odd" classname="v1.2/run"/>
                """));

    assertEquals("shell", report.getLanguage());
    assertEquals(
        List.of("bin/a.bash:shell", "lib/b.dart:dart", "v1.2/run:unknown"),
        report.getFiles().stream().map(f -> f.getPath() + ":" + f.getLanguage()).toList());
    assertEquals("unknown", report.getMutants().get(2).getMutatorName());
    assertEquals(0, report.getMutants().get(2).getLocation().getStart().getLine());
  }

  @Test
  void readsAMutationTestReportWithoutMutants() throws IOException {
    NormalizedMutationReport report = parse(mutationTest(""));

    assertEquals("unknown", report.getLanguage());
    assertEquals(0, report.getSummary().getTotal());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<testsuites><testsuite><testcase name='adds'/></testsuite></testsuites>",
        "<testsuites><property name='test_runner' value='jest'/></testsuites>",
        "<testsuites><property name='version' value='mutation_test'/></testsuites>",
        "<testsuite><property name='test_runner' value='mutation_test'/></testsuite>"
      })
  void refusesTheJUnitReportOfATestSuite(String xml) {
    assertThrows(IOException.class, () -> parse(xml));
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
