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
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService.StateQuotaException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.sonar.api.config.Configuration;

/**
 * The per-project state quota (files and bytes over all branches and names) and the idle sweep that
 * frees it (#92).
 */
// Tests with latches and extra threads: a wrong lock fails within the timeout instead of hanging
// (a separate thread, so a test stuck in a spin or monitor wait is abandoned too).
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MutationStateQuotaTest {

  private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");
  private static final Duration DAY = Duration.ofDays(1);

  @TempDir Path root;

  private Configuration config(Integer maxFiles, Long maxBytes, Integer idleDays) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.state.maxFilesPerProject"))
        .thenReturn(Optional.ofNullable(maxFiles));
    when(config.getLong("chillcode.mutation.state.maxBytesPerProject"))
        .thenReturn(Optional.ofNullable(maxBytes));
    when(config.getInt("chillcode.mutation.state.idleDays"))
        .thenReturn(Optional.ofNullable(idleDays));
    return config;
  }

  private MutationReportStorageService storage(Integer maxFiles, Long maxBytes, Integer idleDays) {
    MutationReportStorageService storage =
        new MutationReportStorageService(config(maxFiles, maxBytes, idleDays));
    storage.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
    return storage;
  }

  private static MutationReportStorageService.StoredState put(
      MutationReportStorageService storage, String branch, String name, int size)
      throws IOException {
    return storage.storeState("proj", branch, name, new ByteArrayInputStream(new byte[size]));
  }

  private Path state(String project, String branch, String name) {
    return root.resolve("@mutation-state").resolve(project).resolve(branch).resolve(name);
  }

  /** Writes a state file directly, last used {@code age} before {@link #NOW}. */
  private Path seed(String branch, String name, int size, Duration age) throws IOException {
    Path file = state("proj", branch, name);
    Files.createDirectories(file.getParent());
    Files.write(file, new byte[size]);
    Files.setLastModifiedTime(file, FileTime.from(NOW.minus(age)));
    return file;
  }

  private List<Path> filesUnder(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return List.of();
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      return walk.filter(Files::isRegularFile).sorted().toList();
    }
  }

  // ---- D5: file cap ----

  @Test
  void theFileCapAllowsTheLastSlotAndRefusesTheNextNewName() throws IOException {
    MutationReportStorageService storage = storage(3, null, null);
    put(storage, "main", "a.bin", 1);
    put(storage, "develop", "b.bin", 1); // cap - 1 = 2 files
    put(storage, "main", "c.bin", 1); // cap = 3 files

    StateQuotaException refused =
        assertThrows(StateQuotaException.class, () -> put(storage, "other", "d.bin", 1));

    assertTrue(refused.getMessage().contains("3 files"), refused.getMessage());
    assertTrue(refused.getMessage().contains("maxFilesPerProject"), refused.getMessage());
    assertEquals(3, filesUnder(root.resolve("@mutation-state")).size(), "nothing written");
    assertFalse(Files.exists(state("proj", "other", "d.bin")));
    assertEquals(List.of(), filesUnder(state("proj", "other", "x").getParent()), "no temp file");
  }

  @Test
  void aReplacementAtTheFileCapIsAlwaysAllowed() throws IOException {
    MutationReportStorageService storage = storage(2, null, null);
    put(storage, "main", "a.bin", 1);
    put(storage, "main", "b.bin", 1);

    MutationReportStorageService.StoredState replaced = put(storage, "main", "a.bin", 5);

    assertEquals(5, replaced.size());
    assertEquals(5, Files.size(state("proj", "main", "a.bin")));
  }

  @Test
  void aReplacementIsAllowedEvenAboveALoweredFileCap() throws IOException {
    put(storage(5, null, null), "main", "a.bin", 1);
    put(storage(5, null, null), "main", "b.bin", 1);
    put(storage(5, null, null), "main", "c.bin", 1);
    MutationReportStorageService lowered = storage(1, null, null);

    assertDoesNotThrow(() -> put(lowered, "main", "b.bin", 2));
    assertThrows(StateQuotaException.class, () -> put(lowered, "main", "d.bin", 1));
  }

  @Test
  void theCapIsPerProjectOverAllBranches() throws IOException {
    MutationReportStorageService storage = storage(1, null, null);
    put(storage, "main", "a.bin", 1);

    assertThrows(StateQuotaException.class, () -> put(storage, "feature/x", "a.bin", 1));
    assertDoesNotThrow(
        () -> storage.storeState("other", "main", "a.bin", new ByteArrayInputStream(new byte[1])));
  }

  // ---- D5: byte cap ----

  @ParameterizedTest
  @ValueSource(ints = {99, 100, 101})
  void theByteCapIsInclusive(int total) throws IOException {
    MutationReportStorageService storage = storage(null, 100L, null);
    put(storage, "main", "a.bin", 60);

    if (total <= 100) {
      assertEquals(total - 60, put(storage, "develop", "b.bin", total - 60).size());
    } else {
      StateQuotaException refused =
          assertThrows(StateQuotaException.class, () -> put(storage, "develop", "b.bin", 41));
      assertTrue(refused.getMessage().contains("100 bytes"), refused.getMessage());
      assertTrue(refused.getMessage().contains("maxBytesPerProject"), refused.getMessage());
      assertFalse(Files.exists(state("proj", "develop", "b.bin")));
      assertEquals(List.of(), filesUnder(state("proj", "develop", "x").getParent()));
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {99, 100, 101})
  void aReplacementCountsItsNewSizeMinusTheOldOne(int newSize) throws IOException {
    MutationReportStorageService storage = storage(null, 100L, null);
    put(storage, "main", "a.bin", 50);

    if (newSize <= 100) {
      assertEquals(newSize, put(storage, "main", "a.bin", newSize).size());
    } else {
      assertThrows(StateQuotaException.class, () -> put(storage, "main", "a.bin", newSize));
      assertEquals(50, Files.size(state("proj", "main", "a.bin")), "the old state stays");
    }
  }

  @Test
  void aQuotaRefusalIsAStateTooLargeAnswer() {
    assertTrue(
        MutationReportStorageService.StateTooLargeException.class.isAssignableFrom(
            StateQuotaException.class));
  }

  @Test
  void linksAndTemporaryFilesDoNotCount(@TempDir Path outside) throws IOException {
    MutationReportStorageService storage = storage(2, 10L, 0);
    Path big = Files.write(outside.resolve("big"), new byte[1000]);
    Path branch = state("proj", "main", "x").getParent();
    Files.createDirectories(branch);
    Files.createSymbolicLink(branch.resolve("linked.bin"), big);
    Files.write(branch.resolve(".upload-1.tmp"), new byte[1000]);
    Files.createSymbolicLink(state("proj", "linked-branch", "x").getParent(), outside);

    put(storage, "main", "a.bin", 5);
    put(storage, "develop", "b.bin", 5);

    assertEquals(1000, Files.size(big));
  }

  @Test
  void twoParallelUploadsCannotBothTakeTheLastSlot() throws Exception {
    CountDownLatch bothStreamed = new CountDownLatch(2);
    MutationReportStorageService storage = storage(1, null, null);
    AtomicReference<Throwable> first = new AtomicReference<>();
    AtomicReference<Throwable> second = new AtomicReference<>();
    Thread one = new Thread(() -> first.set(uploadAfterBoth(storage, "a.bin", bothStreamed)));
    Thread two = new Thread(() -> second.set(uploadAfterBoth(storage, "b.bin", bothStreamed)));
    one.start();
    two.start();
    one.join();
    two.join();

    assertEquals(1, filesUnder(root.resolve("@mutation-state")).size());
    assertTrue(
        (first.get() == null) != (second.get() == null),
        "exactly one wins: " + first.get() + " / " + second.get());
    Throwable loser = first.get() == null ? second.get() : first.get();
    assertTrue(loser instanceof StateQuotaException, String.valueOf(loser));
  }

  /**
   * The quota check and the move run under the project's state lock: while one upload is held
   * inside the locked step, a second upload of the same project waits on that lock (BLOCKED in
   * storeState, never inside the step), and once the first finishes, the second is refused.
   */
  @Test
  void aSecondUploadWaitsOnTheStateLockAndIsThenRefused() throws Exception {
    CountDownLatch firstInside = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    AtomicInteger entries = new AtomicInteger();
    MutationReportStorageService storage =
        new MutationReportStorageService(config(1, null, null)) {
          @Override
          void insideStateLock(Path projectDir) {
            if (entries.incrementAndGet() == 1) {
              firstInside.countDown();
              awaitQuietly(releaseFirst);
            }
          }
        };
    storage.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
    AtomicReference<Throwable> first = new AtomicReference<>();
    AtomicReference<Throwable> second = new AtomicReference<>();
    Thread one = new Thread(() -> first.set(upload(storage, "a.bin")));
    Thread two = new Thread(() -> second.set(upload(storage, "b.bin")));
    one.start();
    assertTrue(firstInside.await(10, TimeUnit.SECONDS), "the first upload never took the lock");

    two.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!blockedInStoreState(two) && entries.get() == 1 && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
    boolean blocked = blockedInStoreState(two);
    int entriesWhileHeld = entries.get();
    releaseFirst.countDown();
    one.join();
    two.join();

    assertEquals(1, entriesWhileHeld, "the second upload entered the locked step");
    assertTrue(blocked, "the second upload did not wait on the state lock");
    assertNull(first.get());
    assertTrue(second.get() instanceof StateQuotaException, String.valueOf(second.get()));
    assertEquals(
        List.of(state("proj", "main", "a.bin")), filesUnder(root.resolve("@mutation-state")));
  }

  private static boolean blockedInStoreState(Thread thread) {
    StackTraceElement[] stack = thread.getStackTrace();
    return thread.getState() == Thread.State.BLOCKED
        && stack.length > 0
        && stack[0].getMethodName().equals("storeState");
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static Throwable upload(MutationReportStorageService storage, String name) {
    try {
      storage.storeState("proj", "main", name, new ByteArrayInputStream(new byte[1]));
      return null;
    } catch (IOException | RuntimeException e) {
      return e;
    }
  }

  /** Streams one byte, then waits until the other upload has streamed too, then finishes. */
  private static Throwable uploadAfterBoth(
      MutationReportStorageService storage, String name, CountDownLatch bothStreamed) {
    ByteArrayInputStream content =
        new ByteArrayInputStream(new byte[1]) {
          @Override
          public synchronized int read(byte[] buffer, int offset, int length) {
            int read = super.read(buffer, offset, length);
            if (read == -1) {
              bothStreamed.countDown();
              try {
                bothStreamed.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return read;
          }
        };
    try {
      storage.storeState("proj", "main", name, content);
      return null;
    } catch (Throwable e) {
      return e;
    }
  }

  // ---- D5: settings ----

  @Test
  void defaultsAre128Files1GiBAnd60IdleDays() {
    assertEquals(128, MutationReportStorageService.DEFAULT_MAX_STATE_FILES);
    assertEquals(1L << 30, MutationReportStorageService.DEFAULT_MAX_STATE_BYTES);
    assertEquals(60, MutationReportStorageService.DEFAULT_STATE_IDLE_DAYS);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void anInvalidLimitFallsBackToTheDefaultInsteadOfRefusingEveryUpload(int invalid)
      throws IOException {
    MutationReportStorageService storage = storage(invalid, (long) invalid, -1);
    seed("main", "idle.bin", 1, DAY.multipliedBy(60));

    assertEquals(3, put(storage, "main", "a.bin", 3).size());
    assertFalse(Files.exists(state("proj", "main", "idle.bin")), "idleDays fell back to 60");
  }

  // ---- D6: idle sweep ----

  @Test
  void aFileExactlyAtTheIdleLimitGoesAndOneSecondYoungerStays() throws IOException {
    MutationReportStorageService storage = storage(null, null, 30);
    Path atLimit = seed("main", "old.bin", 1, DAY.multipliedBy(30));
    Path younger = seed("main", "young.bin", 1, DAY.multipliedBy(30).minusSeconds(1));

    put(storage, "develop", "a.bin", 1);

    assertFalse(Files.exists(atLimit));
    assertTrue(Files.exists(younger));
  }

  @Test
  void expiredFilesFreeQuotaBeforeTheCapCheck() throws IOException {
    MutationReportStorageService storage = storage(1, 10L, 60);
    seed("old-branch", "old.bin", 10, DAY.multipliedBy(61));

    assertEquals(10, put(storage, "main", "a.bin", 10).size());
    assertFalse(Files.exists(state("proj", "old-branch", "x").getParent()), "emptied branch dir");
  }

  @Test
  void zeroDisablesTheSweep() throws IOException {
    MutationReportStorageService storage = storage(null, null, 0);
    Path ancient = seed("main", "old.bin", 1, DAY.multipliedBy(10_000));

    put(storage, "main", "a.bin", 1);

    assertTrue(Files.exists(ancient));
  }

  @Test
  void theSweepOnlyTouchesTheUploadingProject() throws IOException {
    MutationReportStorageService storage = storage(null, null, 1);
    Path foreign = state("other", "main", "old.bin");
    Files.createDirectories(foreign.getParent());
    Files.write(foreign, new byte[1]);
    Files.setLastModifiedTime(foreign, FileTime.from(NOW.minus(DAY.multipliedBy(5))));

    put(storage, "main", "a.bin", 1);

    assertTrue(Files.exists(foreign));
  }

  @Test
  void theFileBeingReplacedIsNeverSweptAndKeepsItsReplacementSlot() throws IOException {
    // The cap was lowered below the stored count; an idle file being replaced must stay a
    // replacement instead of being swept first and then counted as a new name.
    MutationReportStorageService storage = storage(1, null, 1);
    seed("main", "a.bin", 1, DAY.multipliedBy(5));
    seed("main", "b.bin", 1, Duration.ZERO);

    assertEquals(2, put(storage, "main", "a.bin", 2).size());
    assertTrue(Files.exists(state("proj", "main", "b.bin")));
  }

  @Test
  void anUploadAndADownloadBothCountAsUse() throws IOException {
    MutationReportStorageService storage = storage(null, null, 10);
    Instant uploaded = put(storage, "main", "a.bin", 1).updatedAt();
    assertEquals(NOW, uploaded, "the upload time comes from the clock");
    Path downloaded = seed("main", "b.bin", 1, DAY.multipliedBy(20));

    storage.markStateUsed(storage.findState("proj", "main", "b.bin"));

    assertEquals(NOW, Files.getLastModifiedTime(downloaded).toInstant());
    storage.setClock(Clock.fixed(NOW.plus(DAY.multipliedBy(9)), ZoneOffset.UTC));
    put(storage, "develop", "c.bin", 1);
    assertTrue(Files.exists(downloaded));
    assertTrue(Files.exists(state("proj", "main", "a.bin")));
  }

  @Test
  void markingALinkUsedTouchesTheLinkNotItsTarget(@TempDir Path outside) throws IOException {
    MutationReportStorageService storage = storage(null, null, null);
    Path target = Files.write(outside.resolve("t"), new byte[1]);
    FileTime before = FileTime.from(NOW.minus(DAY.multipliedBy(100)));
    Files.setLastModifiedTime(target, before);
    Path link = state("proj", "main", "l.bin");
    Files.createDirectories(link.getParent());
    Files.createSymbolicLink(link, target);

    storage.markStateUsed(link);

    assertEquals(before, Files.getLastModifiedTime(target));
  }

  @Test
  void theSweepNeverFollowsALinkedFileOrDirectory(@TempDir Path outside) throws IOException {
    MutationReportStorageService storage = storage(null, null, 1);
    Path target = Files.write(outside.resolve("target.bin"), new byte[1]);
    Files.setLastModifiedTime(target, FileTime.from(NOW.minus(DAY.multipliedBy(9))));
    Path branch = state("proj", "main", "x").getParent();
    Files.createDirectories(branch);
    Path link = Files.createSymbolicLink(branch.resolve("linked.bin"), target);
    Path linkedDir =
        Files.createSymbolicLink(state("proj", "linked-branch", "x").getParent(), outside);

    put(storage, "develop", "a.bin", 1);

    assertTrue(Files.exists(target));
    assertTrue(Files.isSymbolicLink(link));
    assertTrue(Files.isSymbolicLink(linkedDir));
  }

  @Test
  void aSymlinkedProjectDirectoryIsNeitherSweptNorMeasured(@TempDir Path outside)
      throws IOException {
    MutationReportStorageService storage = storage(null, null, 1);
    Files.createDirectories(outside.resolve("main"));
    Path foreign = Files.write(outside.resolve("main/old.bin"), new byte[1]);
    Files.setLastModifiedTime(foreign, FileTime.from(NOW.minus(DAY.multipliedBy(9))));
    Files.createDirectories(root.resolve("@mutation-state"));
    Files.createSymbolicLink(root.resolve("@mutation-state/proj"), outside);

    put(storage, "develop", "a.bin", 1);

    assertTrue(Files.exists(foreign));
  }

  @Test
  void theBudgetStopsTheSweep() throws IOException {
    MutationReportStorageService storage = storage(null, null, 1);
    storage.setStateSweepBudget(2);
    for (int i = 0; i < 5; i++) {
      seed("main", "old" + i + ".bin", 1, DAY.multipliedBy(9));
    }

    put(storage, "develop", "a.bin", 1);

    assertEquals(3, filesUnder(state("proj", "main", "x").getParent()).size());
    put(storage, "develop", "a.bin", 1);
    assertEquals(1, filesUnder(state("proj", "main", "x").getParent()).size());
  }

  @Test
  void theDefaultBudgetIsBoundedAndCoversTheDefaultCapHalfway() {
    assertEquals(64, MutationReportStorageService.STATE_SWEEP_BUDGET);
  }

  @Test
  void aSweepErrorIsLoggedAndTheUploadGoesOn() throws IOException {
    MutationReportStorageService storage = storage(null, null, 1);
    Path old = seed("main", "old.bin", 1, DAY.multipliedBy(9));

    try (MockedStatic<Files> ignored = deleteFailing(old)) {
      assertEquals(1, put(storage, "develop", "a.bin", 1).size());
    }

    assertTrue(Files.exists(old), "the failed deletion keeps the file");
    assertNotNull(storage.findState("proj", "develop", "a.bin"));
  }

  @Test
  void aBranchDirectoryThatStillHoldsStateStays() throws IOException {
    MutationReportStorageService storage = storage(null, null, 1);
    seed("main", "old.bin", 1, DAY.multipliedBy(9));
    Path fresh = seed("main", "fresh.bin", 1, Duration.ZERO);

    put(storage, "develop", "a.bin", 1);

    assertTrue(Files.exists(fresh));
    assertNull(storage.findState("proj", "main", "old.bin"));
  }

  private static MockedStatic<Files> deleteFailing(Path target) {
    return mockStatic(
        Files.class,
        invocation -> {
          if (invocation.getMethod().getName().equals("delete")
              && target.equals(invocation.getArgument(0))) {
            throw new IOException("read-only");
          }
          return invocation.callRealMethod();
        });
  }

  @Test
  void theStoredBytesAreExactlyTheUploadedOnes() throws IOException {
    MutationReportStorageService storage = storage(1, 3L, null);
    storage.storeState("proj", "main", "a.bin", new ByteArrayInputStream(new byte[] {1, 2, 3}));

    assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(state("proj", "main", "a.bin")));
  }
}
