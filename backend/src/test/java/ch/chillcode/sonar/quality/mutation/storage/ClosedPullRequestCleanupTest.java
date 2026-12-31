package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService.ClosedCleanup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.sonar.api.config.Configuration;

/** Pull request reports are removed only for a pull request the caller says is closed. */
class ClosedPullRequestCleanupTest {

  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");
  private static final Instant LONG_AGO = NOW.minus(Duration.ofDays(100));
  private static final Instant JUST_EXPIRED = NOW.minus(Duration.ofDays(14)).minusMillis(1);

  private static MutationReportStorageService storage(Path root, int maxBranches, int prDays) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.maxBranchesPerProject"))
        .thenReturn(Optional.of(maxBranches));
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.of(prDays));
    MutationReportStorageService storage = new MutationReportStorageService(config);
    storage.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
    return storage;
  }

  private static Path aged(Path file, Instant time) throws IOException {
    Files.setLastModifiedTime(file, FileTime.from(time));
    return file;
  }

  @Test
  void anUploadKeepsAPullRequestReportHoweverOld(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path open = aged(store(storage, "pull-1"), LONG_AGO);

    store(storage, "main");

    assertTrue(Files.exists(open));
  }

  @Test
  void removesAPullRequestClosedAndLastUploadedBeforeTheRetention(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, 2, 14);
    store(storage, "main");
    Path closed = aged(store(storage, "PR-1"), JUST_EXPIRED);

    assertEquals(
        ClosedCleanup.DELETED, storage.deleteClosedPullRequest("proj", "PR-1", JUST_EXPIRED));

    assertFalse(Files.exists(closed.getParent().getParent()));
    assertTrue(Files.exists(root.resolve("@mutation-reports/proj")));
    assertDoesNotThrow(() -> store(storage, "pull-2"));
  }

  @Test
  void keepsAPullRequestClosedOrUploadedWithinTheRetention(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Instant atLimit = NOW.minus(Duration.ofDays(14));
    Path closedRecently = aged(store(storage, "pull-1"), LONG_AGO);
    Path uploadedRecently = aged(store(storage, "pull-2"), atLimit);

    assertEquals(ClosedCleanup.RECENT, storage.deleteClosedPullRequest("proj", "pull-1", atLimit));
    assertEquals(ClosedCleanup.RECENT, storage.deleteClosedPullRequest("proj", "pull-2", LONG_AGO));

    assertTrue(Files.exists(closedRecently));
    assertTrue(Files.exists(uploadedRecently));
  }

  @Test
  void zeroRetentionDaysKeepEverything(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 0);
    Path old = aged(store(storage, "pull-1"), LONG_AGO);

    assertEquals(
        ClosedCleanup.RETENTION_OFF, storage.deleteClosedPullRequest("proj", "pull-1", LONG_AGO));

    assertTrue(Files.exists(old));
  }

  @Test
  void negativeRetentionDaysFallBackToTheDefault(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, -1);
    aged(store(storage, "pull-1"), JUST_EXPIRED);

    assertEquals(
        ClosedCleanup.RECENT,
        storage.deleteClosedPullRequest("proj", "pull-1", NOW.minus(Duration.ofDays(13))));
    assertEquals(
        ClosedCleanup.DELETED, storage.deleteClosedPullRequest("proj", "pull-1", JUST_EXPIRED));
  }

  @ParameterizedTest
  @ValueSource(strings = {"main", "pull-1-fix", "feature/pull-1"})
  void refusesABranchThatIsNoPullRequest(String branch, @TempDir Path root) {
    MutationReportStorageService storage = storage(root, 8, 14);

    assertThrows(
        IllegalArgumentException.class,
        () -> storage.deleteClosedPullRequest("proj", branch, LONG_AGO));
  }

  @Test
  void findsNothingWithoutAReportAndLeavesLegacyDirectoriesAlone(@TempDir Path root)
      throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path legacy = root.resolve("proj/pull-9/current.json.gz");
    Files.createDirectories(legacy.getParent());
    Files.writeString(legacy, "legacy");
    aged(legacy, LONG_AGO);
    Path empty = root.resolve("@mutation-reports/proj/pull-8");
    Files.createDirectories(empty);

    assertEquals(
        ClosedCleanup.NO_REPORT, storage.deleteClosedPullRequest("proj", "pull-9", LONG_AGO));
    assertEquals(
        ClosedCleanup.NO_REPORT, storage.deleteClosedPullRequest("proj", "pull-8", LONG_AGO));

    assertTrue(Files.exists(legacy));
    assertFalse(Files.exists(root.resolve("@mutation-reports/proj/pull-9")));
    assertTrue(Files.exists(empty));
  }

  @Test
  void oneRecentToolKeepsTheWholeClosedPullRequest(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path first = aged(store(storage, "pull-1"), LONG_AGO);
    for (String name : new String[] {"a-tool.json.gz", "z-tool.json.gz"}) {
      Path recent = first.resolveSibling(name);
      Files.copy(first, recent);
      aged(recent, NOW); // a copy keeps the old time on some file systems

      assertEquals(
          ClosedCleanup.RECENT, storage.deleteClosedPullRequest("proj", "pull-1", LONG_AGO));

      assertTrue(Files.exists(first));
      aged(recent, LONG_AGO);
    }
  }

  @Test
  void followsNoLinkedProjectBranchOrToolsDirectory(@TempDir Path root, @TempDir Path outside)
      throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path foreign = outside.resolve("pull-1/tools/pitest-java.json.gz");
    Files.createDirectories(foreign.getParent());
    Files.writeString(foreign, "x");
    aged(foreign, LONG_AGO);
    Path reports = root.resolve("@mutation-reports");
    Files.createDirectories(reports.resolve("proj/pull-3"));
    try {
      Files.createSymbolicLink(reports.resolve("linked"), outside);
      Files.createSymbolicLink(reports.resolve("proj/pull-2"), outside.resolve("pull-1"));
      Files.createSymbolicLink(reports.resolve("proj/pull-3/tools"), foreign.getParent());
    } catch (IOException | UnsupportedOperationException noLinks) {
      abort("this host cannot create symbolic links");
    }

    for (String[] target :
        new String[][] {{"linked", "pull-1"}, {"proj", "pull-2"}, {"proj", "pull-3"}}) {
      assertEquals(
          ClosedCleanup.NO_REPORT, storage.deleteClosedPullRequest(target[0], target[1], LONG_AGO));
    }

    assertTrue(Files.exists(foreign));
  }

  @Test
  void aLinkedProjectDirectoryIsNotEntered(@TempDir Path root) throws IOException {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path report = aged(store(storage, "pull-1"), LONG_AGO);
    Path projectDir = root.resolve("@mutation-reports/proj");

    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation ->
                "isDirectory".equals(invocation.getMethod().getName())
                        && projectDir.equals(invocation.getArgument(0))
                    ? false
                    : invocation.callRealMethod())) {
      assertEquals(
          ClosedCleanup.NO_REPORT, storage.deleteClosedPullRequest("proj", "pull-1", LONG_AGO));
    }

    assertTrue(Files.exists(report));
  }

  @Test
  void waitsForTheLockOfTheBranch(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, 8, 14);
    Path report = aged(store(storage, "pull-1"), LONG_AGO);
    Thread cleanup =
        new Thread(
            () -> {
              try {
                storage.deleteClosedPullRequest("proj", "pull-1", LONG_AGO);
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            });

    synchronized (storage.lockOf(report.getParent().getParent())) {
      cleanup.start();
      while (cleanup.getState() != Thread.State.BLOCKED
          && cleanup.getState() != Thread.State.TERMINATED) {
        Thread.onSpinWait();
      }
      assertEquals(Thread.State.BLOCKED, cleanup.getState());
      assertTrue(Files.exists(report));
    }
    cleanup.join();

    assertFalse(Files.exists(report));
  }

  private static Path store(MutationReportStorageService storage, String branch)
      throws IOException {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setProject("proj");
    report.setBranch(branch);
    report.setSummary(new NormalizedMutationReport.MutationSummary());
    return storage.storeReport(report);
  }
}
