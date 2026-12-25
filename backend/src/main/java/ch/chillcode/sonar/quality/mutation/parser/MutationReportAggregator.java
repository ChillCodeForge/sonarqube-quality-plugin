package ch.chillcode.sonar.quality.mutation.parser;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationFile;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationMutant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One report of a project branch made from the reports of several mutation tools (for example PIT
 * for the backend and Stryker for the frontend): their files and mutants side by side, and one
 * summary scored by {@link ReportAssembler} over all mutants, so the aggregate score is the same
 * ratio a single tool's score is.
 */
public final class MutationReportAggregator {

  private MutationReportAggregator() {}

  /**
   * The aggregate of {@code reports}, in their order. A single report is returned as it is, so a
   * project with one tool sees exactly what it saw before reports were kept per tool.
   *
   * @throws IllegalArgumentException when {@code reports} is empty
   */
  public static NormalizedMutationReport aggregate(List<NormalizedMutationReport> reports) {
    if (reports.isEmpty()) {
      throw new IllegalArgumentException("Nothing to aggregate");
    }
    if (reports.size() == 1) {
      return reports.get(0);
    }
    Map<String, List<MutationFile>> filesByPath = new LinkedHashMap<>();
    List<MutationMutant> mutants = new ArrayList<>();
    Set<String> tools = new LinkedHashSet<>();
    Set<String> languages = new LinkedHashSet<>();
    for (NormalizedMutationReport report : reports) {
      for (MutationFile file :
          Objects.requireNonNullElse(report.getFiles(), List.<MutationFile>of())) {
        filesByPath.computeIfAbsent(file.getPath(), path -> new ArrayList<>()).add(file);
      }
      mutants.addAll(Objects.requireNonNullElse(report.getMutants(), List.of()));
      addIfPresent(tools, report.getTool());
      addIfPresent(languages, report.getLanguage());
    }
    NormalizedMutationReport latest =
        reports.stream()
            .max(
                Comparator.comparing(
                    NormalizedMutationReport::getTimestamp,
                    Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder())))
            .orElseThrow();

    NormalizedMutationReport aggregate = new NormalizedMutationReport();
    aggregate.setSchemaVersion(1);
    aggregate.setTool(String.join(", ", tools));
    aggregate.setLanguage(String.join(", ", languages));
    aggregate.setProject(reports.get(0).getProject());
    aggregate.setBranch(reports.get(0).getBranch());
    aggregate.setCommit(latest.getCommit());
    aggregate.setTimestamp(latest.getTimestamp());
    aggregate.setFiles(
        filesByPath.values().stream().map(MutationReportAggregator::merged).toList());
    aggregate.setMutants(mutants);
    aggregate.setSummary(ReportAssembler.summaryOf(mutants));
    return aggregate;
  }

  /**
   * One file row per path: a file two tools both report gets their mutants together and metrics
   * recomputed over them, so the UI never shows (or keys) the same path twice. Its language is the
   * alphabetically first one the tools give it, whatever order the reports come in. The input files
   * stay unchanged.
   */
  private static MutationFile merged(List<MutationFile> samePath) {
    if (samePath.size() == 1) {
      return samePath.get(0);
    }
    List<MutationMutant> fileMutants = new ArrayList<>();
    for (MutationFile file : samePath) {
      fileMutants.addAll(Objects.requireNonNullElse(file.getMutants(), List.of()));
    }
    MutationFile file = new MutationFile();
    file.setPath(samePath.get(0).getPath());
    file.setLanguage(
        samePath.stream()
            .map(MutationFile::getLanguage)
            .filter(language -> language != null && !language.isEmpty())
            .min(Comparator.naturalOrder())
            .orElse(null));
    file.setMutants(fileMutants);
    file.setMetrics(ReportAssembler.metricsOf(fileMutants));
    return file;
  }

  private static void addIfPresent(Set<String> values, String value) {
    if (value != null && !value.isEmpty()) {
      values.add(value);
    }
  }
}
