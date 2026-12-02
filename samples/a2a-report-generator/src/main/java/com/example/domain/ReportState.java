package com.example.domain;

import java.util.Optional;

public record ReportState(
  String topic,
  String contextId,
  String progress,
  Optional<String> report
) {
  public static ReportState started(String topic, String contextId) {
    return new ReportState(topic, contextId, "Started the report.", Optional.empty());
  }

  public ReportState withProgress(String newProgress) {
    return new ReportState(topic, contextId, newProgress, report);
  }

  public ReportState withReport(String newReport) {
    return new ReportState(topic, contextId, progress, Optional.of(newReport));
  }
}
