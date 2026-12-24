package com.example.domain;

import java.time.Instant;
import java.util.Optional;

public record ReportState(
  String owner,
  String topic,
  String contextId,
  int updateCount,
  String progress,
  Instant progressedAt,
  Optional<String> report
) {
  public static ReportState started(
    String owner,
    String topic,
    String contextId,
    Instant startedAt
  ) {
    return new ReportState(
      owner,
      topic,
      contextId,
      0,
      "Started the report.",
      startedAt,
      Optional.empty()
    );
  }

  public ReportState withProgress(String newProgress, Instant at) {
    return new ReportState(owner, topic, contextId, updateCount + 1, newProgress, at, report);
  }

  public ReportState withReport(String newReport, Instant at) {
    return new ReportState(
      owner,
      topic,
      contextId,
      updateCount,
      progress,
      at,
      Optional.of(newReport)
    );
  }
}
