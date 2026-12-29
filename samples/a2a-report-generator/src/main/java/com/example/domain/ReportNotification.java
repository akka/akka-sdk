package com.example.domain;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.time.Instant;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(
  {
    @JsonSubTypes.Type(value = ReportNotification.Progressed.class, name = "progressed"),
    @JsonSubTypes.Type(
      value = ReportNotification.InputRequired.class,
      name = "input-required"
    ),
    @JsonSubTypes.Type(value = ReportNotification.Completed.class, name = "completed"),
    @JsonSubTypes.Type(value = ReportNotification.Failed.class, name = "failed"),
    @JsonSubTypes.Type(value = ReportNotification.Canceled.class, name = "canceled"),
  }
)
public sealed interface ReportNotification {
  record Progressed(String progress, Instant at) implements ReportNotification {}

  record InputRequired(String question, Instant at) implements ReportNotification {}

  record Completed(String report, Instant at) implements ReportNotification {}

  record Failed(String reason, Instant at) implements ReportNotification {}

  record Canceled(Instant at) implements ReportNotification {}
}
