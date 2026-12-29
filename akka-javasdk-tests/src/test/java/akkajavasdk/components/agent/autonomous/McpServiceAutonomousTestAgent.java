/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.agent.autonomous;

import akka.javasdk.agent.RemoteMcpTools;
import akka.javasdk.agent.autonomous.AgentDefinition;
import akka.javasdk.agent.autonomous.AutonomousAgent;
import akka.javasdk.agent.autonomous.capability.TaskAcceptance;
import akka.javasdk.annotations.Component;

/** Uses the tools of another service. */
@Component(id = "mcp-service-autonomous-agent", description = "Test agent for a mocked MCP server.")
public class McpServiceAutonomousTestAgent extends AutonomousAgent {

  @Override
  public AgentDefinition definition() {
    return define()
        .capability(TaskAcceptance.of(TestTasks.STRING_TASK).maxIterationsPerTask(5))
        .mcpTools(RemoteMcpTools.fromService("weather-service"));
  }
}
