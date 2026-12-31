package ch.chillcode.sonar.quality.mutation.api;

import ch.chillcode.sonar.quality.auth.ProjectScanPermission;
import ch.chillcode.sonar.quality.auth.SystemAdminPermission;
import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportAggregator;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportGuard;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportRejectedException;
import ch.chillcode.sonar.quality.mutation.storage.LegacyInventory;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.Response;
import org.sonar.api.server.ws.WebService;
import org.sonar.api.utils.text.JsonWriter;

public class MutationWebService implements WebService {

  // API parameter names and the response property keys this service emits,
  // constants keep the web-service description and the JSON responses in sync.
  static final String PARAM_PROJECT_KEY = "projectKey";
  static final String PARAM_BRANCH = "branch";
  static final String PARAM_CLOSED_AT = "closedAt";
  private static final Instant EARLIEST_CLOSING = Instant.parse("2000-01-01T00:00:00Z");
  static final String PARAM_REPORT = "report";
  static final String PARAM_NAME = "name";
  static final String PARAM_STATE = "state";
  static final String PARAM_TOOL = "tool";
  static final String HEADER_SHA256 = "X-Content-SHA256";
  static final String NOT_FOUND = "Not Found";
  static final String BAD_REQUEST = "Bad Request: ";
  static final String DESC_STATE_NAME =
      "Tool-native state file name, e.g. stryker-incremental.json or pit-history.bin"
          + " (pattern [A-Za-z0-9][A-Za-z0-9._-]{0,63})";
  static final String DESC_PROJECT_KEY = "SonarQube project key";
  static final String DESC_BRANCH = "Branch name (default: main)";
  static final String PROP_STATUS = "status";
  static final String PROP_PROJECT_KEY = "projectKey";
  static final String PROP_BRANCH = "branch";
  static final String PROP_HAS_REPORT = "hasReport";
  static final String PROP_MUTATION_SCORE = "mutationScore";
  static final String PROP_TOTAL_MUTANTS = "totalMutants";
  static final String PROP_TOOL = "tool";
  static final String DESC_TOOL =
      "Tool name the report is kept under (pattern [A-Za-z0-9][A-Za-z0-9._-]{0,63}); default:"
          + " the report's tool and file languages, e.g. pitest-java or stryker-typescript";

  private final MutationReportParser parser;
  private final MutationReportStorageService storage;

  public MutationWebService(MutationReportParser parser, MutationReportStorageService storage) {
    this.parser = parser;
    this.storage = storage;
  }

  @Override
  public void define(Context context) {
    NewController controller =
        context
            .createController("api/chillcode_mutation")
            .setDescription("ChillCode Mutation Testing API")
            .setSince("1.0");

    // Upload mutation report
    NewAction uploadAction =
        controller
            .createAction("upload")
            .setDescription("Upload normalized mutation report (JSON gzipped)")
            .setSince("1.0")
            .setPost(true)
            .setHandler(this::handleUpload);

    uploadAction.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription(DESC_PROJECT_KEY);

    uploadAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);

    uploadAction
        .createParam(PARAM_REPORT)
        .setRequired(true)
        .setDescription("Mutation report JSON (gzipped)");

    uploadAction
        .createParam(PARAM_TOOL)
        .setRequired(false)
        .setSince("1.2")
        .setDescription(
            DESC_TOOL + ". Replaces only this tool's report; the branch's other tools stay.");

    // Download current report
    NewAction downloadAction =
        controller
            .createAction("download")
            .setDescription("Download current mutation report for project")
            .setSince("1.0")
            .setResponseExample(example("download.json"))
            .setHandler(this::handleDownload);

    downloadAction
        .createParam(PARAM_PROJECT_KEY)
        .setRequired(true)
        .setDescription(DESC_PROJECT_KEY);

    downloadAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);

    // Summary (lightweight)
    NewAction summaryAction =
        controller
            .createAction("summary")
            .setDescription("Get mutation summary (score, counts)")
            .setSince("1.0")
            .setResponseExample(example("summary.json"))
            .setHandler(this::handleSummary);

    summaryAction.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription(DESC_PROJECT_KEY);

    summaryAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);

    // Status check
    NewAction statusAction =
        controller
            .createAction(PROP_STATUS)
            .setDescription("Quick status check - has report? score?")
            .setSince("1.0")
            .setResponseExample(example("status.json"))
            .setHandler(this::handleStatus);

    statusAction.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription(DESC_PROJECT_KEY);

    statusAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);

    // Delete report (cleanup)
    NewAction deleteAction =
        controller
            .createAction("delete")
            .setDescription(
                "Delete the mutation reports of a project branch: every tool's, or only the"
                    + " given tool's")
            .setSince("1.0")
            .setPost(true)
            .setHandler(this::handleDelete);

    deleteAction.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription(DESC_PROJECT_KEY);

    deleteAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);

    deleteAction
        .createParam(PARAM_TOOL)
        .setRequired(false)
        .setSince("1.2")
        .setDescription("Only this tool's report (default: every tool's)");

    // Cleanup the CI triggers: only it knows whether a pull request is closed
    NewAction closedAction =
        controller
            .createAction("delete_closed_pull_request")
            .setDescription(
                "Delete the mutation reports of a closed pull request, once it was closed and"
                    + " last uploaded longer ago than chillcode.mutation.retention.prDays")
            .setSince("1.4")
            .setPost(true)
            .setHandler(this::handleDeleteClosedPullRequest);

    closedAction.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription(DESC_PROJECT_KEY);

    closedAction
        .createParam(PARAM_BRANCH)
        .setRequired(true)
        .setDescription("Pull request branch, pull-<n> or PR-<n>");

    closedAction
        .createParam(PARAM_CLOSED_AT)
        .setRequired(true)
        .setDescription("When the pull request was closed, such as 2026-12-01T10:00:00Z");

    // SVG badge (shields.io style) - SonarQube's own project badge
    // endpoint only accepts a fixed whitelist of core metrics and
    // rejects custom ones like mutation_score with HTTP 400 ("Value
    // of parameter 'metric' ... must be one of: [coverage, ...]"),
    // so a live badge for mutation data needs its own endpoint.
    NewAction badgeAction =
        controller
            .createAction("badge")
            .setDescription("Mutation score badge (SVG, shields.io style)")
            .setSince("1.0")
            .setResponseExample(example("badge.svg"))
            .setHandler(this::handleBadge);

    badgeAction.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription(DESC_PROJECT_KEY);

    badgeAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);

    // Raw mutation-tool state (incremental files) per project and branch
    NewAction stateUploadAction =
        controller
            .createAction("state_upload")
            .setDescription(
                "Store a raw mutation-tool state file (opaque bytes, stored as-is) for a project"
                    + " branch, replacing only the file of the same name. Requires 'Execute"
                    + " Analysis' on the project.")
            .setSince("1.1")
            .setPost(true)
            .setHandler(this::handleStateUpload);
    stateUploadAction
        .createParam(PARAM_PROJECT_KEY)
        .setRequired(true)
        .setDescription(DESC_PROJECT_KEY);
    stateUploadAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);
    stateUploadAction.createParam(PARAM_NAME).setRequired(true).setDescription(DESC_STATE_NAME);
    stateUploadAction
        .createParam(PARAM_STATE)
        .setRequired(true)
        .setDescription("The state file as multipart data");

    NewAction stateDownloadAction =
        controller
            .createAction("state_download")
            .setDescription(
                "Return a stored raw mutation-tool state file byte for byte, with its SHA-256 in"
                    + " the X-Content-SHA256 header. Requires 'Execute Analysis' on the project.")
            .setSince("1.1")
            .setResponseExample(example("state_download.txt"))
            .setHandler(this::handleStateDownload);
    stateDownloadAction
        .createParam(PARAM_PROJECT_KEY)
        .setRequired(true)
        .setDescription(DESC_PROJECT_KEY);
    stateDownloadAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);
    stateDownloadAction.createParam(PARAM_NAME).setRequired(true).setDescription(DESC_STATE_NAME);

    NewAction stateDeleteAction =
        controller
            .createAction("state_delete")
            .setDescription(
                "Delete a stored raw mutation-tool state file, for example one a tool no longer"
                    + " reads. Requires the global 'Administer System' permission.")
            .setSince("1.3")
            .setPost(true)
            .setHandler(this::handleStateDelete);
    stateDeleteAction
        .createParam(PARAM_PROJECT_KEY)
        .setRequired(true)
        .setDescription(DESC_PROJECT_KEY);
    stateDeleteAction.createParam(PARAM_BRANCH).setRequired(false).setDescription(DESC_BRANCH);
    stateDeleteAction.createParam(PARAM_NAME).setRequired(true).setDescription(DESC_STATE_NAME);

    controller
        .createAction("legacy_inventory")
        .setDescription(
            "List the report directories still in the layout of plugin 1.2.0 and older. Read-only:"
                + " nothing is moved or removed. Requires the global 'Administer System'"
                + " permission.")
        .setSince("1.4")
        .setResponseExample(example("legacy_inventory.json"))
        .setHandler(this::handleLegacyInventory);

    controller.done();
  }

  /**
   * A response example shipped as a resource beside this class, which SonarQube's web API
   * documentation renders; it logs a warning at startup for each GET action without one.
   */
  static URL example(String name) {
    return MutationWebService.class.getResource("example-" + name);
  }

  /**
   * Whether the caller may browse {@code projectKey}, answered by SonarQube's own permission model
   * through the local connector. A report names every surviving mutant with its file and line, so
   * it is as private as the project's source. A refusal answers 404, the same as a project with no
   * report, so the endpoint does not say which private projects exist.
   */
  static boolean authorizeProjectRead(
      LocalConnector connector, Response response, String projectKey) throws IOException {
    int status = connector.call(new ComponentShowRequest(projectKey)).getStatus();
    if (status == 200) {
      return true;
    }
    writeText(response, 404, NOT_FOUND);
    return false;
  }

  /**
   * A plain-text answer. The media type is set explicitly because some messages echo parser errors
   * that quote the uploaded body, and a browser must never sniff one as HTML.
   */
  static void writeText(Response response, int status, String message) throws IOException {
    response.stream()
        .setMediaType("text/plain")
        .setStatus(status)
        .output()
        .write(message.getBytes(StandardCharsets.UTF_8));
  }

  /** The optional {@code branch} parameter; absent or empty means {@code main}. */
  static String branchOf(Request request) {
    String branch = request.param(PARAM_BRANCH);
    return branch == null || branch.isEmpty() ? "main" : branch;
  }

  static byte[] readLimited(InputStream input, long maxBytes) throws IOException {
    try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
      byte[] buffer = new byte[8192];
      long total = 0;
      int read;
      while ((read = input.read(buffer)) != -1) {
        total += read;
        if (total > maxBytes) {
          throw new IOException("Decompressed mutation report exceeds configured size limit");
        }
        output.write(buffer, 0, read);
      }
      return output.toByteArray();
    }
  }

  private void handleUpload(Request request, Response response) throws Exception {
    // Before any other parameter, the body or a file is touched.
    String projectKey = authorizedScanProject(request, response);
    if (projectKey == null) {
      return;
    }
    String branch = branchOf(request);
    String tool = toolOf(request);
    if (tool != null && !MutationReportStorageService.isValidTool(tool)) {
      writeText(response, 400, BAD_REQUEST + INVALID_TOOL);
      return;
    }

    try {
      NormalizedMutationReport report = parser.parse(readReport(request), PARAM_REPORT);
      MutationReportGuard.check(report);
      // The report body (raw Stryker JSON / PITest XML) has no
      // reliable project identifier of its own - the projectKey/
      // branch the caller passed as query params are the source of
      // truth and must win, otherwise storeReport() saves under
      // "unknown" and the project's own /summary lookup never finds
      // it again.
      report.setProject(projectKey);
      report.setBranch(branch);
      String storedTool = MutationReportStorageService.resolveTool(tool, report);
      storage.storeReport(report, storedTool);

      try (JsonWriter json = response.newJsonWriter()) {
        json.beginObject()
            .prop(PROP_STATUS, "ok")
            .prop(PROP_PROJECT_KEY, projectKey)
            .prop(PROP_BRANCH, branch)
            .prop(PROP_TOOL, storedTool)
            .prop(PROP_MUTATION_SCORE, report.getSummary().getScore())
            .prop(PROP_TOTAL_MUTANTS, report.getSummary().getTotal())
            .endObject();
      }
    } catch (MutationReportRejectedException e) {
      reject(response, projectKey, branch, e.getMessage());
    } catch (MutationReportStorageService.ToolLimitException
        | MutationReportStorageService.BranchLimitException e) {
      writeText(response, 413, "Payload Too Large: " + e.getMessage());
    } catch (IOException e) {
      writeText(response, 400, BAD_REQUEST + e.getMessage());
    }
  }

  static final String INVALID_TOOL = "invalid tool name, expected [A-Za-z0-9][A-Za-z0-9._-]{0,63}";

  /** The optional {@code tool} parameter; absent or empty means none. */
  static String toolOf(Request request) {
    String tool = request.param(PARAM_TOOL);
    return tool == null || tool.isEmpty() ? null : tool;
  }

  /** The uploaded report, decompressed and within the configured size limit. */
  private byte[] readReport(Request request) throws IOException {
    try (InputStream is = request.paramAsInputStream(PARAM_REPORT);
        GZIPInputStream gis = new GZIPInputStream(is)) {
      return readLimited(gis, storage.getMaxReportSize());
    }
  }

  /**
   * 422 with every reason, so the CI upload step fails and its log says why; the stored report
   * stays the last trustworthy one.
   */
  private static void reject(Response response, String projectKey, String branch, String reasons)
      throws IOException {
    writeText(
        response,
        422,
        "Rejected mutation report for "
            + projectKey
            + " ("
            + branch
            + "), nothing was stored: "
            + reasons);
  }

  private void handleDownload(Request request, Response response) throws Exception {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    if (!authorizeProjectRead(request.localConnector(), response, projectKey)) {
      return;
    }
    String branch = branchOf(request);

    NormalizedMutationReport report = storage.loadReport(projectKey, branch);
    if (report == null) {
      writeText(response, 404, NOT_FOUND);
      return;
    }

    response.stream()
        .setMediaType("application/json")
        .setStatus(200)
        .output()
        .write(report.toJson().getBytes());
  }

  private void handleSummary(Request request, Response response) throws Exception {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    if (!authorizeProjectRead(request.localConnector(), response, projectKey)) {
      return;
    }
    String branch = branchOf(request);

    List<MutationReportStorageService.ToolReport> tools =
        storage.loadToolReports(projectKey, branch);
    if (tools.isEmpty()) {
      try (JsonWriter json = response.newJsonWriter()) {
        json.beginObject().prop(PROP_HAS_REPORT, false).endObject();
      }
      return;
    }
    NormalizedMutationReport report =
        MutationReportAggregator.aggregate(
            tools.stream().map(MutationReportStorageService.ToolReport::report).toList());

    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject()
          .prop(PROP_HAS_REPORT, true)
          .prop(PROP_PROJECT_KEY, projectKey)
          .prop(PROP_BRANCH, branch);
      writeCounts(json, report.getSummary());
      json.prop(PROP_TOOL, report.getTool()).prop(PROP_LANGUAGE, report.getLanguage());
      // Per tool, in tool-name order; the totals above are their sum.
      json.name("tools").beginArray();
      for (MutationReportStorageService.ToolReport tool : tools) {
        json.beginObject()
            .prop(PROP_TOOL, tool.tool())
            .prop("name", tool.report().getTool())
            .prop(PROP_LANGUAGE, tool.report().getLanguage())
            .prop("updatedAt", tool.updatedAt().toString());
        writeCounts(json, tool.report().getSummary());
        json.endObject();
      }
      json.endArray().endObject();
    }
  }

  static final String PROP_LANGUAGE = "language";

  private static void writeCounts(
      JsonWriter json, NormalizedMutationReport.MutationSummary summary) {
    json.prop(PROP_MUTATION_SCORE, summary.getScore())
        .prop(PROP_TOTAL_MUTANTS, summary.getTotal())
        .prop("killedMutants", summary.getKilled())
        .prop("survivedMutants", summary.getSurvived())
        .prop("noCoverageMutants", summary.getNoCoverage())
        .prop("timeoutMutants", summary.getTimeout())
        .prop("ignoredMutants", summary.getIgnored());
  }

  private void handleStatus(Request request, Response response) throws Exception {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    if (!authorizeProjectRead(request.localConnector(), response, projectKey)) {
      return;
    }
    String branch = branchOf(request);

    NormalizedMutationReport report = storage.loadReport(projectKey, branch);

    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject()
          .prop(PROP_PROJECT_KEY, projectKey)
          .prop(PROP_BRANCH, branch)
          .prop(PROP_HAS_REPORT, report != null);
      if (report != null) {
        json.prop(PROP_MUTATION_SCORE, report.getSummary().getScore())
            .prop(PROP_TOTAL_MUTANTS, report.getSummary().getTotal());
      }
      json.endObject();
    }
  }

  private void handleDelete(Request request, Response response) throws Exception {
    String projectKey = authorizedScanProject(request, response);
    if (projectKey == null) {
      return;
    }
    String branch = branchOf(request);
    String tool = toolOf(request);

    if (tool == null) {
      storage.deleteReport(projectKey, branch);
    } else if (MutationReportStorageService.isValidTool(tool)) {
      storage.deleteReport(projectKey, branch, tool);
    } else {
      writeText(response, 400, BAD_REQUEST + INVALID_TOOL);
      return;
    }

    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject()
          .prop(PROP_STATUS, "deleted")
          .prop(PROP_PROJECT_KEY, projectKey)
          .prop(PROP_BRANCH, branch)
          .prop(PROP_TOOL, tool == null ? null : tool.toLowerCase(Locale.ROOT))
          .endObject();
    }
  }

  private void handleDeleteClosedPullRequest(Request request, Response response) throws Exception {
    String projectKey = authorizedScanProject(request, response);
    if (projectKey == null) {
      return;
    }
    String branch = request.mandatoryParam(PARAM_BRANCH);
    if (!MutationReportStorageService.isPullRequestBranch(branch)) {
      writeText(response, 400, BAD_REQUEST + "branch must be pull-<n> or PR-<n>");
      return;
    }
    Instant closedAt = closingTime(request.mandatoryParam(PARAM_CLOSED_AT));
    if (closedAt == null) {
      writeText(
          response, 400, BAD_REQUEST + "closedAt must be a time such as 2026-12-01T10:00:00Z");
      return;
    }

    MutationReportStorageService.ClosedCleanup result =
        storage.deleteClosedPullRequest(projectKey, branch, closedAt);

    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject()
          .prop(PROP_STATUS, result.name().toLowerCase(Locale.ROOT))
          .prop(PROP_PROJECT_KEY, projectKey)
          .prop(PROP_BRANCH, branch)
          .endObject();
    }
  }

  /**
   * The time with its zone, or {@code null} when it is none or lies before 2000: clients send dates
   * such as year 1 for "not set", which must not read as "closed long ago".
   */
  private static Instant closingTime(String value) {
    try {
      Instant time = OffsetDateTime.parse(value).toInstant();
      return time.isBefore(EARLIEST_CLOSING) ? null : time;
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /**
   * The caller's project, after checking it may execute analysis there; {@code null} when the
   * answer (401/403) has been written. Every write ({@code upload}, {@code delete} and the state
   * actions) goes through it, so a token is only ever good for the projects SonarQube lets it
   * analyse.
   */
  private static String authorizedScanProject(Request request, Response response)
      throws IOException {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    return ProjectScanPermission.authorize(request.localConnector(), response, projectKey)
        ? projectKey
        : null;
  }

  /** The state name, or {@code null} after answering 400 for an invalid one. */
  private static String stateNameOf(Request request, Response response) throws IOException {
    String name = request.mandatoryParam(PARAM_NAME);
    if (MutationReportStorageService.isValidStateName(name)) {
      return name;
    }
    writeText(
        response,
        400,
        BAD_REQUEST + "invalid state name, expected [A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    return null;
  }

  private void handleStateUpload(Request request, Response response) throws Exception {
    String projectKey = authorizedScanProject(request, response);
    if (projectKey == null) {
      return;
    }
    String branch = branchOf(request);
    String name = stateNameOf(request, response);
    if (name == null) {
      return;
    }
    InputStream state = request.paramAsInputStream(PARAM_STATE);
    if (state == null) {
      writeText(response, 400, BAD_REQUEST + "multipart part 'state' is required");
      return;
    }
    try (state) {
      MutationReportStorageService.StoredState stored =
          storage.storeState(projectKey, branch, name, state);
      try (JsonWriter json = response.newJsonWriter()) {
        json.beginObject()
            .prop(PROP_PROJECT_KEY, stored.projectKey())
            .prop(PROP_BRANCH, stored.branch())
            .prop(PARAM_NAME, stored.name())
            .prop("size", stored.size())
            .prop("sha256", stored.sha256())
            .prop("updatedAt", stored.updatedAt().toString())
            .endObject();
      }
    } catch (MutationReportStorageService.StateTooLargeException e) {
      writeText(response, 413, "Payload Too Large: " + e.getMessage());
    } catch (IllegalArgumentException e) {
      writeText(response, 400, BAD_REQUEST + e.getMessage());
    }
  }

  private void handleStateDownload(Request request, Response response) throws Exception {
    String projectKey = authorizedScanProject(request, response);
    if (projectKey == null) {
      return;
    }
    String branch = branchOf(request);
    String name = stateNameOf(request, response);
    if (name == null) {
      return;
    }
    Path file;
    try {
      file = storage.findState(projectKey, branch, name);
    } catch (IllegalArgumentException e) {
      writeText(response, 400, BAD_REQUEST + e.getMessage());
      return;
    }
    if (file == null) {
      writeText(response, 404, NOT_FOUND);
      return;
    }
    // One open file for digest and body: an atomic replacement during the download leaves this
    // reader on the old file, so header and bytes always belong together.
    try (FileChannel channel =
        FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      storage.markStateUsed(file); // a download is use: the idle sweep keeps the file
      MessageDigest digest = MutationReportStorageService.sha256();
      ByteBuffer buffer = ByteBuffer.allocate(8192);
      while (channel.read(buffer) != -1) {
        buffer.flip();
        digest.update(buffer);
        buffer.clear();
      }
      channel.position(0);
      response.setHeader(HEADER_SHA256, HexFormat.of().formatHex(digest.digest()));
      OutputStream output =
          response.stream().setMediaType("application/octet-stream").setStatus(200).output();
      Channels.newInputStream(channel).transferTo(output);
    } catch (NoSuchFileException e) {
      writeText(response, 404, NOT_FOUND);
    }
  }

  /**
   * Deletes one state file. Only a system administrator may: unlike upload and download, the action
   * is no part of a CI run, and Execute Analysis on the project is not enough.
   */
  private void handleStateDelete(Request request, Response response) throws Exception {
    if (!SystemAdminPermission.authorize(request.localConnector(), response)) {
      return;
    }
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    String branch = branchOf(request);
    String name = stateNameOf(request, response);
    if (name == null) {
      return;
    }
    boolean deleted;
    try {
      deleted = storage.deleteState(projectKey, branch, name);
    } catch (IllegalArgumentException e) {
      writeText(response, 400, BAD_REQUEST + e.getMessage());
      return;
    }
    if (!deleted) {
      writeText(response, 404, NOT_FOUND);
      return;
    }
    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject()
          .prop(PROP_STATUS, "deleted")
          .prop(PROP_PROJECT_KEY, projectKey)
          .prop(PROP_BRANCH, branch)
          .prop(PARAM_NAME, name)
          .endObject();
    }
  }

  /** Directory names are the server's own data, so only a system administrator may list them. */
  private void handleLegacyInventory(Request request, Response response) throws Exception {
    if (!SystemAdminPermission.authorize(request.localConnector(), response)) {
      return;
    }
    LegacyInventory.Result inventory = storage.legacyInventory();
    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject().prop("truncated", inventory.truncated()).name("directories").beginArray();
      for (LegacyInventory.Entry entry : inventory.directories()) {
        json.beginObject()
            .prop("project", entry.project())
            .prop(PROP_BRANCH, entry.branch())
            .prop(PROP_STATUS, entry.status().name())
            .prop("reportFiles", entry.reportFiles())
            .prop("reportBytes", entry.reportBytes())
            .prop(
                "newestReportAt",
                entry.newestReportAt() == null ? null : entry.newestReportAt().toString())
            .prop("otherEntries", entry.otherEntries())
            .endObject();
      }
      json.endArray().endObject();
    }
  }

  private void handleBadge(Request request, Response response) throws Exception {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    String branch = branchOf(request);

    NormalizedMutationReport report = storage.loadReport(projectKey, branch);
    String label = "mutation score";
    String value;
    String color;

    if (report == null) {
      value = "no report";
      color = "#9f9f9f"; // grey, shields.io "inactive" convention
    } else {
      double score = report.getSummary().getScore();
      value = String.format("%.1f%%", score);
      // Same 5-band coloring the UI already uses for the A-E rating
      // (getRating() in MutationTesting.tsx), so the badge and the
      // in-app score always agree on what counts as "good".
      if (score >= 90) color = "#4c1"; // A - bright green
      else if (score >= 75) color = "#97CA00"; // B - green
      else if (score >= 60) color = "#dfb317"; // C - yellow
      else if (score >= 40) color = "#fe7d37"; // D - orange
      else color = "#e05d44"; // E - red
    }

    String svg = buildShieldsBadgeSvg(label, value, color);

    response.stream()
        .setMediaType("image/svg+xml")
        .setStatus(200)
        .output()
        .write(svg.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  // Minimal flat-style badge, shape/metrics modeled on shields.io's
  // "flat" template so it looks at home next to coverage/build badges in
  // a README. No external HTTP call, no dependency - just static SVG
  // text with widths estimated from character count (good enough for
  // short label/value strings, avoids pulling in a font-metrics lib).
  private String buildShieldsBadgeSvg(String label, String value, String color) {
    int labelWidth = 11 + label.length() * 6;
    int valueWidth = 14 + value.length() * 6;
    int totalWidth = labelWidth + valueWidth;

    return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\""
        + totalWidth
        + "\" height=\"20\" role=\"img\" aria-label=\""
        + label
        + ": "
        + value
        + "\">"
        + "<linearGradient id=\"s\" x2=\"0\" y2=\"100%\">"
        + "<stop offset=\"0\" stop-color=\"#bbb\" stop-opacity=\".1\"/>"
        + "<stop offset=\"1\" stop-opacity=\".1\"/>"
        + "</linearGradient>"
        + "<clipPath id=\"r\"><rect width=\""
        + totalWidth
        + "\" height=\"20\" rx=\"3\" fill=\"#fff\"/></clipPath>"
        + "<g clip-path=\"url(#r)\">"
        + "<rect width=\""
        + labelWidth
        + "\" height=\"20\" fill=\"#555\"/>"
        + "<rect x=\""
        + labelWidth
        + "\" width=\""
        + valueWidth
        + "\" height=\"20\" fill=\""
        + color
        + "\"/>"
        + "<rect width=\""
        + totalWidth
        + "\" height=\"20\" fill=\"url(#s)\"/>"
        + "</g>"
        + "<g fill=\"#fff\" text-anchor=\"middle\" font-family=\"Verdana,Geneva,DejaVu Sans,sans-serif\" font-size=\"11\">"
        + "<text x=\""
        + (labelWidth / 2.0)
        + "\" y=\"14\">"
        + escapeXml(label)
        + "</text>"
        + "<text x=\""
        + (labelWidth + valueWidth / 2.0)
        + "\" y=\"14\">"
        + escapeXml(value)
        + "</text>"
        + "</g>"
        + "</svg>";
  }

  private String escapeXml(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }
}
