package ch.chillcode.sonar.quality.mutation.api;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.sonar.api.server.ws.LocalConnector;

/**
 * Stand-ins for SonarQube's local web-service connector, answering the two calls {@code
 * ProjectScanPermission} makes ({@code api/users/current}, then {@code batch/project?key=}) the way
 * SonarQube does.
 */
final class LocalConnectors {

  private LocalConnectors() {}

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

  /**
   * A logged-in caller who may execute analysis on exactly {@code scannable}: SonarQube answers 403
   * for another existing project and 404 for an unknown key ({@code unknown*}).
   */
  static LocalConnector scanner(String... scannable) {
    Set<String> allowed = Set.of(scannable);
    return call -> {
      if ("api/users/current".equals(call.getPath())) {
        return answer(200, "{\"isLoggedIn\":true}");
      }
      if ("batch/project".equals(call.getPath())) {
        String key = call.getParam("key");
        if (allowed.contains(key)) {
          return answer(200, "{}");
        }
        return answer(key.startsWith("unknown") ? 404 : 403, "{}");
      }
      return answer(404, "{}");
    };
  }

  /** A caller without a valid login, as SonarQube's {@code api/users/current} reports one. */
  static LocalConnector anonymous() {
    return call -> answer(200, "{\"isLoggedIn\":false}");
  }
}
