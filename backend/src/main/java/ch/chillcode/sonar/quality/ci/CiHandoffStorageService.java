package ch.chillcode.sonar.quality.ci;

import ch.chillcode.sonar.quality.storage.PathSegments;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.sonar.api.config.Configuration;
import org.sonar.api.server.ServerSide;
import org.sonar.api.utils.log.Logger;
import org.sonar.api.utils.log.Loggers;

/**
 * The CI handoff storage ("CI-Ablage"): opaque files a CI stage hands to a later stage of the same
 * build, kept per project and commit for a limited time.
 *
 * <p>Layout: {@code <root>/<project segment>/<commit>/<name>} plus a hidden sidecar {@code
 * .<name>.meta} (sha256, size, uploadedAt). Names never start with a dot, so hidden files are
 * reserved for sidecars and temporary files. Writes stream into a temporary file and move it into
 * place atomically. Nothing below the root is ever followed through a symbolic link.
 *
 * <p>The default root lies beside the mutation report storage under {@code @ci-handoff}: {@code @}
 * is outside the alphabet the mutation storage maps project keys to, so the two can never collide.
 */
@ServerSide
public class CiHandoffStorageService {

  private static final Logger LOG = Loggers.get(CiHandoffStorageService.class);

  static final String KEY_STORAGE = "chillcode.ci.handoff.storage";
  static final String KEY_MAX_FILE_SIZE = "chillcode.ci.handoff.maxFileSize";
  static final String KEY_MAX_FILES_PER_COMMIT = "chillcode.ci.handoff.maxFilesPerCommit";
  static final String KEY_MAX_BYTES_PER_COMMIT = "chillcode.ci.handoff.maxBytesPerCommit";
  static final String KEY_TTL_HOURS = "chillcode.ci.handoff.ttlHours";

  static final String DEFAULT_ROOT = "/opt/sonarqube/mutation-reports/@ci-handoff";
  static final long DEFAULT_MAX_FILE_SIZE = 32L * 1024 * 1024;
  static final int DEFAULT_MAX_FILES_PER_COMMIT = 50;
  static final long DEFAULT_MAX_BYTES_PER_COMMIT = 256L * 1024 * 1024;
  static final int DEFAULT_TTL_HOURS = 48;

  /** Most entries one sweep deletes, so an upload never waits on an unbounded cleanup. */
  static final int MAX_SWEEP_ENTRIES = 10_000;

  /**
   * Shortest time between two sweeps an upload starts, so an upload does not enumerate every
   * sidecar each time. Expired files stay invisible meanwhile: every read checks the expiry itself.
   */
  static final Duration SWEEP_INTERVAL = Duration.ofMinutes(5);

  private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}([0-9a-f]{24})?");
  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
  private static final Pattern PROJECT_KEY = Pattern.compile("[A-Za-z0-9_.:-]+");
  private static final String META_SUFFIX = ".meta";
  private static final String TMP_SUFFIX = ".tmp";
  private static final String FIELD_SHA256 = "sha256";
  private static final String FIELD_SIZE = "size";
  private static final String FIELD_UPLOADED_AT = "uploadedAt";
  private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

  private final Path root;
  private final long maxFileSize;
  private final int maxFilesPerCommit;
  private final long maxBytesPerCommit;
  private final Duration ttl;
  private final Clock clock;
  private final ObjectMapper mapper = new ObjectMapper();
  private final Object lock = new Object();

  /** When an upload may sweep again; guarded by {@link #lock}. */
  private Instant nextSweep = Instant.MIN;

  public CiHandoffStorageService(Configuration config) {
    this(config, Clock.systemUTC());
  }

  CiHandoffStorageService(Configuration config, Clock clock) {
    this.root = Path.of(config.get(KEY_STORAGE).orElse(DEFAULT_ROOT));
    this.maxFileSize = positive(config.getLong(KEY_MAX_FILE_SIZE), DEFAULT_MAX_FILE_SIZE);
    this.maxFilesPerCommit =
        (int)
            positive(
                config.getInt(KEY_MAX_FILES_PER_COMMIT).map(Long::valueOf),
                DEFAULT_MAX_FILES_PER_COMMIT);
    this.maxBytesPerCommit =
        positive(config.getLong(KEY_MAX_BYTES_PER_COMMIT), DEFAULT_MAX_BYTES_PER_COMMIT);
    this.ttl =
        Duration.ofHours(
            positive(config.getInt(KEY_TTL_HOURS).map(Long::valueOf), DEFAULT_TTL_HOURS));
    this.clock = clock;
  }

  private static long positive(Optional<Long> value, long fallback) {
    return value.filter(v -> v > 0).orElse(fallback);
  }

  Path root() {
    return root;
  }

  long maxFileSize() {
    return maxFileSize;
  }

  int maxFilesPerCommit() {
    return maxFilesPerCommit;
  }

  long maxBytesPerCommit() {
    return maxBytesPerCommit;
  }

  Duration ttl() {
    return ttl;
  }

  /**
   * Stores {@code content} as {@code name} for the project and commit, replacing a file of the same
   * name atomically. Sweeps expired entries first when the last sweep is {@link #SWEEP_INTERVAL}
   * old.
   *
   * @throws HandoffRejectedException 400 for an invalid key, commit or name; 413 above a limit
   * @throws IOException when the upload stream or the disk fails; nothing partial is left behind
   */
  public HandoffEntry store(String projectKey, String commit, String name, InputStream content)
      throws HandoffRejectedException, IOException {
    Path dir = commitDir(projectKey, commit);
    checkName(name);
    sweepIfDue();
    String id = UUID.randomUUID().toString();
    Path dataTmp = dir.resolve("." + name + "." + id + TMP_SUFFIX);
    Path metaTmp = dir.resolve("." + name + "." + id + META_SUFFIX + TMP_SUFFIX);
    try {
      prepareUpload(dir, name, dataTmp);
      MessageDigest digest = digest("SHA-256");
      long size = copyLimited(content, dataTmp, digest);
      HandoffEntry entry = entry(name, size, HexFormat.of().formatHex(digest.digest()), now());
      writeMeta(metaTmp, entry);
      synchronized (lock) {
        Usage usage = usage(dir, name);
        checkFileCount(usage);
        if (usage.bytes() + size > maxBytesPerCommit) {
          throw new HandoffRejectedException(
              413, "The files of this commit would exceed " + maxBytesPerCommit + " bytes");
        }
        // Drop the old sidecar first: a crash between the moves leaves an invisible orphan, never a
        // file paired with another file's checksum.
        Files.deleteIfExists(metaPath(dir, name));
        Files.move(
            dataTmp,
            dir.resolve(name),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
        Files.move(
            metaTmp,
            metaPath(dir, name),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
      }
      return entry;
    } finally {
      Files.deleteIfExists(dataTmp);
      Files.deleteIfExists(metaTmp);
    }
  }

  /**
   * Sweeps unless the last sweep started less than {@link #SWEEP_INTERVAL} ago. A failed sweep does
   * not count, so the next upload tries again.
   */
  private void sweepIfDue() throws IOException {
    synchronized (lock) {
      Instant start = now();
      if (start.isBefore(nextSweep)) {
        return;
      }
      sweepExpired();
      nextSweep = start.plus(SWEEP_INTERVAL);
    }
  }

  /**
   * The locked first step of an upload: the file-count pre-check (before any byte is read), then
   * the directories and the empty temporary file. Both appear under the lock, so a concurrent sweep
   * never sees (and removes) the still-empty directories of this upload.
   */
  void prepareUpload(Path dir, String name, Path dataTmp)
      throws HandoffRejectedException, IOException {
    synchronized (lock) {
      checkFileCount(usage(dir, name));
      createDirectories(dir);
      createTemporaryFile(dataTmp);
    }
  }

  /** Creates the empty temporary file of an upload; called by {@link #prepareUpload} only. */
  void createTemporaryFile(Path dataTmp) throws IOException {
    Files.createFile(dataTmp);
  }

  /** Whether the calling thread holds the storage lock. Package-private for lock tests. */
  boolean holdsLock() {
    return Thread.holdsLock(lock);
  }

  /** The stored, unexpired file, or empty. The caller closes the returned download. */
  public Optional<HandoffDownload> open(String projectKey, String commit, String name)
      throws HandoffRejectedException, IOException {
    Path dir = commitDir(projectKey, commit);
    checkName(name);
    synchronized (lock) {
      if (!isRealDirectoryChain(dir)) {
        return Optional.empty();
      }
      Optional<HandoffEntry> entry = visibleEntry(dir, name);
      if (entry.isEmpty()) {
        return Optional.empty();
      }
      // Opened under the lock: a later replacement swaps the directory entry, not this stream.
      InputStream content = Files.newInputStream(dir.resolve(name), NOFOLLOW);
      return Optional.of(new HandoffDownload(entry.get(), content));
    }
  }

  /** The unexpired files of one commit, sorted by name. */
  public List<HandoffEntry> list(String projectKey, String commit)
      throws HandoffRejectedException, IOException {
    Path dir = commitDir(projectKey, commit);
    synchronized (lock) {
      return visibleEntries(dir);
    }
  }

  /**
   * Deletes expired entries below the root, at most {@link #MAX_SWEEP_ENTRIES} units of work: one
   * per deleted entry and one per directory that could not be removed. A root that cannot be read
   * fails the sweep, and with it the upload, instead of growing unnoticed; an unreadable project or
   * commit directory is logged and skipped.
   *
   * @return the units of work spent
   */
  public int sweepExpired() throws IOException {
    return sweepExpired(MAX_SWEEP_ENTRIES);
  }

  int sweepExpired(int limit) throws IOException {
    if (!Files.isDirectory(root)) {
      return 0;
    }
    int used = 0;
    synchronized (lock) {
      for (Path project : children(root)) {
        if (used >= limit) {
          break;
        }
        if (Files.isDirectory(project, NOFOLLOW)) {
          try {
            used += sweepProject(project, limit - used);
          } catch (IOException e) {
            skipped(project, e);
          }
        }
      }
    }
    if (used > 0) {
      LOG.debug("CI handoff sweep spent {} of {} units", used, limit);
    }
    return used;
  }

  private int sweepProject(Path project, int budget) throws IOException {
    int used = 0;
    for (Path commit : children(project)) {
      if (used >= budget) {
        break;
      }
      if (Files.isDirectory(commit, NOFOLLOW)) {
        try {
          used += sweepCommit(commit, budget - used);
          used += deleteIfEmpty(commit);
        } catch (IOException e) {
          skipped(commit, e);
        }
      }
    }
    return used + deleteIfEmpty(project);
  }

  /** Only an unreadable root fails the sweep; an unreadable subtree is logged and left alone. */
  private void skipped(Path dir, IOException e) {
    LOG.warn("CI handoff sweep skipped {}: {}", root.relativize(dir), e.toString());
  }

  private int sweepCommit(Path dir, int budget) throws IOException {
    int deleted = 0;
    for (Path path : children(dir)) {
      if (deleted >= budget) {
        break;
      }
      if (sweepEntry(dir, path)) {
        deleted++;
      }
    }
    return deleted;
  }

  /** Deletes one expired, stale or broken entry; never follows or deletes a symbolic link. */
  private boolean sweepEntry(Path dir, Path path) throws IOException {
    if (!Files.isRegularFile(path, NOFOLLOW)) {
      return false;
    }
    String file = path.getFileName().toString();
    if (file.startsWith(".") && file.endsWith(META_SUFFIX)) {
      String name = file.substring(1, file.length() - META_SUFFIX.length());
      Optional<HandoffEntry> entry = readMeta(path, name);
      if (entry.isPresent() && isVisible(entry.get())) {
        return false;
      }
      Path data = dir.resolve(name);
      if (Files.isRegularFile(data, NOFOLLOW)) {
        Files.deleteIfExists(data);
      }
      return Files.deleteIfExists(path);
    }
    boolean hidden = file.startsWith(".");
    boolean orphan = !hidden && !Files.exists(metaPath(dir, file), NOFOLLOW);
    // Only the plugin's own temporary files are hidden; a visible "report.tmp" is a normal entry.
    boolean temporary = hidden && file.endsWith(TMP_SUFFIX);
    if ((orphan || temporary) && isStale(path)) {
      // deleteIfExists: a finished upload may have removed its temporary file meanwhile.
      Files.deleteIfExists(path);
      return true;
    }
    return false;
  }

  /**
   * A temporary or orphaned file older than the TTL; younger ones may belong to a live upload. Only
   * called for regular files; a file that vanished reads as modified at the epoch.
   */
  private boolean isStale(Path path) {
    Instant modified = Instant.ofEpochMilli(path.toFile().lastModified());
    return !modified.plus(ttl).isAfter(now());
  }

  /**
   * Removes a directory the sweep emptied. One that still holds live entries stays; one that cannot
   * be removed is logged and costs one unit of the sweep budget, so undeletable directories cannot
   * make a sweep unbounded.
   *
   * @return the units of the sweep budget spent: 1 for a failed removal, else 0
   */
  private int deleteIfEmpty(Path dir) {
    try {
      deleteDirectory(dir);
      return 0;
    } catch (DirectoryNotEmptyException e) {
      return 0; // still holds live entries
    } catch (IOException e) {
      skipped(dir, e);
      return 1;
    }
  }

  /** Removes an empty directory. Package-private as a seam for removal failures. */
  void deleteDirectory(Path dir) throws IOException {
    Files.deleteIfExists(dir);
  }

  /** The entries of a directory, sorted. Package-private as a seam for listing failures. */
  List<Path> children(Path dir) throws IOException {
    List<Path> children = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
      stream.forEach(children::add);
    }
    children.sort(Comparator.naturalOrder());
    return children;
  }

  // --- reading -----------------------------------------------------------------------------

  private List<HandoffEntry> visibleEntries(Path dir) throws IOException {
    if (!isRealDirectoryChain(dir)) {
      return List.of();
    }
    List<HandoffEntry> entries = new ArrayList<>();
    for (Path path : children(dir)) {
      String file = path.getFileName().toString();
      if (NAME.matcher(file).matches()) {
        visibleEntry(dir, file).ifPresent(entries::add);
      }
    }
    entries.sort(Comparator.comparing(HandoffEntry::name));
    return entries;
  }

  /**
   * The entry if its data file is a regular file (not a symbolic link) with a live sidecar.
   * Package-private as a seam: {@link #open} opens the data file without following links as well,
   * so a file swapped for a link after this check is still refused.
   */
  Optional<HandoffEntry> visibleEntry(Path dir, String name) {
    if (!Files.isRegularFile(dir.resolve(name), NOFOLLOW)) {
      return Optional.empty();
    }
    return readMeta(metaPath(dir, name), name).filter(this::isVisible);
  }

  private boolean isVisible(HandoffEntry entry) {
    return now().isBefore(entry.expiresAt());
  }

  private Optional<HandoffEntry> readMeta(Path meta, String name) {
    if (!Files.isRegularFile(meta, NOFOLLOW)) {
      return Optional.empty();
    }
    try {
      JsonNode node = mapper.readTree(Files.readAllBytes(meta));
      JsonNode sha = node.get(FIELD_SHA256);
      JsonNode size = node.get(FIELD_SIZE);
      JsonNode uploaded = node.get(FIELD_UPLOADED_AT);
      if (!isText(sha) || !isLong(size) || !isLong(uploaded)) {
        return Optional.empty();
      }
      return Optional.of(
          entry(name, size.asLong(), sha.asText(), Instant.ofEpochMilli(uploaded.asLong())));
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  private static boolean isText(JsonNode node) {
    return node != null && node.isTextual();
  }

  private static boolean isLong(JsonNode node) {
    return node != null && node.canConvertToLong() && node.isIntegralNumber();
  }

  private void writeMeta(Path target, HandoffEntry entry) throws IOException {
    ObjectNode node = mapper.createObjectNode();
    node.put(FIELD_SHA256, entry.sha256());
    node.put(FIELD_SIZE, entry.size());
    node.put(FIELD_UPLOADED_AT, entry.uploadedAt().toEpochMilli());
    Files.write(target, mapper.writeValueAsBytes(node), StandardOpenOption.CREATE_NEW);
  }

  // --- writing -----------------------------------------------------------------------------

  private record Usage(int otherFiles, long bytes) {}

  /** Live files of the commit other than {@code name}, and their total size. */
  private Usage usage(Path dir, String name) throws IOException {
    int files = 0;
    long bytes = 0;
    for (HandoffEntry entry : visibleEntries(dir)) {
      if (!entry.name().equals(name)) {
        files++;
        bytes += entry.size();
      }
    }
    return new Usage(files, bytes);
  }

  private void checkFileCount(Usage usage) throws HandoffRejectedException {
    if (usage.otherFiles() >= maxFilesPerCommit) {
      throw new HandoffRejectedException(
          413, "This commit already holds " + maxFilesPerCommit + " files");
    }
  }

  private long copyLimited(InputStream content, Path target, MessageDigest digest)
      throws IOException, HandoffRejectedException {
    long total = 0;
    try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.WRITE)) {
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = content.read(buffer)) != -1) {
        total += read;
        if (total > maxFileSize) {
          throw new HandoffRejectedException(413, "File exceeds " + maxFileSize + " bytes");
        }
        digest.update(buffer, 0, read);
        out.write(buffer, 0, read);
      }
    }
    return total;
  }

  void createDirectories(Path commitDir) throws IOException {
    Files.createDirectories(root);
    createRealDirectory(commitDir.getParent());
    createRealDirectory(commitDir);
  }

  private static void createRealDirectory(Path dir) throws IOException {
    if (Files.isSymbolicLink(dir)) {
      throw new IOException("Refusing a symbolic link inside the CI handoff storage");
    }
    try {
      Files.createDirectory(dir);
    } catch (FileAlreadyExistsException e) {
      if (!Files.isDirectory(dir, NOFOLLOW)) {
        throw new IOException("CI handoff storage path is not a directory", e);
      }
    }
  }

  /** Both levels below the root exist as real directories, not symbolic links. */
  private static boolean isRealDirectoryChain(Path commitDir) {
    return Files.isDirectory(commitDir.getParent(), NOFOLLOW)
        && Files.isDirectory(commitDir, NOFOLLOW);
  }

  // --- validation and naming ---------------------------------------------------------------

  private Path commitDir(String projectKey, String commit) throws HandoffRejectedException {
    String project = projectSegment(projectKey);
    if (commit == null || !COMMIT.matcher(commit).matches()) {
      throw new HandoffRejectedException(
          400, "commit must be a full lowercase hex commit SHA (40 or 64 characters)");
    }
    return root.resolve(project).resolve(commit);
  }

  private static void checkName(String name) throws HandoffRejectedException {
    if (name == null || !NAME.matcher(name).matches()) {
      throw new HandoffRejectedException(
          400,
          "name must start with a letter or digit and use only letters, digits, '.', '_' or '-'"
              + " (at most 128 characters)");
    }
  }

  /**
   * The directory name of a project: SonarQube's key alphabet with {@code _} and {@code :} escaped
   * as {@code _5f} and {@code _3a} by {@link PathSegments#escape}. The mapping is injective, so two
   * projects never share a directory (a plain replacement would map {@code a:b} and {@code a_b} to
   * the same one).
   */
  static String projectSegment(String projectKey) throws HandoffRejectedException {
    if (projectKey == null
        || !PROJECT_KEY.matcher(projectKey).matches()
        || projectKey.chars().allMatch(c -> c == '.')) {
      throw new HandoffRejectedException(400, "projectKey is not a valid SonarQube project key");
    }
    String segment = PathSegments.escape(projectKey);
    if (segment.length() > PathSegments.MAX_LENGTH) {
      throw new HandoffRejectedException(400, "projectKey is too long");
    }
    return segment;
  }

  private static Path metaPath(Path dir, String name) {
    return dir.resolve("." + name + META_SUFFIX);
  }

  private HandoffEntry entry(String name, long size, String sha256, Instant uploadedAt) {
    return new HandoffEntry(name, size, sha256, uploadedAt, uploadedAt.plus(ttl));
  }

  private Instant now() {
    return clock.instant();
  }

  static MessageDigest digest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }
}
