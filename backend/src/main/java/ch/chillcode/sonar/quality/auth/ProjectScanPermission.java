package ch.chillcode.sonar.quality.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Response;

/**
 * Whether the caller behind {@code request.localConnector()} may execute analysis on a project,
 * answered by SonarQube itself.
 *
 * <p>The check asks the scanner's own bootstrap endpoint {@code batch/project?key=} through the
 * local connector, which runs as the caller of the outer request. Verified live on SonarQube 26.12
 * (issue #85): it answers 200 when the caller holds Execute Analysis on the project (project or
 * global permission, or a project analysis token for that project), 403 for a foreign project and
 * 404 for an unknown key. Anonymous callers are recognised first through {@code api/users/current}.
 * Every other answer and every failure is {@link Result#FORBIDDEN}: the check fails closed.
 */
public final class ProjectScanPermission {

  /** Outcome of a permission check for the caller behind request.localConnector(). */
  public enum Result {
    ALLOWED,
    UNAUTHENTICATED,
    FORBIDDEN
  }

  static final String IDENTITY_PATH = "api/users/current";
  static final String PROBE_PATH = "batch/project";
  static final String PROBE_PARAM = "key";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private ProjectScanPermission() {}

  /**
   * ALLOWED iff the caller may execute analysis on projectKey (project "Execute Analysis" or global
   * scan). UNAUTHENTICATED if the caller is anonymous. FORBIDDEN otherwise, including any probe
   * error (fail closed).
   */
  public static Result check(LocalConnector connector, String projectKey) {
    if (connector == null) {
      return Result.FORBIDDEN;
    }
    try {
      Result identity = identity(connector.call(new LocalGet(IDENTITY_PATH, Map.of())));
      if (identity != Result.ALLOWED) {
        return identity;
      }
      if (projectKey == null || projectKey.isBlank()) {
        return Result.FORBIDDEN;
      }
      int status =
          connector.call(new LocalGet(PROBE_PATH, Map.of(PROBE_PARAM, projectKey))).getStatus();
      return status == 200 ? Result.ALLOWED : Result.FORBIDDEN;
    } catch (RuntimeException e) {
      return Result.FORBIDDEN;
    }
  }

  /**
   * Writes 401 / 403 text answers (text/plain) for non-ALLOWED results; returns true iff ALLOWED.
   */
  public static boolean authorize(LocalConnector connector, Response response, String projectKey)
      throws IOException {
    return answer(check(connector, projectKey), response);
  }

  /**
   * Writes the 401 / 403 text answer (text/plain) for a non-ALLOWED result; returns true iff
   * ALLOWED.
   */
  static boolean answer(Result result, Response response) throws IOException {
    if (result == Result.ALLOWED) {
      return true;
    }
    boolean anonymous = result == Result.UNAUTHENTICATED;
    response.stream()
        .setMediaType("text/plain")
        .setStatus(anonymous ? 401 : 403)
        .output()
        .write((anonymous ? "Unauthorized" : "Forbidden").getBytes(StandardCharsets.UTF_8));
    return false;
  }

  /** ALLOWED for a logged-in caller, UNAUTHENTICATED for an anonymous one, else FORBIDDEN. */
  static Result identity(LocalConnector.LocalResponse response) {
    if (response.getStatus() == 401) {
      return Result.UNAUTHENTICATED;
    }
    if (response.getStatus() != 200) {
      return Result.FORBIDDEN;
    }
    JsonNode loggedIn;
    try {
      loggedIn = MAPPER.readTree(response.getBytes()).get("isLoggedIn");
    } catch (IOException e) {
      return Result.FORBIDDEN;
    }
    if (loggedIn == null || !loggedIn.isBoolean()) {
      return Result.FORBIDDEN;
    }
    return loggedIn.booleanValue() ? Result.ALLOWED : Result.UNAUTHENTICATED;
  }

  /** A GET through the local connector, carrying the outer caller's identity unchanged. */
  static final class LocalGet implements LocalConnector.LocalRequest {
    private final String path;
    private final Map<String, String> params;

    LocalGet(String path, Map<String, String> params) {
      this.path = path;
      this.params = params;
    }

    @Override
    public String getPath() {
      return path;
    }

    @Override
    public String getMediaType() {
      return "application/json";
    }

    @Override
    public String getMethod() {
      return "GET";
    }

    @Override
    public boolean hasParam(String key) {
      return params.containsKey(key);
    }

    @Override
    public String getParam(String key) {
      return params.get(key);
    }

    @Override
    public List<String> getMultiParam(String key) {
      String value = params.get(key);
      return value == null ? List.of() : List.of(value);
    }

    @Override
    public Optional<String> getHeader(String name) {
      return Optional.empty();
    }

    @Override
    public Map<String, String[]> getParameterMap() {
      Map<String, String[]> map = new java.util.HashMap<>();
      params.forEach((key, value) -> map.put(key, new String[] {value}));
      return map;
    }
  }
}
