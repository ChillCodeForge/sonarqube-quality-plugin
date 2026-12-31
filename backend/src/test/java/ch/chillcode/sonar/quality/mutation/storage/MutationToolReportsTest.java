package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;

/** Mutation reports kept per tool and aggregated per project branch (issue #94). */
class MutationToolReportsTest {

  /** PIT: 3 killed, 1 survived. */
  static final String PIT =
      "<mutations>"
          + pit("KILLED", 3)
          + pit("KILLED", 4)
          + pit("KILLED", 5)
          + pit("SURVIVED", 6)
          + "</mutations>";

  /** Stryker (TypeScript): 1 killed, 1 survived, 1 without coverage. */
  static final String STRYKER =
      "{\"schemaVersion\":\"1.0\",\"files\":{\"src/app.ts\":{\"language\":\"typescript\","
          + "\"source\":\"\",\"mutants\":["
          + stryker("1", "Killed")
          + ","
          + stryker("2", "Survived")
          + ","
          + stryker("3", "NoCoverage")
          + "]}}}";

  /** Stryker JSON converted from mutmut (Python): 2 killed. */
  static final String MUTMUT_STRYKER =
      "{\"schemaVersion\":1,\"projectName\":\"backend\",\"files\":{\"app/core.py\":{"
          + "\"language\":\"python\",\"source\":\"\",\"mutants\":["
          + stryker("1", "Killed")
          + ","
          + stryker("2", "Killed")
          + "]}}}";

  private static String pit(String status, int line) {
    return "<mutation detected=\"true\" status=\""
        + status
        + "\"><sourceFile>Calc.java</sourceFile><mutatedClass>a.b.Calc</mutatedClass>"
        + "<mutatedMethod>add</mutatedMethod><lineNumber>"
        + line
        + "</lineNumber><mutator>org.pitest.X</mutator></mutation>";
  }

  private static String stryker(String id, String status) {
    return "{\"id\":\""
        + id
        + "\",\"mutatorName\":\"M\",\"replacement\":\"r\",\"status\":\""
        + status
        + "\",\"location\":{\"start\":{\"line\":1,\"column\":1},\"end\":{\"line\":1,\"column\":2}}}";
  }

  static NormalizedMutationReport parsed(String body, String project, String branch)
      throws IOException {
    NormalizedMutationReport report =
        new MutationReportParser().parse(body.getBytes(StandardCharsets.UTF_8), "report");
    report.setProject(project);
    report.setBranch(branch);
    return report;
  }

  private static MutationReportStorageService storage(Path root, Integer toolRetentionDays) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.of(1));
    when(config.getInt("chillcode.mutation.toolRetentionDays"))
        .thenReturn(Optional.ofNullable(toolRetentionDays));
    return new MutationReportStorageService(config);
  }

  private static void setAge(Path file, long millisAgo) throws IOException {
    Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() - millisAgo));
  }

  private static final long DAY = 86_400_000L;

  @Test
  void aSecondToolsUploadKeepsTheFirstAndTheLoadSumsBoth(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);

    storage.storeReport(parsed(PIT, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"));

    NormalizedMutationReport loaded = storage.loadReport("proj", "main");
    assertEquals(7, loaded.getSummary().getTotal());
    assertEquals(4, loaded.getSummary().getKilled());
    assertEquals(2, loaded.getSummary().getSurvived());
    assertEquals(1, loaded.getSummary().getNoCoverage());
    assertEquals(4.0 / 7 * 100, loaded.getSummary().getScore(), 1e-9);
    assertEquals("pitest, stryker", loaded.getTool());
    assertEquals("java, typescript", loaded.getLanguage());
    assertEquals("proj", loaded.getProject());
    assertEquals("main", loaded.getBranch());
    assertEquals(7, loaded.getMutants().size());
    assertEquals(
        List.of("a/b/Calc.java", "src/app.ts"),
        loaded.getFiles().stream().map(NormalizedMutationReport.MutationFile::getPath).toList());
  }

  @Test
  void twoStrykerReportsOfDifferentLanguagesAreTwoTools(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);

    storage.storeReport(parsed(MUTMUT_STRYKER, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"));

    assertEquals(
        List.of("stryker-python", "stryker-typescript"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
    assertEquals(5, storage.loadReport("proj", "main").getSummary().getTotal());
    assertEquals("stryker", storage.loadReport("proj", "main").getTool());
  }

  @Test
  void aSingleToolIsLoadedUnchanged(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"));

    NormalizedMutationReport loaded = storage.loadReport("proj", "main");

    assertEquals("pitest", loaded.getTool());
    assertEquals("java", loaded.getLanguage());
    assertEquals(4, loaded.getSummary().getTotal());
  }

  @Test
  void theSameToolReplacesOnlyItsOwnReport(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"));

    storage.storeReport(parsed(STRYKER.replace("NoCoverage", "Killed"), "proj", "main"));

    NormalizedMutationReport loaded = storage.loadReport("proj", "main");
    assertEquals(7, loaded.getSummary().getTotal());
    assertEquals(5, loaded.getSummary().getKilled());
    assertEquals(0, loaded.getSummary().getNoCoverage());
  }

  @Test
  void toolReportsOfOtherBranchesStayApart(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "feature"));

    assertEquals(4, storage.loadReport("proj", "main").getSummary().getTotal());
    assertEquals(3, storage.loadReport("proj", "feature").getSummary().getTotal());
  }

  @Test
  void derivesTheToolKeyFromToolAndFileLanguages() throws IOException {
    assertEquals(
        "pitest-java", MutationReportStorageService.toolKeyOf(parsed(PIT, "proj", "main")));
    assertEquals(
        "stryker-typescript",
        MutationReportStorageService.toolKeyOf(parsed(STRYKER, "proj", "main")));
  }

  @Test
  void aReportWithoutToolOrFilesIsTheToolUnknown() {
    assertEquals("unknown", MutationReportStorageService.toolKeyOf(new NormalizedMutationReport()));
  }

  @Test
  void normalizesClientChosenToolAndLanguageNamesToOneSegment() {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setTool("Stryker JS");
    NormalizedMutationReport.MutationFile ts = new NormalizedMutationReport.MutationFile();
    ts.setLanguage("TypeScript");
    NormalizedMutationReport.MutationFile js = new NormalizedMutationReport.MutationFile();
    js.setLanguage("java/script");
    NormalizedMutationReport.MutationFile unknown = new NormalizedMutationReport.MutationFile();
    unknown.setLanguage("unknown");
    report.setFiles(List.of(ts, js, unknown, new NormalizedMutationReport.MutationFile()));

    assertEquals(
        "stryker_js-java_script.typescript", MutationReportStorageService.toolKeyOf(report));
  }

  @Test
  void aToolNameOutsideTheSegmentAlphabetFallsBackToUnknown() {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setTool("_hidden");

    assertEquals("unknown", MutationReportStorageService.toolKeyOf(report));
  }

  @Test
  void anOverlongLanguageListKeepsTheToolAlone() {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setTool("stryker");
    NormalizedMutationReport.MutationFile file = new NormalizedMutationReport.MutationFile();
    file.setLanguage("x".repeat(64));
    report.setFiles(List.of(file));

    assertEquals("stryker", MutationReportStorageService.toolKeyOf(report));
  }

  @ParameterizedTest
  @ValueSource(strings = {"pit", "stryker-frontend", "a", "A.b_c-9"})
  void acceptsAToolNameThatIsOneSafeSegment(String tool) {
    assertTrue(MutationReportStorageService.isValidTool(tool));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ".hidden", "-x", "_x", "a/b", "a b", "..", "a:b"})
  void refusesAToolNameThatIsNotOneSafeSegment(String tool) {
    assertFalse(MutationReportStorageService.isValidTool(tool));
  }

  @Test
  void aToolNameIsAtMost64Characters() {
    assertTrue(MutationReportStorageService.isValidTool("a".repeat(64)));
    assertFalse(MutationReportStorageService.isValidTool("a".repeat(65)));
    assertFalse(MutationReportStorageService.isValidTool(null));
  }

  @Test
  void storingUnderAnInvalidExplicitToolIsRefused(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    NormalizedMutationReport report = parsed(PIT, "proj", "main");

    assertThrows(IllegalArgumentException.class, () -> storage.storeReport(report, "../x"));
    assertNull(storage.loadReport("proj", "main"));
  }

  @Test
  void anExplicitToolNameKeepsTwoReportsOfTheSameKindApart(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);

    storage.storeReport(parsed(STRYKER, "proj", "main"), "web-a");
    storage.storeReport(parsed(STRYKER, "proj", "main"), "web-b");

    assertEquals(
        List.of("web-a", "web-b"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
    assertEquals(6, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  // A client that starts naming its tool replaces the report it stored before without a name.
  @Test
  void anExplicitToolReplacesTheSameKindStoredWithoutName(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(STRYKER, "proj", "main"));
    storage.storeReport(parsed(PIT, "proj", "main"));

    storage.storeReport(parsed(STRYKER, "proj", "main"), "stryker");

    assertEquals(
        List.of("pitest-java", "stryker"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
  }

  @Test
  void aBlankExplicitToolMeansTheDerivedOne(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);

    Path stored = storage.storeReport(parsed(PIT, "proj", "main"), "");

    assertEquals("pitest-java.json.gz", stored.getFileName().toString());
  }

  // ---- legacy single report (plugin <= 1.1.0) ----

  private static final ObjectMapper MAPPER =
      new ObjectMapper().registerModule(new JavaTimeModule());

  private static Path writeLegacy(Path root, String project, String branch, String body)
      throws IOException {
    Path file = root.resolve(project).resolve(branch).resolve("current.json.gz");
    Files.createDirectories(file.getParent());
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      if (body == null) {
        MAPPER.writeValue(out, parsed(STRYKER, project, branch));
      } else {
        out.write(body.getBytes(StandardCharsets.UTF_8));
      }
    }
    // Where it lives after the first access moved the branch below @mutation-reports.
    return root.resolve("@mutation-reports")
        .resolve(project)
        .resolve(branch)
        .resolve(file.getFileName());
  }

  @Test
  void aLegacySingleReportIsReadAsOneTool(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    writeLegacy(root, "proj", "main", null);

    assertEquals(
        List.of("stryker-typescript"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void aLegacyReportCountsBesideAnotherToolUntilItsOwnToolUploads(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path legacy = writeLegacy(root, "proj", "main", null);

    storage.storeReport(parsed(PIT, "proj", "main"));

    assertTrue(Files.exists(legacy));
    assertEquals(7, storage.loadReport("proj", "main").getSummary().getTotal());

    storage.storeReport(parsed(STRYKER.replace("NoCoverage", "Killed"), "proj", "main"));

    assertFalse(Files.exists(legacy), "the tool's own upload replaces the legacy report");
    assertEquals(5, storage.loadReport("proj", "main").getSummary().getKilled());
  }

  @Test
  void aToolReportShadowsALegacyReportOfTheSameTool(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(STRYKER.replace("NoCoverage", "Killed"), "proj", "main"));
    writeLegacy(root, "proj", "main", null);

    NormalizedMutationReport loaded = storage.loadReport("proj", "main");

    assertEquals(3, loaded.getSummary().getTotal());
    assertEquals(2, loaded.getSummary().getKilled());
  }

  @Test
  void anUnreadableReportIsSkippedNotFatal(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path legacy = writeLegacy(root, "proj", "main", "not json");
    storage.storeReport(parsed(PIT, "proj", "main"));

    assertEquals(4, storage.loadReport("proj", "main").getSummary().getTotal());
    assertTrue(Files.exists(legacy), "an unreadable legacy report is never matched to a tool");
  }

  @Test
  void aStrayFileInTheToolDirectoryIsNoReport(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path stored = storage.storeReport(parsed(PIT, "proj", "main"));
    Files.writeString(stored.resolveSibling(".upload-1.tmp"), "partial");
    Files.writeString(stored.resolveSibling("notes.txt"), "x");
    Files.createDirectory(stored.resolveSibling("dir.json.gz"));

    assertEquals(
        List.of("pitest-java"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
  }

  @Test
  void anUnreadableToolReportIsSkipped(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path stored = storage.storeReport(parsed(PIT, "proj", "main"));
    Files.writeString(stored.resolveSibling("broken.json.gz"), "not gzip");
    Files.writeString(stored.resolveSibling("_x.json.gz"), "not a tool name");

    assertEquals(
        List.of("pitest-java"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
  }

  // ---- stale tool reports ----

  @Test
  void ignoresAToolReportOlderThanTheNewestByMoreThanTheRetentionWindow(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, 3);
    Path pit = storage.storeReport(parsed(PIT, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"));
    setAge(pit, 3 * DAY + 60_000);

    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
    assertTrue(Files.exists(pit), "a stale report is ignored, not deleted");
  }

  @Test
  void keepsAToolReportExactlyAtTheRetentionWindow(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 3);
    Path pit = storage.storeReport(parsed(PIT, "proj", "main"));
    Path stryker = storage.storeReport(parsed(STRYKER, "proj", "main"));
    long now = System.currentTimeMillis();
    Files.setLastModifiedTime(stryker, FileTime.fromMillis(now));
    Files.setLastModifiedTime(pit, FileTime.fromMillis(now - 3 * DAY));

    assertEquals(7, storage.loadReport("proj", "main").getSummary().getTotal());

    Files.setLastModifiedTime(pit, FileTime.fromMillis(now - 3 * DAY - 1));

    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void theDefaultRetentionWindowIsFourteenDays(@TempDir Path root) throws IOException {
    assertEquals(14, MutationReportStorageService.DEFAULT_TOOL_RETENTION_DAYS);
    MutationReportStorageService storage = storage(root, null);
    Path pit = storage.storeReport(parsed(PIT, "proj", "main"));
    Path stryker = storage.storeReport(parsed(STRYKER, "proj", "main"));
    long now = System.currentTimeMillis();
    Files.setLastModifiedTime(stryker, FileTime.fromMillis(now));
    Files.setLastModifiedTime(pit, FileTime.fromMillis(now - 14 * DAY));

    assertEquals(7, storage.loadReport("proj", "main").getSummary().getTotal());

    Files.setLastModifiedTime(pit, FileTime.fromMillis(now - 14 * DAY - 1));

    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void aStaleLegacyReportIsIgnoredToo(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 3);
    writeLegacy(root, "proj", "main", null);
    setAge(root.resolve("proj/main/current.json.gz"), 10 * DAY); // still in the legacy layout
    storage.storeReport(parsed(PIT, "proj", "main"));

    assertEquals(4, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  // ---- deletion and pull request cleanup ----

  @Test
  void deletingABranchRemovesEveryToolReportAndTheLegacyOne(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path legacy = writeLegacy(root, "proj", "main", null);
    Path pit = storage.storeReport(parsed(PIT, "proj", "main"));
    Path py = storage.storeReport(parsed(MUTMUT_STRYKER, "proj", "main"));

    storage.deleteReport("proj", "main");

    assertFalse(Files.exists(legacy));
    assertFalse(Files.exists(pit));
    assertFalse(Files.exists(py));
    assertNull(storage.loadReport("proj", "main"));
    assertFalse(Files.exists(root.resolve("proj")), "the legacy directory was moved");
    assertFalse(Files.exists(root.resolve("@mutation-reports/proj/main")), "the branch is removed");
  }

  @Test
  void deletingOneToolKeepsTheOthers(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"));

    storage.deleteReport("proj", "main", "pitest-java");

    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void deletingOneToolAlsoRemovesItsLegacyReport(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path legacy = writeLegacy(root, "proj", "main", null);
    storage.storeReport(parsed(PIT, "proj", "main"));

    storage.deleteReport("proj", "main", "pitest-java");
    assertTrue(Files.exists(legacy), "the legacy report belongs to another tool");

    storage.deleteReport("proj", "main", "stryker-typescript");

    assertFalse(Files.exists(legacy));
    assertNull(storage.loadReport("proj", "main"));
  }

  @Test
  void deletingAnInvalidToolNameIsRefused(@TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);

    assertThrows(
        IllegalArgumentException.class, () -> storage.deleteReport("proj", "main", "../x"));
  }

  @Test
  void pullRequestCleanupRemovesEveryToolReportOfAnOldPullRequest(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path legacy = writeLegacy(root, "proj", "pull-9", null);
    Path pit = storage.storeReport(parsed(PIT, "proj", "pull-9"));
    Path py = storage.storeReport(parsed(MUTMUT_STRYKER, "proj", "pull-9"));
    for (Path file : List.of(legacy, pit, py)) {
      setAge(file, 2 * DAY);
    }

    storage.deleteClosedPullRequest("proj", "pull-9", java.time.Instant.EPOCH);

    assertFalse(Files.exists(legacy));
    assertFalse(Files.exists(pit));
    assertFalse(Files.exists(py));
    assertNull(storage.loadReport("proj", "pull-9"));
  }

  @Test
  void pullRequestCleanupKeepsAPullRequestWithOneFreshTool(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    Path pit = storage.storeReport(parsed(PIT, "proj", "pull-9"));
    storage.storeReport(parsed(MUTMUT_STRYKER, "proj", "pull-9"));
    setAge(pit, 2 * DAY);

    storage.storeReport(parsed(PIT, "proj", "main"));

    assertTrue(Files.exists(pit));
    assertNotNull(storage.loadReport("proj", "pull-9"));
  }

  // ---- #100 item 1: an empty PIT run never leaves a stale pitest-java beside it ----

  static final String EMPTY_PIT = "<mutations></mutations>";

  private static List<String> tools(
      MutationReportStorageService storage, String project, String branch) throws IOException {
    return storage.loadToolReports(project, branch).stream()
        .map(MutationReportStorageService.ToolReport::tool)
        .toList();
  }

  @Test
  void anEmptyPitRunReplacesTheReportOfEarlierPitRuns(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"));

    Path stored = storage.storeReport(parsed(EMPTY_PIT, "proj", "main"));

    assertEquals("pitest-java.json.gz", stored.getFileName().toString());
    assertEquals(List.of("pitest-java", "stryker-typescript"), tools(storage, "proj", "main"));
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  /** quality-node names an empty PIT run "pitest" explicitly; the stale pitest-java goes too. */
  @Test
  void anEmptyPitRunNamedPitestRemovesTheStalePitestJava(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"));

    storage.storeReport(parsed(EMPTY_PIT, "proj", "main"), "pitest");

    assertEquals(List.of("pitest"), tools(storage, "proj", "main"));
    assertEquals(0, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  /** Storing one tool's report never removes another tool's or another language's report. */
  @ParameterizedTest
  @ValueSource(strings = {"", "pitest"})
  void anEmptyPitRunKeepsEveryOtherToolAndLanguage(String tool, @TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(parsed(PIT, "proj", "main"), "pitest-kotlin");
    storage.storeReport(parsed(PIT, "proj", "main"), "backend");
    storage.storeReport(parsed(STRYKER, "proj", "main"));
    storage.storeReport(parsed(MUTMUT_STRYKER, "proj", "main"));

    storage.storeReport(parsed(EMPTY_PIT, "proj", "main"), tool);

    List<String> tools = tools(storage, "proj", "main");
    assertTrue(
        tools.containsAll(
            List.of("pitest-kotlin", "backend", "stryker-typescript", "stryker-python")),
        tools.toString());
    assertEquals(4 + 4 + 3 + 2, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void onlyAnEmptyPitReportTakesTheReportLanguage() {
    NormalizedMutationReport emptyPit = new NormalizedMutationReport();
    emptyPit.setTool("PITest");
    emptyPit.setLanguage("java");
    NormalizedMutationReport emptyStryker = new NormalizedMutationReport();
    emptyStryker.setTool("stryker");
    emptyStryker.setLanguage("typescript");
    NormalizedMutationReport unknownLanguage = new NormalizedMutationReport();
    unknownLanguage.setTool("pitest");
    unknownLanguage.setLanguage("unknown");

    assertEquals("pitest-java", MutationReportStorageService.toolKeyOf(emptyPit));
    assertEquals("stryker", MutationReportStorageService.toolKeyOf(emptyStryker));
    assertEquals("pitest", MutationReportStorageService.toolKeyOf(unknownLanguage));
  }
}
