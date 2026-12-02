package com.example.api;

import akka.javasdk.a2a.A2aMessage;
import akka.javasdk.a2a.A2aReply;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.a2a.A2aEndpoint;
import akka.javasdk.annotations.a2a.A2aSkill;

@Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
@A2aEndpoint(
  path = "/a2a/report",
  name = "Report Generator",
  description = "Generates a report about a topic",
  version = "1.0.0",
  skills = {
    @A2aSkill(
      id = "generate-report",
      name = "Generate a report",
      description = "Generates a report about the topic in the message",
      tags = { "report" },
      examples = { "Solar energy" }
    ),
  }
)
public class ReportA2aEndpoint extends AbstractA2aEndpoint {

  @Override
  public A2aReply onMessage(A2aMessage message) {
    var topic = message.text();

    if (topic.isBlank()) {
      return A2aReply.text("Send the topic of the report.");
    }

    // FIXME: the workflow replaces this fixed report
    return A2aReply.text("Report: " + topic + "\n\nThis report has no findings.");
  }
}
