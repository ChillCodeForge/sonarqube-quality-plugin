package ch.chillcode.sonar.quality.ci;

/** A request the handoff storage refuses, with the HTTP status the web service answers. */
public class HandoffRejectedException extends Exception {

  private static final long serialVersionUID = 1L;

  private final int status;

  HandoffRejectedException(int status, String message) {
    super(message);
    this.status = status;
  }

  public int status() {
    return status;
  }
}
