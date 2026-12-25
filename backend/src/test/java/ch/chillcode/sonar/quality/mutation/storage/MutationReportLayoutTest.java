package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.sonar.api.config.Configuration;

/**
 * Report directories are injective in project key and branch ({@code @mutation-reports}), and a
 * legacy directory is used only by the one key that provably owns it, moved on first access.
 */
// Tests with latches and extra threads: a wrong lock fails within the timeout instead of hanging
// (a separate thread, so a test stuck in a spin or monitor wait is abandoned too).
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MutationReportLayoutTest {

  private static final ObjectMapper MAPPER =
      new ObjectMapper().registerModule(new JavaTimeModule());

  @TempDir Path root;

  private static Configuration config(Path root) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.of(1));
    return config;
  }

  private MutationReportStorageService storage() {
    return new MutationReportStorageService(config(root));
  }

  private static NormalizedMutationReport report(String project, String branch, int total) {
    return report(project, branch, total, "stryker");
  }

  /** A report of {@code tool} with {@code total} mutants, stored under the tool's own name. */
  private static NormalizedMutationReport report(
      String project, String branch, int total, String tool) {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setProject(project);
    report.setBranch(branch);
    report.setTool(tool);
    NormalizedMutationReport.MutationSummary summary =
        new NormalizedMutationReport.MutationSummary();
    summary.setTotal(total);
    report.setSummary(summary);
    return report;
  }

  /** What the legacy layout (plugin 1.2.0 and older) named a project key or branch. */
  private static String legacySanitize(String value) {
    return value.replaceAll("[^a-zA-Z0-9._-]", "_");
  }

  /** Writes a legacy single report of {@code total} mutants where plugin 1.2.0 kept it. */
  private Path writeLegacy(String project, String branch, int total) throws IOException {
    Path file =
        root.resolve(legacySanitize(project))
            .resolve(legacySanitize(branch))
            .resolve("current.json.gz");
    Files.createDirectories(file.getParent());
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      MAPPER.writeValue(out, report(project, branch, total));
    }
    return file;
  }

  private static List<Integer> totals(
      MutationReportStorageService storage, String project, String branch) throws IOException {
    List<Integer> totals = new ArrayList<>();
    for (MutationReportStorageService.ToolReport tool : storage.loadToolReports(project, branch)) {
      totals.add(tool.report().getSummary().getTotal());
    }
    return totals;
  }

  private Map<String, byte[]> filesBelow(Path dir) throws IOException {
    Map<String, byte[]> files = new TreeMap<>();
    if (!Files.exists(dir)) {
      return files;
    }
    try (Stream<Path> paths = Files.walk(dir)) {
      for (Path path : paths.filter(Files::isRegularFile).toList()) {
        files.put(root.relativize(path).toString(), Files.readAllBytes(path));
      }
    }
    return files;
  }

  private static void assertSameFiles(Map<String, byte[]> expected, Map<String, byte[]> actual) {
    assertEquals(expected.keySet(), actual.keySet());
    expected.forEach((path, bytes) -> assertArrayEquals(bytes, actual.get(path), path));
  }

  // ---- the ownership rule ----

  /**
   * The argument behind {@code ownsLegacyDirectory}, checked exhaustively over every value of up to
   * three characters from an alphabet with kept, replaced and {@code _} characters: whenever an
   * owning value and any other value share a legacy directory, they are the same value.
   */
  @Test
  void anOwningValueSharesItsLegacyDirectoryWithNoOtherValue() {
    String[] alphabet = {"a", "Z", "7", ".", "-", "_", ":", "/", " ", "é", "😀"};
    List<String> values = new ArrayList<>();
    for (String a : alphabet) {
      values.add(a);
      for (String b : alphabet) {
        values.add(a + b);
        for (String c : alphabet) {
          values.add(a + b + c);
        }
      }
    }
    int owning = 0;
    for (String owner : values) {
      if (!MutationReportStorageService.ownsLegacyDirectory(owner)) {
        continue;
      }
      owning++;
      assertEquals(owner, legacySanitize(owner), "an owning value keeps its name");
      for (String other : values) {
        if (legacySanitize(other).equals(legacySanitize(owner))) {
          assertEquals(owner, other, "shares the legacy directory of " + owner);
        }
      }
    }
    assertEquals(5 + 25 + 125, owning, "every value over a, Z, 7, '.' and '-' owns its directory");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "a:b|a_b",
        "a b|a_b",
        "feature/x|feature_x",
        "Haembina_dosiary|Haembina:dosiary",
        "_|é"
      })
  void valuesThatShareALegacyDirectoryOwnNone(String one, String other) {
    assertEquals(legacySanitize(one), legacySanitize(other));
    assertFalse(MutationReportStorageService.ownsLegacyDirectory(one));
    assertFalse(MutationReportStorageService.ownsLegacyDirectory(other));
  }

  // ---- injective layout ----

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {"a:b|main|a_b|main", "a b|main|a_b|main", "proj|feature/x|proj|feature_x"})
  void keysThatSanitizeAlikeNeverSeeEachOthersReport(
      String project, String branch, String otherProject, String otherBranch) throws IOException {
    MutationReportStorageService storage = storage();
    storage.storeReport(report(project, branch, 11));

    assertTrue(storage.loadToolReports(otherProject, otherBranch).isEmpty());
    assertNull(storage.loadReport(otherProject, otherBranch));

    storage.storeReport(report(otherProject, otherBranch, 22));
    assertEquals(List.of(11), totals(storage, project, branch));
    assertEquals(List.of(22), totals(storage, otherProject, otherBranch));

    storage.deleteReport(otherProject, otherBranch, "stryker");
    assertEquals(List.of(11), totals(storage, project, branch));
    storage.storeReport(report(otherProject, otherBranch, 22));
    storage.deleteReport(otherProject, otherBranch);
    assertEquals(List.of(11), totals(storage, project, branch));
  }

  @Test
  void storesBelowTheReportRootWithInjectivelyEncodedSegments() throws IOException {
    Path stored = storage().storeReport(report("a:b", "feature/x", 1), "stryker");

    assertEquals(root.resolve("@mutation-reports/a_3ab/feature_2fx/tools/stryker.json.gz"), stored);
  }

  /** Java writes a lone surrogate as "?", so the value would otherwise share "a?"'s directory. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {"a\uD800|main", "proj|a\uDC00", "proj|x\uD83D"})
  void refusesALoneSurrogateInProjectKeyOrBranch(String project, String branch) throws IOException {
    MutationReportStorageService storage = storage();
    storage.storeReport(report("a?", "main", 1));
    storage.storeReport(report("proj", "a?", 1));
    storage.storeReport(report("proj", "x?", 1));
    Map<String, byte[]> before = filesBelow(root);

    NormalizedMutationReport refused = report(project, branch, 2);
    assertThrows(IllegalArgumentException.class, () -> storage.storeReport(refused));
    assertThrows(IllegalArgumentException.class, () -> storage.loadToolReports(project, branch));
    assertThrows(IllegalArgumentException.class, () -> storage.deleteReport(project, branch));
    assertSameFiles(before, filesBelow(root));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {"a:b|main", "a b|main", "a_b|main", "proj|feature/x"})
  void legacyDataOfASharedDirectoryIsNeverReadWrittenOrDeleted(String project, String branch)
      throws IOException {
    MutationReportStorageService storage = storage();
    Path legacy = writeLegacy(project, branch, 99);
    Map<String, byte[]> before = filesBelow(legacy.getParent());

    assertNull(storage.loadReport(project, branch));
    assertTrue(storage.loadToolReports(project, branch).isEmpty());
    storage.storeReport(report(project, branch, 5));
    assertEquals(List.of(5), totals(storage, project, branch));
    storage.deleteReport(project, branch, "stryker");
    storage.deleteReport(project, branch);

    assertSameFiles(before, filesBelow(legacy.getParent()));
  }

  // ---- migration of owned legacy data ----

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "proj|main",
        "AssetAllocator|main",
        "chillcode-website|release-1.2",
        "my.proj|pull-12"
      })
  void ownedLegacyDataIsServedAndMovedOnce(String project, String branch) throws IOException {
    MutationReportStorageService storage = storage();
    Path legacy = writeLegacy(project, branch, 7);
    byte[] bytes = Files.readAllBytes(legacy);
    Path moved =
        root.resolve("@mutation-reports")
            .resolve(project)
            .resolve(branch)
            .resolve("current.json.gz");

    assertEquals(List.of(7), totals(storage, project, branch));

    assertFalse(Files.exists(legacy.getParent()), "the legacy branch directory is gone");
    assertFalse(Files.exists(root.resolve(project)), "and its empty project directory");
    assertArrayEquals(bytes, Files.readAllBytes(moved));

    assertEquals(7, storage.loadReport(project, branch).getSummary().getTotal());
    assertFalse(Files.exists(legacy.getParent()), "a second access finds only the new location");
  }

  @Test
  void everyPathMovesOwnedLegacyDataFirst() throws IOException {
    MutationReportStorageService storage = storage();

    writeLegacy("proj", "a", 1);
    storage.storeReport(report("proj", "a", 2, "pitest"));
    assertEquals(List.of(2, 1), totals(storage, "proj", "a"), "the upload kept the legacy report");

    writeLegacy("proj", "b", 1);
    storage.storeReport(report("proj", "b", 3));
    assertEquals(List.of(3), totals(storage, "proj", "b"), "the upload replaced its own tool");

    writeLegacy("proj", "c", 1);
    storage.deleteReport("proj", "c", "stryker");
    assertNull(storage.loadReport("proj", "c"), "delete of the tool reached the legacy report");

    writeLegacy("proj", "d", 1);
    storage.deleteReport("proj", "d");
    assertNull(storage.loadReport("proj", "d"), "delete of the branch reached the legacy report");

    for (String branch : List.of("a", "b", "c", "d")) {
      assertFalse(Files.exists(root.resolve("proj").resolve(branch)), branch);
    }
  }

  @Test
  void theProjectsOtherLegacyBranchesStayUntilTheirOwnAccess() throws IOException {
    MutationReportStorageService storage = storage();
    writeLegacy("proj", "main", 1);
    Path other = writeLegacy("proj", "develop", 2);

    assertEquals(List.of(1), totals(storage, "proj", "main"));

    assertTrue(Files.exists(other));
    assertEquals(List.of(2), totals(storage, "proj", "develop"));
    assertFalse(Files.exists(root.resolve("proj")));
  }

  @Test
  void theNewLocationWinsWhenBothExist() throws IOException {
    MutationReportStorageService storage = storage();
    storage.storeReport(report("proj", "main", 3));
    Path legacy = writeLegacy("proj", "main", 9);
    byte[] bytes = Files.readAllBytes(legacy);

    assertEquals(List.of(3), totals(storage, "proj", "main"));
    assertArrayEquals(bytes, Files.readAllBytes(legacy), "the legacy directory stays untouched");
  }

  @Test
  void aLegacyPathThatIsNoDirectoryIsIgnored() throws IOException {
    MutationReportStorageService storage = storage();
    Files.createDirectories(root.resolve("proj"));
    Files.writeString(root.resolve("proj/main"), "not a directory");

    assertNull(storage.loadReport("proj", "main"));
    assertEquals("not a directory", Files.readString(root.resolve("proj/main")));
  }

  @Test
  void aSymlinkedLegacyBranchIsNeverMovedOrRead(@TempDir Path outside) throws IOException {
    MutationReportStorageService storage = storage();
    Path target = outside.resolve("main");
    Files.createDirectories(target);
    Files.copy(writeLegacy("elsewhere", "main", 5), target.resolve("current.json.gz"));
    Files.createDirectories(root.resolve("proj"));
    Files.createSymbolicLink(root.resolve("proj/main"), target);

    assertNull(storage.loadReport("proj", "main"));
    assertTrue(Files.isSymbolicLink(root.resolve("proj/main")));
    assertTrue(Files.exists(target.resolve("current.json.gz")));
  }

  @Test
  void aLegacyBranchBelowASymlinkedProjectIsNeverMovedOrRead(@TempDir Path outside)
      throws IOException {
    MutationReportStorageService storage = storage();
    Path target = outside.resolve("proj");
    Files.createDirectories(target.resolve("main"));
    Files.copy(writeLegacy("elsewhere", "main", 5), target.resolve("main/current.json.gz"));
    Files.createSymbolicLink(root.resolve("proj"), target);

    assertNull(storage.loadReport("proj", "main"));
    assertTrue(Files.exists(target.resolve("main/current.json.gz")));
  }

  @Test
  void aMoveDoneMeanwhileByAnotherProcessIsNoError() throws IOException {
    MutationReportStorageService storage =
        new MutationReportStorageService(config(root)) {
          @Override
          void beforeLegacyMove(Path legacy, Path dir) {
            try {
              Files.move(legacy, dir); // the Compute Engine, a second JVM, is faster
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          }
        };
    writeLegacy("proj", "main", 4);

    assertEquals(List.of(4), totals(storage, "proj", "main"));
    assertFalse(Files.exists(root.resolve("proj/main")));
  }

  /**
   * An upload that arrives while the legacy directory is being moved waits on the branch lock and
   * then writes into the moved directory: both reports survive. The interleaving is forced through
   * the seam, without sleeps: the upload thread is started under the lock and the move only runs
   * once that thread is blocked on it.
   */
  @Test
  void anUploadDuringTheMoveLosesNoReport() throws Exception {
    AtomicReference<Thread> upload = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    MutationReportStorageService[] holder = new MutationReportStorageService[1];
    MutationReportStorageService storage =
        new MutationReportStorageService(config(root)) {
          @Override
          void beforeLegacyMove(Path legacy, Path dir) {
            if (upload.get() != null) {
              return;
            }
            Thread thread =
                new Thread(
                    () -> {
                      try {
                        holder[0].storeReport(report("proj", "main", 2, "pitest"));
                      } catch (Throwable e) {
                        failure.set(e);
                      }
                    });
            upload.set(thread);
            thread.start();
            while (thread.getState() != Thread.State.BLOCKED) {
              Thread.onSpinWait();
            }
          }
        };
    holder[0] = storage;
    writeLegacy("proj", "main", 1);

    // The reader may already see the upload; the legacy report is there in any case.
    assertTrue(totals(storage, "proj", "main").contains(1));
    upload.get().join();

    assertNull(failure.get());
    assertEquals(List.of(2, 1), totals(storage, "proj", "main"));
    assertFalse(Files.exists(root.resolve("proj")));
  }

  // ---- pull request cleanup over both layouts ----

  @Test
  void pullRequestCleanupCoversLegacyDirectoriesNotMovedYet() throws IOException {
    MutationReportStorageService storage = storage();
    Path legacy = writeLegacy("proj", "pull-9", 1);
    Files.setLastModifiedTime(
        legacy,
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3L * 86_400_000L));
    Path shared = writeLegacy("a:b", "pull-9", 1);
    Files.setLastModifiedTime(
        shared,
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3L * 86_400_000L));
    Path fresh = writeLegacy("proj", "pull-10", 1);

    storage.cleanupOldPRReports();

    assertFalse(Files.exists(legacy));
    assertFalse(Files.exists(shared));
    assertTrue(Files.exists(fresh));
  }
}
