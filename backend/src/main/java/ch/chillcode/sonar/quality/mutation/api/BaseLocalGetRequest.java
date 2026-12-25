package ch.chillcode.sonar.quality.mutation.api;

import java.util.Optional;
import org.sonar.api.server.ws.LocalConnector;

/** Common base for local GET requests dispatched via {@link LocalConnector}. */
abstract class BaseLocalGetRequest implements LocalConnector.LocalRequest {

  @Override
  public String getMediaType() {
    return "application/json";
  }

  @Override
  public String getMethod() {
    return "GET";
  }

  @Override
  public Optional<String> getHeader(String name) {
    return Optional.empty();
  }
}
