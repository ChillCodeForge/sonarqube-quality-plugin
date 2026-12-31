package ch.chillcode.sonar.quality.mutation.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.sonar.api.utils.log.Logger;
import org.sonar.api.utils.log.Loggers;

/**
 * A read-only list of the report directories that are still in the layout of plugin 1.2.0 and
 * older, {@code <root>/<sanitized project>/<sanitized branch>}. Directory names are reported as
 * they are on disk: the legacy sanitizer was not reversible, so no project key or branch is guessed
 * from them. Nothing is moved, changed or removed, and no link is followed.
 */
public final class LegacyInventory {

  private static final Logger LOG = Loggers.get(LegacyInventory.class);

  /** Most directories one inventory lists. */
  static final int MAX_ENTRIES = 1000;

  /** What the layout alone proves about a directory. */
  public enum Status {
    /** A name holds a replaced character, so no project key or branch owns the directory. */
    NO_OWNER,
    /** Owned by the key and branch of the same names; the next access to them moves it. */
    MOVES_ON_ACCESS,
    /** Owned, but the current layout already has this branch: the plugin never reads it again. */
    SHADOWED,
    /** A project directory without a branch directory; the plugin never reads it. */
    EMPTY,
    /** A symbolic link; it is not followed. */
    LINK,
    /** The directory could not be read. */
    UNREADABLE
  }

  /**
   * One legacy directory; {@code branch} is {@code null} for a project directory listed on its own
   * (no branch directory, a link, or unreadable).
   */
  public record Entry(
      String project,
      String branch,
      Status status,
      int reportFiles,
      long reportBytes,
      Instant newestReportAt,
      int otherEntries) {

    private static Entry of(String project, String branch, Status status) {
      return new Entry(project, branch, status, 0, 0, null, 0);
    }
  }

  public record Result(List<Entry> directories, boolean truncated) {}

  private final Path root;
  private final List<Entry> entries = new ArrayList<>();
  private boolean truncated;

  private LegacyInventory(Path root) {
    this.root = root;
  }

  static Result of(Path root) throws IOException {
    LegacyInventory inventory = new LegacyInventory(root);
    if (Files.isDirectory(root)) {
      for (Path project : children(root)) {
        if (inventory.truncated) {
          break;
        }
        // "@" starts every root of the current layout and never a legacy project directory.
        if (!name(project).startsWith("@")) {
          inventory.addProject(project);
        }
      }
    }
    LOG.info(
        "Legacy report inventory: {} directories listed, truncated={}",
        inventory.entries.size(),
        inventory.truncated);
    return new Result(List.copyOf(inventory.entries), inventory.truncated);
  }

  private void addProject(Path project) {
    if (Files.isSymbolicLink(project)) {
      add(Entry.of(name(project), null, Status.LINK));
      return;
    }
    if (!Files.isDirectory(project, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try {
      List<Path> children = children(project);
      List<Path> branches =
          children.stream()
              .filter(
                  child ->
                      Files.isSymbolicLink(child)
                          || Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS))
              .toList();
      if (branches.isEmpty()) {
        add(new Entry(name(project), null, Status.EMPTY, 0, 0, null, children.size()));
      }
      branches.forEach(branch -> addBranch(name(project), branch));
    } catch (IOException e) {
      LOG.warn("Cannot read legacy directory {}: {}", project, e.toString());
      add(Entry.of(name(project), null, Status.UNREADABLE));
    }
  }

  private void addBranch(String project, Path branchDir) {
    String branch = name(branchDir);
    if (Files.isSymbolicLink(branchDir)) {
      add(Entry.of(project, branch, Status.LINK));
      return;
    }
    try {
      List<Path> reports = MutationReportStorageService.reportFiles(branchDir);
      long bytes = 0;
      Instant newest = null;
      for (Path report : reports) {
        BasicFileAttributes attributes =
            Files.readAttributes(report, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        bytes += attributes.size();
        Instant modified = attributes.lastModifiedTime().toInstant();
        if (newest == null || modified.isAfter(newest)) {
          newest = modified;
        }
      }
      add(
          new Entry(
              project,
              branch,
              statusOf(project, branch),
              reports.size(),
              bytes,
              newest,
              countOthers(branchDir, reports)));
    } catch (IOException e) {
      LOG.warn("Cannot read legacy directory {}: {}", branchDir, e.toString());
      add(Entry.of(project, branch, Status.UNREADABLE));
    }
  }

  /** Direct entries of the branch and of its tools directory that are no report. */
  private static int countOthers(Path branchDir, List<Path> reports) throws IOException {
    Path toolsDir = branchDir.resolve(MutationReportStorageService.TOOLS_DIR);
    List<Path> others = new ArrayList<>(children(branchDir));
    if (Files.isDirectory(toolsDir, LinkOption.NOFOLLOW_LINKS)) {
      others.remove(toolsDir);
      others.addAll(children(toolsDir));
    }
    others.removeAll(reports);
    return others.size();
  }

  private Status statusOf(String project, String branch) {
    if (!MutationReportStorageService.ownsLegacyDirectory(project)
        || !MutationReportStorageService.ownsLegacyDirectory(branch)) {
      return Status.NO_OWNER;
    }
    // An owned name is its own encoding in the current layout.
    if (Files.exists(
        root.resolve(MutationReportStorageService.REPORT_ROOT).resolve(project).resolve(branch),
        LinkOption.NOFOLLOW_LINKS)) {
      return Status.SHADOWED;
    }
    return Status.MOVES_ON_ACCESS;
  }

  private void add(Entry entry) {
    if (entries.size() < MAX_ENTRIES) {
      entries.add(entry);
    } else {
      truncated = true;
    }
  }

  private static List<Path> children(Path dir) throws IOException {
    try (Stream<Path> stream = Files.list(dir)) {
      return stream.sorted().toList();
    }
  }

  private static String name(Path path) {
    return path.getFileName().toString();
  }
}
