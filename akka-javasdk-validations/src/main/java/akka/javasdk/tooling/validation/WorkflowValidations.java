/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.tooling.validation;

import static akka.javasdk.tooling.validation.Validations.commandHandlerArityShouldBeZeroOrOne;
import static akka.javasdk.tooling.validation.Validations.functionToolMustNotBeOnNonPublicMethods;
import static akka.javasdk.tooling.validation.Validations.strictlyPublicCommandHandlerArityShouldBeZeroOrOne;

import akka.javasdk.validation.ast.MethodDef;
import akka.javasdk.validation.ast.TypeDef;
import java.util.ArrayList;
import java.util.List;

/** Contains validation logic specific to Workflow components. */
public class WorkflowValidations {

  private static final String STEP_EFFECT_TYPE = "akka.javasdk.workflow.Workflow.StepEffect";
  private static final String TIMEOUT_EFFECT_TYPE = "akka.javasdk.workflow.Workflow.TimeoutEffect";

  /**
   * Validates a Workflow component.
   *
   * @param typeDef the Workflow class to validate
   * @return a Validation result indicating success or failure with error messages
   */
  public static Validation validate(TypeDef typeDef) {
    if (!typeDef.extendsType("akka.javasdk.workflow.Workflow")) {
      return Validation.Valid.instance();
    }

    String[] strictlyPublicEffectTypes = {
      "akka.javasdk.workflow.Workflow.Effect", "akka.javasdk.workflow.Workflow.ReadOnlyEffect"
    };

    return Validations
        // a workflow is not required to have step methods,
        // but must have at least one Effect or ReadOnlyEffect
        // although a single ReadOnlyEffect is questionable
        .hasEffectMethod(typeDef, strictlyPublicEffectTypes)
        // method returning Effect or ReadOnlyEffect must be public
        // users can still have private methods with arity > 1
        .combine(
            strictlyPublicCommandHandlerArityShouldBeZeroOrOne(typeDef, strictlyPublicEffectTypes))
        // pause timeout handlers must be public
        // users can still have private methods with arity > 1
        .combine(strictlyPublicCommandHandlerArityShouldBeZeroOrOne(typeDef, TIMEOUT_EFFECT_TYPE))
        // method returning StepEffect can be private and therefore must comply with arity rule
        .combine(commandHandlerArityShouldBeZeroOrOne(typeDef, STEP_EFFECT_TYPE))
        .combine(
            // we should not validate on StepEffect or TimeoutEffect and on private
            // if functionToolMustNotBeOnStepOrTimeoutEffect returns Invalid, we can stop
            functionToolMustNotBeOnStepOrTimeoutEffect(typeDef)
                .or(functionToolMustNotBeOnNonPublicMethods(typeDef)));
  }

  /**
   * Validates that @FunctionTool is not used on StepEffect or TimeoutEffect methods.
   *
   * @param typeDef the Workflow class to validate
   * @return a Validation result indicating success or failure
   */
  private static Validation functionToolMustNotBeOnStepOrTimeoutEffect(TypeDef typeDef) {
    List<String> errors = new ArrayList<>();

    for (MethodDef method : typeDef.getMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(STEP_EFFECT_TYPE) || returnTypeName.equals(TIMEOUT_EFFECT_TYPE)) {
        if (method.hasAnnotation("akka.javasdk.annotations.FunctionTool")) {
          errors.add(
              Validations.errorMessage(
                  method,
                  "Workflow methods annotated with @FunctionTool cannot return "
                      + returnTypeName.substring(returnTypeName.lastIndexOf('.') + 1)
                      + ". Only"
                      + " methods returning Effect or ReadOnlyEffect can be annotated with"
                      + " @FunctionTool."));
        }
      }
    }

    return Validation.of(errors);
  }
}
