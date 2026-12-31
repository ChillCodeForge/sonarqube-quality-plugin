package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
  void keepsOldBranchesThatAreNoPullRequestAndOtherProjects(@TempDir Path root)
      throws IOException {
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
  void aFailingRemovalNeitherFailsTheUploadNorStopsTheSweep(@TempDir Path root)
      throws IOException {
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
}
