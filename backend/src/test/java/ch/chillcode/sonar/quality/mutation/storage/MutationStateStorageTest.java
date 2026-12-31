package ch.chillcode.sonar.quality.mutation.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;

class MutationStateStorageTest {

  private static MutationReportStorageService storage(Path root, Long maxStateSize) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getLong("chillcode.mutation.maxReportSize")).thenReturn(Optional.empty());
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.of(7));
    when(config.getLong("chillcode.mutation.state.maxSize"))
        .thenReturn(Optional.ofNullable(maxStateSize));
    return new MutationReportStorageService(config);
  }

  private static InputStream bytes(byte[] content) {
    return new ByteArrayInputStream(content);
  }

  private static String sha256(byte[] content) throws NoSuchAlgorithmException {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
  }

  private static List<Path> filesUnder(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return List.of();
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      return walk.filter(Files::isRegularFile).toList();
    }
  }

  @Test
  void anUnavailableDigestIsAnIllegalState() {
    assertThrows(
        IllegalStateException.class, () -> MutationReportStorageService.digest("NO-SUCH-DIGEST"));
    assertEquals("SHA-256", MutationReportStorageService.sha256().getAlgorithm());
  }

  @Test
  void defaultsTheStateLimitTo64MiB() {
    assertEquals(64L * 1024 * 1024, MutationReportStorageService.DEFAULT_MAX_STATE_SIZE);
    assertEquals(67_108_864L, new MutationReportStorageService().getMaxStateSize());
  }

  @Test
  void readsTheStateLimitFromTheConfiguration(@TempDir Path root) {
    assertEquals(16L, storage(root, 16L).getMaxStateSize());
    assertEquals(67_108_864L, storage(root, null).getMaxStateSize());
  }

  @Test
  void storesTheRawBytesUnderProjectBranchAndName(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    byte[] content = {0x00, (byte) 0xFF, (byte) 0xC3, 0x28, 0x0A, 0x0D, 0x00, 'x'};

    MutationReportStorageService.StoredState stored =
        storage.storeState("proj", "feature/x", "pit-history.bin", bytes(content));

    Path file =
        root.resolve("@mutation-state")
            .resolve("proj")
            .resolve("feature_2fx")
            .resolve("pit-history.bin");
    assertArrayEquals(content, Files.readAllBytes(file));
    assertEquals(file, storage.findState("proj", "feature/x", "pit-history.bin"));
    assertEquals("proj", stored.projectKey());
    assertEquals("feature/x", stored.branch());
    assertEquals("pit-history.bin", stored.name());
    assertEquals(content.length, stored.size());
    assertEquals(sha256(content), stored.sha256());
    assertEquals(Files.getLastModifiedTime(file).toInstant(), stored.updatedAt());
    assertEquals(List.of(file), filesUnder(root));
  }

  @Test
  void acceptsAStateExactlyAtTheLimit(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, 16L);
    byte[] content = new byte[16];

    assertEquals(16, storage.storeState("proj", "main", "s.json", bytes(content)).size());
  }

  @Test
  void refusesAStateOneByteAboveTheLimitAndLeavesNoPartialFile(@TempDir Path root)
      throws Exception {
    MutationReportStorageService storage = storage(root, 16L);

    assertThrows(
        MutationReportStorageService.StateTooLargeException.class,
        () -> storage.storeState("proj", "main", "s.json", bytes(new byte[17])));
    assertEquals(List.of(), filesUnder(root));
    assertNull(storage.findState("proj", "main", "s.json"));
  }

  @Test
  void aRefusedOverwriteKeepsThePreviousState(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, 16L);
    byte[] previous = "previous".getBytes();
    storage.storeState("proj", "main", "s.json", bytes(previous));

    assertThrows(
        MutationReportStorageService.StateTooLargeException.class,
        () -> storage.storeState("proj", "main", "s.json", bytes(new byte[17])));

    Path file = storage.findState("proj", "main", "s.json");
    assertArrayEquals(previous, Files.readAllBytes(file));
    assertEquals(List.of(file), filesUnder(root));
  }

  @Test
  void aFailingStreamLeavesNoPartialFile(@TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);
    InputStream broken =
        new InputStream() {
          private int sent;

          @Override
          public int read() throws IOException {
            if (sent++ < 10) {
              return 'a';
            }
            throw new IOException("connection reset");
          }
        };

    assertThrows(IOException.class, () -> storage.storeState("proj", "main", "s.json", broken));
    assertDoesNotThrow(() -> assertEquals(List.of(), filesUnder(root)));
  }

  @Test
  void overwritesOnlyTheSameProjectBranchAndName(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    storage.storeState("proj", "main", "s.json", bytes("main-1".getBytes()));
    storage.storeState("proj", "feature", "s.json", bytes("feature-1".getBytes()));
    storage.storeState("proj", "main", "other.json", bytes("other-1".getBytes()));
    storage.storeState("proj2", "main", "s.json", bytes("proj2-1".getBytes()));

    storage.storeState("proj", "main", "s.json", bytes("main-2".getBytes()));

    assertArrayEquals(
        "main-2".getBytes(), Files.readAllBytes(storage.findState("proj", "main", "s.json")));
    assertArrayEquals(
        "feature-1".getBytes(), Files.readAllBytes(storage.findState("proj", "feature", "s.json")));
    assertArrayEquals(
        "other-1".getBytes(), Files.readAllBytes(storage.findState("proj", "main", "other.json")));
    assertArrayEquals(
        "proj2-1".getBytes(), Files.readAllBytes(storage.findState("proj2", "main", "s.json")));
    assertEquals(4, filesUnder(root).size());
  }

  @Test
  void findsNothingForAnAbsentState(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    storage.storeState("proj", "main", "s.json", bytes("x".getBytes()));

    assertNull(storage.findState("proj", "main", "other.json"));
    assertNull(storage.findState("proj", "feature", "s.json"));
    assertNull(storage.findState("other", "main", "s.json"));
  }

  @Test
  void aDirectoryWithTheStateNameIsNoState(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    Files.createDirectories(
        root.resolve("@mutation-state").resolve("proj").resolve("main").resolve("s.json"));

    assertNull(storage.findState("proj", "main", "s.json"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "stryker-incremental.json",
        "pit-history.bin",
        "a",
        "A.b_c-d",
        "0123456789012345678901234567890123456789012345678901234567890123"
      })
  void acceptsAToolStateName(String name) {
    assertTrue(MutationReportStorageService.isValidStateName(name));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        ".",
        "..",
        ".hidden",
        "-flag",
        "_x",
        "../x",
        "..%2Fx",
        "a/b",
        "a\\b",
        "a b",
        "näme",
        "a:b",
        "01234567890123456789012345678901234567890123456789012345678901234"
      })
  void refusesAnyOtherStateName(String name) {
    assertFalse(MutationReportStorageService.isValidStateName(name));
  }

  @Test
  void refusesANullStateName() {
    assertFalse(MutationReportStorageService.isValidStateName(null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"../x", "a/b", ".hidden", ""})
  void storageRefusesAnInvalidNameBeforeWriting(String name, @TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);

    assertThrows(
        IllegalArgumentException.class,
        () -> storage.storeState("proj", "main", name, bytes("x".getBytes())));
    assertThrows(IllegalArgumentException.class, () -> storage.findState("proj", "main", name));
    assertDoesNotThrow(() -> assertEquals(List.of(), filesUnder(root)));
  }

  @ParameterizedTest
  @ValueSource(strings = {".", "..", "..."})
  void storageRefusesABranchThatWouldLeaveTheRoot(String branch, @TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);

    assertThrows(
        IllegalArgumentException.class,
        () -> storage.storeState("proj", branch, "s.json", bytes("x".getBytes())));
    assertThrows(IllegalArgumentException.class, () -> storage.findState("..", "main", "s.json"));
  }

  @Test
  void aTraversalBranchStaysOneSegmentInsideTheProject(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);

    storage.storeState("proj", "../../etc", "s.json", bytes("x".getBytes()));

    assertEquals(
        List.of(
            root.resolve("@mutation-state")
                .resolve("proj")
                .resolve(".._2f.._2fetc")
                .resolve("s.json")),
        filesUnder(root));
  }

  private static NormalizedMutationReport report(String project, String branch) {
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setProject(project);
    report.setBranch(branch);
    report.setSummary(new NormalizedMutationReport.MutationSummary());
    return report;
  }

  @Test
  void deletingTheReportKeepsTheBranchState(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    storage.storeReport(report("proj", "main"));
    storage.storeState("proj", "main", "s.json", bytes("state".getBytes()));

    assertDoesNotThrow(() -> storage.deleteReport("proj", "main"));

    assertNull(storage.loadReport("proj", "main"));
    assertArrayEquals(
        "state".getBytes(), Files.readAllBytes(storage.findState("proj", "main", "s.json")));
  }

  @Test
  void deletingAMissingReportKeepsTheBranchState(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    storage.storeState("proj", "main", "s.json", bytes("state".getBytes()));

    assertDoesNotThrow(() -> storage.deleteReport("proj", "main"));

    assertNotNull(storage.findState("proj", "main", "s.json"));
  }

  @Test
  void pullRequestCleanupDeletesTheOldReportButKeepsTheState(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    Path report = storage.storeReport(report("proj", "pull-12"));
    storage.storeState("proj", "pull-12", "s.json", bytes("state".getBytes()));
    // A state file may legitimately carry the report's own file name.
    storage.storeState("proj", "pull-12", "current.json.gz", bytes("raw".getBytes()));
    FileTime old = FileTime.fromMillis(System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000);
    Files.setLastModifiedTime(report, old);
    for (String name : List.of("s.json", "current.json.gz")) {
      Files.setLastModifiedTime(storage.findState("proj", "pull-12", name), old);
    }

    storage.deleteClosedPullRequest("proj", "pull-12", java.time.Instant.EPOCH);

    assertFalse(Files.exists(report));
    assertArrayEquals(
        "state".getBytes(), Files.readAllBytes(storage.findState("proj", "pull-12", "s.json")));
    assertArrayEquals(
        "raw".getBytes(),
        Files.readAllBytes(storage.findState("proj", "pull-12", "current.json.gz")));
  }

  @Test
  void aStateFileNamedLikeAReportNeverTriggersTheReportCleanup(@TempDir Path root)
      throws Exception {
    MutationReportStorageService storage = storage(root, null);
    Path report = storage.storeReport(report("proj", "pull-12"));
    storage.storeState("proj", "pull-12", "current.json.gz", bytes("raw".getBytes()));
    FileTime old = FileTime.fromMillis(System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000);
    Files.setLastModifiedTime(storage.findState("proj", "pull-12", "current.json.gz"), old);

    storage.storeReport(report("proj", "main"));

    assertTrue(Files.exists(report), "a fresh report stays although an old state file matches");
    assertNotNull(storage.findState("proj", "pull-12", "current.json.gz"));
  }

  @Test
  void keepsProjectsThatSanitizeToTheSameDirectoryApart(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    storage.storeState("a:b", "main", "s.json", bytes("colon".getBytes()));
    storage.storeState("a_b", "main", "s.json", bytes("underscore".getBytes()));

    assertArrayEquals(
        "colon".getBytes(), Files.readAllBytes(storage.findState("a:b", "main", "s.json")));
    assertArrayEquals(
        "underscore".getBytes(), Files.readAllBytes(storage.findState("a_b", "main", "s.json")));
    assertEquals(
        root.resolve("@mutation-state/a_3ab/main/s.json"),
        storage.findState("a:b", "main", "s.json"));
    assertEquals(
        root.resolve("@mutation-state/a_5fb/main/s.json"),
        storage.findState("a_b", "main", "s.json"));
  }

  @Test
  void keepsBranchesThatSanitizeToTheSameDirectoryApart(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    storage.storeState("proj", "feature/x", "s.json", bytes("slash".getBytes()));
    storage.storeState("proj", "feature_x", "s.json", bytes("underscore".getBytes()));
    storage.storeState("proj", "feature:x", "s.json", bytes("colon".getBytes()));

    assertArrayEquals(
        "slash".getBytes(), Files.readAllBytes(storage.findState("proj", "feature/x", "s.json")));
    assertArrayEquals(
        "underscore".getBytes(),
        Files.readAllBytes(storage.findState("proj", "feature_x", "s.json")));
    assertArrayEquals(
        "colon".getBytes(), Files.readAllBytes(storage.findState("proj", "feature:x", "s.json")));
    assertEquals(3, filesUnder(root).size());
  }

  @Test
  void acceptsSegmentsUpToTheFileSystemLimit(@TempDir Path root) throws Exception {
    MutationReportStorageService storage = storage(root, null);
    String project = "p".repeat(255);
    String branch = "b".repeat(252) + "/";

    storage.storeState(project, branch, "s.json", bytes("x".getBytes()));

    assertNotNull(storage.findState(project, branch, "s.json"));
  }

  @ParameterizedTest
  @ValueSource(ints = {256, 1000})
  void refusesAnOverLongBranchOrProjectAsInvalid(int length, @TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);
    String tooLong = "x".repeat(length);
    // 253 characters plus one escaped slash (3 characters) end at 256 as well.
    String escapedTooLong = "x".repeat(253) + "/";

    for (String[] key :
        new String[][] {
          {tooLong, "main"}, {"proj", tooLong}, {"proj", escapedTooLong}, {escapedTooLong, "main"}
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () -> storage.storeState(key[0], key[1], "s.json", bytes("x".getBytes())));
      assertThrows(
          IllegalArgumentException.class, () -> storage.findState(key[0], key[1], "s.json"));
    }
    assertDoesNotThrow(() -> assertEquals(List.of(), filesUnder(root)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ".", "..", "..."})
  void refusesAnEmptyOrDotOnlyProject(String project, @TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);

    assertThrows(
        IllegalArgumentException.class,
        () -> storage.storeState(project, "main", "s.json", bytes("x".getBytes())));
  }

  @Test
  void refusesAMissingProjectOrBranch(@TempDir Path root) {
    MutationReportStorageService storage = storage(root, null);

    assertThrows(IllegalArgumentException.class, () -> storage.findState(null, "main", "s.json"));
    assertThrows(IllegalArgumentException.class, () -> storage.findState("proj", null, "s.json"));
  }
}
