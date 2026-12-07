package ch.chillcode.sonar.quality.mutation.storage;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.storage.PathSegments;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.sonar.api.config.Configuration;
import org.sonar.api.server.ServerSide;
import org.sonar.api.utils.log.Logger;
import org.sonar.api.utils.log.Loggers;

@ServerSide
public class MutationReportStorageService {

  private static final Logger LOG = Loggers.get(MutationReportStorageService.class);
  private Path storageRoot;
  private final ObjectMapper mapper;
  private long maxReportSize;
  private int prRetentionDays;
  private long maxStateSize;

  private static final String FILE_NAME = "current.json.gz";
  private static final int REPORT_DEPTH = 3;
  private static final String DEFAULT_ROOT = "/opt/sonarqube/mutation-reports";
  private static final long DEFAULT_MAX_REPORT_SIZE = 50L * 1024 * 1024; // 50MB

  /** Largest raw mutation-state file (64 MiB) unless {@code chillcode.mutation.state.maxSize}. */
  static final long DEFAULT_MAX_STATE_SIZE = 64L * 1024 * 1024;

  public MutationReportStorageService() {
    this.storageRoot = Path.of(DEFAULT_ROOT);
    this.mapper = new ObjectMapper();
    this.mapper.registerModule(new JavaTimeModule());
    this.maxReportSize = DEFAULT_MAX_REPORT_SIZE;
    this.prRetentionDays = 14;
    this.maxStateSize = DEFAULT_MAX_STATE_SIZE;
  }

  private void ensureStorageDirectory() {
    try {
      Files.createDirectories(storageRoot);
    } catch (AccessDeniedException e) {
      LOG.warn(
          "Cannot create storage directory (permission denied): {}. Directory must be created by container setup.",
          storageRoot);
    } catch (IOException e) {
      LOG.error("Failed to create storage directory: " + storageRoot, e);
    }
  }

  public MutationReportStorageService(Configuration config) {
    this();
    setConfiguration(config);
  }

  public void setConfiguration(Configuration config) {
    if (config != null) {
      this.storageRoot = Path.of(config.get("chillcode.mutation.storage").orElse(DEFAULT_ROOT));
      this.maxReportSize =
          config.getLong("chillcode.mutation.maxReportSize").orElse(DEFAULT_MAX_REPORT_SIZE);
      this.prRetentionDays = config.getInt("chillcode.mutation.retention.prDays").orElse(14);
      this.maxStateSize =
          config.getLong("chillcode.mutation.state.maxSize").orElse(DEFAULT_MAX_STATE_SIZE);
      ensureStorageDirectory();
    }
  }

  public long getMaxReportSize() {
    return maxReportSize;
  }

  /**
   * A tool-native state file name such as {@code stryker-incremental.json}: one path segment that
   * cannot be {@code .}, {@code ..}, hidden, or mistaken for an option, at most 64 characters.
   */
  private static final Pattern STATE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  /**
   * The directory below the storage root that holds every raw state file, as {@code
   * <root>/@mutation-state/<project>/<branch>/<name>} with both segments encoded by {@link
   * PathSegments#escape}. {@code @} is outside {@link #sanitize}'s output, so no report directory
   * can be named like it, and report cleanup never reaches a state file.
   */
  static final String STATE_ROOT = "@mutation-state";

  /** What a stored raw state file is: its identity, byte size, SHA-256 (hex) and write time. */
  public record StoredState(
      String projectKey, String branch, String name, long size, String sha256, Instant updatedAt) {}

  /** A state upload above {@link #getMaxStateSize()}; nothing of it was kept. */
  public static final class StateTooLargeException extends IOException {
    private static final long serialVersionUID = 1L;

    public StateTooLargeException(String message) {
      super(message);
    }
  }

  public long getMaxStateSize() {
    return maxStateSize;
  }

  public static boolean isValidStateName(String name) {
    return name != null && STATE_NAME.matcher(name).matches();
  }

  /**
   * Stores {@code content} byte for byte as the state {@code name} of the project's branch,
   * replacing only that file. The bytes stream into a temporary file in the same directory and move
   * over the target atomically, so a reader sees the old or the new state, never a mix. Above the
   * size limit, or when the stream fails, the temporary file is removed and the previous state
   * stays.
   *
   * @throws IllegalArgumentException for an invalid name, or an empty, dot-only or over-long
   *     project key or branch
   * @throws StateTooLargeException when the content exceeds {@link #getMaxStateSize()}
   */
  public StoredState storeState(String projectKey, String branch, String name, InputStream content)
      throws IOException {
    Path target = statePath(projectKey, branch, name);
    Path dir = target.getParent();
    Files.createDirectories(dir);
    // A leading dot is outside STATE_NAME, so a temporary file never shadows a real state.
    Path temp = Files.createTempFile(dir, ".upload-", ".tmp");
    try {
      MessageDigest digest = sha256();
      long size = copyLimited(content, temp, digest);
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      LOG.info(
          "Stored mutation state: project={}, branch={}, name={}, size={} bytes",
          dir.getParent().getFileName(),
          dir.getFileName(),
          name,
          size);
      return new StoredState(
          projectKey,
          branch,
          name,
          size,
          HexFormat.of().formatHex(digest.digest()),
          Files.getLastModifiedTime(target).toInstant());
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /** The stored state file, or {@code null} when there is none. */
  public Path findState(String projectKey, String branch, String name) {
    Path file = statePath(projectKey, branch, name);
    return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? file : null;
  }

  private Path statePath(String projectKey, String branch, String name) {
    if (!isValidStateName(name)) {
      throw new IllegalArgumentException(
          "Invalid state name: expected " + STATE_NAME.pattern() + " (1-64 characters)");
    }
    return storageRoot
        .resolve(STATE_ROOT)
        .resolve(stateSegment(projectKey, "project key"))
        .resolve(stateSegment(branch, "branch"))
        .resolve(name);
  }

  /**
   * One injectively encoded directory name; empty, dot-only and over-long values are refused with
   * an {@link IllegalArgumentException}, which the web service answers with 400.
   */
  private static String stateSegment(String value, String what) {
    if (value == null || value.isEmpty() || value.chars().allMatch(c -> c == '.')) {
      throw new IllegalArgumentException("Invalid " + what);
    }
    String segment = PathSegments.escape(value);
    if (segment.length() > PathSegments.MAX_LENGTH) {
      throw new IllegalArgumentException("The " + what + " is too long");
    }
    return segment;
  }

  private long copyLimited(InputStream content, Path temp, MessageDigest digest)
      throws IOException {
    try (OutputStream out = Files.newOutputStream(temp, StandardOpenOption.TRUNCATE_EXISTING)) {
      byte[] buffer = new byte[8192];
      long total = 0;
      int read;
      while ((read = content.read(buffer)) != -1) {
        total += read;
        if (total > maxStateSize) {
          throw new StateTooLargeException(
              "Mutation state exceeds the configured limit of " + maxStateSize + " bytes");
        }
        digest.update(buffer, 0, read);
        out.write(buffer, 0, read);
      }
      return total;
    }
  }

  /** A fresh SHA-256 digest; every Java platform must provide the algorithm. */
  public static MessageDigest sha256() {
    return digest("SHA-256");
  }

  static MessageDigest digest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(algorithm + " is unavailable", e);
    }
  }

  public Path storeReport(NormalizedMutationReport report) throws IOException {
    ensureStorageDirectory();
    String projectKey = sanitize(report.getProject());
    String branch = sanitize(report.getBranch());
    Path projectDir = storageRoot.resolve(projectKey).resolve(branch);

    Files.createDirectories(projectDir);

    // Write to temp file first, then atomic rename
    Path tempFile = projectDir.resolve(FILE_NAME + ".tmp");
    Path targetFile = projectDir.resolve(FILE_NAME);

    try (GZIPOutputStream gos =
        new GZIPOutputStream(
            Files.newOutputStream(
                tempFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING))) {
      mapper.writeValue(gos, report);
    }

    Files.move(
        tempFile,
        targetFile,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);

    LOG.info(
        "Stored mutation report: project={}, branch={}, size={} bytes",
        projectKey,
        branch,
        Files.size(targetFile));

    return targetFile;
  }

  public NormalizedMutationReport loadReport(String projectKey, String branch) throws IOException {
    Path reportFile =
        storageRoot.resolve(sanitize(projectKey)).resolve(sanitize(branch)).resolve(FILE_NAME);

    if (!Files.exists(reportFile)) {
      return null;
    }

    try (GZIPInputStream gis = new GZIPInputStream(Files.newInputStream(reportFile))) {
      return mapper.readValue(gis, NormalizedMutationReport.class);
    }
  }

  public void deleteReport(String projectKey, String branch) throws IOException {
    Path projectDir = storageRoot.resolve(sanitize(projectKey)).resolve(sanitize(branch));
    Path reportFile = projectDir.resolve(FILE_NAME);
    Files.deleteIfExists(reportFile);

    // Clean up empty directories
    try {
      Files.deleteIfExists(projectDir);
      Files.deleteIfExists(projectDir.getParent());
    } catch (IOException ignored) {
      // Directory not empty, that's fine
    }
  }

  public void cleanupOldPRReports() {
    if (!Files.isDirectory(storageRoot)) {
      return;
    }
    try {
      // Reports sit exactly at <root>/<project>/<branch>/current.json.gz. Deeper files, such as a
      // state file that happens to carry the same name, are never reports.
      Files.walk(storageRoot, REPORT_DEPTH)
          .filter(Files::isRegularFile)
          .filter(path -> FILE_NAME.equals(path.getFileName().toString()))
          .forEach(this::checkAndDeleteOldPRReport);
    } catch (IOException e) {
      LOG.error("Failed to cleanup old PR reports", e);
    }
  }

  private void checkAndDeleteOldPRReport(Path reportFile) {
    try {
      Path projectDir = reportFile.getParent();
      String branch = projectDir.getFileName().toString();

      // Only clean up PR branches (format: pull-XXX or PR-XXX)
      if (!branch.matches("(?i)pull-\\d+|pr-\\d+")) {
        return;
      }

      // Check last modified time
      long lastModified = Files.getLastModifiedTime(reportFile).toMillis();
      long cutoff = System.currentTimeMillis() - (prRetentionDays * 24L * 60 * 60 * 1000);

      if (lastModified < cutoff) {
        deleteReport(projectDir.getParent().getFileName().toString(), branch);
        LOG.info("Deleted old PR mutation report: {}", reportFile);
      }
    } catch (IOException e) {
      LOG.error("Failed to check/delete old PR report: " + reportFile, e);
    }
  }

  /**
   * The one path segment a project key or branch becomes: characters outside SonarQube's key
   * alphabet turn into {@code _}. A segment made only of dots is refused, because {@code .} and
   * {@code ..} pass that replacement unchanged and would resolve outside the storage root. The
   * refusal is an {@link IllegalArgumentException}, which the web service engine answers with 400.
   */
  static String sanitize(String input) {
    if (input == null) return "unknown";
    String segment = input.replaceAll("[^a-zA-Z0-9._-]", "_");
    if (segment.isEmpty() || segment.chars().allMatch(c -> c == '.')) {
      throw new IllegalArgumentException("Invalid project key or branch: " + segment);
    }
    return segment;
  }
}
