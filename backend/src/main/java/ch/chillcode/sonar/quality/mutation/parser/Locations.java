package ch.chillcode.sonar.quality.mutation.parser;

import ch.chillcode.sonar.quality.mutation.model.NormalizedMutationReport.MutationLocation;

/** Builds the location of a mutant from the numbers a tool reports. */
final class Locations {

  private Locations() {}

  /** The whole of {@code line}, for a tool that reports no columns. */
  static MutationLocation ofLine(int line) {
    return between(line, 0, line, 0);
  }

  static MutationLocation between(int startLine, int startColumn, int endLine, int endColumn) {
    MutationLocation location = new MutationLocation();
    location.setStart(position(startLine, startColumn));
    location.setEnd(position(endLine, endColumn));
    return location;
  }

  private static MutationLocation.Position position(int line, int column) {
    MutationLocation.Position position = new MutationLocation.Position();
    position.setLine(line);
    position.setColumn(column);
    return position;
  }
}
