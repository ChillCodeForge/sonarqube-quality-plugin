package ch.chillcode.sonar.quality.mutation.storage;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportAggregator;
import ch.chillcode.sonar.quality.storage.PathSegments;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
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
  private int maxBranchesPerProject;
  private int prSweepBudget = PR_SWEEP_BUDGET;
  private int toolRetentionDays;
  private int maxToolsPerBranch;
  private long maxStateSize;
  private int maxStateFiles;
  private long maxStateBytes;
  private int stateIdleDays;
  private int stateSweepBudget = STATE_SWEEP_BUDGET;
  private Clock clock = Clock.systemUTC();
  private final Map<Path, Object> stateLocks = new ConcurrentHashMap<>();

  private static final String FILE_NAME = "current.json.gz";

  /** Days a pull request branch keeps its reports after its newest upload, by default. */
  static final int DEFAULT_PR_RETENTION_DAYS = 14;

  /** Most branches of one project that may hold reports, by default. */
  static final int DEFAULT_MAX_BRANCHES_PER_PROJECT = 64;

  /** Most expired pull request branches one upload removes, so a sweep stays cheap. */
  static final int PR_SWEEP_BUDGET = 16;

  private static final Pattern PR_BRANCH = Pattern.compile("(?i)(pull|pr)-\\d+");
  private static final String DEFAULT_ROOT = "/opt/sonarqube/mutation-reports";
  private static final long DEFAULT_MAX_REPORT_SIZE = 50L * 1024 * 1024; // 50MB

  /** Largest raw mutation-state file (64 MiB) unless {@code chillcode.mutation.state.maxSize}. */
  static final long DEFAULT_MAX_STATE_SIZE = 64L * 1024 * 1024;

  /** Most state files one project may hold, over all branches and names, by default. */
  static final int DEFAULT_MAX_STATE_FILES = 128;

  /** Most state bytes one project may hold, over all branches and names, by default (1 GiB). */
  static final long DEFAULT_MAX_STATE_BYTES = 1024L * 1024 * 1024;

  /** Days a state file may go neither uploaded nor downloaded before it is removed, by default. */
  static final int DEFAULT_STATE_IDLE_DAYS = 60;

  /** Most idle state files one {@code state_upload} removes, so a sweep stays cheap. */
  static final int STATE_SWEEP_BUDGET = 64;

  public MutationReportStorageService() {
    this.storageRoot = Path.of(DEFAULT_ROOT);
    this.mapper = new ObjectMapper();
    this.mapper.registerModule(new JavaTimeModule());
    this.maxReportSize = DEFAULT_MAX_REPORT_SIZE;
    this.prRetentionDays = DEFAULT_PR_RETENTION_DAYS;
    this.maxBranchesPerProject = DEFAULT_MAX_BRANCHES_PER_PROJECT;
    this.toolRetentionDays = DEFAULT_TOOL_RETENTION_DAYS;
    this.maxToolsPerBranch = DEFAULT_MAX_TOOLS_PER_BRANCH;
    this.maxStateSize = DEFAULT_MAX_STATE_SIZE;
    this.maxStateFiles = DEFAULT_MAX_STATE_FILES;
    this.maxStateBytes = DEFAULT_MAX_STATE_BYTES;
    this.stateIdleDays = DEFAULT_STATE_IDLE_DAYS;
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
      this.prRetentionDays =
          atLeast(
              config
                  .getInt("chillcode.mutation.retention.prDays")
                  .orElse(DEFAULT_PR_RETENTION_DAYS),
              0,
              DEFAULT_PR_RETENTION_DAYS,
              "chillcode.mutation.retention.prDays");
      this.maxBranchesPerProject =
          atLeast(
              config
                  .getInt("chillcode.mutation.maxBranchesPerProject")
                  .orElse(DEFAULT_MAX_BRANCHES_PER_PROJECT),
              1,
              DEFAULT_MAX_BRANCHES_PER_PROJECT,
              "chillcode.mutation.maxBranchesPerProject");
      this.toolRetentionDays =
          config.getInt("chillcode.mutation.toolRetentionDays").orElse(DEFAULT_TOOL_RETENTION_DAYS);
      this.maxToolsPerBranch =
          atLeast(
              config.getInt(KEY_MAX_TOOLS_PER_BRANCH).orElse(DEFAULT_MAX_TOOLS_PER_BRANCH),
              1,
              DEFAULT_MAX_TOOLS_PER_BRANCH,
              KEY_MAX_TOOLS_PER_BRANCH);
      this.maxStateSize =
          config.getLong("chillcode.mutation.state.maxSize").orElse(DEFAULT_MAX_STATE_SIZE);
      this.maxStateFiles =
          atLeast(
              config
                  .getInt("chillcode.mutation.state.maxFilesPerProject")
                  .orElse(DEFAULT_MAX_STATE_FILES),
              1,
              DEFAULT_MAX_STATE_FILES,
              "chillcode.mutation.state.maxFilesPerProject");
      this.maxStateBytes =
          atLeast(
              config
                  .getLong("chillcode.mutation.state.maxBytesPerProject")
                  .orElse(DEFAULT_MAX_STATE_BYTES),
              1L,
              DEFAULT_MAX_STATE_BYTES,
              "chillcode.mutation.state.maxBytesPerProject");
      this.stateIdleDays =
          atLeast(
              config.getInt("chillcode.mutation.state.idleDays").orElse(DEFAULT_STATE_IDLE_DAYS),
              0,
              DEFAULT_STATE_IDLE_DAYS,
              "chillcode.mutation.state.idleDays");
      ensureStorageDirectory();
    }
  }

  public long getMaxReportSize() {
    return maxReportSize;
  }

  /**
   * The configured value, or {@code fallback} with a warning when it is below {@code minimum}: a
   * mistyped limit must not turn every upload into 413.
   */
  private static <T extends Number & Comparable<T>> T atLeast(
      T value, T minimum, T fallback, String key) {
    if (value.compareTo(minimum) < 0) {
      LOG.warn("{}={} is below {}, using the default {}", key, value, minimum, fallback);
      return fallback;
    }
    return value;
  }

  /** Test seam: the time idle state is measured against. */
  void setClock(Clock clock) {
    this.clock = clock;
  }

  /** Test seam: how many idle state files one upload may remove. */
  void setStateSweepBudget(int budget) {
    this.stateSweepBudget = budget;
  }

  /** Test seam: how many expired pull request branches one upload may remove. */
  void setPrSweepBudget(int budget) {
    this.prSweepBudget = budget;
  }

  /**
   * A tool-native state file name such as {@code stryker-incremental.json}: one path segment that
   * cannot be {@code .}, {@code ..}, hidden, or mistaken for an option, at most 64 characters.
   */
  private static final Pattern STATE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  /**
   * The directory below the storage root that holds every raw state file, as {@code
   * <root>/@mutation-state/<project>/<branch>/<name>} with both segments encoded by {@link
   * PathSegments#escape}. {@code @} is outside the alphabet of the legacy report directories and
   * {@link PathSegments#escape} encodes it, so no project directory can be named like it, and
   * report cleanup never reaches a state file.
   */
  static final String STATE_ROOT = "@mutation-state";

  /**
   * The directory below the storage root that holds every report, as {@code
   * <root>/@mutation-reports/<project>/<branch>/tools/<tool>.json.gz} with project key and branch
   * encoded by {@link PathSegments#escape}, so two different keys never share a directory. The name
   * starts with {@code @}, like {@link #STATE_ROOT}, so it can never be a legacy project directory.
   */
  static final String REPORT_ROOT = "@mutation-reports";

  /**
   * A project key or branch whose legacy directory (plugin 1.2.0 and older stored reports under
   * {@code <root>/<sanitized project>/<sanitized branch>}) provably belongs to it. The legacy
   * sanitizer replaced every character outside {@code [a-zA-Z0-9._-]} by {@code _}, one for one. A
   * value made only of {@code [a-zA-Z0-9.-]} kept every character, and its directory name holds no
   * {@code _}; any other value that sanitized to the same name would have had, at each position, a
   * character that was kept, so it is the same value. Values containing {@code _} or any replaced
   * character share their legacy directory with other values ({@code a:b} and {@code a_b}), so
   * their legacy data is never read, moved or deleted.
   */
  private static final Pattern LEGACY_OWNED = Pattern.compile("[a-zA-Z0-9.-]+");

  /** What a stored raw state file is: its identity, byte size, SHA-256 (hex) and write time. */
  public record StoredState(
      String projectKey, String branch, String name, long size, String sha256, Instant updatedAt) {}

  /**
   * A state upload that would take the project above its state quota (files or bytes); nothing of
   * it was kept.
   */
  public static final class StateQuotaException extends StateTooLargeException {
    private static final long serialVersionUID = 1L;

    public StateQuotaException(String message) {
      super(message);
    }
  }

  /** A state upload above {@link #getMaxStateSize()}; nothing of it was kept. */
  public static class StateTooLargeException extends IOException {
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
   * size limit, above the project's quota, or when the stream fails, the temporary file is removed
   * and the previous state stays.
   *
   * <p>Under the project's lock, the project's idle state is swept first (see {@link
   * #sweepIdleState}), then the quota is checked and the file moved into place, so two parallel
   * uploads cannot both pass at the boundary. A replacement counts with its new size minus the old
   * one and never fails on the file count.
   *
   * @throws IllegalArgumentException for an invalid name, or an empty, dot-only or over-long
   *     project key or branch
   * @throws StateTooLargeException when the content exceeds {@link #getMaxStateSize()}
   * @throws StateQuotaException when the project would exceed its file or byte quota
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
      Path projectDir = dir.getParent();
      synchronized (stateLock(projectDir)) {
        insideStateLock(projectDir);
        sweepIdleState(projectDir, target);
        StateUsage usage = measureState(projectDir);
        checkStateQuota(usage, target, size);
        Files.move(
            temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(target, FileTime.from(clock.instant()));
      }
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

  /**
   * Deletes the state {@code name} of the project's branch, and the branch and project directories
   * this empties, under the project's state lock. A link is never followed nor deleted.
   *
   * @return false when there is no such state file
   * @throws IllegalArgumentException for an invalid name, or an empty, dot-only or over-long
   *     project key or branch
   */
  public boolean deleteState(String projectKey, String branch, String name) throws IOException {
    Path file = statePath(projectKey, branch, name);
    Path projectDir = file.getParent().getParent();
    synchronized (stateLock(projectDir)) {
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      Files.delete(file);
      LOG.info(
          "Deleted mutation state: project={}, branch={}, name={}",
          projectDir.getFileName(),
          file.getParent().getFileName(),
          name);
      if (removeIfEmpty(file.getParent())) {
        removeIfEmpty(projectDir);
      }
      return true;
    }
  }

  private Object stateLock(Path projectDir) {
    return stateLocks.computeIfAbsent(projectDir, dir -> new Object());
  }

  /** Removes an empty directory; one that still holds something stays. True iff removed. */
  private static boolean removeIfEmpty(Path dir) throws IOException {
    try {
      Files.delete(dir);
      return true;
    } catch (DirectoryNotEmptyException stillUsed) {
      return false;
    }
  }

  /**
   * Records a download of a state file as use, so the idle sweep keeps it: its modification time
   * becomes now. The link itself, never its target, is touched.
   */
  public void markStateUsed(Path file) throws IOException {
    Files.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
        .setTimes(FileTime.from(clock.instant()), null, null);
  }

  /** Files and bytes one project's state holds, and the sizes by file. */
  private record StateUsage(int files, long bytes, Map<Path, Long> sizes) {}

  /**
   * Removes up to {@link #STATE_SWEEP_BUDGET} of the project's state files that went neither
   * uploaded nor downloaded for {@code chillcode.mutation.state.idleDays} days or longer (a file
   * exactly that old goes), and the branch directories this empties. Links are neither followed nor
   * removed, and neither is {@code inUse}, the file being replaced. A sweep error is logged and
   * ends the sweep; the upload goes on.
   */
  private void sweepIdleState(Path projectDir, Path inUse) {
    if (stateIdleDays == 0) {
      return;
    }
    long cutoff = clock.millis() - stateIdleDays * DAY_MILLIS;
    int budget = stateSweepBudget;
    try {
      for (Map.Entry<Path, BasicFileAttributes> state : stateFiles(projectDir).entrySet()) {
        if (budget == 0) {
          return;
        }
        if (!state.getKey().equals(inUse)
            && state.getValue().lastModifiedTime().toMillis() <= cutoff) {
          budget--;
          Files.delete(state.getKey());
          LOG.info("Removed idle mutation state {}", state.getKey());
          removeIfEmpty(state.getKey().getParent());
        }
      }
    } catch (IOException e) {
      LOG.warn("Sweep of idle mutation state in {} stopped: {}", projectDir, e.toString());
    }
  }

  /** Files and bytes of the project's state, see {@link #stateFiles}. */
  private static StateUsage measureState(Path projectDir) throws IOException {
    Map<Path, Long> sizes = new HashMap<>();
    long bytes = 0;
    for (Map.Entry<Path, BasicFileAttributes> state : stateFiles(projectDir).entrySet()) {
      sizes.put(state.getKey(), state.getValue().size());
      bytes += state.getValue().size();
    }
    return new StateUsage(sizes.size(), bytes, sizes);
  }

  /**
   * The project's state files ({@code <project>/<branch>/<name>}), found without following links:
   * regular files with a valid state name in real branch directories. Temporary files of uploads in
   * flight and links do not count.
   */
  private static Map<Path, BasicFileAttributes> stateFiles(Path projectDir) throws IOException {
    Map<Path, BasicFileAttributes> files = new TreeMap<>();
    if (!Files.isDirectory(projectDir, LinkOption.NOFOLLOW_LINKS)) {
      return files;
    }
    try (Stream<Path> branches = Files.list(projectDir)) {
      for (Path branchDir : branches.toList()) {
        if (!Files.isDirectory(branchDir, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        try (Stream<Path> entries = Files.list(branchDir)) {
          for (Path file : entries.toList()) {
            BasicFileAttributes attributes =
                Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isRegularFile() && isValidStateName(file.getFileName().toString())) {
              files.put(file, attributes);
            }
          }
        }
      }
    }
    return files;
  }

  private void checkStateQuota(StateUsage usage, Path target, long size)
      throws StateQuotaException {
    Long old = usage.sizes().get(target);
    if (old == null && usage.files() + 1 > maxStateFiles) {
      throw new StateQuotaException(
          "Mutation state of this project would exceed the limit of "
              + maxStateFiles
              + " files (chillcode.mutation.state.maxFilesPerProject)");
    }
    long after = usage.bytes() - (old == null ? 0 : old) + size;
    if (after > maxStateBytes) {
      throw new StateQuotaException(
          "Mutation state of this project would exceed the limit of "
              + maxStateBytes
              + " bytes (chillcode.mutation.state.maxBytesPerProject)");
    }
  }

  private Path statePath(String projectKey, String branch, String name) {
    if (!isValidStateName(name)) {
      throw new IllegalArgumentException(
          "Invalid state name: expected " + STATE_NAME.pattern() + " (1-64 characters)");
    }
    return storageRoot
        .resolve(STATE_ROOT)
        .resolve(segment(projectKey, "project key"))
        .resolve(segment(branch, "branch"))
        .resolve(name);
  }

  /**
   * One injectively encoded directory name; empty, dot-only and over-long values are refused with
   * an {@link IllegalArgumentException}, which the web service answers with 400.
   */
  private static String segment(String value, String what) {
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

  /**
   * A tool name: one path segment that cannot be {@code .}, {@code ..}, hidden or mistaken for an
   * option, at most 64 characters. Explicit names (the {@code tool} parameter) must match it;
   * derived names are normalized into it.
   */
  private static final Pattern TOOL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  /** The tool name of a report that names no usable tool. */
  static final String UNKNOWN_TOOL = "unknown";

  /** The tool name of every PIT report (see {@code MutationReportParser}). */
  private static final String PITEST = "pitest";

  /** Per-tool reports of a branch: {@code <root>/<project>/<branch>/tools/<tool>.json.gz}. */
  static final String TOOLS_DIR = "tools";

  private static final String REPORT_SUFFIX = ".json.gz";

  /**
   * How far a tool's report may lag behind the branch's newest tool report before it is ignored (14
   * days unless {@code chillcode.mutation.toolRetentionDays}): a tool that stopped uploading stops
   * counting instead of freezing its old numbers into the aggregate.
   */
  static final int DEFAULT_TOOL_RETENTION_DAYS = 14;

  private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;

  /**
   * Most tool reports one branch may hold (8 unless {@code chillcode.mutation.maxToolsPerBranch});
   * the legacy report and stale tool reports occupy a slot too. Every write token can choose a tool
   * name, so without a cap one branch could collect unbounded reports that every read loads.
   */
  static final int DEFAULT_MAX_TOOLS_PER_BRANCH = 8;

  /** The setting of the tool cap, read by the web service and the measure computer alike. */
  public static final String KEY_MAX_TOOLS_PER_BRANCH = "chillcode.mutation.maxToolsPerBranch";

  /**
   * The tool cap a setting's text means: a whole number of at least 1, otherwise (logged) the
   * default; absent or blank is the default. 0 would make every upload 413 and every read empty.
   */
  public static int maxToolsPerBranchOf(String value) {
    if (value == null || value.isBlank()) {
      return DEFAULT_MAX_TOOLS_PER_BRANCH;
    }
    try {
      return atLeast(
          Integer.parseInt(value.trim()),
          1,
          DEFAULT_MAX_TOOLS_PER_BRANCH,
          KEY_MAX_TOOLS_PER_BRANCH);
    } catch (NumberFormatException e) {
      LOG.warn(
          "{}={} is no whole number, using the default {}",
          KEY_MAX_TOOLS_PER_BRANCH,
          value,
          DEFAULT_MAX_TOOLS_PER_BRANCH);
      return DEFAULT_MAX_TOOLS_PER_BRANCH;
    }
  }

  /** How many locks the branch directories share, see {@link #lockOf}. */
  static final int BRANCH_LOCK_STRIPES = 64;

  private final Object[] branchLocks =
      Stream.generate(Object::new).limit(BRANCH_LOCK_STRIPES).toArray();

  /**
   * The locks of the project report directories, striped like the branch locks. A store or delete
   * takes its project lock before any branch lock, never the other way round, and the two kinds are
   * separate arrays, so they cannot deadlock.
   */
  private final Object[] projectLocks =
      Stream.generate(Object::new).limit(BRANCH_LOCK_STRIPES).toArray();

  /** One tool's stored report of a branch and when the server stored it. */
  public record ToolReport(String tool, NormalizedMutationReport report, Instant updatedAt) {}

  public static boolean isValidTool(String tool) {
    return tool != null && TOOL.matcher(tool).matches();
  }

  /**
   * The tool name a report is stored under when the upload names none: its tool and the sorted
   * languages of its files ({@code pitest-java}, {@code stryker-typescript}, {@code stryker-python}
   * for a mutmut report converted to Stryker JSON), lower case, with characters outside the name
   * alphabet turned into {@code _}. So two tools of one repository, or one tool over two languages,
   * get their own report without any client change. Without a usable tool name it is {@code
   * unknown}; a language list that would make the name too long is left out. A PIT report without
   * files (a run with no mutation) takes the report's language, {@code pitest-java}, like PIT's
   * other runs.
   */
  public static String toolKeyOf(NormalizedMutationReport report) {
    String tool = normalized(report.getTool());
    if (!isValidTool(tool)) {
      return UNKNOWN_TOOL;
    }
    Set<String> languages = new TreeSet<>();
    for (NormalizedMutationReport.MutationFile file :
        Objects.requireNonNullElse(
            report.getFiles(), List.<NormalizedMutationReport.MutationFile>of())) {
      addLanguage(languages, file.getLanguage());
    }
    if (languages.isEmpty() && PITEST.equals(tool)) {
      // A PIT run without mutations has no file. Every file of a PIT report has the report's
      // language (Java), so the empty run keeps the name of the runs before it and replaces
      // their report instead of leaving it beside an empty "pitest" to be aggregated stale.
      addLanguage(languages, report.getLanguage());
    }
    String key = languages.isEmpty() ? tool : tool + "-" + String.join(".", languages);
    return isValidTool(key) ? key : tool;
  }

  private static void addLanguage(Set<String> languages, String name) {
    String language = normalized(name);
    if (!language.isEmpty() && !UNKNOWN_TOOL.equals(language)) {
      languages.add(language);
    }
  }

  private static String normalized(String name) {
    return name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
  }

  /** Stores {@code report} under its derived tool name, see {@link #toolKeyOf}. */
  public Path storeReport(NormalizedMutationReport report) throws IOException {
    return storeReport(report, null);
  }

  /**
   * Stores {@code report} as the report of {@code tool} (blank: the derived name) for its project
   * branch, replacing only that tool's report, atomically. The branch's other tools stay. A legacy
   * single report (plugin 1.1.0 and older) of the same tool is removed, and so is a report stored
   * without explicit name under this report's derived name, so a client that starts naming its tool
   * does not count twice.
   *
   * <p>Under the project's lock, the project's expired pull request reports are removed first (see
   * {@link #sweepPrReports}), then the branch cap is checked: a branch that holds no report yet is
   * refused when {@code chillcode.mutation.maxBranchesPerProject} other branches hold one.
   *
   * @throws IllegalArgumentException for an explicit tool name outside {@link #isValidTool}
   * @throws BranchLimitException when the report would open a branch beyond the project's cap
   */
  public Path storeReport(NormalizedMutationReport report, String tool) throws IOException {
    String derived = toolKeyOf(report);
    String key = resolveTool(tool, derived);
    ensureStorageDirectory();
    Path branchDir = branchDir(report.getProject(), report.getBranch());
    Path projectDir = branchDir.getParent();
    synchronized (projectLockOf(projectDir)) {
      sweepPrReports(projectDir, branchDir, prSweepBudget);
      checkBranchLimit(projectDir, branchDir);
      synchronized (lockOf(branchDir)) {
        beforeToolLimitCheck(branchDir);
        checkToolLimit(branchDir, key, derived);
        return writeToolReport(report, branchDir, key, derived);
      }
    }
  }

  private Object projectLockOf(Path projectDir) {
    return projectLocks[Math.floorMod(projectDir.hashCode(), projectLocks.length)];
  }

  /**
   * Refuses a report that would give the project more than its cap of branches with reports. A full
   * project first removes as many further expired pull request branches as it needs for this one.
   */
  private void checkBranchLimit(Path projectDir, Path branchDir) throws IOException {
    if (!reportFiles(branchDir).isEmpty()) {
      return;
    }
    int held = 0;
    for (Path other : branchDirs(projectDir)) {
      if (holdsReports(other)) {
        held++;
      }
    }
    if (held >= maxBranchesPerProject) {
      held -= sweepPrReports(projectDir, branchDir, held - maxBranchesPerProject + 1);
    }
    if (held >= maxBranchesPerProject) {
      throw new BranchLimitException(
          "the project already holds reports for the limit of "
              + maxBranchesPerProject
              + " branches (chillcode.mutation.maxBranchesPerProject); upload to an existing branch"
              + " or delete one first");
    }
  }

  /** A branch that cannot be read counts as held, so it neither frees a slot nor blocks all. */
  private static boolean holdsReports(Path branchDir) {
    try {
      return !reportFiles(branchDir).isEmpty();
    } catch (IOException e) {
      LOG.warn("Counting unreadable report branch {} against the cap: {}", branchDir, e.toString());
      return true;
    }
  }

  /**
   * Removes the reports of up to {@code budget} of the project's pull request branches ({@code
   * pull-<n>} or {@code PR-<n>}, in any case) whose newest report is older than {@code
   * chillcode.mutation.retention.prDays} days ({@code 0} disables the removal), and returns how
   * many it removed. Only this project's directory below {@link #REPORT_ROOT} is entered: other
   * projects, legacy directories and state files are never touched, links are not followed, and
   * neither is {@code inUse}, the branch being uploaded. A branch that cannot be checked or removed
   * is logged and left; the upload goes on. The project directory stays, so a legacy move into it
   * that runs at the same time keeps its target.
   */
  private int sweepPrReports(Path projectDir, Path inUse, int budget) {
    if (prRetentionDays == 0) {
      return 0;
    }
    long cutoff = clock.millis() - prRetentionDays * DAY_MILLIS;
    int removed = 0;
    List<Path> branches;
    try {
      branches = branchDirs(projectDir);
    } catch (IOException e) {
      LOG.warn("Cannot sweep pull request reports of {}: {}", projectDir, e.toString());
      return 0;
    }
    for (Path branchDir : branches) {
      if (removed == budget) {
        break;
      }
      if (branchDir.equals(inUse)
          || !PR_BRANCH.matcher(branchDir.getFileName().toString()).matches()) {
        continue;
      }
      synchronized (lockOf(branchDir)) {
        try {
          if (expired(reportFiles(branchDir), cutoff)) {
            deleteReportFiles(branchDir);
            removeEmptyDirectories(List.of(branchDir.resolve(TOOLS_DIR), branchDir));
            removed++;
            LOG.info("Removed expired pull request mutation reports {}", branchDir);
          }
        } catch (IOException e) {
          LOG.warn("Keeping pull request reports {}: {}", branchDir, e.toString());
        }
      }
    }
    return removed;
  }

  /** True iff there is a report and every one is older than {@code cutoff}. */
  private static boolean expired(List<Path> reports, long cutoff) throws IOException {
    for (Path report : reports) {
      if (modified(report).toEpochMilli() >= cutoff) {
        return false;
      }
    }
    return !reports.isEmpty();
  }

  /** The real directories of a project report directory; links are left out. */
  private static List<Path> branchDirs(Path projectDir) throws IOException {
    if (!Files.isDirectory(projectDir, LinkOption.NOFOLLOW_LINKS)) {
      return List.of();
    }
    try (Stream<Path> entries = Files.list(projectDir)) {
      return entries
          .filter(entry -> Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))
          .sorted()
          .toList();
    }
  }

  /** The report files of a branch directory: its tool reports and a legacy single report. */
  static List<Path> reportFiles(Path branchDir) throws IOException {
    List<Path> files = new ArrayList<>(toolFiles(branchDir.resolve(TOOLS_DIR)));
    Path legacy = branchDir.resolve(FILE_NAME);
    if (Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS)) {
      files.add(legacy);
    }
    return files;
  }

  /** A store that would open a branch beyond the project's branch cap; nothing was stored. */
  public static final class BranchLimitException extends IOException {
    private static final long serialVersionUID = 1L;

    public BranchLimitException(String message) {
      super(message);
    }
  }

  /**
   * Refuses a store that would leave the branch with more than {@code maxToolsPerBranch} reports.
   * Slots after the store: the existing tool reports (stale ones too) plus {@code key}, minus the
   * report this store replaces under the derived name, plus a legacy report of another kind.
   * Replacing a report never needs a new slot.
   */
  private void checkToolLimit(Path branchDir, String key, String derived) throws IOException {
    Set<String> slots = new TreeSet<>();
    for (Path file : toolFiles(branchDir.resolve(TOOLS_DIR))) {
      String name = file.getFileName().toString();
      slots.add(name.substring(0, name.length() - REPORT_SUFFIX.length()));
    }
    if (slots.contains(key)) {
      return;
    }
    slots.remove(derived);
    slots.add(key);
    Path legacy = branchDir.resolve(FILE_NAME);
    if (Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS)) {
      NormalizedMutationReport report = readReport(legacy);
      String legacyKey = report == null ? null : toolKeyOf(report);
      if (!key.equals(legacyKey) && !derived.equals(legacyKey)) {
        slots.add("@legacy"); // outside the tool-name alphabet, so never a tool's slot
      }
    }
    if (slots.size() > maxToolsPerBranch) {
      throw new ToolLimitException(
          "the branch already holds the limit of "
              + maxToolsPerBranch
              + " tool reports; replace an existing tool or delete one first");
    }
  }

  private Path writeToolReport(
      NormalizedMutationReport report, Path branchDir, String key, String derived)
      throws IOException {
    Path toolsDir = branchDir.resolve(TOOLS_DIR);
    Files.createDirectories(toolsDir);
    // A leading dot is outside TOOL, so a temporary file is never read as a report.
    Path tempFile = Files.createTempFile(toolsDir, ".upload-", ".tmp");
    Path targetFile = toolsDir.resolve(key + REPORT_SUFFIX);
    try {
      writeCompressed(tempFile, report);
      Files.move(
          tempFile,
          targetFile,
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(tempFile);
    }
    if (!key.equals(derived)) {
      Files.deleteIfExists(toolsDir.resolve(derived + REPORT_SUFFIX));
      deleteLegacyOf(branchDir, derived);
    }
    deleteLegacyOf(branchDir, key);

    LOG.info(
        "Stored mutation report: project={}, branch={}, tool={}, size={} bytes",
        branchDir.getParent().getFileName(),
        branchDir.getFileName(),
        key,
        Files.size(targetFile));
    return targetFile;
  }

  private void writeCompressed(Path file, NormalizedMutationReport report) throws IOException {
    try (GZIPOutputStream gos =
        new GZIPOutputStream(Files.newOutputStream(file, StandardOpenOption.TRUNCATE_EXISTING))) {
      mapper.writeValue(gos, report);
    }
  }

  /** A store under a new tool name beyond the branch's tool limit; nothing was stored. */
  public static final class ToolLimitException extends IOException {
    private static final long serialVersionUID = 1L;

    public ToolLimitException(String message) {
      super(message);
    }
  }

  /** Test seam: runs under the project's state lock, before the sweep and the quota check. */
  void insideStateLock(Path projectDir) {
    // nothing in production
  }

  /** Test seam: runs under the branch lock, right before the tool count is checked. */
  void beforeToolLimitCheck(Path branchDir) {
    // nothing in production
  }

  /**
   * The tool name {@code report} is stored under: {@code tool} in lower case, or the derived name
   * when {@code tool} is null or empty.
   *
   * @throws IllegalArgumentException for a tool name outside {@link #isValidTool}
   */
  public static String resolveTool(String tool, NormalizedMutationReport report) {
    return resolveTool(tool, toolKeyOf(report));
  }

  private static String resolveTool(String tool, String derived) {
    if (tool == null || tool.isEmpty()) {
      return derived;
    }
    if (!isValidTool(tool)) {
      throw invalidTool();
    }
    return tool.toLowerCase(Locale.ROOT);
  }

  private static IllegalArgumentException invalidTool() {
    return new IllegalArgumentException(
        "Invalid tool name: expected " + TOOL.pattern() + " (1-64 characters)");
  }

  /**
   * Whether the legacy directory named like {@code value} can only be its own, see {@link
   * #LEGACY_OWNED}.
   */
  static boolean ownsLegacyDirectory(String value) {
    return LEGACY_OWNED.matcher(value).matches();
  }

  /**
   * The lock of a branch directory: the tool count check and the write, and a legacy move, happen
   * under it. A directory always maps to the same one of {@link #BRANCH_LOCK_STRIPES} locks, so the
   * locks stay bounded however many branch names clients choose; two directories that share a lock
   * only wait for each other. No code path holds two branch locks at once, so they cannot deadlock.
   */
  Object lockOf(Path branchDir) {
    return branchLocks[Math.floorMod(branchDir.hashCode(), branchLocks.length)];
  }

  /**
   * The report directory of a project branch below {@link #REPORT_ROOT}. Every read and write goes
   * through it, so a legacy directory that provably belongs to the key is moved here on its first
   * access, see {@link #migrateLegacy}.
   *
   * @throws IllegalArgumentException for an empty, dot-only or over-long project key or branch
   */
  private Path branchDir(String projectKey, String branch) throws IOException {
    Path dir =
        storageRoot
            .resolve(REPORT_ROOT)
            .resolve(segment(projectKey, "project key"))
            .resolve(segment(branch, "branch"));
    if (ownsLegacyDirectory(projectKey) && ownsLegacyDirectory(branch)) {
      migrateLegacy(storageRoot.resolve(projectKey).resolve(branch), dir);
    }
    return dir;
  }

  /**
   * Moves the legacy branch directory of a key that owns it (see {@link #LEGACY_OWNED}) to {@code
   * dir}, once: one atomic rename under the branch lock, so a crash leaves either the old or the
   * new directory and the next access finishes the job. Neither a symbolic link nor a directory
   * below one is moved. When {@code dir} exists already it wins and the legacy directory stays
   * untouched.
   */
  private void migrateLegacy(Path legacy, Path dir) throws IOException {
    synchronized (lockOf(dir)) {
      if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)
          || !Files.isDirectory(legacy.getParent(), LinkOption.NOFOLLOW_LINKS)
          || !Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) {
        return;
      }
      Files.createDirectories(dir.getParent());
      beforeLegacyMove(legacy, dir);
      try {
        Files.move(legacy, dir, StandardCopyOption.ATOMIC_MOVE);
      } catch (NoSuchFileException movedMeanwhile) {
        return; // the Compute Engine, another process, moved it first
      }
      LOG.info("Moved legacy mutation reports {} to {}", legacy, dir);
      try {
        Files.deleteIfExists(legacy.getParent());
      } catch (DirectoryNotEmptyException otherBranches) {
        // the project's other legacy branches move on their own first access
      }
    }
  }

  /** Test seam: runs under the branch lock, right before a legacy directory is moved. */
  void beforeLegacyMove(Path legacy, Path dir) {
    // nothing in production
  }

  /**
   * The aggregate of the branch's current tool reports (see {@link #loadToolReports}), or {@code
   * null} when there is none.
   */
  public NormalizedMutationReport loadReport(String projectKey, String branch) throws IOException {
    return loadReport(projectKey, branch, maxToolsPerBranch);
  }

  /**
   * The aggregate of the branch's current tool reports, reading at most the newest {@code
   * maxTools}, or {@code null} when there is none. For the measure computer, which reads the cap
   * from the analysis settings.
   */
  public NormalizedMutationReport loadReport(String projectKey, String branch, int maxTools)
      throws IOException {
    List<ToolReport> reports = loadToolReports(projectKey, branch, maxTools);
    if (reports.isEmpty()) {
      return null;
    }
    return MutationReportAggregator.aggregate(reports.stream().map(ToolReport::report).toList());
  }

  /**
   * The branch's tool reports, sorted by tool name: every per-tool report, plus a legacy single
   * report as the tool it names until that tool stores its own. A report stored more than the tool
   * retention window before the branch's newest one is left out (and kept on disk); an unreadable
   * one is skipped with a warning.
   */
  public List<ToolReport> loadToolReports(String projectKey, String branch) throws IOException {
    return loadToolReports(projectKey, branch, maxToolsPerBranch);
  }

  private List<ToolReport> loadToolReports(String projectKey, String branch, int maxTools)
      throws IOException {
    Path branchDir = branchDir(projectKey, branch);
    Path legacy = branchDir.resolve(FILE_NAME);
    // Only the newest maxToolsPerBranch files are ever deserialized.
    List<Path> candidates = new ArrayList<>(toolFiles(branchDir.resolve(TOOLS_DIR)));
    if (Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS)) {
      candidates.add(legacy);
    }
    Map<Path, Instant> modified = new HashMap<>();
    for (Path file : candidates) {
      modified.put(file, modified(file));
    }
    candidates.sort(Comparator.comparing(modified::get, Comparator.reverseOrder()));
    Map<String, ToolReport> reports = new TreeMap<>();
    ToolReport legacyReport = null;
    for (Path file : candidates.subList(0, Math.min(candidates.size(), maxTools))) {
      NormalizedMutationReport report = readReport(file);
      if (report == null) {
        continue;
      }
      if (file.equals(legacy)) {
        legacyReport = new ToolReport(toolKeyOf(report), report, modified.get(file));
      } else {
        String name = file.getFileName().toString();
        String tool = name.substring(0, name.length() - REPORT_SUFFIX.length());
        reports.put(tool, new ToolReport(tool, report, modified.get(file)));
      }
    }
    if (legacyReport != null) {
      reports.putIfAbsent(legacyReport.tool(), legacyReport);
    }
    Instant newest =
        reports.values().stream().map(ToolReport::updatedAt).max(Instant::compareTo).orElse(null);
    if (newest == null) {
      return List.of();
    }
    Instant oldestKept = newest.minusMillis(toolRetentionDays * DAY_MILLIS);
    return reports.values().stream().filter(r -> !r.updatedAt().isBefore(oldestKept)).toList();
  }

  private static Instant modified(Path file) throws IOException {
    return Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
  }

  /** The stored report, or {@code null} with a warning when it cannot be read. */
  private NormalizedMutationReport readReport(Path file) {
    try (GZIPInputStream gis = new GZIPInputStream(Files.newInputStream(file))) {
      return mapper.readValue(gis, NormalizedMutationReport.class);
    } catch (IOException e) {
      LOG.warn("Skipping unreadable mutation report {}: {}", file, e.getMessage());
      return null;
    }
  }

  /** The regular {@code <tool>.json.gz} files of a tools directory; none when it is absent. */
  private static List<Path> toolFiles(Path toolsDir) throws IOException {
    if (!Files.isDirectory(toolsDir, LinkOption.NOFOLLOW_LINKS)) {
      return List.of();
    }
    try (Stream<Path> entries = Files.list(toolsDir)) {
      return entries.filter(MutationReportStorageService::isToolFile).sorted().toList();
    }
  }

  private static boolean isToolFile(Path file) {
    String name = file.getFileName().toString();
    return name.endsWith(REPORT_SUFFIX)
        && isValidTool(name.substring(0, name.length() - REPORT_SUFFIX.length()))
        && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
  }

  /** Removes the legacy single report when it belongs to {@code tool}. */
  private void deleteLegacyOf(Path branchDir, String tool) throws IOException {
    Path legacy = branchDir.resolve(FILE_NAME);
    if (Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS)) {
      NormalizedMutationReport report = readReport(legacy);
      if (report != null && tool.equals(toolKeyOf(report))) {
        Files.delete(legacy);
      }
    }
  }

  /** The report directories still in the legacy layout, see {@link LegacyInventory}. */
  public LegacyInventory.Result legacyInventory() throws IOException {
    return LegacyInventory.of(storageRoot);
  }

  /** Deletes every tool report of the branch, the legacy one included. */
  public void deleteReport(String projectKey, String branch) throws IOException {
    Path branchDir = branchDir(projectKey, branch);
    synchronized (projectLockOf(branchDir.getParent())) {
      synchronized (lockOf(branchDir)) {
        deleteBranch(branchDir);
      }
    }
  }

  private static void deleteBranch(Path branchDir) throws IOException {
    deleteReportFiles(branchDir);
    removeEmptyDirectories(branchDir);
  }

  private static void deleteReportFiles(Path branchDir) throws IOException {
    Files.deleteIfExists(branchDir.resolve(FILE_NAME));
    for (Path file : toolFiles(branchDir.resolve(TOOLS_DIR))) {
      Files.deleteIfExists(file);
    }
  }

  /** Deletes one tool's report of the branch (and a legacy report of that tool). */
  public void deleteReport(String projectKey, String branch, String tool) throws IOException {
    if (!isValidTool(tool)) {
      throw invalidTool();
    }
    String key = tool.toLowerCase(Locale.ROOT);
    Path branchDir = branchDir(projectKey, branch);
    synchronized (projectLockOf(branchDir.getParent())) {
      synchronized (lockOf(branchDir)) {
        Files.deleteIfExists(branchDir.resolve(TOOLS_DIR).resolve(key + REPORT_SUFFIX));
        deleteLegacyOf(branchDir, key);
        removeEmptyDirectories(branchDir);
      }
    }
  }

  private static void removeEmptyDirectories(Path branchDir) {
    removeEmptyDirectories(List.of(branchDir.resolve(TOOLS_DIR), branchDir, branchDir.getParent()));
  }

  /** Removes the directories in order, up to the first one that still holds something. */
  private static void removeEmptyDirectories(List<Path> dirs) {
    for (Path dir : dirs) {
      try {
        Files.deleteIfExists(dir);
      } catch (IOException notEmpty) {
        return; // a directory that still holds something stays, and so do its parents
      }
    }
  }
}
