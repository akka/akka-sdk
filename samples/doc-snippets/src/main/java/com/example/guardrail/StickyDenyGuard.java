package com.example.guardrail;

// tag::prior-decisions[]
import akka.javasdk.agent.Decision;
import akka.javasdk.agent.GuardrailContext;
import akka.javasdk.agent.ModelCallGuardrail;

public class StickyDenyGuard implements ModelCallGuardrail {

  private final String stickyCategory;

  public StickyDenyGuard(GuardrailContext context) {
    this.stickyCategory = context.config().getString("sticky-category"); // <1>
  }

  @Override
  public Decision decide(CallContext ctx) {
    for (var prior : ctx.priorDecisions()) { // <2>
      if (
        prior.decision() instanceof Decision.Deny deny &&
        prior.category().equals(stickyCategory)
      ) {
        return new Decision.Deny(
          "Guardrail '%s' denied earlier: %s".formatted(prior.name(), deny.reason())
        ); // <3>
      }
    }
    return new Decision.Allow();
  }
}
// end::prior-decisions[]
