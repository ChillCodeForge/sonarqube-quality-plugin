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
 * Whether the caller of the current web-service request may execute analysis on a project, asked of
 * SonarQube itself through {@link LocalConnector}: the local calls run as the outer request's user
 * or token, so the answer is SonarQube's own permission model, not a parallel one.
 *
 * <p>The probe is {@code api/projects/search_my_scannable_projects}, which lists the projects the
 * caller may scan (project "Execute Analysis" or the global scan permission). Its {@code q} filter
 * matches project names only, never keys, so the whole list is requested and the key is compared
 * exactly. The action is unpaged today; a {@code paging} object is followed defensively up to
 * {@link #MAX_PAGES}. {@code api/users/current} tells an anonymous caller (401) from a refused one
 * (403). Any error or unexpected answer is {@link Result#FORBIDDEN}: the check fails closed.
 */
public final class ProjectScanPermission {

  /** Outcome of a permission check for the caller behind request.localConnector(). */
  public enum Result {
    ALLOWED,
    UNAUTHENTICATED,
    FORBIDDEN
  }

  /** Pages of the scannable-projects list read before the check gives up (fails closed). */
  static final int MAX_PAGES = 20;

  static final String CURRENT_USER_PATH = "api/users/current";
  static final String SCANNABLE_PROJECTS_PATH = "api/projects/search_my_scannable_projects";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private ProjectScanPermission() {}

  /**
   * ALLOWED iff the caller may execute analysis on projectKey (project "Execute Analysis" or global
   * scan). UNAUTHENTICATED if the caller is anonymous. FORBIDDEN otherwise, including any probe
   * error (fail closed).
   */
  public static Result check(LocalConnector connector, String projectKey) {
    if (connector == null || projectKey == null || projectKey.isBlank()) {
      return Result.FORBIDDEN;
    }
    try {
      Result identity = identity(connector);
      if (identity != Result.ALLOWED) {
        return identity;
      }
      return mayScan(connector, projectKey) ? Result.ALLOWED : Result.FORBIDDEN;
    } catch (RuntimeException | IOException e) {
      return Result.FORBIDDEN;
    }
  }

  /**
   * Writes 401 / 403 text answers (text/plain) for non-ALLOWED results; returns true iff ALLOWED.
   */
  public static boolean authorize(LocalConnector connector, Response response, String projectKey)
      throws IOException {
    Result result = check(connector, projectKey);
    if (result == Result.ALLOWED) {
      return true;
    }
    int status = result == Result.UNAUTHENTICATED ? 401 : 403;
    String message = result == Result.UNAUTHENTICATED ? "Unauthorized" : "Forbidden";
    response.stream()
        .setMediaType("text/plain")
        .setStatus(status)
        .output()
        .write(message.getBytes(StandardCharsets.UTF_8));
    return false;
  }

  /** ALLOWED for a logged-in caller, UNAUTHENTICATED for an anonymous one, else FORBIDDEN. */
  private static Result identity(LocalConnector connector) throws IOException {
    LocalConnector.LocalResponse response = connector.call(new Get(CURRENT_USER_PATH, Map.of()));
    if (response.getStatus() == 401) {
      return Result.UNAUTHENTICATED;
    }
    if (response.getStatus() != 200) {
      return Result.FORBIDDEN;
    }
    JsonNode loggedIn = MAPPER.readTree(response.getBytes()).path("isLoggedIn");
    if (!loggedIn.isBoolean()) {
      return Result.FORBIDDEN;
    }
    return loggedIn.booleanValue() ? Result.ALLOWED : Result.UNAUTHENTICATED;
  }

  private static boolean mayScan(LocalConnector connector, String projectKey) throws IOException {
    long seen = 0;
    for (int page = 1; page <= MAX_PAGES; page++) {
      Map<String, String> params = page == 1 ? Map.of() : Map.of("p", Integer.toString(page));
      LocalConnector.LocalResponse response =
          connector.call(new Get(SCANNABLE_PROJECTS_PATH, params));
      if (response.getStatus() != 200) {
        return false;
      }
      JsonNode body = MAPPER.readTree(response.getBytes());
      JsonNode projects = body.path("projects");
      if (!projects.isArray()) {
        return false;
      }
      for (JsonNode project : projects) {
        JsonNode key = project.path("key");
        if (!key.isTextual()) {
          return false;
        }
        if (projectKey.equals(key.textValue())) {
          return true;
        }
      }
      seen += projects.size();
      JsonNode total = body.path("paging").path("total");
      if (!total.canConvertToLong() || seen >= total.longValue() || projects.isEmpty()) {
        return false;
      }
    }
    return false;
  }

  /** A local GET as the outer request's caller; only the given parameters are set. */
  static final class Get implements LocalConnector.LocalRequest {

    private final String path;
    private final Map<String, String> params;

    Get(String path, Map<String, String> params) {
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
      return Map.copyOf(map);
    }
  }
}
