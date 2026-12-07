package ch.chillcode.sonar.quality.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Response;
import org.sonar.api.utils.text.JsonWriter;
import org.sonar.api.utils.text.XmlWriter;

class ProjectScanPermissionTest {

  private static final String LOGGED_IN = "{\"isLoggedIn\":true,\"login\":\"ci\"}";
  private static final String ANONYMOUS = "{\"isLoggedIn\":false}";

  private static String projects(String... keys) {
    StringBuilder json = new StringBuilder("{\"projects\":[");
    for (int i = 0; i < keys.length; i++) {
      if (i > 0) json.append(',');
      json.append("{\"key\":\"").append(keys[i]).append("\",\"name\":\"N\"}");
    }
    return json.append("]}").toString();
  }

  /**
   * A connector answering users/current with {@code current} and the scan probe via {@code scan}.
   */
  private static LocalConnector connector(
      List<LocalConnector.LocalRequest> calls,
      int currentStatus,
      String current,
      Function<LocalConnector.LocalRequest, LocalConnector.LocalResponse> scan) {
    return request -> {
      calls.add(request);
      if ("api/users/current".equals(request.getPath())) {
        return answer(currentStatus, current);
      }
      if ("api/projects/search_my_scannable_projects".equals(request.getPath())) {
        return scan.apply(request);
      }
      return answer(404, "{}");
    };
  }

  private static LocalConnector scannable(String... keys) {
    return connector(new ArrayList<>(), 200, LOGGED_IN, r -> answer(200, projects(keys)));
  }

  static LocalConnector.LocalResponse answer(int status, String body) {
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

  @Test
  void allowsACallerWhoMayScanTheProject() {
    assertEquals(
        ProjectScanPermission.Result.ALLOWED,
        ProjectScanPermission.check(scannable("other", "proj"), "proj"));
  }

  @Test
  void forbidsAForeignProject() {
    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN,
        ProjectScanPermission.check(scannable("other"), "proj"));
  }

  @Test
  void matchesTheKeyExactlyNotAsSubstringOrIgnoringCase() {
    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN,
        ProjectScanPermission.check(scannable("proj-extra", "xproj", "PROJ", "pro"), "proj"));
  }

  @Test
  void answersUnauthenticatedForAnAnonymousCaller() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector = connector(calls, 200, ANONYMOUS, r -> answer(200, projects("proj")));

    assertEquals(
        ProjectScanPermission.Result.UNAUTHENTICATED,
        ProjectScanPermission.check(connector, "proj"));
    assertEquals(1, calls.size(), "the scan probe is not asked for an anonymous caller");
  }

  @Test
  void answersUnauthenticatedWhenTheIdentityProbeSaysUnauthorized() {
    LocalConnector connector =
        connector(new ArrayList<>(), 401, "{}", r -> answer(200, projects("proj")));

    assertEquals(
        ProjectScanPermission.Result.UNAUTHENTICATED,
        ProjectScanPermission.check(connector, "proj"));
  }

  @ParameterizedTest
  @ValueSource(ints = {403, 500})
  void failsClosedWhenTheIdentityProbeFails(int status) {
    LocalConnector connector =
        connector(new ArrayList<>(), status, LOGGED_IN, r -> answer(200, projects("proj")));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"not json", "{\"isLoggedIn\":\"yes\"}", "[]", ""})
  void failsClosedOnAnUnreadableIdentity(String body) {
    LocalConnector connector =
        connector(new ArrayList<>(), 200, body, r -> answer(200, projects("proj")));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 403, 404, 500})
  void failsClosedWhenTheScanProbeAnswersAnError(int status) {
    LocalConnector connector =
        connector(new ArrayList<>(), 200, LOGGED_IN, r -> answer(status, projects("proj")));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "garbage",
        "{}",
        "{\"projects\":{}}",
        "{\"projects\":[{\"name\":\"proj\"}]}",
        "{\"projects\":[\"proj\"]}",
        "{\"projects\":[{\"key\":5}]}"
      })
  void failsClosedOnAnUnexpectedScanProbeBody(String body) {
    LocalConnector connector = connector(new ArrayList<>(), 200, LOGGED_IN, r -> answer(200, body));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
  }

  @Test
  void failsClosedWhenTheConnectorThrows() {
    LocalConnector connector =
        request -> {
          throw new IllegalStateException("boom");
        };

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
  }

  @Test
  void failsClosedWithoutAConnectorOrProjectKey() {
    assertEquals(ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(null, "p"));
    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(scannable("p"), null));
    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(scannable(""), ""));
    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(scannable(" "), " "));
  }

  @Test
  void asksForTheWholeListBecauseTheSearchMatchesNamesOnly() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    ProjectScanPermission.check(
        connector(calls, 200, LOGGED_IN, r -> answer(200, projects("proj"))), "proj");

    assertEquals(2, calls.size());
    LocalConnector.LocalRequest identity = calls.get(0);
    LocalConnector.LocalRequest scan = calls.get(1);
    assertEquals("api/users/current", identity.getPath());
    assertEquals("GET", identity.getMethod());
    assertEquals("api/projects/search_my_scannable_projects", scan.getPath());
    assertEquals("GET", scan.getMethod());
    assertEquals("application/json", scan.getMediaType());
    assertFalse(scan.hasParam("q"));
    assertNull(scan.getParam("q"));
    assertEquals(List.of(), scan.getMultiParam("q"));
    assertEquals(Map.of(), scan.getParameterMap());
    assertEquals(Optional.empty(), scan.getHeader("Authorization"));
  }

  @Test
  void followsPagingWhenTheServerPagesTheList() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector =
        connector(
            calls,
            200,
            LOGGED_IN,
            r ->
                "2".equals(r.getParam("p"))
                    ? answer(
                        200,
                        "{\"paging\":{\"pageIndex\":2,\"pageSize\":2,\"total\":3},"
                            + "\"projects\":[{\"key\":\"proj\"}]}")
                    : answer(
                        200,
                        "{\"paging\":{\"pageIndex\":1,\"pageSize\":2,\"total\":3},"
                            + "\"projects\":[{\"key\":\"a\"},{\"key\":\"b\"}]}"));

    assertEquals(
        ProjectScanPermission.Result.ALLOWED, ProjectScanPermission.check(connector, "proj"));
    LocalConnector.LocalRequest second = calls.get(2);
    assertTrue(second.hasParam("p"));
    assertEquals(List.of("2"), second.getMultiParam("p"));
    assertEquals("2", second.getParameterMap().get("p")[0]);
  }

  @Test
  void stopsAtTheLastPageWithoutAMatch() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector =
        connector(
            calls,
            200,
            LOGGED_IN,
            r ->
                answer(
                    200,
                    "{\"paging\":{\"total\":2},\"projects\":[{\"key\":\"a\"},{\"key\":\"b\"}]}"));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
    assertEquals(2, calls.size());
  }

  @Test
  void failsClosedOnAnEndlessPagedList() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector =
        connector(
            calls,
            200,
            LOGGED_IN,
            r -> answer(200, "{\"paging\":{\"total\":1000000},\"projects\":[{\"key\":\"a\"}]}"));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
    assertEquals(1 + ProjectScanPermission.MAX_PAGES, calls.size());
  }

  @Test
  void failsClosedOnAnEmptyPageBeforeTheTotal() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector =
        connector(
            calls, 200, LOGGED_IN, r -> answer(200, "{\"paging\":{\"total\":5},\"projects\":[]}"));

    assertEquals(
        ProjectScanPermission.Result.FORBIDDEN, ProjectScanPermission.check(connector, "proj"));
    assertEquals(2, calls.size());
  }

  @Test
  void authorizeLeavesTheResponseUntouchedWhenAllowed() throws IOException {
    TextResponse response = new TextResponse();

    assertTrue(ProjectScanPermission.authorize(scannable("proj"), response, "proj"));
    assertNull(response.status);
    assertEquals(0, response.body.size());
  }

  @Test
  void authorizeAnswersForbiddenForAForeignProject() throws IOException {
    TextResponse response = new TextResponse();

    assertFalse(ProjectScanPermission.authorize(scannable("other"), response, "proj"));
    assertEquals(403, response.status);
    assertEquals("text/plain", response.mediaType);
    assertEquals("Forbidden", response.body.toString(StandardCharsets.UTF_8));
  }

  @Test
  void authorizeAnswersUnauthorizedForAnAnonymousCaller() throws IOException {
    TextResponse response = new TextResponse();
    LocalConnector connector =
        connector(new ArrayList<>(), 200, ANONYMOUS, r -> answer(200, projects("proj")));

    assertFalse(ProjectScanPermission.authorize(connector, response, "proj"));
    assertEquals(401, response.status);
    assertEquals("text/plain", response.mediaType);
    assertEquals("Unauthorized", response.body.toString(StandardCharsets.UTF_8));
  }

  /** Records a text answer; everything else is unsupported. */
  private static final class TextResponse implements Response, Response.Stream {
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private Integer status;
    private String mediaType;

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
      throw new UnsupportedOperationException();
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
      throw new UnsupportedOperationException();
    }

    @Override
    public Collection<String> getHeaderNames() {
      throw new UnsupportedOperationException();
    }

    @Override
    public String getHeader(String name) {
      throw new UnsupportedOperationException();
    }
  }
}
