package ch.chillcode.sonar.quality.ci;

import ch.chillcode.sonar.quality.auth.ProjectScanPermission;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.Response;
import org.sonar.api.server.ws.WebService;
import org.sonar.api.utils.text.JsonWriter;

/**
 * {@code api/chillcode_ci}: the CI handoff ("CI-Ablage"). A CI stage that cannot share the build's
 * volume uploads a file for its project and commit; a later stage of the same build lists and
 * downloads it. Every action requires Execute Analysis on the named project, the permission the
 * build's {@code sonar_token} already holds, so no further token exists: 401 without login, 403
 * without that permission.
 */
public class CiHandoffWebService implements WebService {

  static final String CONTROLLER = "api/chillcode_ci";
  static final String PARAM_PROJECT_KEY = "projectKey";
  static final String PARAM_COMMIT = "commit";
  static final String PARAM_NAME = "name";
  static final String PARAM_FILE = "file";
  static final String HEADER_SHA256 = "X-Content-SHA256";

  private static final String PROP_NAME = "name";
  private static final String PROP_SIZE = "size";
  private static final String PROP_SHA256 = "sha256";
  private static final String PROP_UPLOADED_AT = "uploadedAt";
  private static final String PROP_EXPIRES_AT = "expiresAt";
  private static final String SINCE = "1.1";

  private final CiHandoffStorageService storage;

  public CiHandoffWebService(CiHandoffStorageService storage) {
    this.storage = storage;
  }

  @Override
  public void define(Context context) {
    NewController controller =
        context
            .createController(CONTROLLER)
            .setDescription(
                "ChillCode CI handoff: files a CI stage hands to a later stage of the same build,"
                    + " per project and commit, removed after a TTL. Requires Execute Analysis on"
                    + " the project.")
            .setSince(SINCE);

    NewAction upload =
        controller
            .createAction("handoff_upload")
            .setDescription(
                "Store a file for a project and commit; the same name replaces the earlier file.")
            .setSince(SINCE)
            .setPost(true)
            .setHandler(this::handleUpload);
    addFileParams(upload);
    upload.createParam(PARAM_FILE).setRequired(true).setDescription("File content (multipart)");

    NewAction download =
        controller
            .createAction("handoff_download")
            .setDescription(
                "Download a stored file as application/octet-stream; header "
                    + HEADER_SHA256
                    + " carries its checksum.")
            .setSince(SINCE)
            .setResponseExample(example("handoff_download.txt"))
            .setHandler(this::handleDownload);
    addFileParams(download);

    NewAction list =
        controller
            .createAction("handoff_list")
            .setDescription("List the live files of a project and commit.")
            .setSince(SINCE)
            .setResponseExample(example("handoff_list.json"))
            .setHandler(this::handleList);
    addCommitParams(list);

    controller.done();
  }

  private static void addCommitParams(NewAction action) {
    action.createParam(PARAM_PROJECT_KEY).setRequired(true).setDescription("SonarQube project key");
    action
        .createParam(PARAM_COMMIT)
        .setRequired(true)
        .setDescription("Full lowercase commit SHA (40 or 64 hex characters)");
  }

  private static void addFileParams(NewAction action) {
    addCommitParams(action);
    action
        .createParam(PARAM_NAME)
        .setRequired(true)
        .setDescription(
            "File name: a letter or digit, then letters, digits, '.', '_' or '-' (max 128)");
  }

  static URL example(String name) {
    return CiHandoffWebService.class.getResource("example-" + name);
  }

  private void handleUpload(Request request, Response response) throws IOException {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    if (!ProjectScanPermission.authorize(request.localConnector(), response, projectKey)) {
      return;
    }
    String commit = request.mandatoryParam(PARAM_COMMIT);
    String name = request.mandatoryParam(PARAM_NAME);
    InputStream content = request.paramAsInputStream(PARAM_FILE);
    if (content == null) {
      writeText(response, 400, "file is required as multipart data");
      return;
    }
    try (content) {
      HandoffEntry entry = storage.store(projectKey, commit, name, content);
      try (JsonWriter json = response.newJsonWriter()) {
        json.beginObject()
            .prop(PROP_NAME, entry.name())
            .prop(PROP_SIZE, entry.size())
            .prop(PROP_SHA256, entry.sha256())
            .prop(PROP_EXPIRES_AT, entry.expiresAt().toString())
            .endObject();
      }
    } catch (HandoffRejectedException e) {
      writeText(response, e.status(), e.getMessage());
    } catch (IOException e) {
      writeText(response, 500, "Upload failed, nothing was stored");
    }
  }

  private void handleDownload(Request request, Response response) throws IOException {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    if (!ProjectScanPermission.authorize(request.localConnector(), response, projectKey)) {
      return;
    }
    Optional<HandoffDownload> found;
    try {
      found =
          storage.open(
              projectKey, request.mandatoryParam(PARAM_COMMIT), request.mandatoryParam(PARAM_NAME));
    } catch (HandoffRejectedException e) {
      writeText(response, e.status(), e.getMessage());
      return;
    }
    if (found.isEmpty()) {
      writeText(response, 404, "Not Found");
      return;
    }
    try (HandoffDownload download = found.get()) {
      response.setHeader(HEADER_SHA256, download.entry().sha256());
      response.setHeader(
          "Content-Disposition", "attachment; filename=\"" + download.entry().name() + "\"");
      OutputStream out =
          response.stream().setMediaType("application/octet-stream").setStatus(200).output();
      download.content().transferTo(out);
    }
  }

  private void handleList(Request request, Response response) throws IOException {
    String projectKey = request.mandatoryParam(PARAM_PROJECT_KEY);
    if (!ProjectScanPermission.authorize(request.localConnector(), response, projectKey)) {
      return;
    }
    String commit = request.mandatoryParam(PARAM_COMMIT);
    List<HandoffEntry> entries;
    try {
      entries = storage.list(projectKey, commit);
    } catch (HandoffRejectedException e) {
      writeText(response, e.status(), e.getMessage());
      return;
    }
    try (JsonWriter json = response.newJsonWriter()) {
      json.beginObject()
          .prop(PARAM_PROJECT_KEY, projectKey)
          .prop(PARAM_COMMIT, commit)
          .name("files");
      json.beginArray();
      for (HandoffEntry entry : entries) {
        json.beginObject()
            .prop(PROP_NAME, entry.name())
            .prop(PROP_SIZE, entry.size())
            .prop(PROP_SHA256, entry.sha256())
            .prop(PROP_UPLOADED_AT, entry.uploadedAt().toString())
            .prop(PROP_EXPIRES_AT, entry.expiresAt().toString())
            .endObject();
      }
      json.endArray().endObject();
    }
  }

  /** A plain-text answer, so a browser never sniffs an error message as HTML. */
  private static void writeText(Response response, int status, String message) throws IOException {
    response.stream()
        .setMediaType("text/plain")
        .setStatus(status)
        .output()
        .write(message.getBytes(StandardCharsets.UTF_8));
  }
}
