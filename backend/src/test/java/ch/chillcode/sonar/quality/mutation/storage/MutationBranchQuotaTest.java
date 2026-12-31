package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.sonar.api.config.Configuration;

/** The per-project report branch cap and the pull request report sweep that runs with it. */
class MutationBranchQuotaTest {

  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final long DAY = 86_400_000L;

  private static Configuration config(Path root, Integer maxBranches, int prDays) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.maxBranchesPerProject"))
        .thenReturn(Optional.ofNullable(maxBranches));
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.of(prDays));
    return config;
  }

  private static MutationReportStorageService storage(Path root, Integer maxBranches, int prDays) {
    MutationReportStorageService storage =
        new MutationReportStorageService(config(root, maxBranches, prDays));
    storage.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
    return storage;
  }

  private static Path store(MutationReportStorageService storage, String project, String branch)
      throws IOException {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setProject(project);
    report.setBranch(branch);
    report.setSummary(new NormalizedMutationReport.MutationSummary());
    return storage.storeReport(report);
  }

  private static void age(Path file, long millis) throws IOException {
    Files.setLastModifiedTime(file, FileTime.fromMillis(NOW.toEpochMilli() - millis));
  }

  @Test
  void refusesANewBranchBeyondTheCapAndKeepsNothingOfIt(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 2, 14);
    store(storage, "proj", "main");
    store(storage, "proj", "develop");

    assertThrows(
        MutationReportStorageService.BranchLimitException.class,
        () -> store(storage, "proj", "third"));

    assertFalse(Files.exists(root.resolve("@mutation-reports/proj/third")));
  }

  @Test
  void replacesAndAddsToolsOnAnExistingBranchAtAndAboveTheCap(@TempDir Path root)
      throws IOException {
    store(storage(root, 3, 14), "proj", "main");
    store(storage(root, 3, 14), "proj", "develop");
    MutationReportStorageService lowered = storage(root, 1, 14);

    assertDoesNotThrow(() -> store(lowered, "proj", "main"));
    assertDoesNotThrow(() -> store(lowered, "proj", "develop"));
  }

  @Test
  void countsEachProjectOnItsOwn(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 1, 14);
    store(storage, "proj", "main");

    assertDoesNotThrow(() -> store(storage, "other", "main"));
  }

  @Test
  void aDeletedBranchFreesItsSlot(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 1, 14);
    store(storage, "proj", "main");

    storage.deleteReport("proj", "main");

    assertDoesNotThrow(() -> store(storage, "proj", "develop"));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void aCapBelowOneFallsBackToTheDefault(int configured, @TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, configured, 14);

    for (int i = 0; i < MutationReportStorageService.DEFAULT_MAX_BRANCHES_PER_PROJECT; i++) {
      store(storage, "proj", "b" + i);
    }

    assertThrows(
        MutationReportStorageService.BranchLimitException.class,
        () -> store(storage, "proj", "one-more"));
  }

  @Test
  void twoNewBranchesCannotBothTakeTheLastSlot(@TempDir Path root) throws Exception {
    AtomicReference<Thread> second = new AtomicReference<>();
    AtomicReference<Throwable> secondResult = new AtomicReference<>();
    MutationReportStorageService storage =
        new MutationReportStorageService(config(root, 1, 14)) {
          @Override
          void beforeToolLimitCheck(Path branchDir) {
            if (second.get() != null) {
              return;
            }
            Thread thread =
                new Thread(
                    () -> {
                      try {
                        store(this, "proj", "racer");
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

    store(storage, "proj", "first");
    second.get().join();

    assertInstanceOf(MutationReportStorageService.BranchLimitException.class, secondResult.get());
    assertFalse(Files.exists(root.resolve("@mutation-reports/proj/racer")));
  }

  @Test
  void anExpiredPullRequestBranchMakesRoomForTheNextUpload(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 2, 14);
    store(storage, "proj", "main");
    Path expired = store(storage, "proj", "pull-1");
    age(expired, 14 * DAY + 1);

    assertDoesNotThrow(() -> store(storage, "proj", "pull-2"));

    assertFalse(Files.exists(expired.getParent().getParent()));
  }

  @Test
  void keepsAPullRequestBranchExactlyAtTheRetention(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path atLimit = store(storage, "proj", "PR-1");
    age(atLimit, 14 * DAY);

    store(storage, "proj", "main");

    assertTrue(Files.exists(atLimit));
  }

  @Test
  void keepsOldBranchesThatAreNoPullRequestAndOtherProjects(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path main = store(storage, "proj", "main");
    Path lookalike = store(storage, "proj", "pull-1-fix");
    Path otherProject = store(storage, "other", "pull-1");
    Path legacy = root.resolve("proj/pull-9/current.json.gz");
    Files.createDirectories(legacy.getParent());
    Files.writeString(legacy, "legacy");
    for (Path file : new Path[] {main, lookalike, otherProject, legacy}) {
      age(file, 100 * DAY);
    }

    store(storage, "proj", "develop");

    assertTrue(Files.exists(main));
    assertTrue(Files.exists(lookalike));
    assertTrue(Files.exists(otherProject));
    assertTrue(Files.exists(legacy));
  }

  @Test
  void neverSweepsTheBranchBeingUploaded(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path old = store(storage, "proj", "pull-1");
    age(old, 100 * DAY);
    Path otherTool = old.resolveSibling("kept-tool.json.gz");
    Files.copy(old, otherTool);
    age(otherTool, 100 * DAY);

    store(storage, "proj", "pull-1");

    assertTrue(Files.exists(otherTool));
  }

  @Test
  void oneRecentToolKeepsTheWholePullRequestBranch(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path old = store(storage, "proj", "pull-1");
    Path recent = old.resolveSibling("recent.json.gz");
    Files.copy(old, recent);
    age(old, 100 * DAY);
    age(recent, DAY);

    store(storage, "proj", "main");

    assertTrue(Files.exists(old));
    assertTrue(Files.exists(recent));
  }

  @Test
  void zeroRetentionDaysDisableTheSweep(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 0);
    Path old = store(storage, "proj", "pull-1");
    age(old, 1000 * DAY);

    store(storage, "proj", "main");

    assertTrue(Files.exists(old));
  }

  @Test
  void negativeRetentionDaysFallBackToTheDefault(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, -1);
    Path recent = store(storage, "proj", "pull-1");
    Path old = store(storage, "proj", "pull-2");
    age(recent, DAY);
    age(old, 15 * DAY);

    store(storage, "proj", "main");

    assertTrue(Files.exists(recent));
    assertFalse(Files.exists(old));
  }

  @Test
  void oneUploadRemovesAtMostTheSweepBudget(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    storage.setPrSweepBudget(1);
    Path one = store(storage, "proj", "pull-1");
    Path two = store(storage, "proj", "pull-2");
    age(one, 100 * DAY);
    age(two, 100 * DAY);

    store(storage, "proj", "main");

    assertEquals(1, (Files.exists(one) ? 1 : 0) + (Files.exists(two) ? 1 : 0));
  }

  @Test
  void aFailingRemovalNeitherFailsTheUploadNorStopsTheSweep(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path stuck = store(storage, "proj", "pull-1");
    Path next = store(storage, "proj", "pull-2");
    age(stuck, 100 * DAY);
    age(next, 100 * DAY);

    Path main;
    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation -> {
              if ("deleteIfExists".equals(invocation.getMethod().getName())
                  && stuck.equals(invocation.getArgument(0))) {
                throw new IOException("busy");
              }
              return invocation.callRealMethod();
            })) {
      main = store(storage, "proj", "main");
    }

    assertTrue(Files.exists(main));
    assertTrue(Files.exists(stuck));
    assertFalse(Files.exists(next));
  }

  private static long branches(Path root) throws IOException {
    try (var entries = Files.list(root.resolve("@mutation-reports/proj"))) {
      return entries.count();
    }
  }

  /** A project that was far above the cap before the upgrade converges one budget per upload. */
  @Test
  void aProjectAboveTheCapNeverRemovesMoreThanTheBudgetPerUpload(@TempDir Path root)
      throws IOException {
    MutationReportStorageService filling = storage(root, 8, 0);
    for (int i = 1; i <= 4; i++) {
      age(store(filling, "proj", "pull-" + i), 100 * DAY);
    }
    MutationReportStorageService storage = storage(root, 2, 14);
    storage.setPrSweepBudget(1);

    for (int left = 3; left >= 2; left--) {
      assertThrows(
          MutationReportStorageService.BranchLimitException.class,
          () -> store(storage, "proj", "main"));
      assertEquals(left, branches(root));
    }

    assertDoesNotThrow(() -> store(storage, "proj", "main"));
    assertEquals(2, branches(root));
  }

  @Test
  void aProjectAboveTheCapKeepsEverythingAndStaysWritableWithTheCleanupOff(@TempDir Path root)
      throws IOException {
    MutationReportStorageService filling = storage(root, 8, 0);
    for (int i = 1; i <= 3; i++) {
      age(store(filling, "proj", "pull-" + i), 100 * DAY);
    }
    MutationReportStorageService lowered = storage(root, 1, 0);

    assertDoesNotThrow(() -> store(lowered, "proj", "pull-1"));
    assertThrows(
        MutationReportStorageService.BranchLimitException.class,
        () -> store(lowered, "proj", "main"));
    assertEquals(3, branches(root));
    assertDoesNotThrow(() -> store(storage(root, 4, 0), "proj", "main"));
  }

  @Test
  void aRemovalThatFailsUsesUpTheBudgetToo(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path stuck = store(storage, "proj", "pull-1");
    Path next = store(storage, "proj", "pull-2");
    age(stuck, 100 * DAY);
    age(next, 100 * DAY);
    storage.setPrSweepBudget(1);

    try (MockedStatic<Files> ignored = failing("deleteIfExists", stuck)) {
      store(storage, "proj", "main");
    }

    assertTrue(Files.exists(stuck));
    assertTrue(Files.exists(next));
  }

  @Test
  void aDeleteKeepsTheProjectDirectoryForALegacyMoveInFlight(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    store(storage, "proj", "other");
    Path legacy = root.resolve("proj/main/current.json.gz");
    Files.createDirectories(legacy.getParent());
    Files.writeString(legacy, "legacy");
    MutationReportStorageService moving =
        new MutationReportStorageService(config(root, 8, 14)) {
          @Override
          void beforeLegacyMove(Path from, Path to) {
            try {
              storage.deleteReport("proj", "other"); // another process: no shared lock
            } catch (IOException e) {
              throw new java.io.UncheckedIOException(e);
            }
          }
        };

    moving.loadReport("proj", "main");

    assertTrue(Files.exists(root.resolve("@mutation-reports/proj/main/current.json.gz")));
  }

  /** A move that fails while the legacy data is still there must not let a new report shadow it. */
  @Test
  void aLegacyMoveThatLosesItsTargetFailsTheUploadInsteadOfShadowing(@TempDir Path root)
      throws IOException {
    Path legacy = root.resolve("proj/main/current.json.gz");
    Files.createDirectories(legacy.getParent());
    Files.writeString(legacy, "legacy");
    Path target = root.resolve("@mutation-reports/proj/main");
    MutationReportStorageService storage = storage(root, 8, 14);

    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation -> {
              if ("move".equals(invocation.getMethod().getName())
                  && target.equals(invocation.getArgument(1))) {
                throw new java.nio.file.NoSuchFileException(target.toString());
              }
              return invocation.callRealMethod();
            })) {
      assertThrows(java.nio.file.NoSuchFileException.class, () -> store(storage, "proj", "main"));
    }

    assertTrue(Files.exists(legacy));
    assertFalse(Files.exists(target));
  }

  @Test
  void aBranchDirectoryWithoutReportsTakesNoSlotAndNoSweepBudget(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, 2, 14);
    storage.setPrSweepBudget(1);
    Path expired = store(storage, "proj", "pull-1");
    age(expired, 100 * DAY);
    Path empty = root.resolve("@mutation-reports/proj/pull-0");
    Files.createDirectories(empty);

    store(storage, "proj", "main");

    assertTrue(Files.exists(empty));
    assertFalse(Files.exists(expired));
    assertDoesNotThrow(() -> store(storage, "proj", "develop"));
  }

  @Test
  void anUnreadableBranchCountsAsHeldWithoutBlockingOrLeakingItsPath(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, 3, 14);
    Path tools = store(storage, "proj", "broken").getParent();

    try (MockedStatic<Files> ignored = failing("list", tools)) {
      assertDoesNotThrow(() -> store(storage, "proj", "main"));
      assertDoesNotThrow(() -> store(storage, "proj", "develop"));
      var refused =
          assertThrows(
              MutationReportStorageService.BranchLimitException.class,
              () -> store(storage, "proj", "third"));
      assertFalse(refused.getMessage().contains("broken"), refused.getMessage());
    }
  }

  @Test
  void theSweepKeepsTheProjectDirectory(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    age(store(storage, "proj", "pull-1"), 100 * DAY);
    Path projectDir = root.resolve("@mutation-reports/proj");

    try (MockedStatic<Files> files =
        mockStatic(Files.class, invocation -> invocation.callRealMethod())) {
      store(storage, "proj", "main");
      files.verify(() -> Files.deleteIfExists(projectDir), org.mockito.Mockito.never());
    }
  }

  @Test
  void theSweepFollowsNeitherALinkedBranchNorALinkedToolsDirectory(
      @TempDir Path root, @TempDir Path outside) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path foreign = outside.resolve("tools/pitest.json.gz");
    Files.createDirectories(foreign.getParent());
    Files.writeString(foreign, "x");
    age(foreign, 100 * DAY);
    Path project = root.resolve("@mutation-reports/proj");
    Files.createDirectories(project.resolve("pull-2"));
    try {
      Files.createSymbolicLink(project.resolve("pull-1"), outside);
      Files.createSymbolicLink(project.resolve("pull-2/tools"), foreign.getParent());
    } catch (IOException | UnsupportedOperationException noLinks) {
      abort("this host cannot create symbolic links");
    }

    store(storage, "proj", "main");

    assertTrue(Files.exists(foreign));
  }

  @Test
  void aDeleteWaitsForAnUploadOfTheSameProject(@TempDir Path root) throws Exception {
    AtomicReference<Thread> delete = new AtomicReference<>();
    MutationReportStorageService storage =
        new MutationReportStorageService(config(root, 8, 14)) {
          @Override
          void beforeToolLimitCheck(Path branchDir) {
            if (delete.get() == null) {
              String other = otherStripe(this, root, branchDir);
              delete.set(startAndAwaitBlockedOrDone(() -> deleteReport("proj", other)));
              assertEquals(Thread.State.BLOCKED, delete.get().getState());
            }
          }
        };

    store(storage, "proj", "main");
    delete.get().join();
  }

  @Test
  void theSweepWaitsForTheLockOfTheBranchItRemoves(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path main = store(storage, "proj", "main").getParent().getParent();
    String stale = otherStripe(storage, root, main);
    Path expired = store(storage, "proj", stale);
    age(expired, 100 * DAY);
    Thread upload;

    synchronized (storage.lockOf(expired.getParent().getParent())) {
      upload = startAndAwaitBlockedOrDone(() -> store(storage, "proj", "main"));
      assertEquals(Thread.State.BLOCKED, upload.getState());
      assertTrue(Files.exists(expired));
    }
    upload.join();

    assertFalse(Files.exists(expired));
  }

  private static String otherStripe(MutationReportStorageService storage, Path root, Path branch) {
    for (int i = 1; ; i++) {
      Path candidate = root.resolve("@mutation-reports/proj/pull-" + i);
      if (storage.lockOf(candidate) != storage.lockOf(branch)) {
        return "pull-" + i;
      }
    }
  }

  private interface Action {
    void run() throws IOException;
  }

  private static Thread startAndAwaitBlockedOrDone(Action action) {
    Thread thread =
        new Thread(
            () -> {
              try {
                action.run();
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            });
    thread.start();
    while (thread.getState() != Thread.State.BLOCKED
        && thread.getState() != Thread.State.TERMINATED) {
      Thread.onSpinWait();
    }
    return thread;
  }

  private static MockedStatic<Files> failing(String method, Path target) {
    return mockStatic(
        Files.class,
        invocation -> {
          if (method.equals(invocation.getMethod().getName())
              && target.equals(invocation.getArgument(0))) {
            throw new IOException("unreadable " + target);
          }
          return invocation.callRealMethod();
        });
  }
}
