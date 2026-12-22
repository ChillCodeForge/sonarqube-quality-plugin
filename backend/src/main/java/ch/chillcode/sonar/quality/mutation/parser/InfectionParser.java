package ch.chillcode.sonar.quality.mutation.parser;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the log PHP's Infection writes for {@code logs.json}: one list of mutants per outcome.
 *
 * <p>Infection's score (MSI) counts errors and syntax errors as detected, so both are reported as
 * killed with Infection's own outcome as the reason, as PIT's are. A mutant carries its first line
 * only, and skipped mutants are not in the log.
 */
final class InfectionParser {

  static final String TOOL = "infection";
  static final String LANGUAGE = "php";

  private static final String ESCAPED = "escaped";
  private static final String KILLED = "KILLED";

  /** Infection's lists, in the order the log writes them. */
  private static final List<Outcome> OUTCOMES =
      List.of(
          new Outcome(ESCAPED, "SURVIVED", ""),
          new Outcome("timeouted", "TIMEOUT", ""),
          new Outcome("killed", KILLED, ""),
          new Outcome("killedByStaticAnalysis", KILLED, "killed by static analysis"),
          new Outcome("errored", KILLED, "error"),
          new Outcome("syntaxErrors", KILLED, "syntax error"),
          new Outcome("uncovered", "NO_COVERAGE", ""),
          new Outcome("ignored", "IGNORED", ""));

  private InfectionParser() {}

  /** Whether {@code root} is an Infection JSON log. */
  static boolean accepts(JsonNode root) {
    return root.path("stats").has("msi") && root.has(ESCAPED);
  }

  static NormalizedMutationReport parse(JsonNode root) {
    List<MutationMutant> mutants = new ArrayList<>();
    for (Outcome outcome : OUTCOMES) {
      for (JsonNode mutant : root.path(outcome.list())) {
        mutants.add(toMutant(mutant, outcome));
      }
    }
    return ReportAssembler.assemble(TOOL, LANGUAGE, mutants);
  }

  private static MutationMutant toMutant(JsonNode node, Outcome outcome) {
    JsonNode mutator = node.path("mutator");
    MutationMutant mutant = new MutationMutant();
    mutant.setId(node.path("id").asText());
    mutant.setMutatorName(mutator.path("mutatorName").asText());
    mutant.setReplacement(RubyMutantParser.addedLines(node.path("diff").asText()));
    mutant.setStatus(outcome.status());
    mutant.setStatusReason(outcome.reason());
    mutant.setFilePath(mutator.path("originalFilePath").asText("unknown"));
    mutant.setLocation(Locations.ofLine(mutator.path("originalStartLine").asInt(0)));
    mutant.setCoveredBy(List.of());
    mutant.setStaticMutant(false);
    return mutant;
  }

  private record Outcome(String list, String status, String reason) {}
}
