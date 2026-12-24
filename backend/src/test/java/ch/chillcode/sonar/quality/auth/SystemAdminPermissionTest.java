package ch.chillcode.sonar.quality.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.chillcode.sonar.quality.auth.ProjectScanPermission.Result;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Response;
import org.sonar.api.utils.text.JsonWriter;
import org.sonar.api.utils.text.XmlWriter;

class SystemAdminPermissionTest {

  /** The shape the live server answered for the Hermes admin token (read-only GET). */
  private static final String ADMIN =
      "{\"isLoggedIn\":true,\"login\":\"hermes\",\"permissions\":{\"global\":"
          + "[\"admin\",\"gateadmin\",\"profileadmin\",\"provisioning\",\"scan\"]}}";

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

  private static LocalConnector current(int status, String body) {
    return call -> answer(status, body);
  }

  @Test
  void allowsACallerWithTheGlobalAdminPermission() {
    assertEquals(Result.ALLOWED, SystemAdminPermission.check(current(200, ADMIN)));
  }

  @Test
  void asksOnlyAboutTheCallerWithAPlainGet() {
    List<LocalConnector.LocalRequest> calls = new ArrayList<>();
    SystemAdminPermission.check(
        call -> {
          calls.add(call);
          return answer(200, ADMIN);
        });

    assertEquals(1, calls.size());
    assertEquals("api/users/current", calls.get(0).getPath());
    assertEquals("GET", calls.get(0).getMethod());
    assertTrue(calls.get(0).getHeader("Authorization").isEmpty());
  }

  @Test
  void answersUnauthenticatedForAnAnonymousCaller() {
    assertEquals(
        Result.UNAUTHENTICATED,
        SystemAdminPermission.check(current(200, "{\"isLoggedIn\":false}")));
    assertEquals(Result.UNAUTHENTICATED, SystemAdminPermission.check(current(401, "")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // an analysis token: Execute Analysis is not Administer System
        "{\"isLoggedIn\":true,\"permissions\":{\"global\":[\"scan\",\"provisioning\"]}}",
        "{\"isLoggedIn\":true,\"permissions\":{\"global\":[]}}",
        "{\"isLoggedIn\":true,\"permissions\":{\"global\":\"admin\"}}",
        "{\"isLoggedIn\":true,\"permissions\":{\"global\":[[\"admin\"]]}}",
        "{\"isLoggedIn\":true,\"permissions\":{\"global\":[\"Admin\"]}}",
        "{\"isLoggedIn\":true,\"permissions\":{\"project\":[\"admin\"]}}",
        "{\"isLoggedIn\":true,\"permissions\":[\"admin\"]}",
        "{\"isLoggedIn\":true,\"admin\":true}",
        "{\"isLoggedIn\":\"true\",\"permissions\":{\"global\":[\"admin\"]}}",
        "not json"
      })
  void failsClosedOnEveryOtherBody(String body) {
    assertEquals(Result.FORBIDDEN, SystemAdminPermission.check(current(200, body)));
  }

  @ParameterizedTest
  @ValueSource(ints = {403, 404, 500})
  void failsClosedOnAnUnexpectedStatusEvenWithAnAdminBody(int status) {
    assertEquals(Result.FORBIDDEN, SystemAdminPermission.check(current(status, ADMIN)));
  }

  @Test
  void failsClosedWhenTheProbeThrowsOrThereIsNoConnector() {
    LocalConnector failing =
        call -> {
          throw new IllegalStateException("probe failed");
        };

    assertEquals(Result.FORBIDDEN, SystemAdminPermission.check(failing));
    assertEquals(Result.FORBIDDEN, SystemAdminPermission.check(null));
  }

  @Test
  void writesTheRefusalOrLetsTheAdminThrough() throws Exception {
    Recording anonymous = new Recording();
    Recording forbidden = new Recording();
    Recording allowed = new Recording();

    assertFalse(SystemAdminPermission.authorize(current(200, "{\"isLoggedIn\":false}"), anonymous));
    assertFalse(
        SystemAdminPermission.authorize(
            current(200, "{\"isLoggedIn\":true,\"permissions\":{\"global\":[\"scan\"]}}"),
            forbidden));
    assertTrue(SystemAdminPermission.authorize(current(200, ADMIN), allowed));

    assertEquals(401, anonymous.status);
    assertEquals("Unauthorized", anonymous.body.toString(StandardCharsets.UTF_8));
    assertEquals(403, forbidden.status);
    assertEquals("Forbidden", forbidden.body.toString(StandardCharsets.UTF_8));
    assertEquals(0, allowed.status, "nothing written for an admin");
  }

  /** Records status and body; nothing else is used. */
  private static final class Recording implements Response, Response.Stream {
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private int status;

    @Override
    public Stream stream() {
      return this;
    }

    @Override
    public Stream setMediaType(String s) {
      return this;
    }

    @Override
    public Stream setStatus(int httpStatus) {
      status = httpStatus;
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
