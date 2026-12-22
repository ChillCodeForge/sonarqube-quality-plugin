package ch.chillcode.sonar.quality.mutation.parser;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads what {@code cosmic-ray dump} prints for a session: one line per mutant, a pair of its work
 * item and its result.
 *
 * <p>cosmic-ray counts an incompetent mutant, whose test command could not be run, as killed. Here
 * it is a runtime error, so a session whose tests never ran is refused instead of scoring 100 %.
 */
final class CosmicRayParser {

  private static final String RESULT_TIMEOUT = "timeout";

  private CosmicRayParser() {}

  /** Whether {@code lines}, each parsed on its own, are a session dump. */
  static boolean accepts(List<JsonNode> lines) {
    return lines.stream().allMatch(line -> line.size() == 2 && line.path(0).has("job_id"));
  }

  static NormalizedMutationReport parse(List<JsonNode> lines) {
    List<MutationMutant> mutants = new ArrayList<>();
    for (JsonNode line : lines) {
      mutants.add(toMutant(line.path(0), line.path(1)));
    }
    return ReportAssembler.assemble("cosmic-ray", "python", mutants);
  }

  private static MutationMutant toMutant(JsonNode item, JsonNode result) {
    JsonNode mutation = item.path("mutations").path(0);
    JsonNode start = mutation.path("start_pos");
    JsonNode end = mutation.path("end_pos");
    MutationMutant mutant = new MutationMutant();
    mutant.setId(item.path("job_id").asText());
    mutant.setMutatorName(mutation.path("operator_name").asText());
    mutant.setReplacement(RubyMutantParser.addedLines(result.path("diff").asText("")));
    mutant.setStatus(statusOf(result));
    mutant.setStatusReason("");
    mutant.setFilePath(mutation.path("module_path").asText("unknown").replace('\\', '/'));
    mutant.setLocation(
        Locations.between(
            start.path(0).asInt(0), columnOf(start), end.path(0).asInt(0), columnOf(end)));
    mutant.setCoveredBy(List.of());
    mutant.setStaticMutant(false);
    return mutant;
  }

  /** cosmic-ray counts columns from 0, the other tools from 1; 0 stays "no column". */
  private static int columnOf(JsonNode position) {
    return position.path(1).asInt(-1) + 1;
  }

  /** A mutant without a result was never run: unknown, which the upload guard refuses. */
  static String statusOf(JsonNode result) {
    return switch (result.path("worker_outcome").asText()) {
      case "skipped", "no-test" -> "IGNORED";
      case "normal", "exception", "abnormal" -> testStatusOf(result);
      default -> "UNKNOWN";
    };
  }

  private static String testStatusOf(JsonNode result) {
    return switch (result.path("test_outcome").asText()) {
      case "survived" -> "SURVIVED";
      case "killed" -> RESULT_TIMEOUT.equals(result.path("output").asText()) ? "TIMEOUT" : "KILLED";
      default -> "RUNTIME_ERROR";
    };
  }
}
