package ch.chillcode.sonar.quality.mutation.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

  // Two tools can report the same file: one row per path, its mutants and metrics merged.
  @Test
  void mergesTheSameFileReportedByTwoTools() {
    NormalizedMutationReport first = report("a", "c", null, mutant("KILLED"));
    NormalizedMutationReport second = report("b", "c", null, mutant("SURVIVED"), other("KILLED"));

    NormalizedMutationReport aggregate = MutationReportAggregator.aggregate(List.of(first, second));

    assertEquals(
        List.of("f", "g"),
        aggregate.getFiles().stream().map(NormalizedMutationReport.MutationFile::getPath).toList());
    NormalizedMutationReport.MutationFile merged = aggregate.getFiles().get(0);
    assertEquals(2, merged.getMutants().size());
    assertEquals(2, merged.getMetrics().get("total"));
    assertEquals(50.0, (double) merged.getMetrics().get("score"), 1e-9);
    assertEquals("java", merged.getLanguage());
    assertEquals(1, first.getFiles().get(0).getMutants().size(), "inputs stay unchanged");
    assertEquals(3, aggregate.getMutants().size());
  }

  /** #96: the merged row's language does not depend on which tool's report comes first. */
  @Test
  void givesAMergedFileTheSameLanguageInEveryOrder() {
    NormalizedMutationReport typescript =
        ReportAssembler.assemble("stryker", "typescript", List.of(mutant("KILLED")));
    NormalizedMutationReport javascript =
        ReportAssembler.assemble("other", "javascript", List.of(mutant("SURVIVED")));
    NormalizedMutationReport unnamed =
        ReportAssembler.assemble("third", null, List.of(mutant("KILLED")));

    for (List<NormalizedMutationReport> order :
        List.of(
            List.of(typescript, javascript, unnamed),
            List.of(unnamed, javascript, typescript),
            List.of(javascript, unnamed, typescript))) {
      NormalizedMutationReport.MutationFile merged =
          MutationReportAggregator.aggregate(order).getFiles().get(0);
      assertEquals("javascript", merged.getLanguage());
    }
    NormalizedMutationReport blank =
        ReportAssembler.assemble("fourth", "", List.of(mutant("KILLED")));
    assertNull(
        MutationReportAggregator.aggregate(List.of(blank, unnamed))
            .getFiles()
            .get(0)
            .getLanguage());
  }

  private static MutationMutant other(String status) {
    MutationMutant mutant = mutant(status);
    mutant.setFilePath("g");
    return mutant;
  }
}
