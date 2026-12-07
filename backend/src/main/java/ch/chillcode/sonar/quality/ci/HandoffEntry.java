package ch.chillcode.sonar.quality.ci;

import java.time.Instant;

/** One stored handoff file as callers see it. */
public record HandoffEntry(
    String name, long size, String sha256, Instant uploadedAt, Instant expiresAt) {}
