package ch.chillcode.sonar.quality.mutation.api;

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

import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.WebService;

class MutationStateWebServiceTest {

  private static final String UPLOAD = "state_upload";
  private static final String DOWNLOAD = "state_download";

  @TempDir Path root;

  private MutationReportStorageService storage(long maxStateSize) {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getLong("chillcode.mutation.maxReportSize")).thenReturn(Optional.empty());
    when(config.getInt("chillcode.mutation.retention.prDays")).thenReturn(Optional.empty());
    when(config.getLong("chillcode.mutation.state.maxSize")).thenReturn(Optional.of(maxStateSize));
    return new MutationReportStorageService(config);
  }

  private static WebService.Action action(MutationReportStorageService storage, String key) {
    MutationWebService service = new MutationWebService(new MutationReportParser(), storage);
    WebService.Context context = new WebService.Context();
    service.define(context);
    return context.controller("api/chillcode_mutation").action(key);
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

  /** A logged-in caller who may execute analysis on exactly {@code scannable}. */
  private static LocalConnector scanner(String... scannable) {
    Set<String> allowed = Set.of(scannable);
    return call -> {
      if ("api/users/current".equals(call.getPath())) {
        return answer(200, "{\"isLoggedIn\":true}");
      }
      if ("batch/project".equals(call.getPath())) {
        return answer(allowed.contains(call.getParam("key")) ? 200 : 403, "{}");
      }
      return answer(404, "{}");
    };
  }

  private static LocalConnector anonymous() {
    return call -> answer(200, "{\"isLoggedIn\":false}");
  }

  private static LocalConnector failingProbe() {
    return call -> {
      if ("api/users/current".equals(call.getPath())) {
        return answer(200, "{\"isLoggedIn\":true}");
      }
      throw new IllegalStateException("probe failed");
    };
  }

  private static Request request(
      LocalConnector connector, String projectKey, String branch, String name, byte[] state) {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(connector);
    when(request.mandatoryParam("projectKey")).thenReturn(projectKey);
    when(request.param("branch")).thenReturn(branch);
    when(request.mandatoryParam("name")).thenReturn(name);
    when(request.param("name")).thenReturn(name);
    if (state != null) {
      when(request.paramAsInputStream("state")).thenReturn(new ByteArrayInputStream(state));
    }
    return request;
  }

  private static RecordingResponse call(WebService.Action action, Request request)
      throws Exception {
    RecordingResponse response = new RecordingResponse();
    action.handler().handle(request, response);
    return response;
  }

  /** The answered status; a JSON answer leaves it unset, which the servlet sends as 200. */
  private static int statusOf(RecordingResponse response) {
    return response.status() == null ? 200 : response.status();
  }

  private RecordingResponse upload(
      MutationReportStorageService storage, String branch, String name, byte[] state)
      throws Exception {
    return call(action(storage, UPLOAD), request(scanner("proj"), "proj", branch, name, state));
  }

  private RecordingResponse download(
      MutationReportStorageService storage, String branch, String name) throws Exception {
    return call(action(storage, DOWNLOAD), request(scanner("proj"), "proj", branch, name, null));
  }

  private List<Path> storedFiles() throws IOException {
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(Files::isRegularFile).toList();
    }
  }

  private static String sha256(byte[] content) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
  }

  private static JsonNode json(RecordingResponse response) throws IOException {
    return new ObjectMapper().readTree(response.body());
  }

  @Test
  void definesTheStateActions() {
    WebService.Action upload = action(new MutationReportStorageService(), UPLOAD);
    WebService.Action download = action(new MutationReportStorageService(), DOWNLOAD);

    assertNotNull(upload);
    assertTrue(upload.isPost());
    assertTrue(upload.param("projectKey").isRequired());
    assertFalse(upload.param("branch").isRequired());
    assertTrue(upload.param("name").isRequired());
    assertTrue(upload.param("state").isRequired());
    assertNotNull(download);
    assertFalse(download.isPost());
    assertTrue(download.param("projectKey").isRequired());
    assertFalse(download.param("branch").isRequired());
    assertTrue(download.param("name").isRequired());
    assertNull(download.param("state"));
    assertNotNull(download.responseExample());
  }

  // --- authorization -------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {UPLOAD, DOWNLOAD})
  void answersUnauthorizedToAnAnonymousCallerBeforeTouchingStorage(String key) throws Exception {
    MutationReportStorageService storage = mock(MutationReportStorageService.class);
    Request request = request(anonymous(), "proj", null, "s.json", new byte[] {1});

    RecordingResponse response = call(action(storage, key), request);

    assertEquals(401, response.status());
    assertEquals("text/plain", response.mediaType());
    org.mockito.Mockito.verifyNoInteractions(storage);
    verify(request, never()).paramAsInputStream("state");
  }

  @ParameterizedTest
  @ValueSource(strings = {UPLOAD, DOWNLOAD})
  void answersForbiddenForAForeignProject(String key) throws Exception {
    MutationReportStorageService storage = mock(MutationReportStorageService.class);
    Request request = request(scanner("proj"), "foreign", null, "s.json", new byte[] {1});

    RecordingResponse response = call(action(storage, key), request);

    assertEquals(403, response.status());
    assertEquals("Forbidden", response.body());
    org.mockito.Mockito.verifyNoInteractions(storage);
    verify(request, never()).paramAsInputStream("state");
  }

  @ParameterizedTest
  @ValueSource(strings = {UPLOAD, DOWNLOAD})
  void answersForbiddenWhenTheProbeFails(String key) throws Exception {
    MutationReportStorageService storage = mock(MutationReportStorageService.class);
    Request request = request(failingProbe(), "proj", null, "s.json", new byte[] {1});

    RecordingResponse response = call(action(storage, key), request);

    assertEquals(403, response.status());
    org.mockito.Mockito.verifyNoInteractions(storage);
  }

  @Test
  void aForeignProjectCannotReadAnotherProjectsState() throws Exception {
    MutationReportStorageService storage = storage(1024);
    assertEquals(200, statusOf(upload(storage, null, "s.json", "secret".getBytes())));

    RecordingResponse response =
        call(action(storage, DOWNLOAD), request(scanner("other"), "proj", null, "s.json", null));

    assertEquals(403, response.status());
    assertFalse(response.body().contains("secret"));
  }

  @Test
  void answersOkToACallerWhoMayScanTheProject() throws Exception {
    MutationReportStorageService storage = storage(1024);

    assertEquals(200, statusOf(upload(storage, null, "s.json", "x".getBytes())));
    assertEquals(200, statusOf(download(storage, null, "s.json")));
  }

  // --- validation ----------------------------------------------------------

  @ParameterizedTest
  @ValueSource(
      strings = {
        "../escape",
        "..",
        ".hidden",
        "a/b",
        "a\\b",
        "näme",
        "01234567890123456789012345678901234567890123456789012345678901234"
      })
  void refusesAnInvalidNameWithBadRequest(String name) throws Exception {
    MutationReportStorageService storage = storage(1024);

    RecordingResponse up = upload(storage, null, name, "x".getBytes());
    RecordingResponse down = download(storage, null, name);

    assertEquals(400, up.status());
    assertEquals("text/plain", up.mediaType());
    assertTrue(up.body().startsWith("Bad Request: "), up.body());
    assertEquals(400, down.status());
    assertEquals(List.of(), storedFiles());
  }

  @Test
  void refusesAnEmptyNameWithBadRequest() throws Exception {
    assertEquals(400, upload(storage(1024), null, "", "x".getBytes()).status());
  }

  @ParameterizedTest
  @ValueSource(strings = {".", "..", "..."})
  void refusesABranchThatWouldLeaveTheProjectWithBadRequest(String branch) throws Exception {
    MutationReportStorageService storage = storage(1024);

    assertEquals(400, upload(storage, branch, "s.json", "x".getBytes()).status());
    assertEquals(400, download(storage, branch, "s.json").status());
    assertEquals(List.of(), storedFiles());
  }

  @ParameterizedTest
  @ValueSource(strings = {"a\uD800", "\uDC00", "x\uD83D"})
  void refusesABranchWithALoneSurrogateWithBadRequest(String branch) throws Exception {
    MutationReportStorageService storage = storage(1024);
    assertEquals(
        200,
        statusOf(upload(storage, branch.replaceAll("\\p{Cs}", "?"), "s.json", "x".getBytes())));
    List<Path> before = storedFiles();

    RecordingResponse up = upload(storage, branch, "s.json", "y".getBytes());

    assertEquals(400, up.status());
    assertTrue(up.body().startsWith("Bad Request: "), up.body());
    assertEquals(400, download(storage, branch, "s.json").status());
    assertEquals(before, storedFiles());
  }

  @Test
  void keepsATraversalBranchInsideTheProjectDirectory() throws Exception {
    MutationReportStorageService storage = storage(1024);

    assertEquals(200, statusOf(upload(storage, "../../x", "s.json", "x".getBytes())));

    assertEquals(
        List.of(
            root.resolve("@mutation-state")
                .resolve("proj")
                .resolve(".._2f.._2fx")
                .resolve("s.json")),
        storedFiles());
  }

  @Test
  void refusesAnUploadWithoutStatePart() throws Exception {
    MutationReportStorageService storage = storage(1024);
    Request request = request(scanner("proj"), "proj", null, "s.json", null);
    when(request.paramAsInputStream("state")).thenReturn(null);

    RecordingResponse response = call(action(storage, UPLOAD), request);

    assertEquals(400, response.status());
    assertEquals(List.of(), storedFiles());
  }

  // --- size limit ----------------------------------------------------------

  @Test
  void storesAStateExactlyAtTheLimit() throws Exception {
    MutationReportStorageService storage = storage(32);

    RecordingResponse response = upload(storage, null, "s.json", new byte[32]);

    assertEquals(200, statusOf(response));
    assertEquals(32, json(response).get("size").asLong());
  }

  @Test
  void refusesAStateOneByteAboveTheLimitWith413AndLeavesNothing() throws Exception {
    MutationReportStorageService storage = storage(32);

    RecordingResponse response = upload(storage, null, "s.json", new byte[33]);

    assertEquals(413, response.status());
    assertEquals("text/plain", response.mediaType());
    assertTrue(response.body().contains("32"), response.body());
    assertEquals(List.of(), storedFiles());
    assertEquals(404, download(storage, null, "s.json").status());
  }

  @Test
  void aRefusedOversizedUploadKeepsThePreviousState() throws Exception {
    MutationReportStorageService storage = storage(32);
    upload(storage, null, "s.json", "previous".getBytes());

    assertEquals(413, upload(storage, null, "s.json", new byte[33]).status());

    assertArrayEquals("previous".getBytes(), download(storage, null, "s.json").bodyBytes());
  }

  @Test
  void answersPayloadTooLargeNamingTheLimitWhenTheProjectQuotaIsFull() throws Exception {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    when(config.getInt("chillcode.mutation.state.maxFilesPerProject")).thenReturn(Optional.of(1));
    MutationReportStorageService storage = new MutationReportStorageService(config);
    assertEquals(200, statusOf(upload(storage, "main", "a.json", new byte[] {1})));

    RecordingResponse response = upload(storage, "develop", "b.json", new byte[] {2});

    assertEquals(413, response.status());
    assertEquals("text/plain", response.mediaType());
    assertTrue(response.body().contains("limit of 1 files"), response.body());
    assertEquals(1, storedFiles().size());
    assertEquals(200, statusOf(upload(storage, "main", "a.json", new byte[] {3, 4})));
  }

  @Test
  void aDownloadMarksTheStateAsUsed() throws Exception {
    MutationReportStorageService storage = storage(1024);
    upload(storage, null, "s.json", new byte[] {1});
    Path file = root.resolve("@mutation-state/proj/main/s.json");
    java.nio.file.attribute.FileTime old =
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 86_400_000L * 90);
    Files.setLastModifiedTime(file, old);

    assertEquals(200, statusOf(download(storage, null, "s.json")));

    assertTrue(Files.getLastModifiedTime(file).compareTo(old) > 0);
  }

  // --- storage semantics ---------------------------------------------------

  @Test
  void roundTripsABinaryStateByteForByteWithItsDigest() throws Exception {
    MutationReportStorageService storage = storage(1024);
    byte[] content = new byte[256];
    for (int i = 0; i < content.length; i++) {
      content[i] = (byte) i;
    }
    byte[] payload = new byte[content.length + 4];
    System.arraycopy(content, 0, payload, 0, content.length);
    // Invalid UTF-8 (lone continuation byte, truncated sequence) and a trailing NUL.
    payload[256] = (byte) 0x80;
    payload[257] = (byte) 0xC3;
    payload[258] = 0x28;
    payload[259] = 0x00;

    RecordingResponse up = upload(storage, "feature/x", "pit-history.bin", payload);
    RecordingResponse down = download(storage, "feature/x", "pit-history.bin");

    assertEquals(200, statusOf(up));
    JsonNode stored = json(up);
    assertEquals("proj", stored.get("projectKey").asText());
    assertEquals("feature/x", stored.get("branch").asText());
    assertEquals("pit-history.bin", stored.get("name").asText());
    assertEquals(payload.length, stored.get("size").asLong());
    assertEquals(sha256(payload), stored.get("sha256").asText());
    assertNotNull(java.time.Instant.parse(stored.get("updatedAt").asText()));
    assertEquals(
        Set.of("projectKey", "branch", "name", "size", "sha256", "updatedAt"),
        toSet(stored.fieldNames()));

    assertEquals(200, statusOf(down));
    assertEquals("application/octet-stream", down.mediaType());
    assertArrayEquals(payload, down.bodyBytes());
    assertEquals(sha256(payload), down.getHeader("X-Content-SHA256"));
  }

  private static Set<String> toSet(java.util.Iterator<String> names) {
    Set<String> set = new java.util.HashSet<>();
    names.forEachRemaining(set::add);
    return set;
  }

  @Test
  void defaultsAnAbsentBranchToMain() throws Exception {
    MutationReportStorageService storage = storage(1024);

    RecordingResponse up = upload(storage, null, "s.json", "x".getBytes());

    assertEquals("main", json(up).get("branch").asText());
    assertEquals(200, statusOf(download(storage, "main", "s.json")));
    assertEquals(200, statusOf(download(storage, "", "s.json")));
    assertTrue(Files.isRegularFile(root.resolve("@mutation-state/proj/main/s.json")));
  }

  @Test
  void overwritesOnlyTheSameBranchAndName() throws Exception {
    MutationReportStorageService storage = storage(1024);
    upload(storage, "main", "s.json", "main-1".getBytes());
    upload(storage, "feature", "s.json", "feature-1".getBytes());
    upload(storage, "main", "other.json", "other-1".getBytes());

    upload(storage, "main", "s.json", "main-2".getBytes());

    assertArrayEquals("main-2".getBytes(), download(storage, "main", "s.json").bodyBytes());
    assertArrayEquals("feature-1".getBytes(), download(storage, "feature", "s.json").bodyBytes());
    assertArrayEquals("other-1".getBytes(), download(storage, "main", "other.json").bodyBytes());
  }

  @Test
  void answersNotFoundForAnAbsentState() throws Exception {
    MutationReportStorageService storage = storage(1024);
    upload(storage, "main", "s.json", "x".getBytes());

    RecordingResponse other = download(storage, "feature", "s.json");
    RecordingResponse missing = download(storage, "main", "missing.json");

    assertEquals(404, other.status());
    assertEquals("Not Found", other.body());
    assertEquals(404, missing.status());
    assertNull(missing.getHeader("X-Content-SHA256"));
  }

  @Test
  void answersNotFoundWhenTheStateVanishesBeforeItIsRead() throws Exception {
    MutationReportStorageService storage = mock(MutationReportStorageService.class);
    when(storage.findState("proj", "main", "s.json")).thenReturn(root.resolve("gone.json"));

    RecordingResponse response =
        call(action(storage, DOWNLOAD), request(scanner("proj"), "proj", null, "s.json", null));

    assertEquals(404, response.status());
    assertEquals("Not Found", response.body());
  }

  @Test
  void aReportUploadIsNotReadableAsState() throws Exception {
    MutationReportStorageService storage = storage(1024);
    Files.createDirectories(root.resolve("proj/main"));
    Files.write(root.resolve("proj/main/current.json.gz"), new byte[] {1, 2, 3});

    assertEquals(404, download(storage, "main", "current.json.gz").status());
  }

  @Test
  void projectsThatSanitizeAlikeCannotReadEachOthersState() throws Exception {
    MutationReportStorageService storage = storage(1024);
    LocalConnector both = scanner("a:b", "a_b");
    call(action(storage, UPLOAD), request(both, "a:b", null, "s.json", "colon".getBytes()));

    RecordingResponse other =
        call(action(storage, DOWNLOAD), request(both, "a_b", null, "s.json", null));
    RecordingResponse own =
        call(action(storage, DOWNLOAD), request(both, "a:b", null, "s.json", null));

    assertEquals(404, other.status());
    assertArrayEquals("colon".getBytes(), own.bodyBytes());
  }

  @Test
  void branchesThatSanitizeAlikeKeepSeparateState() throws Exception {
    MutationReportStorageService storage = storage(1024);
    upload(storage, "feature/x", "s.json", "slash".getBytes());
    upload(storage, "feature_x", "s.json", "underscore".getBytes());

    assertArrayEquals("slash".getBytes(), download(storage, "feature/x", "s.json").bodyBytes());
    assertArrayEquals(
        "underscore".getBytes(), download(storage, "feature_x", "s.json").bodyBytes());
  }

  @Test
  void answersBadRequestNotAServerErrorForAnOverLongBranch() throws Exception {
    MutationReportStorageService storage = storage(1024);
    String branch = "x".repeat(253) + "/";

    RecordingResponse up = upload(storage, branch, "s.json", "x".getBytes());
    RecordingResponse down = download(storage, branch, "s.json");

    assertEquals(400, up.status());
    assertTrue(up.body().startsWith("Bad Request: "), up.body());
    assertEquals(400, down.status());
    assertEquals(List.of(), storedFiles());
  }

  @Test
  void answersBadRequestNotAServerErrorForAnOverLongProject() throws Exception {
    MutationReportStorageService storage = storage(1024);
    String project = "p".repeat(256);
    LocalConnector connector = scanner(project);

    RecordingResponse up =
        call(action(storage, UPLOAD), request(connector, project, null, "s.json", new byte[] {1}));
    RecordingResponse down =
        call(action(storage, DOWNLOAD), request(connector, project, null, "s.json", null));

    assertEquals(400, up.status());
    assertEquals(400, down.status());
    assertEquals(List.of(), storedFiles());
  }
}
