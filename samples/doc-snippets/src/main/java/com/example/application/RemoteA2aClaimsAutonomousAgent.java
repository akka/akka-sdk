package com.example.application;

import akka.javasdk.agent.RemoteA2aAgent;
import akka.javasdk.agent.autonomous.AgentDefinition;
import akka.javasdk.agent.autonomous.AutonomousAgent;
import akka.javasdk.agent.autonomous.capability.TaskAcceptance;
import akka.javasdk.agent.task.Task;
import akka.javasdk.annotations.Component;

@Component(
  id = "remote-a2a-claims-autonomous-agent",
  description = "Answers questions about claims with the skills of a remote A2A agent"
)
public class RemoteA2aClaimsAutonomousAgent extends AutonomousAgent {

  // prettier-ignore
  public static final Task<String> CLAIM_QUESTION = Task
    .name("Claim question")
    .description("Answer a question about an insurance claim")
    .resultConformsTo(String.class);

  // tag::a2a-agents[]
  @Override
  public AgentDefinition definition() {
    return define()
      .instructions("You answer questions about insurance claims.")
      .a2aAgents(RemoteA2aAgent.named("claims").withAllowedSkills("lookup-claim")) // <1>
      .capability(TaskAcceptance.of(CLAIM_QUESTION));
  }
  // end::a2a-agents[]
}
