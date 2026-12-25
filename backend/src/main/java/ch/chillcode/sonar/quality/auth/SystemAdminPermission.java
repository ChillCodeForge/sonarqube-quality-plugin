package ch.chillcode.sonar.quality.auth;

import ch.chillcode.sonar.quality.auth.ProjectScanPermission.Result;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Response;

/**
 * Whether the caller behind {@code request.localConnector()} holds SonarQube's global "Administer
 * System" permission, answered by SonarQube itself.
 *
 * <p>The check reads {@code api/users/current} through the local connector, which runs as the
 * caller of the outer request. Verified live on SonarQube 26.12 (read-only GET with an admin
 * token): a logged-in caller's answer carries {@code "permissions":{"global":[...]}}, and
 * "Administer System" is the entry {@code admin}; an anonymous caller gets 401 (forced
 * authentication) or {@code isLoggedIn:false}. Every other answer and every failure is {@link
 * Result#FORBIDDEN}: the check fails closed.
 */
public final class SystemAdminPermission {

  static final String ADMIN = "admin";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private SystemAdminPermission() {}

  /**
   * ALLOWED iff the caller is logged in and holds the global {@code admin} permission.
   * UNAUTHENTICATED if the caller is anonymous. FORBIDDEN otherwise, including any probe error.
   */
  public static Result check(LocalConnector connector) {
    if (connector == null) {
      return Result.FORBIDDEN;
    }
    try {
      LocalConnector.LocalResponse current =
          connector.call(
              new ProjectScanPermission.LocalGet(ProjectScanPermission.IDENTITY_PATH, Map.of()));
      Result identity = ProjectScanPermission.identity(current);
      if (identity != Result.ALLOWED) {
        return identity;
      }
      JsonNode global = MAPPER.readTree(current.getBytes()).path("permissions").path("global");
      if (global.isArray()) {
        for (JsonNode permission : global) {
          if (permission.isTextual() && ADMIN.equals(permission.textValue())) {
            return Result.ALLOWED;
          }
        }
      }
      return Result.FORBIDDEN;
    } catch (IOException | RuntimeException e) {
      return Result.FORBIDDEN;
    }
  }

  /** Writes 401 / 403 text answers (text/plain) for non-ALLOWED results; true iff ALLOWED. */
  public static boolean authorize(LocalConnector connector, Response response) throws IOException {
    return ProjectScanPermission.answer(check(connector), response);
  }
}
