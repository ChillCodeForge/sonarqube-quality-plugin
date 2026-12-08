package ch.chillcode.sonar.quality.measure;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.metrics.MutationMetrics;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
}
