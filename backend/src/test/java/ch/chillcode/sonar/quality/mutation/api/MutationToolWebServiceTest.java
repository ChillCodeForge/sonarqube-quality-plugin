package ch.chillcode.sonar.quality.mutation.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sonar.api.config.Configuration;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.WebService;

/** The web service over reports stored per tool (#94): same calls, aggregated answers. */
class MutationToolWebServiceTest {

  private static final String PIT =
      "<mutations>"
          + pit("KILLED")
          + pit("KILLED")
          + pit("KILLED")
          + pit("SURVIVED")
          + "</mutations>";

  private static final String STRYKER =
      "{\"schemaVersion\":\"1.0\",\"files\":{\"src/app.ts\":{\"language\":\"typescript\","
          + "\"source\":\"\",\"mutants\":["
          + stryker("1", "Killed")
          + ","
          + stryker("2", "Survived")
          + ","
          + stryker("3", "NoCoverage")
          + "]}}}";

  private static String pit(String status) {
    return "<mutation detected=\"true\" status=\""
        + status
        + "\"><sourceFile>Calc.java</sourceFile><mutatedClass>a.b.Calc</mutatedClass>"
        + "<lineNumber>3</lineNumber><mutator>X</mutator></mutation>";
  }

  private static String stryker(String id, String status) {
    return "{\"id\":\""
        + id
        + "\",\"mutatorName\":\"M\",\"status\":\""
        + status
        + "\",\"location\":{\"start\":{\"line\":1,\"column\":1},\"end\":{\"line\":1,\"column\":2}}}";
  }

  @TempDir Path root;
  private MutationReportStorageService storage;
  private MutationWebService service;

  @BeforeEach
  void setUp() {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    storage = new MutationReportStorageService(config);
    service = new MutationWebService(new MutationReportParser(), storage);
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

  private RecordingResponse upload(String body, String tool) throws Exception {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(LocalConnectors.scanner("proj"));
    when(request.mandatoryParam("projectKey")).thenReturn("proj");
    when(request.param("tool")).thenReturn(tool);
    when(request.paramAsInputStream("report")).thenReturn(new ByteArrayInputStream(gzip(body)));
    RecordingResponse response = new RecordingResponse();
    action("upload").handler().handle(request, response);
    return response;
  }

  private RecordingResponse read(String key) throws Exception {
    Request request = mock(Request.class);
    when(request.mandatoryParam("projectKey")).thenReturn("proj");
    LocalConnector browseAllowed =
        call ->
            new LocalConnector.LocalResponse() {
              @Override
              public int getStatus() {
                return 200;
              }

              @Override
              public String getMediaType() {
                return "application/json";
              }

              @Override
              public byte[] getBytes() {
                return new byte[0];
              }

              @Override
              public java.util.Collection<String> getHeaderNames() {
                return java.util.List.of();
              }

              @Override
              public String getHeader(String name) {
                return null;
              }
            };
    when(request.localConnector()).thenReturn(browseAllowed);
    RecordingResponse response = new RecordingResponse();
    action(key).handler().handle(request, response);
    return response;
  }

  private RecordingResponse delete(String tool) throws Exception {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(LocalConnectors.scanner("proj"));
    when(request.mandatoryParam("projectKey")).thenReturn("proj");
    when(request.param("tool")).thenReturn(tool);
    RecordingResponse response = new RecordingResponse();
    action("delete").handler().handle(request, response);
    return response;
  }

  private static JsonNode json(RecordingResponse response) throws IOException {
    return new ObjectMapper().readTree(response.body());
  }

  @Test
  void twoToolUploadsGiveOneAggregatedSummaryWithAPerToolBreakdown() throws Exception {
    RecordingResponse first = upload(PIT, null);
    RecordingResponse second = upload(STRYKER, null);

    assertEquals("pitest-java", json(first).path("tool").asText(), first.body());
    assertEquals("stryker-typescript", json(second).path("tool").asText(), second.body());

    JsonNode summary = json(read("summary"));
    assertTrue(summary.path("hasReport").asBoolean());
    assertEquals(7, summary.path("totalMutants").asInt());
    assertEquals(4, summary.path("killedMutants").asInt());
    assertEquals(2, summary.path("survivedMutants").asInt());
    assertEquals(1, summary.path("noCoverageMutants").asInt());
    assertEquals(4.0 / 7 * 100, summary.path("mutationScore").asDouble(), 1e-9);
    assertEquals("pitest, stryker", summary.path("tool").asText());

    JsonNode tools = summary.path("tools");
    assertEquals(2, tools.size());
    assertEquals("pitest-java", tools.get(0).path("tool").asText());
    assertEquals("pitest", tools.get(0).path("name").asText());
    assertEquals("java", tools.get(0).path("language").asText());
    assertEquals(4, tools.get(0).path("totalMutants").asInt());
    assertEquals(3, tools.get(0).path("killedMutants").asInt());
    assertEquals(1, tools.get(0).path("survivedMutants").asInt());
    assertEquals(0, tools.get(0).path("noCoverageMutants").asInt());
    assertEquals(0, tools.get(0).path("timeoutMutants").asInt());
    assertEquals(0, tools.get(0).path("ignoredMutants").asInt());
    assertEquals(75.0, tools.get(0).path("mutationScore").asDouble(), 1e-9);
    assertFalse(tools.get(0).path("updatedAt").asText().isEmpty());
    assertEquals("stryker-typescript", tools.get(1).path("tool").asText());
    assertEquals(3, tools.get(1).path("totalMutants").asInt());
  }

  @Test
  void statusDownloadAndBadgeShowTheAggregate() throws Exception {
    upload(PIT, null);
    upload(STRYKER, null);

    assertEquals(7, json(read("status")).path("totalMutants").asInt());
    JsonNode report = json(read("download"));
    assertEquals(7, report.path("summary").path("total").asInt());
    assertEquals(7, report.path("mutants").size());
    assertTrue(read("badge").body().contains("57.1%"));
  }

  /** #100: an upload of a PIT run without mutations replaces the earlier PIT report. */
  @Test
  void anEmptyPitRunLeavesNoStalePitReport() throws Exception {
    upload(PIT, null);
    upload(STRYKER, null);

    RecordingResponse response = upload("<mutations></mutations>", null);

    assertEquals("pitest-java", json(response).path("tool").asText());
    assertEquals(
        java.util.List.of("pitest-java", "stryker-typescript"),
        storage.loadToolReports("proj", "main").stream()
            .map(MutationReportStorageService.ToolReport::tool)
            .toList());
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void anExplicitToolNamesTheStoredReport() throws Exception {
    RecordingResponse response = upload(STRYKER, "frontend");

    assertEquals("frontend", json(response).path("tool").asText());
    assertEquals("frontend", storage.loadToolReports("proj", "main").get(0).tool());
  }

  @Test
  void anInvalidExplicitToolIsABadRequestAndStoresNothing() throws Exception {
    RecordingResponse response = upload(STRYKER, "../etc");

    assertEquals(400, response.status());
    assertEquals("text/plain", response.mediaType());
    assertTrue(response.body().startsWith("Bad Request: "), response.body());
    assertNull(storage.loadReport("proj", "main"));
  }

  @Test
  void deleteWithAToolRemovesOnlyThatTool() throws Exception {
    upload(PIT, null);
    upload(STRYKER, null);

    RecordingResponse response = delete("pitest-java");

    assertEquals("pitest-java", json(response).path("tool").asText());
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void deleteWithoutAToolRemovesEveryTool() throws Exception {
    upload(PIT, null);
    upload(STRYKER, null);

    RecordingResponse response = delete(null);

    assertTrue(json(response).path("tool").isMissingNode(), response.body());
    assertNull(storage.loadReport("proj", "main"));
  }

  @Test
  void deleteWithAnInvalidToolIsABadRequestAndDeletesNothing() throws Exception {
    upload(PIT, null);

    RecordingResponse response = delete("a/b");

    assertEquals(400, response.status());
    assertEquals(4, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void anEmptyToolParameterMeansNoExplicitTool() throws Exception {
    assertEquals("pitest-java", json(upload(PIT, "")).path("tool").asText());
    upload(STRYKER, null);

    assertTrue(json(delete("")).path("tool").isMissingNode());
    assertNull(storage.loadReport("proj", "main"));
  }

  @Test
  void aNewToolBeyondTheCapIsPayloadTooLargeAndStoresNothing() throws Exception {
    for (int i = 1; i <= 8; i++) {
      upload(STRYKER, "t" + i);
    }

    RecordingResponse response = upload(PIT, "t9");

    assertEquals(413, response.status());
    assertEquals("text/plain", response.mediaType());
    assertTrue(response.body().startsWith("Payload Too Large: "), response.body());
    assertEquals(24, storage.loadReport("proj", "main").getSummary().getTotal());
  }

  @Test
  void toolNamesAreAnsweredAndMatchedInLowerCase() throws Exception {
    assertEquals("frontend", json(upload(STRYKER, "FrontEnd")).path("tool").asText());
    upload(PIT, null);

    assertEquals("pitest-java", json(delete("PITest-Java")).path("tool").asText());
    assertEquals(3, storage.loadReport("proj", "main").getSummary().getTotal());
  }
}
