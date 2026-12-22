package ch.chillcode.sonar.quality.mutation.parser;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.Optional;

/**
 * The tools that write the mutation-testing-elements report StrykerJS introduced, told apart so
 * each is stored and shown under its own name and language.
 *
 * <p>A report names its tool in {@code framework.name}. Stryker.NET leaves that out, so its report
 * is known by its files' language, {@code cs}. Anything else stays {@link #STRYKER}, which is also
 * how converted reports (mutmut's) arrive.
 */
enum ElementsTool {
  STRYKER("stryker", "", "Stryker"),
  STRYKER_NET("stryker-net", "csharp", "Stryker.NET"),
  STRYKER4S("stryker4s", "scala", "Stryker4s"),
  MULL("mull", "cpp", "Mull"),
  INFECTION(InfectionParser.TOOL, InfectionParser.LANGUAGE, "Infection"),
  MUTATION_TEST(MutationTestParser.TOOL, "", MutationTestParser.TOOL);

  private static final String STRYKER_NET_LANGUAGE = "cs";

  private final String key;
  private final String language;
  private final String frameworkName;

  ElementsTool(String key, String language, String frameworkName) {
    this.key = key;
    this.language = language;
    this.frameworkName = frameworkName;
  }

  static ElementsTool of(JsonNode root) {
    String framework = root.path("framework").path("name").asText("");
    return Arrays.stream(values())
        .filter(tool -> tool.frameworkName.equalsIgnoreCase(framework))
        .findFirst()
        .orElseGet(() -> hasCsharpFile(root) ? STRYKER_NET : STRYKER);
  }

  private static boolean hasCsharpFile(JsonNode root) {
    for (JsonNode file : root.path("files")) {
      if (STRYKER_NET_LANGUAGE.equals(file.path("language").asText())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether a RuntimeError is a mutant that crashed the tested program, which the tool's own score
   * counts as killed: Mull writes it for its statuses Crashed and AbnormalExit. Everywhere else it
   * means the test runner crashed.
   */
  boolean killsByCrash() {
    return this == MULL;
  }

  /** The tool name the report is stored under. */
  String key() {
    return key;
  }

  /** The one language the tool mutates; empty where each file has its own. */
  Optional<String> language() {
    return language.isEmpty() ? Optional.empty() : Optional.of(language);
  }
}
