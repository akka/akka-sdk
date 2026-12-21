/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akkajavasdk.components.workflowentities;

import static akka.Done.done;
import static java.time.Duration.ofSeconds;

import akka.Done;
import akka.javasdk.annotations.Component;
import akka.javasdk.workflow.Workflow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component(id = "workflow-with-paused-state-update")
public class WorkflowWithPausedStateUpdate extends Workflow<WorkflowWithPausedStateUpdate.Inputs> {

  public static final Duration PAUSE_TIMEOUT = ofSeconds(10);

  public record Inputs(List<String> values, boolean finished, Optional<Instant> timedOutAt) {

    public static Inputs empty() {
      return new Inputs(List.of(), false, Optional.empty());
    }

    public Inputs with(String value) {
      var updated = new ArrayList<>(values);
      updated.add(value);
      return new Inputs(updated, finished, timedOutAt);
    }

    public Inputs asFinished() {
      return new Inputs(values, true, timedOutAt);
    }

    public Inputs asTimedOut(Instant at) {
      return new Inputs(values, true, Optional.of(at));
    }
  }

  public Effect<String> start() {
    return effects()
        .updateState(Inputs.empty())
        .pause(pauseSetting(PAUSE_TIMEOUT).timeoutHandler(WorkflowWithPausedStateUpdate::timeout))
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
    return effects().updateState(currentState().asTimedOut(Instant.now())).end().thenReply(done());
  }

  public Effect<Inputs> get() {
    if (currentState() == null) {
      return effects().error("not started");
    } else {
      return effects().reply(currentState());
    }
  }
}
