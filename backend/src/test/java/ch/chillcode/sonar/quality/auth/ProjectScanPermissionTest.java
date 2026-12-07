package ch.chillcode.sonar.quality.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.chillcode.sonar.quality.auth.ProjectScanPermission.Result;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

  @Test
  void allowsACallerTheScannerEndpointAcceptsForTheProject() {
    assertEquals(
        Result.ALLOWED, ProjectScanPermission.check(connector(200, LOGGED_IN, 200), "project"));
  }

  @Test
  void asksAboutTheCallerFirstAndThenTheScannerEndpointForExactlyThatProject() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    LocalConnector connector =
        call -> {
          calls.add(call);
          return "api/users/current".equals(call.getPath())
              ? answer(200, LOGGED_IN)
              : answer(200, "{}");
        };

    ProjectScanPermission.check(connector, "my:project");

    assertEquals(2, calls.size());
    assertEquals("api/users/current", calls.get(0).getPath());
    assertEquals("GET", calls.get(0).getMethod());
    assertFalse(calls.get(0).getHeader("Authorization").isPresent());
    LocalConnector.LocalRequest probe = calls.get(1);
    assertEquals("batch/project", probe.getPath());
    assertEquals("GET", probe.getMethod());
    assertEquals("application/json", probe.getMediaType());
    assertTrue(probe.hasParam("key"));
    assertFalse(probe.hasParam("branch"));
    assertEquals("my:project", probe.getParam("key"));
    assertNull(probe.getParam("branch"));
    assertEquals(List.of("my:project"), probe.getMultiParam("key"));
    assertEquals(List.of(), probe.getMultiParam("branch"));
    assertEquals(1, probe.getParameterMap().size());
    assertEquals("my:project", probe.getParameterMap().get("key")[0]);
    assertEquals(Optional.empty(), probe.getHeader("Authorization"));
    assertEquals(Map.of(), calls.get(0).getParameterMap());
  }

  @Test
  void treatsAnAnonymousCallerAsUnauthenticated() {
    assertEquals(
        Result.UNAUTHENTICATED,
        ProjectScanPermission.check(connector(200, ANONYMOUS, 200), "project"));
  }

  @Test
  void treatsARejectedCredentialAsUnauthenticated() {
    assertEquals(
        Result.UNAUTHENTICATED, ProjectScanPermission.check(connector(401, "", 200), "project"));
  }

  @ParameterizedTest
  @ValueSource(ints = {403, 404, 400, 500, 201, 302})
  void forbidsEveryOtherScannerAnswer(int probeStatus) {
    assertEquals(
        Result.FORBIDDEN,
        ProjectScanPermission.check(connector(200, LOGGED_IN, probeStatus), "project"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "not json", "[]", "{}", "{\"isLoggedIn\":\"true\"}"})
  void forbidsWhenTheIdentityAnswerIsUnreadable(String body) {
    assertEquals(
        Result.FORBIDDEN, ProjectScanPermission.check(connector(200, body, 200), "project"));
  }

  @Test
  void forbidsWhenTheIdentityCallFails() {
    assertEquals(
        Result.FORBIDDEN, ProjectScanPermission.check(connector(500, LOGGED_IN, 200), "project"));
  }

  @Test
  void forbidsWhenTheProbeThrows() {
    LocalConnector connector =
        call -> {
          if ("batch/project".equals(call.getPath())) {
            throw new IllegalStateException("boom");
          }
          return answer(200, LOGGED_IN);
        };

    assertEquals(Result.FORBIDDEN, ProjectScanPermission.check(connector, "project"));
  }

  @Test
  void forbidsWhenTheIdentityCallThrows() {
    LocalConnector connector =
        call -> {
          throw new IllegalStateException("boom");
        };

    assertEquals(Result.FORBIDDEN, ProjectScanPermission.check(connector, "project"));
  }

  @Test
  void forbidsWithoutAConnector() {
    assertEquals(Result.FORBIDDEN, ProjectScanPermission.check(null, "project"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " "})
  void forbidsABlankProjectKeyWithoutProbing(String projectKey) {
    List<String> paths = new ArrayList<>();
    LocalConnector connector =
        call -> {
          paths.add(call.getPath());
          return answer(200, LOGGED_IN);
        };

    assertEquals(Result.FORBIDDEN, ProjectScanPermission.check(connector, projectKey));
    assertFalse(paths.contains("batch/project"));
  }

  @Test
  void forbidsANullProjectKey() {
    assertEquals(
        Result.FORBIDDEN, ProjectScanPermission.check(connector(200, LOGGED_IN, 200), null));
  }

  @Test
  void authorizeWritesNothingWhenAllowed() throws IOException {
    TextResponse response = new TextResponse();

    assertTrue(ProjectScanPermission.authorize(connector(200, LOGGED_IN, 200), response, "p"));
    assertNull(response.status);
    assertEquals("", response.body());
  }

  @Test
  void authorizeAnswers401ForAnAnonymousCaller() throws IOException {
    TextResponse response = new TextResponse();

    assertFalse(ProjectScanPermission.authorize(connector(200, ANONYMOUS, 200), response, "p"));
    assertEquals(401, response.status);
    assertEquals("text/plain", response.mediaType);
    assertEquals("Unauthorized", response.body());
  }

  @Test
  void authorizeAnswers403WithoutExecuteAnalysis() throws IOException {
    TextResponse response = new TextResponse();

    assertFalse(ProjectScanPermission.authorize(connector(200, LOGGED_IN, 403), response, "p"));
    assertEquals(403, response.status);
    assertEquals("text/plain", response.mediaType);
    assertEquals("Forbidden", response.body());
  }

  /** Identity call answers {@code meStatus}/{@code meBody}; the probe answers {@code probe}. */
  static LocalConnector connector(int meStatus, String meBody, int probe) {
    return call ->
        "api/users/current".equals(call.getPath()) ? answer(meStatus, meBody) : answer(probe, "{}");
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

  /** Records status, media type and body; everything else is unused here. */
  static final class TextResponse implements Response, Response.Stream {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    Integer status;
    String mediaType;

    String body() {
      return out.toString(StandardCharsets.UTF_8);
    }

    @Override
    public Stream stream() {
      return this;
    }

    @Override
    public Stream setMediaType(String s) {
      mediaType = s;
      return this;
    }

    @Override
    public Stream setStatus(int i) {
      status = i;
      return this;
    }

    @Override
    public OutputStream output() {
      return out;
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
