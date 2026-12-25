package ch.chillcode.sonar.quality.measure;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.metrics.MutationMetrics;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.sonar.api.ce.measure.Component;
import org.sonar.api.ce.measure.Measure;
import org.sonar.api.ce.measure.MeasureComputer.MeasureComputerContext;
import org.sonar.api.config.Configuration;

/** Two tools upload for one branch; the measures are their sum, not the last upload (#94). */
class MutationToolAggregationMeasureTest {

  private static final String PIT =
      "<mutations>"
          + pit("KILLED")
          + pit("KILLED")
          + pit("KILLED")
          + pit("SURVIVED")
          + "</mutations>";

  private static final String STRYKER =
      "{\"schemaVersion\":\"1.0\",\"files\":{\"src/app.ts\":{\"language\":\"typescript\","
          + "\"source\":\"\",\"mutants\":["
          + stryker("1", "Killed")
          + ","
          + stryker("2", "Survived")
          + ","
          + stryker("3", "NoCoverage")
          + "]}}}";

  private static String pit(String status) {
    return "<mutation detected=\"true\" status=\""
        + status
        + "\"><sourceFile>Calc.java</sourceFile><mutatedClass>a.b.Calc</mutatedClass>"
        + "<lineNumber>3</lineNumber><mutator>X</mutator></mutation>";
  }

  private static String stryker(String id, String status) {
    return "{\"id\":\""
        + id
        + "\",\"mutatorName\":\"M\",\"status\":\""
        + status
        + "\",\"location\":{\"start\":{\"line\":1,\"column\":1},\"end\":{\"line\":1,\"column\":2}}}";
  }

  private static void upload(MutationReportStorageService storage, String body) throws IOException {
    NormalizedMutationReport report =
        new MutationReportParser().parse(body.getBytes(StandardCharsets.UTF_8), "report");
    report.setProject("my-project");
    report.setBranch("main");
    storage.storeReport(report);
  }

  @Test
  void publishesTheSumOfBothToolsReports(@TempDir Path root) throws IOException {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    MutationReportStorageService storage = new MutationReportStorageService(config);
    upload(storage, PIT);
    upload(storage, STRYKER);

    MeasureComputerContext context = mock(MeasureComputerContext.class, RETURNS_DEEP_STUBS);
    when(context.getComponent().getType()).thenReturn(Component.Type.PROJECT);
    when(context.getComponent().getKey()).thenReturn("my-project");
    when(context.getMeasure(anyString())).thenReturn(null);
    Measure branch = mock(Measure.class);
    when(branch.getStringValue()).thenReturn("main");
    when(context.getMeasure(MutationMetrics.MUTATION_REPORT_BRANCH.getKey())).thenReturn(branch);

    new MutationMeasureComputer(storage).compute(context);

    verify(context).addMeasure(MutationMetrics.MUTATION_SCORE.getKey(), 4.0 / 7 * 100);
    verify(context).addMeasure(MutationMetrics.MUTATION_TOTAL.getKey(), 7);
    verify(context).addMeasure(MutationMetrics.MUTATION_KILLED.getKey(), 4);
    verify(context).addMeasure(MutationMetrics.MUTATION_SURVIVED.getKey(), 2);
    verify(context).addMeasure(MutationMetrics.MUTATION_NO_COVERAGE.getKey(), 1);
    verify(context).addMeasure(MutationMetrics.MUTATION_TOOL.getKey(), "pitest, stryker");
    verify(context).addMeasure(MutationMetrics.MUTATION_LANGUAGE.getKey(), "java, typescript");
  }

  /** #96: the measures read with the cap the setting names, not always the default of 8. */
  @ParameterizedTest
  @CsvSource(
      nullValues = "null",
      value = {"1, 4", "2, 7", "0, 7", "-3, 7", "many, 7", "null, 7", "' ', 7"})
  void readsTheToolCapFromTheAnalysisSettings(String setting, int total, @TempDir Path root)
      throws IOException {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    MutationReportStorageService storage = new MutationReportStorageService(config);
    upload(storage, STRYKER);
    upload(storage, PIT);
    Files.setLastModifiedTime(
        root.resolve("@mutation-reports/my-project/main/tools/stryker-typescript.json.gz"),
        FileTime.fromMillis(System.currentTimeMillis() - 60_000));
    MeasureComputerContext context = analysisOf("my-project");
    when(context.getSettings().getString("chillcode.mutation.maxToolsPerBranch"))
        .thenReturn(setting);

    new MutationMeasureComputer(storage).compute(context);

    verify(context).addMeasure(MutationMetrics.MUTATION_TOTAL.getKey(), total);
  }

  private static MeasureComputerContext analysisOf(String projectKey) {
    MeasureComputerContext context = mock(MeasureComputerContext.class, RETURNS_DEEP_STUBS);
    when(context.getComponent().getType()).thenReturn(Component.Type.PROJECT);
    when(context.getComponent().getKey()).thenReturn(projectKey);
    when(context.getMeasure(anyString())).thenReturn(null);
    Measure branch = mock(Measure.class);
    when(branch.getStringValue()).thenReturn("main");
    when(context.getMeasure(MutationMetrics.MUTATION_REPORT_BRANCH.getKey())).thenReturn(branch);
    return context;
  }

  /** A report where plugin 1.2.0 stored it: {@code <root>/<sanitized key>/main/current.json.gz}. */
  private static void writeLegacy(Path root, String directory) throws IOException {
    NormalizedMutationReport report =
        new MutationReportParser().parse(PIT.getBytes(StandardCharsets.UTF_8), "report");
    Path file = root.resolve(directory).resolve("main/current.json.gz");
    Files.createDirectories(file.getParent());
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      new ObjectMapper().registerModule(new JavaTimeModule()).writeValue(out, report);
    }
  }

  /**
   * The measures read the same directories as the web service: a legacy report its key owns (every
   * live project key) is published after the upgrade, one in a directory two keys share is not.
   */
  @Test
  void publishesALegacyReportOnlyForTheKeyThatOwnsItsDirectory(@TempDir Path root)
      throws IOException {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    MutationReportStorageService storage = new MutationReportStorageService(config);
    writeLegacy(root, "my-project");
    writeLegacy(root, "my_project");

    MeasureComputerContext owned = analysisOf("my-project");
    new MutationMeasureComputer(storage).compute(owned);
    MeasureComputerContext shared = analysisOf("my:project");
    new MutationMeasureComputer(storage).compute(shared);

    verify(owned).addMeasure(MutationMetrics.MUTATION_TOTAL.getKey(), 4);
    verify(shared, never()).addMeasure(eq(MutationMetrics.MUTATION_TOTAL.getKey()), anyInt());
  }
}
