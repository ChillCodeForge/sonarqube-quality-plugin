package ch.chillcode.sonar.quality.ci;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;

// Tests with latches and extra threads: a wrong lock fails within the timeout instead of hanging
// (a separate thread, so a test stuck in a spin or monitor wait is abandoned too).
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CiHandoffStorageServiceTest {

  static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";
  static final String SHA256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  static final Instant T0 = Instant.parse("2026-12-07T10:00:00Z");

  @TempDir Path temp;
  Path root;
  MutableClock clock;
  CiHandoffStorageService storage;

  @BeforeEach
  void setUp() {
    root = temp.resolve("mutation-reports").resolve("@ci-handoff");
    clock = new MutableClock(T0);
    storage = service(Map.of());
  }

  CiHandoffStorageService service(Map<String, String> overrides) {
    Map<String, String> values = new HashMap<>(overrides);
    values.putIfAbsent(CiHandoffStorageService.KEY_STORAGE, root.toString());
    return new CiHandoffStorageService(config(values), clock);
  }

  // --- configuration -----------------------------------------------------------------------

  @Test
  void defaultLimitsAreTheDocumentedOnes() {
    assertEquals(32L * 1024 * 1024, CiHandoffStorageService.DEFAULT_MAX_FILE_SIZE);
    assertEquals(50, CiHandoffStorageService.DEFAULT_MAX_FILES_PER_COMMIT);
    assertEquals(256L * 1024 * 1024, CiHandoffStorageService.DEFAULT_MAX_BYTES_PER_COMMIT);
    assertEquals(48, CiHandoffStorageService.DEFAULT_TTL_HOURS);
    assertEquals(
        "/opt/sonarqube/mutation-reports/@ci-handoff", CiHandoffStorageService.DEFAULT_ROOT);
  }

  @Test
  void usesTheDefaultsWithoutConfiguration() {
    CiHandoffStorageService defaults = new CiHandoffStorageService(config(Map.of()));

    assertEquals(Path.of(CiHandoffStorageService.DEFAULT_ROOT), defaults.root());
    assertEquals(CiHandoffStorageService.DEFAULT_MAX_FILE_SIZE, defaults.maxFileSize());
    assertEquals(
        CiHandoffStorageService.DEFAULT_MAX_FILES_PER_COMMIT, defaults.maxFilesPerCommit());
    assertEquals(
        CiHandoffStorageService.DEFAULT_MAX_BYTES_PER_COMMIT, defaults.maxBytesPerCommit());
    assertEquals(Duration.ofHours(48), defaults.ttl());
  }

  @Test
  void readsEveryConfigurationKey() {
    CiHandoffStorageService configured =
        service(
            Map.of(
                "chillcode.ci.handoff.maxFileSize", "10",
                "chillcode.ci.handoff.maxFilesPerCommit", "3",
                "chillcode.ci.handoff.maxBytesPerCommit", "25",
                "chillcode.ci.handoff.ttlHours", "2"));

    assertEquals(root, configured.root());
    assertEquals(10, configured.maxFileSize());
    assertEquals(3, configured.maxFilesPerCommit());
    assertEquals(25, configured.maxBytesPerCommit());
    assertEquals(Duration.ofHours(2), configured.ttl());
  }

  @Test
  void fallsBackToDefaultsForNonPositiveValues() {
    CiHandoffStorageService configured =
        service(
            Map.of(
                "chillcode.ci.handoff.maxFileSize", "0",
                "chillcode.ci.handoff.maxFilesPerCommit", "-1",
                "chillcode.ci.handoff.maxBytesPerCommit", "0",
                "chillcode.ci.handoff.ttlHours", "0"));

    assertEquals(CiHandoffStorageService.DEFAULT_MAX_FILE_SIZE, configured.maxFileSize());
    assertEquals(
        CiHandoffStorageService.DEFAULT_MAX_FILES_PER_COMMIT, configured.maxFilesPerCommit());
    assertEquals(
        CiHandoffStorageService.DEFAULT_MAX_BYTES_PER_COMMIT, configured.maxBytesPerCommit());
    assertEquals(Duration.ofHours(48), configured.ttl());
  }

  // --- store / open / list -----------------------------------------------------------------

  @Test
  void storesAFileAndReturnsItsMetadata() throws Exception {
    byte[] content = "coverage report".getBytes(StandardCharsets.UTF_8);

    HandoffEntry entry = storage.store("project", SHA1, "lcov.info", in(content));

    assertEquals("lcov.info", entry.name());
    assertEquals(content.length, entry.size());
    assertEquals(sha256(content), entry.sha256());
    assertEquals(T0, entry.uploadedAt());
    assertEquals(T0.plus(Duration.ofHours(48)), entry.expiresAt());
    assertArrayEquals(content, Files.readAllBytes(root.resolve("project/" + SHA1 + "/lcov.info")));
  }

  @Test
  void opensAStoredFileWithItsMetadata() throws Exception {
    byte[] content = {0, 1, 2, (byte) 0xff, 0x1f, (byte) 0x8b};
    storage.store("project", SHA256, "coverage.xml.gz", in(content));

    try (HandoffDownload download = storage.open("project", SHA256, "coverage.xml.gz").get()) {
      assertArrayEquals(content, download.content().readAllBytes());
      assertEquals(sha256(content), download.entry().sha256());
      assertEquals(content.length, download.entry().size());
    }
  }

  @Test
  void opensNothingForAnUnknownFileCommitOrProject() throws Exception {
    storage.store("project", SHA1, "a.txt", in("a"));

    assertTrue(storage.open("project", SHA1, "b.txt").isEmpty());
    assertTrue(storage.open("project", SHA256, "a.txt").isEmpty());
    assertTrue(storage.open("other", SHA1, "a.txt").isEmpty());
    assertEquals(List.of(), storage.list("other", SHA1));
  }

  @Test
  void listsTheFilesOfOneCommitSortedByName() throws Exception {
    storage.store("project", SHA1, "z.txt", in("zz"));
    clock.advance(Duration.ofMinutes(1));
    storage.store("project", SHA1, "a.txt", in("a"));
    storage.store("project", SHA256, "other.txt", in("o"));

    List<HandoffEntry> entries = storage.list("project", SHA1);

    assertEquals(List.of("a.txt", "z.txt"), entries.stream().map(HandoffEntry::name).toList());
    assertEquals(1, entries.get(0).size());
    assertEquals(sha256("a".getBytes(StandardCharsets.UTF_8)), entries.get(0).sha256());
    assertEquals(T0.plus(Duration.ofMinutes(1)), entries.get(0).uploadedAt());
    assertEquals(T0, entries.get(1).uploadedAt());
    assertEquals(T0.plus(Duration.ofHours(48)), entries.get(1).expiresAt());
  }

  @Test
  void overwritesTheSameNameForTheSameCommit() throws Exception {
    storage.store("project", SHA1, "report.xml", in("first"));
    clock.advance(Duration.ofMinutes(5));

    HandoffEntry second = storage.store("project", SHA1, "report.xml", in("second run"));

    assertEquals(1, storage.list("project", SHA1).size());
    assertEquals(sha256("second run".getBytes(StandardCharsets.UTF_8)), second.sha256());
    assertEquals(T0.plus(Duration.ofMinutes(5)), storage.list("project", SHA1).get(0).uploadedAt());
    try (HandoffDownload download = storage.open("project", SHA1, "report.xml").get()) {
      assertEquals(
          "second run", new String(download.content().readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals(List.of(), temporaryFiles());
  }

  @Test
  void keepsProjectsWhoseKeysWouldSanitizeAlikeApart() throws Exception {
    storage.store("org:app", SHA1, "a.txt", in("colon"));
    storage.store("org_app", SHA1, "a.txt", in("underscore"));

    try (HandoffDownload colon = storage.open("org:app", SHA1, "a.txt").get();
        HandoffDownload underscore = storage.open("org_app", SHA1, "a.txt").get()) {
      assertEquals("colon", new String(colon.content().readAllBytes(), StandardCharsets.UTF_8));
      assertEquals(
          "underscore", new String(underscore.content().readAllBytes(), StandardCharsets.UTF_8));
    }
    assertNotEquals(
        CiHandoffStorageService.projectSegment("org:app"),
        CiHandoffStorageService.projectSegment("org_app"));
  }

  // --- validation ---------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "0123456789ABCDEF0123456789abcdef01234567",
        "0123456789abcdef0123456789abcdef0123456",
        "0123456789abcdef0123456789abcdef012345678",
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde",
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef0",
        "0123456789abcdef0123456789abcdef01234567\n",
        "../456789abcdef0123456789abcdef0123456789",
        "/123456789abcdef0123456789abcdef01234567",
        "０123456789abcdef0123456789abcdef01234567",
        "main"
      })
  void rejectsAnInvalidCommit(String commit) {
    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class, () -> storage.store("project", commit, "a", in("x")));
    assertEquals(400, e.status());
    assertThrows(HandoffRejectedException.class, () -> storage.open("project", commit, "a"));
    assertThrows(HandoffRejectedException.class, () -> storage.list("project", commit));
    assertFalse(Files.exists(root.resolve("project")));
  }

  @Test
  void rejectsANullCommitOrName() {
    assertThrows(HandoffRejectedException.class, () -> storage.store("project", null, "a", in("")));
    assertThrows(
        HandoffRejectedException.class, () -> storage.store("project", SHA1, null, in("")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        ".",
        "..",
        ".hidden",
        "../escape",
        "a/b",
        "a%2Fb",
        "%2F",
        "/etc/passwd",
        "a\\b",
        "-leading-dash",
        "_leading",
        "näme.txt",
        "a b",
        "name\n",
        "name:stream",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
      })
  void rejectsAnInvalidName(String name) {
    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class, () -> storage.store("project", SHA1, name, in("x")));
    assertEquals(400, e.status());
    assertThrows(HandoffRejectedException.class, () -> storage.open("project", SHA1, name));
    assertFalse(Files.exists(root.resolve("project")));
  }

  @Test
  void acceptsANameOfExactly128Characters() throws Exception {
    String name = "a".repeat(128);

    assertEquals(name, storage.store("project", SHA1, name, in("x")).name());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        ".",
        "..",
        "../escape",
        "a/b",
        "/abs",
        "a%2Fb",
        "a\\b",
        "pröject",
        "a b",
        "key\n"
      })
  void rejectsAnInvalidProjectKey(String projectKey) throws IOException {
    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class, () -> storage.store(projectKey, SHA1, "a", in("x")));
    assertEquals(400, e.status());
    assertThrows(HandoffRejectedException.class, () -> storage.list(projectKey, SHA1));
    assertFalse(Files.exists(root) && listRecursively(root).size() > 0);
  }

  @Test
  void rejectsANullProjectKey() {
    assertThrows(HandoffRejectedException.class, () -> storage.store(null, SHA1, "a", in("x")));
  }

  @Test
  void rejectsAProjectKeyWhoseDirectoryNameWouldBeTooLong() throws Exception {
    String fits = "k".repeat(255);
    storage.store(fits, SHA1, "a", in("x"));

    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class,
            () -> storage.store("k".repeat(254) + ":", SHA1, "a", in("x")));
    assertEquals(400, e.status());
  }

  // --- limits -------------------------------------------------------------------------------

  @Test
  void acceptsAFileOfExactlyTheMaximumSize() throws Exception {
    CiHandoffStorageService limited = service(Map.of("chillcode.ci.handoff.maxFileSize", "8"));

    assertEquals(8, limited.store("project", SHA1, "a", in(new byte[8])).size());
  }

  @Test
  void rejectsAFileOneByteOverTheMaximumWithoutLeavingAPartialFile() throws Exception {
    CiHandoffStorageService limited = service(Map.of("chillcode.ci.handoff.maxFileSize", "8"));
    limited.store("project", SHA1, "a", in("old"));

    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class,
            () -> limited.store("project", SHA1, "a", in(new byte[9])));

    assertEquals(413, e.status());
    assertEquals(List.of(), temporaryFiles());
    try (HandoffDownload kept = limited.open("project", SHA1, "a").get()) {
      assertEquals("old", new String(kept.content().readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void enforcesTheDefaultFileSizeAtItsBoundary() throws Exception {
    long max = CiHandoffStorageService.DEFAULT_MAX_FILE_SIZE;

    assertEquals(max, storage.store("project", SHA1, "max", new ZeroStream(max)).size());
    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class,
            () -> storage.store("project", SHA1, "over", new ZeroStream(max + 1)));
    assertEquals(413, e.status());
    assertEquals(List.of(), temporaryFiles());
  }

  @Test
  void acceptsExactlyTheMaximumNumberOfFilesPerCommitAndRejectsOneMore() throws Exception {
    CiHandoffStorageService limited =
        service(Map.of("chillcode.ci.handoff.maxFilesPerCommit", "3"));
    limited.store("project", SHA1, "f1", in("1"));
    limited.store("project", SHA1, "f2", in("2"));
    limited.store("project", SHA1, "f3", in("3"));

    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class, () -> limited.store("project", SHA1, "f4", in("4")));

    assertEquals(413, e.status());
    assertEquals(3, limited.list("project", SHA1).size());
    assertEquals(List.of(), temporaryFiles());
    // Overwriting at the limit needs no free slot, and another commit has its own budget.
    limited.store("project", SHA1, "f3", in("3b"));
    limited.store("project", SHA256, "f4", in("4"));
  }

  @Test
  void enforcesTheDefaultFileCountAtItsBoundary() throws Exception {
    for (int i = 0; i < CiHandoffStorageService.DEFAULT_MAX_FILES_PER_COMMIT; i++) {
      storage.store("project", SHA1, "f" + i, in("x"));
    }

    assertEquals(
        413,
        assertThrows(
                HandoffRejectedException.class,
                () -> storage.store("project", SHA1, "one-more", in("x")))
            .status());
  }

  @Test
  void acceptsExactlyTheMaximumBytesPerCommitAndRejectsOneMore() throws Exception {
    CiHandoffStorageService limited =
        service(Map.of("chillcode.ci.handoff.maxBytesPerCommit", "10"));
    limited.store("project", SHA1, "a", in(new byte[6]));
    limited.store("project", SHA1, "b", in(new byte[4]));

    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class,
            () -> limited.store("project", SHA1, "c", in(new byte[1])));

    assertEquals(413, e.status());
    assertEquals(List.of(), temporaryFiles());
    assertEquals(2, limited.list("project", SHA1).size());
    // Replacing a file only counts the replacement: 6 + 4 -> 6 + 4 fits, 6 + 5 does not.
    limited.store("project", SHA1, "b", in(new byte[4]));
    assertEquals(
        413,
        assertThrows(
                HandoffRejectedException.class,
                () -> limited.store("project", SHA1, "b", in(new byte[5])))
            .status());
    try (HandoffDownload kept = limited.open("project", SHA1, "b").get()) {
      assertEquals(4, kept.content().readAllBytes().length);
    }
  }

  @Test
  void removesThePartialFileWhenTheUploadAborts() throws Exception {
    storage.store("project", SHA1, "a", in("old"));

    assertThrows(
        IOException.class, () -> storage.store("project", SHA1, "a", new FailingStream(5000)));

    assertEquals(List.of(), temporaryFiles());
    try (HandoffDownload kept = storage.open("project", SHA1, "a").get()) {
      assertEquals("old", new String(kept.content().readAllBytes(), StandardCharsets.UTF_8));
    }
    assertThrows(
        IOException.class, () -> storage.store("project", SHA1, "b", new FailingStream(10)));
    assertEquals(
        List.of("a"), storage.list("project", SHA1).stream().map(HandoffEntry::name).toList());
  }

  // --- TTL ----------------------------------------------------------------------------------

  @Test
  void hidesAFileTheMomentItExpires() throws Exception {
    storage.store("project", SHA1, "a", in("x"));

    clock.set(T0.plus(Duration.ofHours(48)).minusMillis(1));
    assertTrue(storage.open("project", SHA1, "a").isPresent());
    assertEquals(1, storage.list("project", SHA1).size());

    clock.set(T0.plus(Duration.ofHours(48)));
    assertTrue(storage.open("project", SHA1, "a").isEmpty());
    assertEquals(List.of(), storage.list("project", SHA1));
  }

  @Test
  void sweepsExpiredFilesOnTheNextUploadAndRemovesEmptyDirectories() throws Exception {
    storage.store("old-project", SHA1, "a", in("x"));
    storage.store("old-project", SHA256, "b", in("y"));
    clock.advance(Duration.ofHours(1));
    storage.store("fresh-project", SHA1, "c", in("z"));

    clock.set(T0.plus(Duration.ofHours(48)));
    assertTrue(Files.exists(root.resolve("old-project/" + SHA1 + "/a")));
    storage.store("another", SHA1, "d", in("w"));

    assertFalse(Files.exists(root.resolve("old-project")));
    assertTrue(Files.exists(root.resolve("fresh-project/" + SHA1 + "/c")));
    assertTrue(Files.exists(root.resolve("another/" + SHA1 + "/d")));
    assertTrue(Files.isDirectory(root));
  }

  @Test
  void sweepsOnlyInsideTheRoot() throws Exception {
    Path outside = temp.resolve("mutation-reports").resolve("project");
    Path outsideFile = outside.resolve("main").resolve("current.json.gz");
    Files.createDirectories(outsideFile.getParent());
    Files.writeString(outsideFile, "mutation report");
    storage.store("project", SHA1, "a", in("x"));

    clock.set(T0.plus(Duration.ofDays(30)));
    storage.sweepExpired();

    assertTrue(Files.exists(outsideFile));
    assertFalse(Files.exists(root.resolve("project")));
    assertTrue(Files.isDirectory(root));
  }

  @Test
  void neverFollowsASymlinkInsideTheRoot() throws Exception {
    // A directory outside the root, shaped like an expired handoff entry.
    Path outside = temp.resolve("outside");
    Path victimDir = outside.resolve(SHA1);
    Files.createDirectories(victimDir);
    Files.writeString(victimDir.resolve("a"), "precious");
    Files.writeString(
        victimDir.resolve(".a.meta"), "{\"sha256\":\"x\",\"size\":8,\"uploadedAt\":0}");
    Files.createDirectories(root);
    Path link = root.resolve("linked-project");
    Files.createSymbolicLink(link, outside);
    Path fileLinkDir = root.resolve("p2").resolve(SHA1);
    Files.createDirectories(fileLinkDir);
    Files.createSymbolicLink(fileLinkDir.resolve("a"), victimDir.resolve("a"));
    Files.writeString(
        fileLinkDir.resolve(".a.meta"), "{\"sha256\":\"x\",\"size\":8,\"uploadedAt\":0}");

    clock.set(T0.plus(Duration.ofDays(30)));
    storage.sweepExpired();

    assertEquals("precious", Files.readString(victimDir.resolve("a")));
    assertTrue(Files.exists(victimDir.resolve(".a.meta")));
    assertTrue(Files.isSymbolicLink(link));
    assertTrue(storage.open("linked-project", SHA1, "a").isEmpty());
    assertEquals(List.of(), storage.list("linked-project", SHA1));
    assertTrue(storage.open("p2", SHA1, "a").isEmpty());
    assertThrows(IOException.class, () -> storage.store("linked-project", SHA1, "b", in("x")));
    assertFalse(Files.exists(victimDir.resolve("b")));
    assertEquals("precious", Files.readString(victimDir.resolve("a")));
  }

  @Test
  void refusesToWriteThroughASymlinkedCommitDirectory() throws Exception {
    Path outside = temp.resolve("outside-commit");
    Files.createDirectories(outside);
    Files.createDirectories(root.resolve("project"));
    Files.createSymbolicLink(root.resolve("project").resolve(SHA1), outside);

    assertThrows(IOException.class, () -> storage.store("project", SHA1, "a", in("x")));
    assertEquals(List.of(), listRecursively(outside));
  }

  @Test
  void sweepsStaleTemporaryOrphanAndCorruptEntries() throws Exception {
    storage.store("project", SHA1, "keep", in("x"));
    Path dir = root.resolve("project").resolve(SHA1);
    Files.writeString(dir.resolve(".lost.123.tmp"), "partial");
    Files.writeString(dir.resolve("orphan"), "no metadata");
    Files.writeString(dir.resolve("corrupt"), "data");
    Files.writeString(dir.resolve(".corrupt.meta"), "not json");
    Files.writeString(dir.resolve(".gone.meta"), "{\"sha256\":\"x\",\"size\":1,\"uploadedAt\":0}");

    assertTrue(storage.open("project", SHA1, "corrupt").isEmpty());
    assertTrue(storage.open("project", SHA1, "orphan").isEmpty());
    assertEquals(
        List.of("keep"), storage.list("project", SHA1).stream().map(HandoffEntry::name).toList());

    // Files the clock has not aged past the TTL are left alone (they may be in flight).
    storage.sweepExpired();
    assertTrue(Files.exists(dir.resolve(".lost.123.tmp")));
    assertTrue(Files.exists(dir.resolve("orphan")));
    assertFalse(Files.exists(dir.resolve(".gone.meta")));

    clock.set(Instant.now().plus(Duration.ofDays(3)));
    storage.sweepExpired();
    assertEquals(List.of(), listRecursively(root));
  }

  @Test
  void boundsTheWorkOfOneSweep() throws Exception {
    storage.store("p1", SHA1, "a", in("x"));
    storage.store("p2", SHA1, "a", in("x"));
    storage.store("p3", SHA1, "a", in("x"));
    clock.set(T0.plus(Duration.ofDays(3)));

    assertEquals(1, storage.sweepExpired(1));
    assertEquals(2, storage.sweepExpired(CiHandoffStorageService.MAX_SWEEP_ENTRIES));
    assertEquals(0, storage.sweepExpired());
    assertEquals(10_000, CiHandoffStorageService.MAX_SWEEP_ENTRIES);
  }

  @Test
  void boundsTheSweepInsideOneProjectToo() throws Exception {
    storage.store("p1", SHA1, "a", in("x"));
    storage.store("p1", SHA256, "a", in("x"));
    clock.set(T0.plus(Duration.ofDays(3)));

    assertEquals(1, storage.sweepExpired(1));
    assertEquals(1, listCommits("p1"));
    assertEquals(1, storage.sweepExpired(1));
    assertFalse(Files.exists(root.resolve("p1")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"size\":1,\"uploadedAt\":NOW}",
        "{\"sha256\":5,\"size\":1,\"uploadedAt\":NOW}",
        "{\"sha256\":\"x\",\"uploadedAt\":NOW}",
        "{\"sha256\":\"x\",\"size\":\"1\",\"uploadedAt\":NOW}",
        "{\"sha256\":\"x\",\"size\":1}",
        "{\"sha256\":\"x\",\"size\":1,\"uploadedAt\":1.5}",
        "{\"sha256\":\"x\",\"size\":1,\"uploadedAt\":99999999999999999999}",
        "[]",
        ""
      })
  void treatsAnIncompleteSidecarAsAbsent(String sidecar) throws Exception {
    Path dir = root.resolve("project").resolve(SHA1);
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("a"), "x");
    Files.writeString(dir.resolve(".a.meta"), sidecar.replace("NOW", "" + T0.toEpochMilli()));

    assertTrue(storage.open("project", SHA1, "a").isEmpty());
    assertEquals(List.of(), storage.list("project", SHA1));
    assertEquals(1, storage.sweepExpired());
    assertFalse(Files.exists(dir.resolve(".a.meta")));
  }

  @Test
  void acceptsAValidSidecarWrittenByHand() throws Exception {
    Path dir = root.resolve("project").resolve(SHA1);
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("a"), "x");
    Files.writeString(
        dir.resolve(".a.meta"),
        "{\"sha256\":\"abc\",\"size\":1,\"uploadedAt\":" + T0.toEpochMilli() + "}");

    assertEquals("abc", storage.list("project", SHA1).get(0).sha256());
  }

  @Test
  void refusesToWriteWhereAFileBlocksTheProjectDirectory() throws Exception {
    Files.createDirectories(root);
    Files.writeString(root.resolve("project"), "not a directory");

    assertThrows(IOException.class, () -> storage.store("project", SHA1, "a", in("x")));
    assertEquals("not a directory", Files.readString(root.resolve("project")));
    assertTrue(storage.open("project", SHA1, "a").isEmpty());
  }

  @Test
  void failsLoudlyWhenTheDigestAlgorithmIsMissing() {
    assertThrows(IllegalStateException.class, () -> CiHandoffStorageService.digest("NO-SUCH"));
    assertEquals("SHA-256", CiHandoffStorageService.digest("SHA-256").getAlgorithm());
  }

  int listCommits(String project) throws IOException {
    try (Stream<Path> s = Files.list(root.resolve(project))) {
      return (int) s.count();
    }
  }

  @Test
  void sweepingAMissingRootIsANoOp() throws Exception {
    assertEquals(0, storage.sweepExpired());
    assertFalse(Files.exists(root));
  }

  // --- review round 1 -----------------------------------------------------------------------

  @Test
  void escapesBothSeparatorCharactersOfTheProjectKey() throws Exception {
    assertEquals("a_3ab", CiHandoffStorageService.projectSegment("a:b"));
    assertEquals("a_5fb", CiHandoffStorageService.projectSegment("a_b"));
    assertEquals("a_5f3ab", CiHandoffStorageService.projectSegment("a_3ab"));
    assertEquals("a_5f5fb", CiHandoffStorageService.projectSegment("a_5fb"));
    assertEquals("plain-key.1", CiHandoffStorageService.projectSegment("plain-key.1"));
  }

  @Test
  void mapsEveryShortKeyToItsOwnDirectory() throws Exception {
    char[] alphabet = {'a', '_', ':', '5', 'f', '3'};
    Map<String, String> owners = new HashMap<>();
    List<String> keys = new java.util.ArrayList<>(List.of(""));
    for (int length = 1; length <= 5; length++) {
      List<String> longer = new java.util.ArrayList<>();
      for (String prefix : keys) {
        for (char c : alphabet) {
          String key = prefix + c;
          longer.add(key);
          String segment = CiHandoffStorageService.projectSegment(key);
          String previous = owners.putIfAbsent(segment, key);
          assertNull(previous, key + " and " + previous + " share " + segment);
          assertEquals(key, decode(segment));
        }
      }
      keys = longer;
    }
    assertEquals(6 + 36 + 216 + 1296 + 7776, owners.size());
  }

  @Test
  void keepsProjectsApartWhoseKeysLookLikeEscapes() throws Exception {
    storage.store("a:b", SHA1, "f", in("colon"));
    storage.store("a_3ab", SHA1, "f", in("escaped colon"));
    storage.store("a_b", SHA1, "f", in("underscore"));
    storage.store("a_5fb", SHA1, "f", in("escaped underscore"));

    assertEquals("colon", read(storage, "a:b"));
    assertEquals("escaped colon", read(storage, "a_3ab"));
    assertEquals("underscore", read(storage, "a_b"));
    assertEquals("escaped underscore", read(storage, "a_5fb"));
  }

  @Test
  void acceptsADirectoryNameOfExactly255AndRejects256Characters() throws Exception {
    assertEquals(255, CiHandoffStorageService.projectSegment("k".repeat(252) + ":").length());
    storage.store("k".repeat(252) + ":", SHA1, "a", in("x"));

    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class,
            () -> storage.store("k".repeat(253) + ":", SHA1, "a", in("x")));
    assertEquals(400, e.status());
    assertThrows(
        HandoffRejectedException.class,
        () -> CiHandoffStorageService.projectSegment("k".repeat(256)));
  }

  @Test
  void aConcurrentUploadCannotExceedTheFileCount() throws Exception {
    CiHandoffStorageService limited =
        service(Map.of("chillcode.ci.handoff.maxFilesPerCommit", "1"));
    InputStream racing = new RacingStream("first", () -> limited.store("p", SHA1, "b", in("x")));

    HandoffRejectedException e =
        assertThrows(HandoffRejectedException.class, () -> limited.store("p", SHA1, "a", racing));

    assertEquals(413, e.status());
    assertEquals(List.of("b"), limited.list("p", SHA1).stream().map(HandoffEntry::name).toList());
    assertEquals(List.of(), temporaryFiles());
  }

  @Test
  void aConcurrentUploadCannotExceedTheBytesPerCommit() throws Exception {
    CiHandoffStorageService limited =
        service(Map.of("chillcode.ci.handoff.maxBytesPerCommit", "10"));
    InputStream racing =
        new RacingStream("123456", () -> limited.store("p", SHA1, "b", in("abcdef")));

    HandoffRejectedException e =
        assertThrows(HandoffRejectedException.class, () -> limited.store("p", SHA1, "a", racing));

    assertEquals(413, e.status());
    assertEquals(List.of("b"), limited.list("p", SHA1).stream().map(HandoffEntry::name).toList());
    assertEquals(List.of(), temporaryFiles());
  }

  @Test
  void neverReadsThroughASymlinkedProjectDirectory() throws Exception {
    Path outside = temp.resolve("outside-project");
    liveEntryIn(outside.resolve(SHA1));
    Files.createDirectories(root);
    Files.createSymbolicLink(root.resolve("linked"), outside);

    assertTrue(storage.open("linked", SHA1, "a").isEmpty());
    assertEquals(List.of(), storage.list("linked", SHA1));
  }

  @Test
  void neverReadsThroughASymlinkedCommitDirectory() throws Exception {
    Path outside = temp.resolve("outside-commit-dir");
    liveEntryIn(outside);
    Files.createDirectories(root.resolve("project"));
    Files.createSymbolicLink(root.resolve("project").resolve(SHA1), outside);

    assertTrue(storage.open("project", SHA1, "a").isEmpty());
    assertEquals(List.of(), storage.list("project", SHA1));
  }

  @Test
  void neverSweepsASymlinkedFile() throws Exception {
    Path target = temp.resolve("outside-file");
    Files.writeString(target, "precious");
    Files.setLastModifiedTime(target, FileTime.from(T0.minus(Duration.ofDays(30))));
    Path dir = root.resolve("project").resolve(SHA1);
    Files.createDirectories(dir);
    Files.createSymbolicLink(dir.resolve("orphan-link"), target);

    assertEquals(0, storage.sweepExpired());

    assertTrue(Files.isSymbolicLink(dir.resolve("orphan-link")));
    assertEquals("precious", Files.readString(target));
  }

  @Test
  void neverSweepsAVisibleFileWhoseNameEndsInTmp() throws Exception {
    storage.store("project", SHA1, "report.tmp", in("x"));
    Path file = root.resolve("project").resolve(SHA1).resolve("report.tmp");
    Files.setLastModifiedTime(file, FileTime.from(T0.minus(Duration.ofDays(30))));
    Path foreignHidden = file.resolveSibling(".keep");
    Files.writeString(foreignHidden, "not ours");
    Files.setLastModifiedTime(foreignHidden, FileTime.from(T0.minus(Duration.ofDays(30))));

    clock.advance(Duration.ofHours(1));
    storage.sweepExpired();

    assertTrue(storage.open("project", SHA1, "report.tmp").isPresent());
    assertTrue(Files.exists(foreignHidden));
  }

  @Test
  void aSweepCannotRemoveTheDirectoryOfAnUploadBeingPrepared() throws Exception {
    AtomicReference<Exception> sweepFailure = new AtomicReference<>();
    HookedStorage hooked = new HookedStorage(root, clock);
    hooked.afterDirectories =
        () -> {
          // Another upload's sweep starts right after this upload created its directories.
          Thread sweeper =
              new Thread(
                  () -> {
                    try {
                      hooked.sweepExpired();
                    } catch (IOException | RuntimeException e) {
                      sweepFailure.set(e);
                    }
                  });
          sweeper.start();
          awaitBlockedOrDone(sweeper);
          hooked.sweeper = sweeper;
        };

    hooked.store("project", SHA1, "a", in("x"));
    hooked.sweeper.join(10_000);

    assertNull(sweepFailure.get());
    assertEquals(1, hooked.list("project", SHA1).size());
  }

  @ParameterizedTest
  @ValueSource(strings = {"broken", "broken/" + SHA1})
  void skipsAnUnreadableSubtreeAndKeepsUploading(String unreadable) throws Exception {
    HookedStorage hooked = new HookedStorage(root, clock);
    hooked.store("broken", SHA1, "a", in("x"));
    hooked.store("expired", SHA1, "a", in("x"));
    clock.set(T0.plus(Duration.ofDays(3)));
    hooked.unreadable = root.resolve(unreadable);

    hooked.store("fresh", SHA1, "a", in("x"));

    assertFalse(Files.exists(root.resolve("expired")));
    assertTrue(Files.exists(root.resolve("broken/" + SHA1 + "/a")));
    assertEquals(1, hooked.list("fresh", SHA1).size());
  }

  @Test
  void stillSweepsTheOtherCommitsOfAProjectWithOneUnreadableCommit() throws Exception {
    HookedStorage hooked = new HookedStorage(root, clock);
    hooked.store("project", SHA1, "a", in("x"));
    hooked.store("project", SHA256, "a", in("x"));
    clock.set(T0.plus(Duration.ofDays(3)));
    hooked.unreadable = root.resolve("project").resolve(SHA1);

    assertEquals(1, hooked.sweepExpired());

    assertTrue(Files.exists(root.resolve("project/" + SHA1 + "/a")));
    assertFalse(Files.exists(root.resolve("project/" + SHA256)));
  }

  @Test
  void failsTheUploadWhenTheRootCannotBeRead() throws Exception {
    HookedStorage hooked = new HookedStorage(root, clock);
    Files.createDirectories(root);
    hooked.unreadable = root;

    assertThrows(IOException.class, () -> hooked.store("project", SHA1, "a", in("x")));
  }

  @Test
  void neverReadsALiveEntryWhoseDataFileIsASymlink() throws Exception {
    Path secret = temp.resolve("secret.txt");
    Files.writeString(secret, "outside secret");
    Path dir = root.resolve("project").resolve(SHA1);
    Files.createDirectories(dir);
    Files.createSymbolicLink(dir.resolve("a"), secret);
    Files.writeString(
        dir.resolve(".a.meta"),
        "{\"sha256\":\"x\",\"size\":14,\"uploadedAt\":" + T0.toEpochMilli() + "}");

    assertTrue(storage.open("project", SHA1, "a").isEmpty(), "download followed a symlinked file");
    assertEquals(List.of(), storage.list("project", SHA1));
    assertEquals("outside secret", Files.readString(secret));
  }

  @Test
  void opensTheDataFileWithoutFollowingALinkEvenAfterTheCheck() throws Exception {
    Path secret = temp.resolve("secret.txt");
    Files.writeString(secret, "outside secret");
    Path dir = root.resolve("project").resolve(SHA1);
    Files.createDirectories(dir);
    Files.createSymbolicLink(dir.resolve("a"), secret);
    HookedStorage hooked = new HookedStorage(root, clock);
    // Simulates the data file being swapped for a link right after the visibility check.
    hooked.trustEveryEntry = true;

    assertThrows(IOException.class, () -> hooked.open("project", SHA1, "a"));
  }

  @Test
  void createsTheTemporaryFileBeforeTheLockIsReleased() throws Exception {
    AtomicReference<Exception> sweepFailure = new AtomicReference<>();
    HookedStorage hooked = new HookedStorage(root, clock);
    hooked.afterPrepare =
        () -> {
          // A sweep that gets the lock right after the locked preparation step must find the
          // upload's temporary file and leave its directories alone.
          Thread sweeper =
              new Thread(
                  () -> {
                    try {
                      hooked.sweepExpired();
                    } catch (IOException | RuntimeException e) {
                      sweepFailure.set(e);
                    }
                  });
          sweeper.start();
          joinQuietly(sweeper);
        };

    hooked.store("project", SHA1, "a", in("x"));

    assertNull(sweepFailure.get());
    assertEquals(1, hooked.list("project", SHA1).size());
  }

  @Test
  void rejectsAFullCommitBeforeReadingTheUpload() throws Exception {
    CiHandoffStorageService limited =
        service(Map.of("chillcode.ci.handoff.maxFilesPerCommit", "1"));
    limited.store("p", SHA1, "a", in("x"));
    InputStream untouchable =
        new InputStream() {
          @Override
          public int read() {
            throw new IllegalStateException("the upload was read");
          }
        };

    HandoffRejectedException e =
        assertThrows(
            HandoffRejectedException.class, () -> limited.store("p", SHA1, "b", untouchable));

    assertEquals(413, e.status());
    assertEquals(List.of(), temporaryFiles());
  }

  // --- review follow-ups (#93) -------------------------------------------------------------

  @Test
  void sweepsAtMostOncePerIntervalButNeverServesAnExpiredFile() throws Exception {
    assertEquals(Duration.ofMinutes(5), CiHandoffStorageService.SWEEP_INTERVAL);
    storage.store("project", SHA1, "a", in("x"));
    Instant expiry = T0.plus(Duration.ofHours(48));
    clock.set(expiry.minus(Duration.ofMinutes(1)));
    storage.store("project", SHA256, "b", in("y")); // sweeps; "a" is still live
    Path a = root.resolve("project/" + SHA1 + "/a");

    clock.set(expiry);
    storage.store("other", SHA1, "c", in("z"));

    assertTrue(Files.exists(a), "an upload within the interval swept again");
    assertTrue(storage.open("project", SHA1, "a").isEmpty(), "an expired file was served");
    assertEquals(List.of(), storage.list("project", SHA1));
    clock.set(expiry.plus(Duration.ofMinutes(4)).minusMillis(1));
    storage.store("other", SHA1, "d", in("w"));
    assertTrue(Files.exists(a));
    clock.set(expiry.plus(Duration.ofMinutes(4)));
    storage.store("other", SHA1, "e", in("v"));
    assertFalse(Files.exists(a));
  }

  @Test
  void aFailedSweepIsTriedAgainByTheNextUpload() throws Exception {
    HookedStorage hooked = new HookedStorage(root, clock);
    Files.createDirectories(root);
    hooked.unreadable = root;

    InputStream first = in("x");
    InputStream second = in("x");
    assertThrows(IOException.class, () -> hooked.store("project", SHA1, "a", first));
    assertThrows(IOException.class, () -> hooked.store("project", SHA1, "a", second));

    hooked.unreadable = null;
    hooked.store("project", SHA1, "a", in("x"));
    assertEquals(1, hooked.list("project", SHA1).size());
  }

  @Test
  void createsTheTemporaryFileWhileHoldingTheLock() throws Exception {
    HookedStorage hooked = new HookedStorage(root, clock);

    hooked.store("project", SHA1, "a", in("x"));

    assertEquals(List.of(true), hooked.temporaryFileUnderLock);
    assertFalse(hooked.holdsLock(), "the lock is released after the upload");
  }

  @Test
  void neverReadsASidecarThatIsASymlink() throws Exception {
    Path forged = temp.resolve("outside-meta").resolve("forged.meta");
    Files.createDirectories(forged.getParent());
    String sidecar = "{\"sha256\":\"forged\",\"size\":1,\"uploadedAt\":" + T0.toEpochMilli() + "}";
    Files.writeString(forged, sidecar);
    Path dir = root.resolve("project").resolve(SHA1);
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("a"), "x");
    Files.createSymbolicLink(dir.resolve(".a.meta"), forged);

    assertTrue(storage.open("project", SHA1, "a").isEmpty(), "download followed a linked sidecar");
    assertEquals(List.of(), storage.list("project", SHA1));
    storage.sweepExpired();
    assertEquals(sidecar, Files.readString(forged));
  }

  @ParameterizedTest
  @ValueSource(strings = {"p1/" + SHA1, "p1"})
  void aDirectoryThatCannotBeRemovedConsumesSweepBudget(String undeletable) throws Exception {
    HookedStorage hooked = new HookedStorage(root, clock);
    hooked.store("p1", SHA1, "a", in("x"));
    hooked.store("p2", SHA1, "a", in("x"));
    clock.set(T0.plus(Duration.ofDays(3)));
    hooked.undeletable = root.resolve(undeletable);

    assertEquals(2, hooked.sweepExpired(2));

    assertFalse(Files.exists(root.resolve("p1/" + SHA1 + "/a")));
    assertTrue(
        Files.exists(root.resolve("p2/" + SHA1 + "/a")),
        "the failed removal spent the rest of the budget");
    hooked.undeletable = null;
    assertEquals(1, hooked.sweepExpired(2));
    assertEquals(List.of(), listRecursively(root));
  }

  static void joinQuietly(Thread thread) {
    try {
      thread.join(10_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  static void awaitBlockedOrDone(Thread thread) {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      Thread.State state = thread.getState();
      if (state == Thread.State.BLOCKED || state == Thread.State.TERMINATED) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("sweeper neither blocked nor finished");
  }

  void liveEntryIn(Path dir) throws IOException {
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("a"), "outside data");
    Files.writeString(
        dir.resolve(".a.meta"),
        "{\"sha256\":\"x\",\"size\":12,\"uploadedAt\":" + T0.toEpochMilli() + "}");
  }

  static String read(CiHandoffStorageService service, String projectKey) throws Exception {
    try (HandoffDownload download = service.open(projectKey, SHA1, "f").get()) {
      return new String(download.content().readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** Inverse of the project segment encoding, to prove it loses nothing. */
  static String decode(String segment) {
    return segment.replace("_3a", ":").replace("_5f", "_");
  }

  /** Storage with seams for directory listing failures and a hook after directory creation. */
  static final class HookedStorage extends CiHandoffStorageService {
    Path unreadable;
    Path undeletable;
    final List<Boolean> temporaryFileUnderLock = new java.util.ArrayList<>();
    Runnable afterDirectories = () -> {};
    Runnable afterPrepare = () -> {};
    boolean trustEveryEntry;
    Thread sweeper;

    HookedStorage(Path root, Clock clock) {
      super(config(Map.of(CiHandoffStorageService.KEY_STORAGE, root.toString())), clock);
    }

    @Override
    List<Path> children(Path dir) throws IOException {
      if (dir.equals(unreadable)) {
        throw new java.nio.file.AccessDeniedException(dir.toString());
      }
      return super.children(dir);
    }

    @Override
    void deleteDirectory(Path dir) throws IOException {
      if (dir.equals(undeletable)) {
        throw new java.nio.file.AccessDeniedException(dir.toString());
      }
      super.deleteDirectory(dir);
    }

    @Override
    void createTemporaryFile(Path dataTmp) throws IOException {
      temporaryFileUnderLock.add(holdsLock());
      super.createTemporaryFile(dataTmp);
    }

    @Override
    void createDirectories(Path commitDir) throws IOException {
      super.createDirectories(commitDir);
      afterDirectories.run();
    }

    @Override
    Optional<HandoffEntry> visibleEntry(Path dir, String name) {
      if (trustEveryEntry) {
        return Optional.of(new HandoffEntry(name, 1, "x", T0, T0.plus(Duration.ofDays(1))));
      }
      return super.visibleEntry(dir, name);
    }

    @Override
    void prepareUpload(Path dir, String name, Path dataTmp)
        throws HandoffRejectedException, IOException {
      super.prepareUpload(dir, name, dataTmp);
      afterPrepare.run();
    }
  }

  /** Runs another upload on the first read, after this upload's pre-check and before its commit. */
  static final class RacingStream extends InputStream {
    interface Upload {
      void run() throws Exception;
    }

    private final InputStream content;
    private Upload other;

    RacingStream(String content, Upload other) {
      this.content = in(content);
      this.other = other;
    }

    @Override
    public int read() throws IOException {
      if (other != null) {
        Upload upload = other;
        other = null;
        try {
          upload.run();
        } catch (Exception e) {
          throw new IOException(e);
        }
      }
      return content.read();
    }
  }

  // --- helpers ------------------------------------------------------------------------------

  List<Path> temporaryFiles() throws IOException {
    return listRecursively(root).stream()
        .filter(p -> p.getFileName().toString().endsWith(".tmp"))
        .toList();
  }

  static List<Path> listRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return List.of();
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      return walk.filter(p -> !p.equals(dir)).toList();
    }
  }

  static InputStream in(String s) {
    return in(s.getBytes(StandardCharsets.UTF_8));
  }

  static InputStream in(byte[] bytes) {
    return new ByteArrayInputStream(bytes);
  }

  static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  static Configuration config(Map<String, String> values) {
    return new Configuration() {
      @Override
      public Optional<String> get(String key) {
        return Optional.ofNullable(values.get(key));
      }

      @Override
      public boolean hasKey(String key) {
        return values.containsKey(key);
      }

      @Override
      public String[] getStringArray(String key) {
        return new String[0];
      }
    };
  }

  /** A clock tests can move. */
  static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void set(Instant instant) {
      now = instant;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** {@code length} zero bytes without allocating them. */
  static final class ZeroStream extends InputStream {
    private long remaining;

    ZeroStream(long length) {
      this.remaining = length;
    }

    @Override
    public int read() {
      if (remaining <= 0) {
        return -1;
      }
      remaining--;
      return 0;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (remaining <= 0) {
        return -1;
      }
      int n = (int) Math.min(len, remaining);
      java.util.Arrays.fill(b, off, off + n, (byte) 0);
      remaining -= n;
      return n;
    }
  }

  /** Delivers {@code before} bytes, then fails like a dropped connection. */
  static final class FailingStream extends InputStream {
    private int before;

    FailingStream(int before) {
      this.before = before;
    }

    @Override
    public int read() throws IOException {
      if (before-- <= 0) {
        throw new IOException("connection reset");
      }
      return 'x';
    }
  }
}
