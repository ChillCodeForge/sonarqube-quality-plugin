package ch.chillcode.sonar.quality.mutation.storage;

import static ch.chillcode.sonar.quality.mutation.storage.MutationToolReportsTest.PIT;
import static ch.chillcode.sonar.quality.mutation.storage.MutationToolReportsTest.STRYKER;
import static ch.chillcode.sonar.quality.mutation.storage.MutationToolReportsTest.parsed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;

/** Review 836 on PR #95: tool cap, legacy replacement by explicit tools, case, test gaps. */
// Tests with latches and extra threads: a wrong lock fails within the timeout instead of hanging
// (a separate thread, so a test stuck in a spin or monitor wait is abandoned too).
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MutationToolLimitsTest {

  private static final long DAY = 86_400_000L;

  private static Configuration config(Path root, Integer maxTools) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.of(1));
    when(config.getInt("chillcode.mutation.maxToolsPerBranch"))
        .thenReturn(Optional.ofNullable(maxTools));
    return config;
  }

  private static MutationReportStorageService storage(Path root) {
    return new MutationReportStorageService(config(root, null));
  }

  private static List<String> tools(MutationReportStorageService storage, String branch)
      throws IOException {
    return storage.loadToolReports("proj", branch).stream()
        .map(MutationReportStorageService.ToolReport::tool)
        .toList();
  }

  private static void setAge(Path file, long millisAgo) throws IOException {
    Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() - millisAgo));
  }

  // ---- blocking 1: at most maxToolsPerBranch tools per branch ----

  @Test
  void theDefaultCapIsEightTools() {
    assertEquals(8, MutationReportStorageService.DEFAULT_MAX_TOOLS_PER_BRANCH);
  }

  @Test
  void acceptsTheEighthNewToolAndRefusesTheNinth(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 8; i++) {
      storage.storeReport(parsed(STRYKER, "proj", "main"), "t" + i);
    }
    NormalizedMutationReport ninth = parsed(STRYKER, "proj", "main");

    MutationReportStorageService.ToolLimitException refused =
        assertThrows(
            MutationReportStorageService.ToolLimitException.class,
            () -> storage.storeReport(ninth, "t9"));

    assertTrue(refused.getMessage().contains("8"), refused.getMessage());
    assertEquals(8, tools(storage, "main").size());
    assertFalse(Files.exists(root.resolve("@mutation-reports/proj/main/tools/t9.json.gz")));
    try (var entries = Files.list(root.resolve("@mutation-reports/proj/main/tools"))) {
      assertEquals(8, entries.count(), "no temporary file is left behind");
    }
  }

  @Test
  void replacingAnExistingToolAtTheCapIsAllowed(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 8; i++) {
      storage.storeReport(parsed(STRYKER, "proj", "main"), "t" + i);
    }

    storage.storeReport(parsed(PIT, "proj", "main"), "t8");

    assertEquals(8, tools(storage, "main").size());
    assertEquals(7 * 3 + 4, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void anExplicitNameReplacingItsDerivedReportAtTheCapIsAllowed(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }
    storage.storeReport(parsed(STRYKER, "proj", "main"));

    storage.storeReport(parsed(STRYKER, "proj", "main"), "frontend");

    assertEquals(8, tools(storage, "main").size());
    assertFalse(tools(storage, "main").contains("stryker-typescript"));
  }

  @Test
  void theLegacyReportsOwnToolAtTheCapIsAllowed(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path legacy = writeLegacy(root, "main");
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }

    storage.storeReport(parsed(STRYKER, "proj", "main"));
    storage.storeReport(parsed(STRYKER, "proj", "main"), "frontend");

    assertFalse(Files.exists(legacy));
    assertEquals(8, tools(storage, "main").size());
  }

  @Test
  void anUnreadableLegacyReportOccupiesOneSlot(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path legacy = root.resolve("proj/main/current.json.gz");
    Files.createDirectories(legacy.getParent());
    Files.writeString(legacy, "not gzip");
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }
    NormalizedMutationReport eighth = parsed(PIT, "proj", "main");

    assertThrows(
        MutationReportStorageService.ToolLimitException.class,
        () -> storage.storeReport(eighth, "t8"));
  }

  @Test
  void theCapIsPerBranch(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 8; i++) {
      storage.storeReport(parsed(STRYKER, "proj", "main"), "t" + i);
    }

    storage.storeReport(parsed(STRYKER, "proj", "feature"), "t9");

    assertEquals(List.of("t9"), tools(storage, "feature"));
  }

  @Test
  void staleToolReportsStillOccupyTheirSlot(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 8; i++) {
      setAge(storage.storeReport(parsed(STRYKER, "proj", "main"), "t" + i), 30 * DAY);
    }
    NormalizedMutationReport ninth = parsed(STRYKER, "proj", "main");

    assertThrows(
        MutationReportStorageService.ToolLimitException.class,
        () -> storage.storeReport(ninth, "t9"));
  }

  @Test
  void aLegacyReportOccupiesOneSlot(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    writeLegacy(root, "main");
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }
    NormalizedMutationReport eighth = parsed(PIT, "proj", "main");

    assertThrows(
        MutationReportStorageService.ToolLimitException.class,
        () -> storage.storeReport(eighth, "t8"));
  }

  // A normalized upload chooses its own tool field, so derived names are capped too.
  @Test
  void derivedToolNamesFromNormalizedReportsAreCappedToo(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 8; i++) {
      storage.storeReport(normalized("tool" + i));
    }
    NormalizedMutationReport ninth = normalized("tool9");

    assertThrows(
        MutationReportStorageService.ToolLimitException.class, () -> storage.storeReport(ninth));
    assertEquals(8, tools(storage, "main").size());
  }

  private static NormalizedMutationReport normalized(String tool) throws IOException {
    String body =
        "{\"tool\":\""
            + tool
            + "\",\"summary\":{},\"mutants\":[{\"filePath\":\"a.kt\",\"status\":\"KILLED\"}]}";
    return parsed(body, "proj", "main");
  }

  @Test
  void aConfiguredCapIsHonoured(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = new MutationReportStorageService(config(root, 2));
    storage.storeReport(parsed(STRYKER, "proj", "main"), "a");
    storage.storeReport(parsed(STRYKER, "proj", "main"), "b");
    NormalizedMutationReport third = parsed(STRYKER, "proj", "main");

    assertThrows(
        MutationReportStorageService.ToolLimitException.class,
        () -> storage.storeReport(third, "c"));
  }

  // ---- #96: invalid caps, lowered caps and the remaining cap-counting gaps ----

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void anInvalidCapFallsBackToTheDefault(int cap, @TempDir Path root) throws IOException {
    MutationReportStorageService storage = new MutationReportStorageService(config(root, cap));
    for (int i = 1; i <= 8; i++) {
      storage.storeReport(parsed(STRYKER, "proj", "main"), "t" + i);
    }
    NormalizedMutationReport ninth = parsed(STRYKER, "proj", "main");

    assertThrows(
        MutationReportStorageService.ToolLimitException.class,
        () -> storage.storeReport(ninth, "t9"));
    assertEquals(8, tools(storage, "main").size());
  }

  @Test
  void readsTheCapFromASettingsText() {
    assertEquals(3, MutationReportStorageService.maxToolsPerBranchOf("3"));
    assertEquals(3, MutationReportStorageService.maxToolsPerBranchOf(" 3 "));
    assertEquals(1, MutationReportStorageService.maxToolsPerBranchOf("1"));
    for (String invalid : new String[] {null, "", " ", "0", "-2", "eight", "9999999999"}) {
      assertEquals(8, MutationReportStorageService.maxToolsPerBranchOf(invalid), invalid);
    }
  }

  @Test
  void aReplacementIsAllowedAfterAnAdminLoweredTheCap(@TempDir Path root) throws IOException {
    MutationReportStorageService wide = storage(root);
    for (int i = 1; i <= 3; i++) {
      wide.storeReport(parsed(STRYKER, "proj", "main"), "t" + i);
    }
    MutationReportStorageService narrow = new MutationReportStorageService(config(root, 2));

    narrow.storeReport(parsed(PIT, "proj", "main"), "t1");

    NormalizedMutationReport fourth = parsed(STRYKER, "proj", "main");
    assertThrows(
        MutationReportStorageService.ToolLimitException.class,
        () -> narrow.storeReport(fourth, "t4"));
    assertEquals(3, tools(wide, "main").size());
  }

  @Test
  void anExplicitNameAtTheCapReplacesALegacyReportOfItsDerivedKind(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root);
    Path legacy = writeLegacy(root, "main"); // a Stryker report: stryker-typescript
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }

    storage.storeReport(parsed(STRYKER, "proj", "main"), "frontend");

    assertFalse(Files.exists(legacy));
    assertEquals(8, tools(storage, "main").size());
  }

  @Test
  void anExplicitNameAtTheCapReplacesALegacyReportOfItsOwnName(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root);
    Path legacy = writeLegacy(root, "main"); // a Stryker report: stryker-typescript
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }

    storage.storeReport(parsed(PIT, "proj", "main"), "stryker-typescript");

    assertFalse(Files.exists(legacy));
    assertEquals(8, tools(storage, "main").size());
  }

  @Test
  void aSymlinkedLegacyReportTakesNoSlot(@TempDir Path root, @TempDir Path outside)
      throws IOException {
    MutationReportStorageService storage = storage(root);
    for (int i = 1; i <= 7; i++) {
      storage.storeReport(parsed(PIT, "proj", "main"), "t" + i);
    }
    Path foreign = outside.resolve("current.json.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(foreign))) {
      MAPPER.writeValue(out, parsed(STRYKER, "proj", "main"));
    }
    Path link = root.resolve("@mutation-reports/proj/main/current.json.gz");
    Files.createSymbolicLink(link, foreign);

    storage.storeReport(parsed(PIT, "proj", "main"), "t8");

    assertEquals(8, tools(storage, "main").size());
    assertTrue(Files.isSymbolicLink(link));
  }

  @Test
  void theBranchLocksStayBoundedAndStable(@TempDir Path root) {
    MutationReportStorageService storage = storage(root);
    java.util.Set<Object> locks =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    for (int i = 0; i < 10_000; i++) {
      Path branchDir = root.resolve("@mutation-reports/proj/b" + i);
      Object lock = storage.lockOf(branchDir);
      locks.add(lock);
      assertSame(lock, storage.lockOf(Path.of(branchDir.toString())), "unstable lock");
    }

    assertEquals(MutationReportStorageService.BRANCH_LOCK_STRIPES, locks.size());
    assertEquals(64, MutationReportStorageService.BRANCH_LOCK_STRIPES);
  }

  /** Two branches that share a stripe only wait for each other: both stores finish. */
  @Test
  void branchesSharingALockBothStore(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root);
    Path main = root.resolve("@mutation-reports/proj/main");
    String other = null;
    for (int i = 0; other == null && i < 10_000; i++) {
      if (storage.lockOf(root.resolve("@mutation-reports/proj/b" + i)) == storage.lockOf(main)) {
        other = "b" + i;
      }
    }
    assertNotNull(other, "no branch shares the lock of main");
    String sharing = other;
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread;
    synchronized (storage.lockOf(main)) {
      thread =
          new Thread(
              () -> {
                try {
                  storage.storeReport(parsed(PIT, "proj", sharing));
                } catch (IOException | RuntimeException e) {
                  failure.set(e);
                }
              });
      thread.start();
      while (thread.getState() != Thread.State.BLOCKED
          && thread.getState() != Thread.State.TERMINATED) {
        Thread.onSpinWait();
      }
      assertEquals(Thread.State.BLOCKED, thread.getState(), "a shared stripe was not taken");
    }
    thread.join(10_000);
    storage.storeReport(parsed(PIT, "proj", "main"));

    assertNull(failure.get());
    assertEquals(List.of("pitest-java"), tools(storage, sharing));
    assertEquals(List.of("pitest-java"), tools(storage, "main"));
  }

  /**
   * The count is re-checked under the branch lock: a second store that starts while the first is
   * between its check and its write must wait, so two stores at 7 tools never make 9.
   */
  @Test
  void theCapIsCheckedUnderTheBranchLock(@TempDir Path root) throws Exception {
    AtomicReference<Thread> second = new AtomicReference<>();
    AtomicReference<Throwable> secondResult = new AtomicReference<>();
    MutationReportStorageService storage =
        new MutationReportStorageService(config(root, null)) {
          @Override
          void beforeToolLimitCheck(Path branchDir) {
            if (second.get() != null) {
              return;
            }
            Thread thread =
                new Thread(
                    () -> {
                      try {
                        storeReport(parsed(STRYKER, "proj", "main"), "racer");
                      } catch (Throwable e) {
                        secondResult.set(e);
                      }
                    });
            second.set(thread);
            thread.start();
            while (thread.getState() != Thread.State.BLOCKED
                && thread.getState() != Thread.State.TERMINATED) {
              Thread.onSpinWait();
            }
          }
        };
    for (int i = 1; i <= 7; i++) {
      new MutationReportStorageService(config(root, null))
          .storeReport(parsed(STRYKER, "proj", "main"), "t" + i);
    }

    storage.storeReport(parsed(STRYKER, "proj", "main"), "first");
    second.get().join();

    assertEquals(8, tools(storage, "main").size());
    assertTrue(
        secondResult.get() instanceof MutationReportStorageService.ToolLimitException,
        String.valueOf(secondResult.get()));
  }

  @Test
  void readsLoadAtMostTheNewestCapToolReports(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    long now = System.currentTimeMillis();
    for (int i = 1; i <= 10; i++) {
      Path file = root.resolve("proj/main/tools/t" + i + ".json.gz");
      Files.createDirectories(file.getParent());
      try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
        MAPPER.writeValue(out, parsed(STRYKER, "proj", "main"));
      }
      Files.setLastModifiedTime(file, FileTime.fromMillis(now - (11 - i) * 1000L));
    }

    assertEquals(List.of("t10", "t3", "t4", "t5", "t6", "t7", "t8", "t9"), tools(storage, "main"));
    assertEquals(24, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  // ---- blocking 2: an explicit tool replaces the legacy report of its derived kind ----

  private static final ObjectMapper MAPPER =
      new ObjectMapper().registerModule(new JavaTimeModule());

  /**
   * Writes a legacy report (plugin 1.1.0 and older, legacy directory layout) and returns where it
   * lives after the first access has moved the branch below {@code @mutation-reports}.
   */
  private static Path writeLegacy(Path root, String branch) throws IOException {
    Path file = root.resolve("proj").resolve(branch).resolve("current.json.gz");
    Files.createDirectories(file.getParent());
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      MAPPER.writeValue(out, parsed(STRYKER, "proj", branch));
    }
    return root.resolve("@mutation-reports/proj").resolve(branch).resolve("current.json.gz");
  }

  @Test
  void anExplicitToolReplacesTheLegacyReportOfItsKind(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path legacy = writeLegacy(root, "main");

    storage.storeReport(parsed(STRYKER, "proj", "main"), "stryker-frontend");

    assertFalse(Files.exists(legacy));
    assertEquals(List.of("stryker-frontend"), tools(storage, "main"));
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void anExplicitToolKeepsALegacyReportOfAnotherKind(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path legacy = writeLegacy(root, "main");

    storage.storeReport(parsed(PIT, "proj", "main"), "backend");

    assertTrue(Files.exists(legacy));
    assertEquals(7, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  // ---- tool names are case-insensitive ----

  @Test
  void explicitToolNamesAreLowerCase(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);

    Path upper = storage.storeReport(parsed(STRYKER, "proj", "main"), "Stryker-TypeScript");
    storage.storeReport(parsed(STRYKER, "proj", "main"), "STRYKER-TYPESCRIPT");

    assertEquals("stryker-typescript.json.gz", upper.getFileName().toString());
    assertEquals(List.of("stryker-typescript"), tools(storage, "main"));
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void lowerCasingIgnoresTheDefaultLocale(@TempDir Path root) throws IOException {
    Locale before = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("tr-TR"));
    try {
      MutationReportStorageService storage = storage(root);
      NormalizedMutationReport report = new NormalizedMutationReport();
      report.setTool("PITEST");

      assertEquals("web-i", MutationReportStorageService.resolveTool("WEB-I", report));
      assertEquals("pitest", MutationReportStorageService.toolKeyOf(report));
      storage.storeReport(parsed(STRYKER, "proj", "main"), "WEB-I");
      storage.deleteReport("proj", "main", "WEB-I");
      assertEquals(List.of(), tools(storage, "main"));
    } finally {
      Locale.setDefault(before);
    }
  }

  @Test
  void resolvesABlankToolToTheDerivedOneAndRefusesAnInvalidOne() throws IOException {
    NormalizedMutationReport report = parsed(PIT, "proj", "main");

    assertEquals("pitest-java", MutationReportStorageService.resolveTool(null, report));
    assertEquals("pitest-java", MutationReportStorageService.resolveTool("", report));
    assertThrows(
        IllegalArgumentException.class,
        () -> MutationReportStorageService.resolveTool("a/b", report));
  }

  // ---- surviving-mutant gaps ----

  @Test
  void aSymlinkedToolFileIsNeverRead(@TempDir Path root, @TempDir Path outside) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path stored = storage.storeReport(parsed(PIT, "proj", "main"));
    Path foreign = outside.resolve("foreign.json.gz");
    Files.copy(stored, foreign);
    Files.createSymbolicLink(stored.resolveSibling("linked.json.gz"), foreign);

    assertEquals(List.of("pitest-java"), tools(storage, "main"));
  }

  /** One branch per fixture: an old tool report plus one fresh file that is not a report. */
  private static Path oldToolWithFreshDecoy(
      MutationReportStorageService storage, Path root, String branch, String decoy)
      throws IOException {
    Path tool = storage.storeReport(parsed(PIT, "proj", branch));
    setAge(tool, 30 * DAY);
    Path decoyPath = root.resolve("@mutation-reports/proj").resolve(branch).resolve(decoy);
    Files.createDirectories(decoyPath.getParent());
    if (decoy.endsWith("/")) {
      Files.createDirectories(decoyPath);
    } else {
      Files.writeString(decoyPath, "fresh");
    }
    return tool;
  }

  @Test
  void aFreshNonReportFileNeverKeepsAnOldPullRequestAlive(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path other = oldToolWithFreshDecoy(storage, root, "pull-1", "other/x.json.gz");
    Path badName = oldToolWithFreshDecoy(storage, root, "pull-2", "tools/_x.json.gz");
    Path dirName = oldToolWithFreshDecoy(storage, root, "pull-3", "tools/dir.json.gz/");
    Path legacyDir = oldToolWithFreshDecoy(storage, root, "pull-4", "current.json.gz/");

    for (int pull = 1; pull <= 4; pull++) {
      storage.deleteClosedPullRequest("proj", "pull-" + pull, java.time.Instant.EPOCH);
    }

    for (Path tool : List.of(other, badName, dirName, legacyDir)) {
      assertFalse(Files.exists(tool), tool.toString());
    }
    assertTrue(Files.exists(root.resolve("@mutation-reports/proj/pull-1/other/x.json.gz")));
    assertTrue(Files.exists(root.resolve("@mutation-reports/proj/pull-2/tools/_x.json.gz")));
  }

  /**
   * Without the {@code @} guard, the walk over legacy directories would take {@code @ci-handoff}
   * for a project and delete its old {@code pull-3} file.
   */
  @Test
  void pullRequestCleanupNeverActsOnAnAtRoot(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root);
    Path foreign = root.resolve("@ci-handoff/pull-3/current.json.gz");
    Files.createDirectories(foreign.getParent());
    Files.writeString(foreign, "x");
    setAge(foreign, 30 * DAY);
    NormalizedMutationReport fresh = parsed(PIT, "_ci-handoff", "pull-3");
    Path real = storage.storeReport(fresh);

    storage.storeReport(parsed(PIT, "_ci-handoff", "main"));

    assertTrue(Files.exists(real));
    assertTrue(Files.exists(foreign));
    assertNotNull(storage.loadReport("_ci-handoff", "pull-3"));
  }
}
