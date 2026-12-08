package ch.chillcode.sonar.quality.mutation.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport;
import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.WebService;

class MutationWebServiceTest {

  @Test
  void readsAReportAtTheConfiguredLimit() throws IOException {
    byte[] report = "12345".getBytes();

    assertArrayEquals(
        report, MutationWebService.readLimited(new ByteArrayInputStream(report), report.length));
  }

  @Test
  void loadsTokenFromASwarmSecretFile() throws IOException {
    Path tokenFile = Files.createTempFile("mutation-upload-token", ".txt");
    try {
      Files.writeString(tokenFile, "token-value\n");

      assertEquals("token-value", MutationWebService.readUploadToken(tokenFile));
    } finally {
      Files.deleteIfExists(tokenFile);
    }
  }

  @Test
  void failsClosedWhenTheSwarmSecretFileIsMissing() {
    assertNull(MutationWebService.readUploadToken(Path.of("/missing/mutation-upload-token")));
  }

  @Test
  void letsACallerWhoMayBrowseTheProjectRead() throws IOException {
    RecordingResponse response = new RecordingResponse();

    assertTrue(
        MutationWebService.authorizeProjectRead(connectorAnswering(200), response, "project"));
    assertNull(response.status());
    assertEquals("", response.body());
  }

  @Test
  void answersNotFoundToACallerWhoMayNotBrowseTheProject() throws IOException {
    RecordingResponse response = new RecordingResponse();

    assertFalse(
        MutationWebService.authorizeProjectRead(
            connectorAnswering(403), response, "private-project"));
    assertEquals(404, response.status());
    assertEquals("text/plain", response.mediaType());
    assertEquals("Not Found", response.body());
  }

  @Test
  void asksSonarQubeAboutTheProjectItWasGiven() throws IOException {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector =
        call -> {
          calls.add(call);
          return answer(200);
        };

    MutationWebService.authorizeProjectRead(connector, new RecordingResponse(), "project");

    assertEquals(1, calls.size());
    assertEquals("api/components/show", calls.get(0).getPath());
    assertEquals("project", calls.get(0).getParam("component"));
  }

  /** A connector whose every local call answers {@code status}. */
  private static LocalConnector connectorAnswering(int status) {
    return connectorAnswering(status, "");
  }

  private static LocalConnector connectorAnswering(int status, String body) {
    return call -> answer(status, body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static LocalConnector.LocalResponse answer(int status) {
    return answer(status, new byte[0]);
  }

  private static LocalConnector.LocalResponse answer(int status, byte[] bytes) {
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

  @ParameterizedTest
  @ValueSource(
      strings = {"download.json", "summary.json", "status.json", "badge.svg", "state_download.txt"})
  void shipsAResponseExampleForEveryReadAction(String name) {
    assertNotNull(MutationWebService.example(name));
  }

  @Test
  void definesControllerAndActions() {
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), new MutationReportStorageService());
    WebService.Context context = new WebService.Context();
    service.define(context);

    WebService.Controller controller = context.controller("api/chillcode_mutation");
    assertNotNull(controller);
    assertEquals("ChillCode Mutation Testing API", controller.description());
    assertEquals("1.0", controller.since());

    assertNotNull(controller.action("upload"));
    assertTrue(controller.action("upload").isPost());
    assertNotNull(controller.action("upload").param("projectKey"));
    assertNotNull(controller.action("upload").param("branch"));
    assertNotNull(controller.action("upload").param("report"));

    assertNotNull(controller.action("download"));
    assertNotNull(controller.action("summary"));
    assertNotNull(controller.action("status"));
    assertNotNull(controller.action("delete"));
    assertTrue(controller.action("delete").isPost());
    assertNotNull(controller.action("badge"));
  }

  @Test
  void handlesStatusAction() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret");
    WebService.Context context = new WebService.Context();
    service.define(context);

    WebService.Action statusAction = context.controller("api/chillcode_mutation").action("status");

    // Case 1: No report
    Request req1 = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req1.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(req1.param("branch")).thenReturn(null);
    org.mockito.Mockito.when(req1.localConnector()).thenReturn(connectorAnswering(200));

    RecordingResponse res1 = new RecordingResponse();
    statusAction.handler().handle(req1, res1);
    assertTrue(res1.body().contains("\"hasReport\":false"));
    assertTrue(res1.body().contains("\"projectKey\":\"proj1\""));

    // Case 2: Has report
    NormalizedMutationReport report = new NormalizedMutationReport();
    NormalizedMutationReport.MutationSummary summary =
        new NormalizedMutationReport.MutationSummary();
    summary.setScore(75.5);
    summary.setTotal(40);
    report.setSummary(summary);
    org.mockito.Mockito.when(storage.loadReport("proj1", "main")).thenReturn(report);

    RecordingResponse res2 = new RecordingResponse();
    statusAction.handler().handle(req1, res2);
    assertTrue(res2.body().contains("\"hasReport\":true"));
    assertTrue(res2.body().contains("\"mutationScore\":75.5"));
    assertTrue(res2.body().contains("\"totalMutants\":40"));

    org.mockito.Mockito.when(req1.param("branch")).thenReturn("");
    RecordingResponse emptyBranchResponse = new RecordingResponse();
    statusAction.handler().handle(req1, emptyBranchResponse);
    org.mockito.Mockito.verify(storage, org.mockito.Mockito.times(3)).loadReport("proj1", "main");
  }

  @Test
  void handlesSummaryAction() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret");
    WebService.Context context = new WebService.Context();
    service.define(context);

    WebService.Action summaryAction =
        context.controller("api/chillcode_mutation").action("summary");

    Request req = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(req.param("branch")).thenReturn("main");
    org.mockito.Mockito.when(req.localConnector()).thenReturn(connectorAnswering(200));

    // Case 1: No report
    RecordingResponse res1 = new RecordingResponse();
    summaryAction.handler().handle(req, res1);
    assertTrue(res1.body().contains("\"hasReport\":false"));

    // Case 2: With report
    NormalizedMutationReport report = new NormalizedMutationReport();
    report.setTool("pitest");
    report.setLanguage("java");
    NormalizedMutationReport.MutationSummary summary =
        new NormalizedMutationReport.MutationSummary();
    summary.setScore(90.0);
    summary.setTotal(20);
    summary.setKilled(18);
    summary.setSurvived(2);
    summary.setNoCoverage(0);
    summary.setTimeout(0);
    summary.setIgnored(0);
    report.setSummary(summary);
    org.mockito.Mockito.when(storage.loadToolReports("proj1", "main"))
        .thenReturn(
            List.of(
                new MutationReportStorageService.ToolReport(
                    "pitest-java", report, java.time.Instant.EPOCH)));

    RecordingResponse res2 = new RecordingResponse();
    summaryAction.handler().handle(req, res2);
    assertTrue(res2.body().contains("\"hasReport\":true"));
    assertTrue(res2.body().contains("\"projectKey\":\"proj1\""));
    assertTrue(res2.body().contains("\"mutationScore\":90.0"));
    assertTrue(res2.body().contains("\"tool\":\"pitest\""));
  }

  @Test
  void handlesDeleteAction() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    WebService.Context context = new WebService.Context();
    service.define(context);

    WebService.Action deleteAction = context.controller("api/chillcode_mutation").action("delete");

    // Case 1: Unauthorized
    Request req1 = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req1.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer wrong"));
    RecordingResponse res1 = new RecordingResponse();
    deleteAction.handler().handle(req1, res1);
    assertEquals(403, res1.status());

    // Case 2: Authorized
    Request req2 = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req2.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer secret-token"));
    org.mockito.Mockito.when(req2.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(req2.param("branch")).thenReturn("main");

    RecordingResponse res2 = new RecordingResponse();
    deleteAction.handler().handle(req2, res2);
    assertTrue(res2.body().contains("\"status\":\"deleted\""));
    assertTrue(res2.body().contains("\"projectKey\":\"proj1\""));
    org.mockito.Mockito.verify(storage).deleteReport("proj1", "main");
  }

  @Test
  void handlesUploadAction() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    org.mockito.Mockito.when(storage.getMaxReportSize()).thenReturn(10L * 1024 * 1024);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    WebService.Context context = new WebService.Context();
    service.define(context);

    WebService.Action uploadAction = context.controller("api/chillcode_mutation").action("upload");

    Request req = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer secret-token"));
    org.mockito.Mockito.when(req.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(req.param("branch")).thenReturn("main");

    // Prepare gzipped report
    String xml = "<mutations></mutations>";
    java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
    try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(baos)) {
      gos.write(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    org.mockito.Mockito.when(req.paramAsInputStream("report"))
        .thenReturn(new ByteArrayInputStream(baos.toByteArray()));

    RecordingResponse res = new RecordingResponse();
    uploadAction.handler().handle(req, res);
    assertTrue(res.body().contains("\"status\":\"ok\""));
    assertTrue(res.body().contains("\"projectKey\":\"proj1\""));
    assertTrue(res.body().contains("\"branch\":\"main\""));
    org.mockito.Mockito.verify(storage)
        .storeReport(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "95.0, #4c1",
    "90.0, #4c1",
    "89.9, #97CA00",
    "80.0, #97CA00",
    "75.0, #97CA00",
    "74.9, #dfb317",
    "65.0, #dfb317",
    "60.0, #dfb317",
    "59.9, #fe7d37",
    "45.0, #fe7d37",
    "40.0, #fe7d37",
    "39.9, #e05d44",
    "20.0, #e05d44"
  })
  void rendersBadgeWithTheScoreBandColor(double score, String color) throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    NormalizedMutationReport report = new NormalizedMutationReport();
    NormalizedMutationReport.MutationSummary summary =
        new NormalizedMutationReport.MutationSummary();
    summary.setScore(score);
    report.setSummary(summary);
    org.mockito.Mockito.when(storage.loadReport("proj1", "main")).thenReturn(report);

    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    WebService.Context context = new WebService.Context();
    service.define(context);
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.mandatoryParam("projectKey")).thenReturn("proj1");
    RecordingResponse response = new RecordingResponse();

    context
        .controller("api/chillcode_mutation")
        .action("badge")
        .handler()
        .handle(request, response);

    assertEquals(200, response.status());
    assertEquals("image/svg+xml", response.mediaType());
    assertTrue(response.body().contains("mutation score: " + String.format("%.1f%%", score)));
    assertTrue(response.body().contains("fill=\"" + color + "\""));
  }

  @Test
  void rendersInactiveBadgeWhenReportDoesNotExist() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    WebService.Context context = new WebService.Context();
    service.define(context);
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.mandatoryParam("projectKey")).thenReturn("proj1");
    RecordingResponse response = new RecordingResponse();

    context
        .controller("api/chillcode_mutation")
        .action("badge")
        .handler()
        .handle(request, response);

    assertTrue(response.body().contains("no report"));
    assertTrue(response.body().contains("fill=\"#9f9f9f\""));
    org.mockito.Mockito.verify(storage).loadReport("proj1", "main");
  }

  @Test
  void handlesDownloadAuthorizationMissingReportAndBranchDefaults() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    WebService.Context context = new WebService.Context();
    service.define(context);
    WebService.Action download = context.controller("api/chillcode_mutation").action("download");

    Request denied = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(denied.mandatoryParam("projectKey")).thenReturn("private");
    org.mockito.Mockito.when(denied.localConnector()).thenReturn(connectorAnswering(403));
    RecordingResponse deniedResponse = new RecordingResponse();
    download.handler().handle(denied, deniedResponse);
    assertEquals(404, deniedResponse.status());

    Request missing = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(missing.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(missing.param("branch")).thenReturn("");
    org.mockito.Mockito.when(missing.localConnector()).thenReturn(connectorAnswering(200));
    RecordingResponse missingResponse = new RecordingResponse();
    download.handler().handle(missing, missingResponse);
    assertEquals(404, missingResponse.status());
    org.mockito.Mockito.verify(storage).loadReport("proj1", "main");

    NormalizedMutationReport report = new NormalizedMutationReport();
    org.mockito.Mockito.when(storage.loadReport("proj1", "feature")).thenReturn(report);
    Request found = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(found.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(found.param("branch")).thenReturn("feature");
    org.mockito.Mockito.when(found.localConnector()).thenReturn(connectorAnswering(200));
    RecordingResponse foundResponse = new RecordingResponse();
    download.handler().handle(found, foundResponse);
    assertEquals(200, foundResponse.status());
    assertEquals("application/json", foundResponse.mediaType());
    assertTrue(foundResponse.body().contains("\"project\""));
  }

  @Test
  void rejectsAReportAboveTheConfiguredLimit() {
    byte[] report = "123456".getBytes();

    assertThrows(
        IOException.class,
        () -> MutationWebService.readLimited(new ByteArrayInputStream(report), report.length - 1));
  }

  @Test
  void validatesSonarTokenSuccessfully() {
    LocalConnector connector = connectorAnswering(200, "{\"isLoggedIn\":true}");
    assertTrue(MutationWebService.isValidSonarToken(connector, "Bearer squ_valid_token"));
  }

  @Test
  void rejectsInvalidSonarToken() {
    LocalConnector connector = connectorAnswering(200, "{\"isLoggedIn\":false}");
    assertFalse(MutationWebService.isValidSonarToken(connector, "Bearer squ_invalid_token"));
  }

  @Test
  void rejectsSonarTokenOnNon200Response() {
    LocalConnector connector = connectorAnswering(401, "{\"isLoggedIn\":false}");
    assertFalse(MutationWebService.isValidSonarToken(connector, "Bearer squ_token"));
  }

  @Test
  void handlesExceptionDuringTokenValidationSafely() {
    LocalConnector throwingConnector =
        call -> {
          throw new RuntimeException("connection error");
        };
    assertFalse(MutationWebService.isValidSonarToken(throwingConnector, "Bearer squ_token"));
    assertFalse(MutationWebService.isValidSonarToken(null, "Bearer squ_token"));
    assertFalse(MutationWebService.isValidSonarToken(connectorAnswering(200), null));
    assertFalse(MutationWebService.isValidSonarToken(connectorAnswering(200), "   "));
  }

  @Test
  void authorizesMutationWriteWithValidSonarToken() throws IOException {
    MutationWebService service =
        new MutationWebService(
            new MutationReportParser(), new MutationReportStorageService(), "configured-secret");

    Request req = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer squ_sonar_token"));
    org.mockito.Mockito.when(req.localConnector())
        .thenReturn(connectorAnswering(200, "{\"isLoggedIn\":true}"));

    RecordingResponse res = new RecordingResponse();
    assertTrue(service.authorizeMutationWrite(req, res));
    assertNull(res.status());
  }

  @Test
  void authorizesMutationWriteWithValidSonarTokenWhenNoSecretConfigured() throws IOException {
    MutationWebService service =
        new MutationWebService(
            new MutationReportParser(), new MutationReportStorageService(), null);

    Request req = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer squ_sonar_token"));
    org.mockito.Mockito.when(req.localConnector())
        .thenReturn(connectorAnswering(200, "{\"isLoggedIn\":true}"));

    RecordingResponse res = new RecordingResponse();
    assertTrue(service.authorizeMutationWrite(req, res));
    assertNull(res.status());
  }

  @Test
  void rejectsMutationWriteWithInvalidTokenWhenSecretConfigured() throws IOException {
    MutationWebService service =
        new MutationWebService(
            new MutationReportParser(), new MutationReportStorageService(), "configured-secret");

    Request req = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer invalid_token"));
    org.mockito.Mockito.when(req.localConnector())
        .thenReturn(connectorAnswering(200, "{\"isLoggedIn\":false}"));

    RecordingResponse res = new RecordingResponse();
    assertFalse(service.authorizeMutationWrite(req, res));
    assertEquals(403, res.status());
  }

  @Test
  void answersNotConfiguredWhenNoSecretAndInvalidToken() throws IOException {
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), new MutationReportStorageService(), "");

    Request req = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(req.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer invalid_token"));
    org.mockito.Mockito.when(req.localConnector())
        .thenReturn(connectorAnswering(200, "{\"isLoggedIn\":false}"));

    RecordingResponse res = new RecordingResponse();
    assertFalse(service.authorizeMutationWrite(req, res));
    assertEquals(503, res.status());
  }

  @Test
  void readsAnEmptySecretFileAsNoToken() throws IOException {
    Path tokenFile = Files.createTempFile("mutation-upload-token", ".txt");
    try {
      Files.writeString(tokenFile, "  \n");

      assertNull(MutationWebService.readUploadToken(tokenFile));
    } finally {
      Files.deleteIfExists(tokenFile);
    }
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource(
      value = {"NULL, main", "'', main", "feature, feature"},
      nullValues = "NULL")
  void defaultsAnAbsentOrEmptyBranchToMain(String given, String expected) {
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.param("branch")).thenReturn(given);

    assertEquals(expected, MutationWebService.branchOf(request));
  }

  @Test
  void answersNotConfiguredToAnAnonymousWriteWithoutSecret() throws IOException {
    MutationWebService service =
        new MutationWebService(
            new MutationReportParser(), new MutationReportStorageService(), null);
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.header("Authorization"))
        .thenReturn(java.util.Optional.empty());

    RecordingResponse response = new RecordingResponse();
    assertFalse(service.authorizeMutationWrite(request, response));

    assertEquals(503, response.status());
    assertEquals("Mutation upload is not configured", response.body());
    // A missing header is never sent to SonarQube for validation.
    org.mockito.Mockito.verify(request, org.mockito.Mockito.never()).localConnector();
  }

  private static WebService.Action action(MutationWebService service, String key) {
    WebService.Context context = new WebService.Context();
    service.define(context);
    return context.controller("api/chillcode_mutation").action(key);
  }

  @ParameterizedTest
  @ValueSource(strings = {"upload", "delete"})
  void refusesAnUnauthorizedWriteBeforeTouchingStorage(String key) throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer wrong"));

    RecordingResponse response = new RecordingResponse();
    action(service, key).handler().handle(request, response);

    assertEquals(403, response.status());
    org.mockito.Mockito.verifyNoInteractions(storage);
    org.mockito.Mockito.verify(request, org.mockito.Mockito.never()).mandatoryParam("projectKey");
  }

  @ParameterizedTest
  @ValueSource(strings = {"summary", "status"})
  void hidesAProjectTheCallerMayNotBrowse(String key) throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.mandatoryParam("projectKey")).thenReturn("private");
    org.mockito.Mockito.when(request.localConnector()).thenReturn(connectorAnswering(403));

    RecordingResponse response = new RecordingResponse();
    action(service, key).handler().handle(request, response);

    assertEquals(404, response.status());
    assertEquals("Not Found", response.body());
    org.mockito.Mockito.verifyNoInteractions(storage);
  }

  @Test
  void answersBadRequestToAnUploadThatIsNotAReport() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    org.mockito.Mockito.when(storage.getMaxReportSize()).thenReturn(1024L);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer secret-token"));
    org.mockito.Mockito.when(request.mandatoryParam("projectKey")).thenReturn("proj1");
    org.mockito.Mockito.when(request.paramAsInputStream("report"))
        .thenReturn(new ByteArrayInputStream("not gzip".getBytes()));

    RecordingResponse response = new RecordingResponse();
    action(service, "upload").handler().handle(request, response);

    assertEquals(400, response.status());
    assertEquals("text/plain", response.mediaType());
    assertTrue(response.body().startsWith("Bad Request: "));
    org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
        .storeReport(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void storesAnUploadUnderTheGivenProjectAndDefaultBranch() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    org.mockito.Mockito.when(storage.getMaxReportSize()).thenReturn(1024L);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer secret-token"));
    org.mockito.Mockito.when(request.mandatoryParam("projectKey")).thenReturn("proj1");
    java.io.ByteArrayOutputStream gzipped = new java.io.ByteArrayOutputStream();
    try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(gzipped)) {
      gos.write("<mutations></mutations>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    org.mockito.Mockito.when(request.paramAsInputStream("report"))
        .thenReturn(new ByteArrayInputStream(gzipped.toByteArray()));

    RecordingResponse response = new RecordingResponse();
    action(service, "upload").handler().handle(request, response);

    org.mockito.ArgumentCaptor<NormalizedMutationReport> stored =
        org.mockito.ArgumentCaptor.forClass(NormalizedMutationReport.class);
    org.mockito.Mockito.verify(storage)
        .storeReport(stored.capture(), org.mockito.ArgumentMatchers.any());
    assertEquals("proj1", stored.getValue().getProject());
    assertEquals("main", stored.getValue().getBranch());
    assertTrue(response.body().contains("\"branch\":\"main\""));
  }

  @Test
  void rejectsAMassTimeoutReportWithAnExplanationAndStoresNothing() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);
    org.mockito.Mockito.when(storage.getMaxReportSize()).thenReturn(10L * 1024 * 1024);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer secret-token"));
    org.mockito.Mockito.when(request.mandatoryParam("projectKey"))
        .thenReturn("development-standards");
    byte[] report =
        ch.chillcode.sonar.quality.mutation.StoredReports.stryker("development-standards");
    java.io.ByteArrayOutputStream gzipped = new java.io.ByteArrayOutputStream();
    try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(gzipped)) {
      gos.write(report);
    }
    org.mockito.Mockito.when(request.paramAsInputStream("report"))
        .thenReturn(new ByteArrayInputStream(gzipped.toByteArray()));

    RecordingResponse response = new RecordingResponse();
    action(service, "upload").handler().handle(request, response);

    assertEquals(422, response.status());
    assertEquals("text/plain", response.mediaType());
    assertEquals(
        "Rejected mutation report for development-standards (main), nothing was stored:"
            + " 6733 timed out and 0 ended in RuntimeError, 88.5 % of the 7606 scored mutants"
            + " (limit 10 % together): a share this high means the test runner overran its"
            + " timeouts or crashed, not that the tests decided the mutants",
        response.body());
    org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
        .storeReport(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  private static RecordingResponse upload(MutationReportStorageService storage, String report)
      throws Exception {
    org.mockito.Mockito.when(storage.getMaxReportSize()).thenReturn(10L * 1024 * 1024);
    MutationWebService service =
        new MutationWebService(new MutationReportParser(), storage, "secret-token");
    Request request = org.mockito.Mockito.mock(Request.class);
    org.mockito.Mockito.when(request.header("Authorization"))
        .thenReturn(java.util.Optional.of("Bearer secret-token"));
    org.mockito.Mockito.when(request.mandatoryParam("projectKey")).thenReturn("proj1");
    java.io.ByteArrayOutputStream gzipped = new java.io.ByteArrayOutputStream();
    try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(gzipped)) {
      gos.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    org.mockito.Mockito.when(request.paramAsInputStream("report"))
        .thenReturn(new ByteArrayInputStream(gzipped.toByteArray()));
    RecordingResponse response = new RecordingResponse();
    action(service, "upload").handler().handle(request, response);
    return response;
  }

  @Test
  void storesTheSummaryRebuiltFromTheMutantsOfANormalizedUpload() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);

    RecordingResponse response =
        upload(
            storage,
            "{\"tool\":\"stryker\",\"summary\":{\"timeout\":50,\"score\":100},\"files\":"
                + "[{\"path\":\"a.ts\",\"mutants\":[{\"status\":\"SURVIVED\"}]}]}");

    org.mockito.ArgumentCaptor<NormalizedMutationReport> stored =
        org.mockito.ArgumentCaptor.forClass(NormalizedMutationReport.class);
    org.mockito.Mockito.verify(storage)
        .storeReport(stored.capture(), org.mockito.ArgumentMatchers.any());
    assertEquals(0, stored.getValue().getSummary().getTimeout());
    assertEquals(0.0, stored.getValue().getSummary().getScore(), 0.001);
    assertTrue(response.body().contains("\"mutationScore\":0.0"), response.body());
  }

  @Test
  void rejectsASummaryOnlyNormalizedUploadAndStoresNothing() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);

    RecordingResponse response =
        upload(
            storage,
            "{\"tool\":\"stryker\",\"summary\":{\"total\":7606,\"timeout\":6733,\"score\":91.9}}");

    assertEquals(422, response.status());
    assertEquals("text/plain", response.mediaType());
    assertEquals(
        "Rejected mutation report for proj1 (main), nothing was stored: the report lists no"
            + " mutants: an upload in the normalized format must carry them, its summary is"
            + " rebuilt from them",
        response.body());
    org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
        .storeReport(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void rejectsAMutantWithoutStatusAsUnprocessableNotAsAServerError() throws Exception {
    MutationReportStorageService storage =
        org.mockito.Mockito.mock(MutationReportStorageService.class);

    RecordingResponse response =
        upload(
            storage, "{\"tool\":\"stryker\",\"summary\":{},\"mutants\":[{\"filePath\":\"a.ts\"}]}");

    assertEquals(422, response.status());
    assertTrue(
        response.body().contains("status outside the documented list (missing 1)"),
        response.body());
    org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
        .storeReport(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }
}
