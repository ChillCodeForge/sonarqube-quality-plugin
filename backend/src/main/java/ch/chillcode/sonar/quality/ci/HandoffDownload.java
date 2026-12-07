package ch.chillcode.sonar.quality.ci;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/** An opened handoff file: its metadata and a stream of its bytes, which the caller closes. */
public record HandoffDownload(HandoffEntry entry, InputStream content) implements Closeable {

  @Override
  public void close() throws IOException {
    content.close();
  }
}
