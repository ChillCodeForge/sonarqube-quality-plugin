package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.sonar.api.config.Configuration;

/** The read-only inventory of report directories left in the layout of plugin 1.2.0 (#113). */
class LegacyInventoryTest {

  @TempDir Path root;

  private MutationReportStorageService storage() {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    return new MutationReportStorageService(config);
  }

  private Path file(String relative, String content) throws IOException {
    Path file = root.resolve(relative);
    Files.createDirectories(file.getParent());
    return Files.writeString(file, content);
  }

  private static LegacyInventory.Entry entry(
      LegacyInventory.Result result, String project, String branch) {
    return result.directories().stream()
        .filter(e -> e.project().equals(project) && String.valueOf(e.branch()).equals(branch))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void classifiesEveryDirectoryByWhatTheLayoutProves() throws IOException {
    file("nutrition/ci_250-runtime/current.json.gz", "ab");
    file("unknown/main/current.json.gz", "a");
    file("proj/main/current.json.gz", "a");
    file("@mutation-reports/proj/main/tools/pitest.json.gz", "new");

    LegacyInventory.Result result = storage().legacyInventory();

    assertEquals(
        LegacyInventory.Status.NO_OWNER, entry(result, "nutrition", "ci_250-runtime").status());
    assertEquals(LegacyInventory.Status.MOVES_ON_ACCESS, entry(result, "unknown", "main").status());
    assertEquals(LegacyInventory.Status.SHADOWED, entry(result, "proj", "main").status());
    assertEquals(3, result.directories().size());
    assertFalse(result.truncated());
  }

  @Test
  void countsReportsAndEverythingElseSeparately() throws IOException {
    Path current = file("a_b/main/current.json.gz", "12");
    Path tool = file("a_b/main/tools/pitest.json.gz", "345");
    file("a_b/main/tools/notes.txt", "x");
    file("a_b/main/stray", "x");
    Files.setLastModifiedTime(current, FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
    Files.setLastModifiedTime(tool, FileTime.from(Instant.parse("2026-02-01T00:00:00Z")));

    LegacyInventory.Entry entry = entry(storage().legacyInventory(), "a_b", "main");

    assertEquals(2, entry.reportFiles());
    assertEquals(5, entry.reportBytes());
    assertEquals(Instant.parse("2026-02-01T00:00:00Z"), entry.newestReportAt());
    assertEquals(2, entry.otherEntries());
  }

  @Test
  void aProjectDirectoryWithoutBranchesIsEmptyAndCountsItsFiles() throws IOException {
    Files.createDirectories(root.resolve("empty_one"));
    file("owned/stray", "x");
    file("top-level-file", "x");

    LegacyInventory.Result result = storage().legacyInventory();

    assertEquals(2, result.directories().size());
    LegacyInventory.Entry owned = entry(result, "owned", "null");
    assertEquals(LegacyInventory.Status.EMPTY, owned.status());
    assertEquals(1, owned.otherEntries());
    assertNull(owned.newestReportAt());
    assertEquals(LegacyInventory.Status.EMPTY, entry(result, "empty_one", "null").status());
  }

  @Test
  void aFileBesideTheBranchesIsNoBranchAndTheNewestReportWins() throws IOException {
    file("a_b/stray", "x");
    Path current = file("a_b/main/current.json.gz", "1");
    Path tool = file("a_b/main/tools/pitest.json.gz", "1");
    Files.setLastModifiedTime(current, FileTime.from(Instant.parse("2026-03-01T00:00:00Z")));
    Files.setLastModifiedTime(tool, FileTime.from(Instant.parse("2026-02-01T00:00:00Z")));

    LegacyInventory.Result result = storage().legacyInventory();

    assertEquals(1, result.directories().size());
    assertEquals(
        Instant.parse("2026-03-01T00:00:00Z"), result.directories().get(0).newestReportAt());
  }

  @Test
  void anUnreadableBranchIsReportedOnItsOwn() throws IOException {
    file("a_b/main/current.json.gz", "a");
    MutationReportStorageService storage = storage();
    Path branch = root.resolve("a_b/main");

    LegacyInventory.Result result;
    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation -> {
              if ("newDirectoryStream".equals(invocation.getMethod().getName())
                  && branch.equals(invocation.getArgument(0))) {
                throw new IOException("unreadable");
              }
              return invocation.callRealMethod();
            })) {
      result = storage.legacyInventory();
    }

    assertEquals(LegacyInventory.Status.UNREADABLE, entry(result, "a_b", "main").status());
  }

  @Test
  void aLinkedBranchIsNamedButNeverFollowed(@TempDir Path outside) throws IOException {
    Files.createDirectories(root.resolve("proj"));
    try {
      Files.createSymbolicLink(root.resolve("proj/linked"), outside);
    } catch (IOException | UnsupportedOperationException noLinks) {
      abort("this host cannot create symbolic links");
    }

    LegacyInventory.Result result = storage().legacyInventory();

    assertEquals(LegacyInventory.Status.LINK, entry(result, "proj", "linked").status());
  }

  @Test
  void changesNothingOnDisk() throws IOException {
    file("proj/main/current.json.gz", "a");
    file("a_b/main/current.json.gz", "a");
    List<String> before = tree();

    storage().legacyInventory();

    assertEquals(before, tree());
  }

  private List<String> tree() throws IOException {
    try (Stream<Path> paths = Files.walk(root)) {
      return paths.map(path -> root.relativize(path).toString()).sorted().toList();
    }
  }

  @Test
  void aFullListStopsReadingAndSaysItIsTruncated() throws IOException {
    for (String branch : new String[] {"a", "b", "c"}) {
      file("a_b/" + branch + "/current.json.gz", "x");
    }
    file("c_d/main/current.json.gz", "x");
    List<Path> opened = new ArrayList<>();
    List<Path> stated = new ArrayList<>();

    LegacyInventory.Result result;
    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation -> {
              String method = invocation.getMethod().getName();
              if ("readAttributes".equals(method)) {
                stated.add(invocation.getArgument(0));
              }
              if ("newDirectoryStream".equals(method) || "list".equals(method)) {
                opened.add(invocation.getArgument(0));
              }
              return invocation.callRealMethod();
            })) {
      result = LegacyInventory.of(root, 1);
    }

    assertTrue(result.truncated());
    assertEquals(1, result.directories().size());
    assertEquals(1, stated.stream().filter(p -> p.endsWith("current.json.gz")).distinct().count());
    // the storage root and one project directory, then that one branch
    assertEquals(1, opened.stream().filter(p -> root.equals(p.getParent())).count());
  }

  // The listing order of projects is up to the file system, so one project alone holds the surplus.
  @Test
  void aProjectWithMoreBranchesThanFitTruncatesTheList() throws IOException {
    file("a_b/a/current.json.gz", "x");
    file("a_b/b/current.json.gz", "x");

    LegacyInventory.Result result = LegacyInventory.of(root, 1);

    assertTrue(result.truncated());
    assertEquals(1, result.directories().size());
  }

  @Test
  void anExactlyFullListIsNotTruncated() throws IOException {
    file("a_b/main/current.json.gz", "x");
    file("c_d/main/current.json.gz", "x");
    file("top-level-file", "x");
    Files.createDirectories(root.resolve("@mutation-reports/p"));

    LegacyInventory.Result result = LegacyInventory.of(root, 2);

    assertFalse(result.truncated());
    assertEquals(2, result.directories().size());
  }

  @Test
  void aFullListIsTruncatedByOneMoreProject() throws IOException {
    Files.createDirectories(root.resolve("a_b"));
    Files.createDirectories(root.resolve("c_d"));

    LegacyInventory.Result result = LegacyInventory.of(root, 1);

    assertTrue(result.truncated());
    assertEquals(1, result.directories().size());
  }

  @Test
  void aProjectThatFailsAfterFillingTheListOnlyTruncatesIt() throws IOException {
    file("a_b/main/current.json.gz", "x");
    Path project = root.resolve("a_b");
    Path branch = project.resolve("main");

    LegacyInventory.Result result;
    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation -> {
              if ("newDirectoryStream".equals(invocation.getMethod().getName())
                  && project.equals(invocation.getArgument(0))) {
                return failingAfter(branch);
              }
              return invocation.callRealMethod();
            })) {
      result = LegacyInventory.of(root, 1);
    }

    assertTrue(result.truncated());
    assertEquals(1, result.directories().size());
  }

  /** A directory listing that yields one entry and then fails, as an I/O error midway does. */
  private static DirectoryStream<Path> failingAfter(Path first) {
    return new DirectoryStream<>() {
      @Override
      public Iterator<Path> iterator() {
        return new Iterator<>() {
          private boolean done;

          @Override
          public boolean hasNext() {
            if (done) {
              throw new DirectoryIteratorException(new IOException("midway"));
            }
            return true;
          }

          @Override
          public Path next() {
            done = true;
            return first;
          }
        };
      }

      @Override
      public void close() {
        // nothing is open
      }
    };
  }

  @Test
  void anUnreadableDirectoryIsReportedAndDoesNotHideTheOthers() throws IOException {
    file("bad_one/main/current.json.gz", "a");
    file("good_one/main/current.json.gz", "a");
    MutationReportStorageService storage = storage();
    Path bad = root.resolve("bad_one");

    LegacyInventory.Result result;
    try (MockedStatic<Files> ignored =
        mockStatic(
            Files.class,
            invocation -> {
              if ("newDirectoryStream".equals(invocation.getMethod().getName())
                  && bad.equals(invocation.getArgument(0))) {
                throw new IOException("unreadable");
              }
              return invocation.callRealMethod();
            })) {
      result = storage.legacyInventory();
    }

    assertEquals(LegacyInventory.Status.UNREADABLE, entry(result, "bad_one", "null").status());
    assertEquals(LegacyInventory.Status.NO_OWNER, entry(result, "good_one", "main").status());
  }

  @Test
  void aLinkIsNamedButNeverFollowed(@TempDir Path outside) throws IOException {
    Files.createDirectories(outside.resolve("main"));
    try {
      Files.createSymbolicLink(root.resolve("linked"), outside);
    } catch (IOException | UnsupportedOperationException noLinks) {
      abort("this host cannot create symbolic links");
    }

    LegacyInventory.Result result = storage().legacyInventory();

    assertEquals(LegacyInventory.Status.LINK, entry(result, "linked", "null").status());
    assertEquals(1, result.directories().size());
  }

  @Test
  void aMissingStorageRootIsAnEmptyInventory() throws IOException {
    MutationReportStorageService storage = storage();
    Files.delete(root);

    assertTrue(storage.legacyInventory().directories().isEmpty());
  }
}
