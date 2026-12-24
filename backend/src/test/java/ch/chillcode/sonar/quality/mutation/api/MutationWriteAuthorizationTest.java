package ch.chillcode.sonar.quality.mutation.api;

import static ch.chillcode.sonar.quality.mutation.api.LocalConnectors.anonymous;
import static ch.chillcode.sonar.quality.mutation.api.LocalConnectors.scanner;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.WebService;

/**
 * {@code upload} and {@code delete} write a project's mutation report, so they require SonarQube's
 * Execute Analysis permission on exactly that project, checked before the request body is read.
 */
class MutationWriteAuthorizationTest {

  private static final String PIT =
      "<mutations><mutation detected=\"true\" status=\"KILLED\"><sourceFile>Calc.java</sourceFile>"
          + "<mutatedClass>a.b.Calc</mutatedClass><lineNumber>3</lineNumber><mutator>X</mutator>"
          + "</mutation></mutations>";

  /** The value the removed global upload token had in production tests. */
  private static final String FORMER_GLOBAL_TOKEN = "Bearer former-global-upload-token";

  @TempDir Path root;
  private MutationWebService service;

  @BeforeEach
  void setUp() {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    service =
        new MutationWebService(
            new MutationReportParser(), new MutationReportStorageService(config));
  }

  private WebService.Action action(String key) {
    WebService.Context context = new WebService.Context();
    service.define(context);
    return context.controller("api/chillcode_mutation").action(key);
  }

  private static byte[] gzip(String body) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gos = new GZIPOutputStream(out)) {
      gos.write(body.getBytes(StandardCharsets.UTF_8));
    }
    return out.toByteArray();
  }

  private static Request request(LocalConnector connector, String projectKey, byte[] report) {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(connector);
    when(request.mandatoryParam("projectKey")).thenReturn(projectKey);
    when(request.header("Authorization")).thenReturn(Optional.of(FORMER_GLOBAL_TOKEN));
    if (report != null) {
      when(request.paramAsInputStream("report")).thenReturn(new ByteArrayInputStream(report));
    }
    return request;
  }

  private RecordingResponse call(String key, Request request) throws Exception {
    RecordingResponse response = new RecordingResponse();
    action(key).handler().handle(request, response);
    return response;
  }

  private RecordingResponse upload(LocalConnector connector, String projectKey) throws Exception {
    return call("upload", request(connector, projectKey, gzip(PIT)));
  }

  /** Every regular file below the storage root with its bytes. */
  private Map<String, byte[]> storedFiles() throws IOException {
    Map<String, byte[]> files = new TreeMap<>();
    try (Stream<Path> paths = Files.walk(root)) {
      for (Path path : paths.filter(Files::isRegularFile).toList()) {
        files.put(root.relativize(path).toString(), Files.readAllBytes(path));
      }
    }
    return files;
  }

  private static void assertSameFiles(Map<String, byte[]> expected, Map<String, byte[]> actual) {
    assertEquals(expected.keySet(), actual.keySet());
    expected.forEach((path, bytes) -> assertArrayEquals(bytes, actual.get(path), path));
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void answersUnauthorizedToAnAnonymousCaller(String key) throws Exception {
    RecordingResponse response = call(key, request(anonymous(), "proj", gzip(PIT)));

    assertEquals(401, response.status());
    assertEquals("text/plain", response.mediaType());
    assertTrue(storedFiles().isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void answersForbiddenWithoutExecuteAnalysisOnTheProject(String key) throws Exception {
    RecordingResponse response = call(key, request(scanner(), "proj", gzip(PIT)));

    assertEquals(403, response.status());
    assertTrue(storedFiles().isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void answersForbiddenForAProjectSonarQubeDoesNotKnow(String key) throws Exception {
    RecordingResponse response = call(key, request(scanner("proj"), "unknown-proj", gzip(PIT)));

    assertEquals(403, response.status());
    assertTrue(storedFiles().isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void failsClosedWhenThePermissionProbeFails(String key) throws Exception {
    LocalConnector failing =
        call -> {
          if ("api/users/current".equals(call.getPath())) {
            return LocalConnectors.answer(200, "{\"isLoggedIn\":true}");
          }
          throw new IllegalStateException("probe failed");
        };

    RecordingResponse response = call(key, request(failing, "proj", gzip(PIT)));

    assertEquals(403, response.status());
    assertTrue(storedFiles().isEmpty());
  }

  @Test
  void storesAndDeletesForACallerWithExecuteAnalysisOnTheProject() throws Exception {
    RecordingResponse stored = upload(scanner("proj"), "proj");

    assertNull(stored.status(), stored.body()); // a JSON answer keeps the default 200
    assertTrue(stored.body().contains("\"status\":\"ok\""), stored.body());
    assertFalse(storedFiles().isEmpty());

    RecordingResponse deleted = call("delete", request(scanner("proj"), "proj", null));

    assertNull(deleted.status(), deleted.body());
    assertTrue(deleted.body().contains("\"status\":\"deleted\""), deleted.body());
    assertTrue(storedFiles().isEmpty());
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void aCallerAllowedOnOneProjectCannotWriteAnother(String key) throws Exception {
    assertNull(upload(scanner("project-b"), "project-b").status());
    assertFalse(storedFiles().isEmpty());
    Map<String, byte[]> before = storedFiles();

    RecordingResponse response =
        call(key, request(scanner("project-a"), "project-b", gzip(PIT.replace("KILLED", "X"))));

    assertEquals(403, response.status());
    assertSameFiles(before, storedFiles());
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void theFormerGlobalUploadTokenIsNoCredentialAnyMore(String key) throws Exception {
    // SonarQube does not know the former plugin token, so its caller is anonymous.
    Request request = request(anonymous(), "proj", gzip(PIT));

    RecordingResponse response = call(key, request);

    assertEquals(401, response.status());
    assertTrue(storedFiles().isEmpty());
    verify(request, never()).header(anyString());
  }

  /**
   * {@code a:b} and {@code a_b} once shared one report directory; now no action of one key sees or
   * changes the other's report.
   */
  @Test
  void keysThatOnceSharedADirectoryNeverSeeEachOthersReport() throws Exception {
    assertNull(upload(scanner("a:b"), "a:b").status());
    Map<String, byte[]> before = storedFiles();
    LocalConnector browsesAndScans =
        call ->
            "api/components/show".equals(call.getPath())
                ? LocalConnectors.answer(200, "{}")
                : scanner("a_b").call(call);

    for (String read : new String[] {"summary", "status"}) {
      RecordingResponse response = call(read, request(browsesAndScans, "a_b", null));
      assertTrue(response.body().contains("\"hasReport\":false"), read + ": " + response.body());
    }
    assertEquals(404, call("download", request(browsesAndScans, "a_b", null)).status());
    assertTrue(call("badge", request(browsesAndScans, "a_b", null)).body().contains("no report"));
    assertNull(call("delete", request(browsesAndScans, "a_b", null)).status());
    assertSameFiles(before, storedFiles());

    assertNull(upload(browsesAndScans, "a_b").status());
    Map<String, byte[]> after = storedFiles();
    assertEquals(2, after.size());
    before.forEach((path, bytes) -> assertArrayEquals(bytes, after.get(path), path));
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void refusesAnUnauthorizedCallerBeforeReadingTheBody(String key) throws Exception {
    Map<LocalConnector, Integer> callers = Map.of(anonymous(), 401, scanner("other"), 403);
    for (Map.Entry<LocalConnector, Integer> caller : callers.entrySet()) {
      Request request = request(caller.getKey(), "proj", null);
      // An invalid tool name and an endless, oversized body would answer 400 or 413 if read.
      when(request.param("tool")).thenReturn("../invalid");
      InputStream oversized =
          new InputStream() {
            @Override
            public int read() {
              throw new AssertionError("the body of an unauthorized caller was read");
            }
          };
      when(request.paramAsInputStream("report")).thenReturn(oversized);

      RecordingResponse response = call(key, request);

      assertEquals(caller.getValue(), response.status());
      verify(request, never()).paramAsInputStream(anyString());
      verify(request, never()).param("tool");
      assertTrue(storedFiles().isEmpty());
    }
  }
}
