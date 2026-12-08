package ch.chillcode.sonar.quality.mutation.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class MutationReportAggregatorTest {

  private static MutationMutant mutant(String status) {
    MutationMutant mutant = new MutationMutant();
    mutant.setStatus(status);
    mutant.setFilePath("f");
    return mutant;
  }

  private static NormalizedMutationReport report(
      String tool, String commit, LocalDateTime timestamp, MutationMutant... mutants) {
    NormalizedMutationReport report = ReportAssembler.assemble(tool, "java", List.of(mutants));
    report.setProject("proj");
    report.setBranch("main");
    report.setCommit(commit);
    report.setTimestamp(timestamp);
    return report;
  }

  @Test
  void refusesToAggregateNothing() {
    List<NormalizedMutationReport> none = List.of();

    assertThrows(IllegalArgumentException.class, () -> MutationReportAggregator.aggregate(none));
  }

  @Test
  void returnsASingleReportItself() {
    NormalizedMutationReport only = report("pitest", "c1", null, mutant("KILLED"));

    assertSame(only, MutationReportAggregator.aggregate(List.of(only)));
  }

  @Test
  void takesCommitAndTimestampOfTheLatestReport() {
    LocalDateTime early = LocalDateTime.of(2026, 12, 1, 0, 0);
    LocalDateTime late = LocalDateTime.of(2026, 12, 8, 0, 0);

    NormalizedMutationReport aggregate =
        MutationReportAggregator.aggregate(
            List.of(
                report("a", "undated", null, mutant("KILLED")),
                report("b", "late", late, mutant("SURVIVED")),
                report("c", "early", early, mutant("TIMEOUT"))));

    assertEquals("late", aggregate.getCommit());
    assertEquals(late, aggregate.getTimestamp());
    assertEquals("a, b, c", aggregate.getTool());
    assertEquals("java", aggregate.getLanguage());
    assertEquals(3, aggregate.getSummary().getTotal());
    assertEquals(2.0 / 3 * 100, aggregate.getSummary().getScore(), 1e-9);
  }

  // A stored report may predate a field: nothing missing breaks the aggregate.
  @Test
  void toleratesReportsWithoutFilesMutantsToolOrLanguage() {
    NormalizedMutationReport bare = new NormalizedMutationReport();
    bare.setTool("");
    NormalizedMutationReport full = report("pitest", "c", null, mutant("KILLED"));

    NormalizedMutationReport aggregate = MutationReportAggregator.aggregate(List.of(bare, full));

    assertEquals("pitest", aggregate.getTool());
    assertEquals("java", aggregate.getLanguage());
    assertEquals(1, aggregate.getMutants().size());
    assertEquals(1, aggregate.getFiles().size());
    assertEquals(100.0, aggregate.getSummary().getScore(), 1e-9);
  }
}
