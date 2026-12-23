package ch.chillcode.sonar.quality.mutation.parser;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the JSON file Go's gremlins writes for {@code gremlins unleash --output}.
 *
 * <p>gremlins has no single score: its test efficacy leaves uncovered and timed out mutants out,
 * and its mutator coverage counts the uncovered ones. The shared score counts both, as it does for
 * every other tool, so it can differ from the test efficacy gremlins prints.
 */
final class GremlinsParser {

  private GremlinsParser() {}

  /** Whether {@code root} is a gremlins report. */
  static boolean accepts(JsonNode root) {
    return root.has("go_module") && root.has("files");
  }

  static NormalizedMutationReport parse(JsonNode root) {
    List<MutationMutant> mutants = new ArrayList<>();
    for (JsonNode file : root.path("files")) {
      String path = file.path("file_name").asText("unknown");
      for (JsonNode mutation : file.path("mutations")) {
        mutants.add(toMutant(mutation, path));
      }
    }
    return ReportAssembler.assemble("gremlins", "go", mutants);
  }

  private static MutationMutant toMutant(JsonNode node, String path) {
    int line = node.path("line").asInt(0);
    int column = node.path("column").asInt(0);
    String mutator = node.path("type").asText();
    MutationMutant mutant = new MutationMutant();
    // gremlins 0.5 wrote no id and no end position.
    mutant.setId(node.path("id").asText(path + ":" + line + ":" + column + ":" + mutator));
    mutant.setMutatorName(mutator);
    mutant.setReplacement(node.path("mutated").asText().strip());
    mutant.setStatus(statusOf(node.path("status").asText()));
    mutant.setStatusReason(node.path("reason").asText());
    mutant.setFilePath(path);
    mutant.setLocation(
        Locations.between(
            line,
            column,
            node.path("end_line").asInt(line),
            node.path("end_column").asInt(column)));
    List<String> tests = new ArrayList<>();
    node.path("tests_run").forEach(test -> tests.add(test.asText()));
    mutant.setCoveredBy(tests);
    mutant.setStaticMutant(false);
    return mutant;
  }

  /**
   * gremlins' status as a normalized one. RUNNABLE is a dry run's, which judged nothing, so it
   * stays unknown and the upload guard refuses the report.
   */
  static String statusOf(String status) {
    return switch (status) {
      case "KILLED" -> "KILLED";
      case "LIVED" -> "SURVIVED";
      case "NOT COVERED" -> "NO_COVERAGE";
      case "TIMED OUT", "RUN TIMED OUT" -> "TIMEOUT";
      case "NOT VIABLE" -> "COMPILE_ERROR";
      case "ERRORED" -> "RUNTIME_ERROR";
      case "SKIPPED", "FLAKY" -> "IGNORED";
      default -> "UNKNOWN";
    };
  }
}
