package com.example.domain;

import java.time.Instant;
import java.util.Optional;

public record ReportState(
  String owner,
  Type type,
  String topic,
  String contextId,
  Status status,
  int updateCount,
  String statusMessage,
  Instant statusAt,
  Optional<String> input,
  Optional<String> report
) {
  public enum Type {
    SHORT,
    LONG,
  }

  public enum Status {
    WORKING,
    WAITING_FOR_INPUT,
    COMPLETED,
    FAILED,
    CANCELED,
  }

  public static ReportState started(
    String owner,
    Type type,
    String topic,
    String contextId,
    Instant startedAt
  ) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      Status.WORKING,
      0,
      "Started the report.",
      startedAt,
      Optional.empty(),
      Optional.empty()
    );
  }

  public ReportState withProgress(String newProgress, Instant at) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      status,
      updateCount + 1,
      newProgress,
      at,
      input,
      report
    );
  }

  public ReportState waitingForInput(String question, Instant at) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      Status.WAITING_FOR_INPUT,
      updateCount,
      question,
      at,
      input,
      report
    );
  }

  public ReportState withInput(String newInput, Instant at) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      Status.WORKING,
      updateCount,
      "Continuing the report with your input.",
      at,
      Optional.of(newInput),
      report
    );
  }

  public ReportState withReport(String newReport, Instant at) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      Status.COMPLETED,
      updateCount,
      statusMessage,
      at,
      input,
      Optional.of(newReport)
    );
  }

  public ReportState failed(String reason, Instant at) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      Status.FAILED,
      updateCount,
      reason,
      at,
      input,
      report
    );
  }

  public ReportState canceled(Instant at) {
    return new ReportState(
      owner,
      type,
      topic,
      contextId,
      Status.CANCELED,
      updateCount,
      statusMessage,
      at,
      input,
      report
    );
  }
}
