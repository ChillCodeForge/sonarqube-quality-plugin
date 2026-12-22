package ch.chillcode.sonar.quality.mutation.parser;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationFile;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Reads the JUnit report mutation-test writes for {@code -f junit}: one test case per mutant, named
 * after its line and rule, in a suite per rule.
 *
 * <p>mutation-test mutates any text file by rules its user writes, so each file's language comes
 * from its extension. A caught mutant carries no replacement, only its line and rule.
 */
final class MutationTestParser {

  static final String TOOL = "mutation-test";

  private static final String UNKNOWN = "unknown";
  private static final String MUTATION_LABEL = "\nMutation: ";

  /** {@code Line<line>_<rule>_<index of the rule's replacement>}. */
  private static final Pattern CASE_NAME = Pattern.compile("Line(\\d{1,9})_(.*)_\\d+");

  /** The extensions whose language goes by another name; any other extension names its own. */
  private static final Map<String, String> LANGUAGES =
      Map.ofEntries(
          Map.entry("sh", "shell"),
          Map.entry("bash", "shell"),
          Map.entry("ps1", "powershell"),
          Map.entry("py", "python"),
          Map.entry("rb", "ruby"),
          Map.entry("rs", "rust"),
          Map.entry("kt", "kotlin"),
          Map.entry("cs", "csharp"),
          Map.entry("cc", "cpp"),
          Map.entry("js", "javascript"),
          Map.entry("ts", "typescript"),
          Map.entry("gd", "gdscript"));

  private MutationTestParser() {}

  /** Whether {@code root} is a JUnit report of mutation-test, not of some test suite. */
  static boolean accepts(Element root) {
    if (!"testsuites".equals(root.getTagName())) {
      return false;
    }
    NodeList properties = root.getElementsByTagName("property");
    for (int i = 0; i < properties.getLength(); i++) {
      Element property = (Element) properties.item(i);
      if ("test_runner".equals(property.getAttribute("name"))
          && "mutation_test".equals(property.getAttribute("value"))) {
        return true;
      }
    }
    return false;
  }

  static NormalizedMutationReport parse(Element root) {
    List<MutationMutant> mutants = new ArrayList<>();
    NodeList cases = root.getElementsByTagName("testcase");
    for (int i = 0; i < cases.getLength(); i++) {
      mutants.add(toMutant((Element) cases.item(i), i));
    }
    String language = mutants.isEmpty() ? UNKNOWN : languageOf(mutants.get(0).getFilePath());
    NormalizedMutationReport report = ReportAssembler.assemble(TOOL, language, mutants);
    for (MutationFile file : report.getFiles()) {
      file.setLanguage(languageOf(file.getPath()));
    }
    return report;
  }

  private static MutationMutant toMutant(Element testCase, int index) {
    Matcher name = CASE_NAME.matcher(testCase.getAttribute("name"));
    boolean named = name.matches();
    Element outcome = outcomeOf(testCase);
    MutationMutant mutant = new MutationMutant();
    // Two matches of one rule on one line share their case name.
    mutant.setId("mutation-test-" + index);
    mutant.setMutatorName(named ? name.group(2) : UNKNOWN);
    mutant.setReplacement(outcome == null ? "" : replacementIn(outcome.getTextContent()));
    mutant.setStatus(outcome == null ? "KILLED" : statusOf(outcome.getAttribute("type")));
    mutant.setStatusReason("");
    mutant.setFilePath(testCase.getAttribute("classname").replace('\\', '/'));
    mutant.setLocation(Locations.ofLine(named ? Integer.parseInt(name.group(1)) : 0));
    mutant.setCoveredBy(List.of());
    mutant.setStaticMutant(false);
    return mutant;
  }

  /** The {@code failure} or {@code error} of a mutant no test caught; null for a caught one. */
  private static Element outcomeOf(Element testCase) {
    for (String tag : List.of("failure", "error")) {
      NodeList outcomes = testCase.getElementsByTagName(tag);
      if (outcomes.getLength() > 0) {
        return (Element) outcomes.item(0);
      }
    }
    return null;
  }

  private static String statusOf(String type) {
    return switch (type) {
      case "undetected" -> "SURVIVED";
      case "timeout" -> "TIMEOUT";
      case "not covered by tests" -> "NO_COVERAGE";
      default -> "UNKNOWN";
    };
  }

  private static String replacementIn(String details) {
    int label = details.indexOf(MUTATION_LABEL);
    return label < 0 ? "" : details.substring(label + MUTATION_LABEL.length()).strip();
  }

  /** The language of the file at {@code path}, by its extension. */
  static String languageOf(String path) {
    int dot = path.lastIndexOf('.');
    if (dot <= path.lastIndexOf('/')) {
      return UNKNOWN;
    }
    String extension = path.substring(dot + 1).toLowerCase(Locale.ROOT);
    return LANGUAGES.getOrDefault(extension, extension);
  }
}
