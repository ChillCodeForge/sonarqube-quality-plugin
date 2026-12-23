package ch.chillcode.sonar.quality.mutation.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.chillcode.sonar.quality.mutation.StoredReports;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationSummary;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The reports the tools themselves wrote (tool-reports/README.md), read as an upload is. */
class ToolReportsTest {

  private final MutationReportParser parser = new MutationReportParser();

  private NormalizedMutationReport parse(String fileName) throws IOException {
    return parser.parse(StoredReports.ofTool(fileName), "report");
  }

  @ParameterizedTest
  @CsvSource({
    "stryker-net.json, stryker-net, csharp, stryker-net-csharp",
    "mull.json, mull, cpp, mull-cpp",
    "infection.json, infection, php, infection-php",
    "gremlins.json, gremlins, go, gremlins-go",
    "cosmic-ray.jsonl, cosmic-ray, python, cosmic-ray-python",
    "mutation-test.xml, mutation-test, shell, mutation-test-shell"
  })
  void namesTheToolAndItsLanguage(String file, String tool, String language, String key)
      throws IOException {
    NormalizedMutationReport report = parse(file);

    assertEquals(tool, report.getTool());
    assertEquals(language, report.getLanguage());
    assertEquals(language, report.getFiles().get(0).getLanguage());
    assertEquals(key, MutationReportStorageService.toolKeyOf(report));
  }

  @ParameterizedTest
  @CsvSource({
    // file, total, killed, survived, no coverage, timeout, ignored, score the tool printed
    "stryker-net.json, 10, 5, 3, 1, 0, 1, 55.56",
    "mull.json, 17, 11, 4, 0, 2, 0, 76.47",
    "infection.json, 6, 4, 2, 0, 0, 0, 66.67",
    "cosmic-ray.jsonl, 16, 12, 4, 0, 0, 0, 75.00",
    "mutation-test.xml, 9, 5, 4, 0, 0, 0, 55.56"
  })
  void countsAndScoresAsTheToolDoes(
      String file,
      int total,
      int killed,
      int survived,
      int noCoverage,
      int timeout,
      int ignored,
      double score)
      throws IOException {
    MutationSummary summary = parse(file).getSummary();

    assertEquals(total, summary.getTotal());
    assertEquals(killed, summary.getKilled());
    assertEquals(survived, summary.getSurvived());
    assertEquals(noCoverage, summary.getNoCoverage());
    assertEquals(timeout, summary.getTimeout());
    assertEquals(ignored, summary.getIgnored());
    assertEquals(score, summary.getScore(), 0.005);
  }

  @Test
  void scoresTheUncoveredMutantsOfGremlinsToo() throws IOException {
    MutationSummary summary = parse("gremlins.json").getSummary();

    assertEquals(2, summary.getKilled());
    assertEquals(2, summary.getSurvived());
    assertEquals(1, summary.getNoCoverage());
    assertEquals(40.0, summary.getScore(), 1e-9);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "stryker-net.json",
        "infection.json",
        "gremlins.json",
        "cosmic-ray.jsonl",
        "mutation-test.xml"
      })
  void passesTheUploadGuard(String file) throws IOException {
    assertEquals(List.of(), MutationReportGuard.problems(parse(file)));
  }

  @ParameterizedTest
  @CsvSource({
    "stryker-net.json, Range.cs",
    "mull.json, /tmp/sample.cpp",
    "infection.json, /w/src/Clamp.php",
    "gremlins.json, clamp.go",
    "cosmic-ray.jsonl, pkg/clamp.py",
    "mutation-test.xml, clamp.sh"
  })
  void placesEverySurvivorInItsFile(String file, String path) throws IOException {
    List<MutationMutant> survivors =
        parse(file).getMutants().stream().filter(m -> "SURVIVED".equals(m.getStatus())).toList();

    assertTrue(survivors.stream().allMatch(m -> path.equals(m.getFilePath())));
    assertTrue(survivors.stream().allMatch(m -> m.getLocation().getStart().getLine() > 0));
    assertTrue(survivors.stream().noneMatch(m -> m.getMutatorName().isEmpty()));
    assertTrue(survivors.stream().noneMatch(m -> m.getReplacement().isEmpty()));
  }
}
