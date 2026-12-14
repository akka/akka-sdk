/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.workflowentities;

import static akka.Done.done;
import static java.time.Duration.ofSeconds;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.workflow.Workflow;
import java.util.ArrayList;
import java.util.List;

@Component(id = "workflow-with-paused-state-update")
public class WorkflowWithPausedStateUpdate extends Workflow<WorkflowWithPausedStateUpdate.Inputs> {

  public record Inputs(List<String> values, boolean finished) {

    public static Inputs empty() {
      return new Inputs(List.of(), false);
    }

    public Inputs with(String value) {
      var updated = new ArrayList<>(values);
      updated.add(value);
      return new Inputs(updated, finished);
    }

    public Inputs asFinished() {
      return new Inputs(values, true);
    }
  }

  public Effect<String> start() {
    return effects()
        .updateState(Inputs.empty())
        .pause(pauseSetting(ofSeconds(5)).timeoutHandler(WorkflowWithPausedStateUpdate::timeout))
        .thenReply("started");
  }

  public Effect<String> add(String input) {
    var state = currentState() == null ? Inputs.empty() : currentState();
    return effects().updateState(state.with(input)).noTransition().thenReply("added " + input);
  }

  public Effect<String> finish() {
    return effects().updateState(currentState().asFinished()).end().thenReply("finished");
  }

  public Effect<Done> timeout() {
    return effects().updateState(currentState().asFinished()).end().thenReply(done());
  }

  public Effect<Inputs> get() {
    if (currentState() == null) {
      return effects().error("not started");
    } else {
      return effects().reply(currentState());
    }
  }
}
