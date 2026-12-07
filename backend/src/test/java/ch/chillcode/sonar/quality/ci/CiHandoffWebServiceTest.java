package ch.chillcode.sonar.quality.ci;

import static ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.SHA1;
import static ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.T0;
import static ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.config;
import static ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.in;
import static ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.sha256;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.FailingStream;
import ch.chillcode.sonar.quality.ci.CiHandoffStorageServiceTest.MutableClock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.Response;
import org.sonar.api.server.ws.WebService;
import org.sonar.api.utils.text.JsonWriter;
import org.sonar.api.utils.text.XmlWriter;

class CiHandoffWebServiceTest {

  private static final String OWN = "own-project";
  private static final String FOREIGN = "foreign-project";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path temp;
  Path root;
  MutableClock clock;
  CiHandoffStorageService storage;
  WebService.Controller controller;

  @BeforeEach
  void setUp() {
    root = temp.resolve("@ci-handoff");
    clock = new MutableClock(T0);
    storage =
        new CiHandoffStorageService(
            config(
                Map.of(
                    CiHandoffStorageService.KEY_STORAGE,
                    root.toString(),
                    "chillcode.ci.handoff.maxFileSize",
                    "16")),
            clock);
    WebService.Context context = new WebService.Context();
    new CiHandoffWebService(storage).define(context);
    controller = context.controller("api/chillcode_ci");
  }

  // --- definition ---------------------------------------------------------------------------

  @Test
  void definesTheThreeHandoffActions() {
    assertNotNull(controller);
    assertEquals(3, controller.actions().size());
    WebService.Action upload = controller.action("handoff_upload");
    assertTrue(upload.isPost());
    assertFalse(controller.action("handoff_download").isPost());
    assertFalse(controller.action("handoff_list").isPost());
    for (String param : List.of("projectKey", "commit", "name", "file")) {
      assertTrue(upload.param(param).isRequired(), param);
    }
    assertTrue(controller.action("handoff_download").param("name").isRequired());
    assertTrue(controller.action("handoff_list").param("commit").isRequired());
    assertNull(controller.action("handoff_list").param("name"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"handoff_download", "handoff_list"})
  void shipsAResponseExampleForEveryReadAction(String action) {
    assertNotNull(controller.action(action).responseExampleAsString());
  }

  // --- auth per action ------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"handoff_upload", "handoff_download", "handoff_list"})
  void answers401ToAnAnonymousCaller(String action) throws Exception {
    HandoffResponse response = call(action, request(anonymous(), OWN, "a", "x"));

    assertEquals(401, response.status);
    assertEquals("text/plain", response.mediaType);
    assertEquals("Unauthorized", response.text());
    assertFalse(Files.exists(root));
  }

  @ParameterizedTest
  @ValueSource(strings = {"handoff_upload", "handoff_download", "handoff_list"})
  void answers403WithoutExecuteAnalysisOnTheProject(String action) throws Exception {
    HandoffResponse response = call(action, request(scanAllowedOn(OWN), FOREIGN, "a", "x"));

    assertEquals(403, response.status);
    assertEquals("Forbidden", response.text());
    assertFalse(Files.exists(root));
  }

  @ParameterizedTest
  @ValueSource(strings = {"handoff_upload", "handoff_download", "handoff_list"})
  void answers403WhenThePermissionProbeFails(String action) throws Exception {
    LocalConnector broken =
        call -> {
          if ("batch/project".equals(call.getPath())) {
            throw new IllegalStateException("probe failed");
          }
          return answer(200, "{\"isLoggedIn\":true}");
        };

    HandoffResponse response = call(action, request(broken, OWN, "a", "x"));

    assertEquals(403, response.status);
  }

  @ParameterizedTest
  @ValueSource(strings = {"handoff_upload", "handoff_download", "handoff_list"})
  void answers200WithExecuteAnalysis(String action) throws Exception {
    storage.store(OWN, SHA1, "a", in("stored"));

    HandoffResponse response = call(action, request(scanAllowedOn(OWN), OWN, "a", "x"));

    assertEquals(200, response.status);
  }

  @Test
  void neverReadsTheUploadOfARefusedCaller() throws Exception {
    Request request = request(scanAllowedOn(OWN), FOREIGN, "a", "x");

    call("handoff_upload", request);

    verify(request, never()).paramAsInputStream("file");
  }

  @Test
  void keepsOneProjectsFilesFromAnotherProjectsCaller() throws Exception {
    storage.store(OWN, SHA1, "secret.txt", in("own data"));

    HandoffResponse download =
        call("handoff_download", request(scanAllowedOn(FOREIGN), OWN, "secret.txt", null));
    HandoffResponse list = call("handoff_list", request(scanAllowedOn(FOREIGN), OWN, null, null));
    HandoffResponse sameName =
        call("handoff_download", request(scanAllowedOn(FOREIGN), FOREIGN, "secret.txt", null));

    assertEquals(403, download.status);
    assertEquals(403, list.status);
    assertEquals(404, sameName.status);
  }

  // --- upload ---------------------------------------------------------------------------------

  @Test
  void uploadAnswersTheStoredFilesMetadata() throws Exception {
    HandoffResponse response =
        call("handoff_upload", request(scanAllowedOn(OWN), OWN, "lcov.info", "coverage"));

    assertEquals(200, response.status);
    JsonNode json = JSON.readTree(response.text());
    assertEquals("lcov.info", json.get("name").asText());
    assertEquals(8, json.get("size").asLong());
    assertEquals(sha256("coverage".getBytes(StandardCharsets.UTF_8)), json.get("sha256").asText());
    assertEquals(T0.plus(Duration.ofHours(48)).toString(), json.get("expiresAt").asText());
  }

  @ParameterizedTest
  @ValueSource(strings = {"../escape", "a/b", "%2F", "/etc/passwd", "näme", ".hidden"})
  void uploadRejectsAnInvalidNameWith400(String name) throws Exception {
    HandoffResponse response = call("handoff_upload", request(scanAllowedOn(OWN), OWN, name, "x"));

    assertEquals(400, response.status);
    assertEquals("text/plain", response.mediaType);
    assertFalse(Files.exists(root.resolve(OWN)));
  }

  @Test
  void uploadRejectsAnInvalidCommitWith400() throws Exception {
    Request request = request(scanAllowedOn(OWN), OWN, "a", "x");
    when(request.mandatoryParam("commit")).thenReturn("../" + SHA1.substring(3));

    assertEquals(400, call("handoff_upload", request).status);
  }

  @Test
  void uploadRejectsAnOversizedFileWith413() throws Exception {
    HandoffResponse response =
        call("handoff_upload", request(scanAllowedOn(OWN), OWN, "big", "x".repeat(17)));

    assertEquals(413, response.status);
    assertTrue(response.text().contains("16"));
    assertEquals(List.of(), storage.list(OWN, SHA1));
  }

  @Test
  void uploadAcceptsAFileOfExactlyTheConfiguredMaximum() throws Exception {
    assertEquals(
        200,
        call("handoff_upload", request(scanAllowedOn(OWN), OWN, "max", "x".repeat(16))).status);
  }

  @Test
  void uploadWithoutAFileAnswers400() throws Exception {
    Request request = request(scanAllowedOn(OWN), OWN, "a", null);

    HandoffResponse response = call("handoff_upload", request);

    assertEquals(400, response.status);
    assertEquals("text/plain", response.mediaType);
  }

  @Test
  void anAbortedUploadAnswers500AndStoresNothing() throws Exception {
    Request request = request(scanAllowedOn(OWN), OWN, "a", null);
    when(request.paramAsInputStream("file")).thenReturn(new FailingStream(3));

    HandoffResponse response = call("handoff_upload", request);

    assertEquals(500, response.status);
    assertEquals("Upload failed, nothing was stored", response.text());
    assertEquals(List.of(), storage.list(OWN, SHA1));
  }

  // --- download -------------------------------------------------------------------------------

  @Test
  void downloadStreamsTheBytesWithTheirChecksum() throws Exception {
    byte[] content = {0x1f, (byte) 0x8b, 0, 1, 2, (byte) 0xff};
    storage.store(OWN, SHA1, "coverage.gz", new java.io.ByteArrayInputStream(content));

    HandoffResponse response =
        call("handoff_download", request(scanAllowedOn(OWN), OWN, "coverage.gz", null));

    assertEquals(200, response.status);
    assertEquals("application/octet-stream", response.mediaType);
    assertArrayEquals(content, response.bytes());
    assertEquals(sha256(content), response.headers.get("X-Content-SHA256"));
    assertEquals(
        "attachment; filename=\"coverage.gz\"", response.headers.get("Content-Disposition"));
  }

  @Test
  void downloadAnswers404ForAMissingFile() throws Exception {
    HandoffResponse response =
        call("handoff_download", request(scanAllowedOn(OWN), OWN, "missing", null));

    assertEquals(404, response.status);
    assertEquals("Not Found", response.text());
  }

  @Test
  void downloadAnswers404OnceTheFileExpired() throws Exception {
    storage.store(OWN, SHA1, "a", in("x"));
    clock.set(T0.plus(Duration.ofHours(48)));

    assertEquals(404, call("handoff_download", request(scanAllowedOn(OWN), OWN, "a", null)).status);
  }

  @Test
  void downloadNeverServesASymlinkedDataFile() throws Exception {
    Path secret = temp.resolve("secret.txt");
    Files.writeString(secret, "outside secret");
    Path dir = root.resolve(OWN).resolve(SHA1);
    Files.createDirectories(dir);
    Files.createSymbolicLink(dir.resolve("a"), secret);
    Files.writeString(
        dir.resolve(".a.meta"),
        "{\"sha256\":\"x\",\"size\":14,\"uploadedAt\":" + T0.toEpochMilli() + "}");

    HandoffResponse download =
        call("handoff_download", request(scanAllowedOn(OWN), OWN, "a", null));
    HandoffResponse list = call("handoff_list", request(scanAllowedOn(OWN), OWN, null, null));

    assertEquals(404, download.status);
    assertFalse(download.text().contains("outside secret"));
    assertEquals(0, JSON.readTree(list.text()).get("files").size());
  }

  @Test
  void downloadRejectsAnInvalidNameWith400() throws Exception {
    assertEquals(
        400, call("handoff_download", request(scanAllowedOn(OWN), OWN, "../a", null)).status);
  }

  // --- list -----------------------------------------------------------------------------------

  @Test
  void listAnswersEveryLiveFileWithItsMetadata() throws Exception {
    storage.store(OWN, SHA1, "b.xml", in("bb"));
    clock.advance(Duration.ofMinutes(1));
    storage.store(OWN, SHA1, "a.info", in("a"));

    HandoffResponse response = call("handoff_list", request(scanAllowedOn(OWN), OWN, null, null));

    assertEquals(200, response.status);
    JsonNode json = JSON.readTree(response.text());
    assertEquals(OWN, json.get("projectKey").asText());
    assertEquals(SHA1, json.get("commit").asText());
    JsonNode files = json.get("files");
    assertEquals(2, files.size());
    JsonNode first = files.get(0);
    assertEquals("a.info", first.get("name").asText());
    assertEquals(1, first.get("size").asLong());
    assertEquals(sha256("a".getBytes(StandardCharsets.UTF_8)), first.get("sha256").asText());
    assertEquals(T0.plus(Duration.ofMinutes(1)).toString(), first.get("uploadedAt").asText());
    assertEquals(
        T0.plus(Duration.ofMinutes(1)).plus(Duration.ofHours(48)).toString(),
        first.get("expiresAt").asText());
    assertEquals("b.xml", files.get(1).get("name").asText());
  }

  @Test
  void listIsEmptyForAnUnknownCommit() throws Exception {
    HandoffResponse response = call("handoff_list", request(scanAllowedOn(OWN), OWN, null, null));

    assertEquals(0, JSON.readTree(response.text()).get("files").size());
  }

  @Test
  void listRejectsAnInvalidCommitWith400() throws Exception {
    Request request = request(scanAllowedOn(OWN), OWN, null, null);
    when(request.mandatoryParam("commit")).thenReturn("HEAD");

    assertEquals(400, call("handoff_list", request).status);
  }

  // --- helpers --------------------------------------------------------------------------------

  private HandoffResponse call(String action, Request request) throws Exception {
    HandoffResponse response = new HandoffResponse();
    controller.action(action).handler().handle(request, response);
    return response;
  }

  private static Request request(
      LocalConnector connector, String projectKey, String name, String content) throws Exception {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(connector);
    when(request.mandatoryParam("projectKey")).thenReturn(projectKey);
    when(request.mandatoryParam("commit")).thenReturn(SHA1);
    when(request.mandatoryParam("name")).thenReturn(name);
    InputStream stream = content == null ? null : in(content);
    when(request.paramAsInputStream("file")).thenReturn(stream);
    return request;
  }

  private static LocalConnector anonymous() {
    return call ->
        "api/users/current".equals(call.getPath())
            ? answer(200, "{\"isLoggedIn\":false}")
            : answer(403, "{}");
  }

  /** A logged-in caller with Execute Analysis on {@code project} only. */
  private static LocalConnector scanAllowedOn(String project) {
    return call -> {
      if ("api/users/current".equals(call.getPath())) {
        return answer(200, "{\"isLoggedIn\":true}");
      }
      return answer(project.equals(call.getParam("key")) ? 200 : 403, "{}");
    };
  }

  private static LocalConnector.LocalResponse answer(int status, String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return new LocalConnector.LocalResponse() {
      @Override
      public int getStatus() {
        return status;
      }

      @Override
      public String getMediaType() {
        return "application/json";
      }

      @Override
      public byte[] getBytes() {
        return bytes;
      }

      @Override
      public Collection<String> getHeaderNames() {
        return List.of();
      }

      @Override
      public String getHeader(String name) {
        return null;
      }
    };
  }

  /** Records status, media type, headers and body; JSON goes through the same body. */
  static final class HandoffResponse implements Response, Response.Stream {
    final Map<String, String> headers = new LinkedHashMap<>();
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    Integer status;
    String mediaType;

    String text() {
      return body.toString(StandardCharsets.UTF_8);
    }

    byte[] bytes() {
      return body.toByteArray();
    }

    @Override
    public Stream stream() {
      return this;
    }

    @Override
    public Stream setMediaType(String mediaType) {
      this.mediaType = mediaType;
      return this;
    }

    @Override
    public Stream setStatus(int status) {
      this.status = status;
      return this;
    }

    @Override
    public OutputStream output() {
      return body;
    }

    @Override
    public JsonWriter newJsonWriter() {
      // SonarQube's own writer answers 200 with application/json.
      status = 200;
      mediaType = "application/json";
      return JsonWriter.of(new OutputStreamWriter(body, StandardCharsets.UTF_8));
    }

    @Override
    public XmlWriter newXmlWriter() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Response noContent() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Response setHeader(String name, String value) {
      headers.put(name, value);
      return this;
    }

    @Override
    public Collection<String> getHeaderNames() {
      return headers.keySet();
    }

    @Override
    public String getHeader(String name) {
      return headers.get(name);
    }
  }
}
