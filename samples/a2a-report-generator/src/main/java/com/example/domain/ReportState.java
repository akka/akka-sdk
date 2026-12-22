package com.example.domain;

import java.time.Instant;
import java.util.Optional;

public record ReportState(
  String topic,
  String contextId,
  String progress,
  Instant progressedAt,
  Optional<String> report
) {
  public static ReportState started(String topic, String contextId, Instant startedAt) {
    return new ReportState(
      topic,
      contextId,
      "Started the report.",
      startedAt,
      Optional.empty()
    );
  }

  public ReportState withProgress(String newProgress, Instant at) {
    return new ReportState(topic, contextId, newProgress, at, report);
  }

  public ReportState withReport(String newReport) {
    return new ReportState(
      topic,
      contextId,
      progress,
      progressedAt,
      Optional.of(newReport)
    );
  }
}
