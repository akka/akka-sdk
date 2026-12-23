/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.tooling.validation;

import akka.javasdk.validation.ast.AnnotationDef;
import akka.javasdk.validation.ast.MethodDef;
import akka.javasdk.validation.ast.TypeDef;
import akka.javasdk.validation.ast.TypeRefDef;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Contains validation logic for component classes. This class encapsulates all validation rules
 * that are applied during annotation processing or runtime validation.
 */
public class Validations {

  private static final String HTTP_ENDPOINT_ANNOTATION =
      "akka.javasdk.annotations.http.HttpEndpoint";

  private static final String GRPC_ENDPOINT_ANNOTATION = "akka.javasdk.annotations.GrpcEndpoint";

  private static final String MCP_ENDPOINT_ANNOTATION = "akka.javasdk.annotations.mcp.McpEndpoint";

  private static final String A2A_ENDPOINT_ANNOTATION = "akka.javasdk.annotations.a2a.A2aEndpoint";

  private static final String ACL_ANNOTATION = "akka.javasdk.annotations.Acl";
  static final String START_FROM = "akka.javasdk.annotations.Consume.StartFrom";

  private static final String JWT_ANNOTATION = "akka.javasdk.annotations.JWT";

  /**
   * Validates a component class or an http/grpc endpoint
   *
   * @param typeDef the component class to validate
   * @return a Validation result indicating success or failure with error messages
   */
  public static Validation validate(TypeDef typeDef) {
    // @Acl (with its SPIFFE patterns) can appear on any endpoint kind and on @Produce.ServiceStream
    // consumers, so validate its patterns regardless of which branch handles the rest.
    Validation aclPatterns = aclMatcherValidation(typeDef);
    if (typeDef.hasAnnotation(HTTP_ENDPOINT_ANNOTATION)) {
      return HttpEndpointValidations.validate(typeDef).combine(aclPatterns);
    } else if (typeDef.hasAnnotation(GRPC_ENDPOINT_ANNOTATION)) {
      // no specific validations for grpc endpoint beyond ACL patterns
      return aclPatterns;
    } else if (typeDef.hasAnnotation(MCP_ENDPOINT_ANNOTATION)) {
      // no specific validations for mcp endpoint beyond ACL patterns
      return aclPatterns;
    } else if (typeDef.hasAnnotation(A2A_ENDPOINT_ANNOTATION)) {
      return validateA2aEndpoint(typeDef).combine(aclPatterns);
    } else {
      return validateComponent(typeDef).combine(aclPatterns);
    }
  }

  private static Validation validateA2aEndpoint(TypeDef typeDef) {
    if (!typeDef.extendsType("akka.javasdk.a2a.AbstractA2aEndpoint")) {
      return Validation.of(
          errorMessage(
              typeDef,
              "A class annotated with @A2aEndpoint must extend"
                  + " akka.javasdk.a2a.AbstractA2aEndpoint."));
    }
    // the ACL and the JWT of an A2A endpoint apply to the card and to all calls, so only the class
    // can have them
    List<String> errors = new ArrayList<>();
    for (MethodDef method : typeDef.getMethods()) {
      if (method.hasAnnotation(ACL_ANNOTATION)) {
        errors.add(
            errorMessage(
                method,
                "@Acl annotation is not allowed on methods of an @A2aEndpoint, it applies to the"
                    + " whole endpoint and is declared on the class."));
      }
      if (method.hasAnnotation(JWT_ANNOTATION)) {
        errors.add(
            errorMessage(
                method,
                "@JWT annotation is not allowed on methods of an @A2aEndpoint, it applies to the"
                    + " whole endpoint and is declared on the class."));
      }
    }
    return Validation.of(errors);
  }

  /**
   * Finds the A2A endpoints that share a path. The root path can be written as "/" or as an empty
   * string, a missing leading "/" is added, and a trailing "/" does not matter.
   *
   * @param typeDefs the classes to check, those without {@code @A2aEndpoint} are ignored
   * @param allowDuplicates when true, the method returns an empty map
   * @return the error message for each class that shares its path with another class
   */
  public static Map<String, String> duplicateA2aPathErrors(
      Collection<? extends TypeDef> typeDefs, boolean allowDuplicates) {
    if (allowDuplicates) return new LinkedHashMap<>();
    Map<String, Map<String, TypeDef>> classesByPath = new TreeMap<>();

    for (TypeDef typeDef : typeDefs) {
      typeDef
          .findAnnotation(A2A_ENDPOINT_ANNOTATION)
          .ifPresent(
              endpoint -> {
                String path = endpoint.getStringValue("path").orElse("/").trim();
                String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
                String normalized =
                    trimmed.isEmpty() ? "/" : trimmed.startsWith("/") ? trimmed : "/" + trimmed;
                classesByPath
                    .computeIfAbsent(normalized, key -> new TreeMap<>())
                    .putIfAbsent(typeDef.getQualifiedName(), typeDef);
              });
    }

    Map<String, String> errors = new LinkedHashMap<>();
    for (Map.Entry<String, Map<String, TypeDef>> entry : classesByPath.entrySet()) {
      Map<String, TypeDef> classes = entry.getValue();
      if (classes.size() > 1) {
        for (TypeDef typeDef : classes.values()) {
          String className = typeDef.getQualifiedName();
          String otherClassNames =
              classes.keySet().stream()
                  .filter(name -> !name.equals(className))
                  .collect(Collectors.joining(", "));
          errors.put(
              className,
              errorMessage(
                  typeDef,
                  "@A2aEndpoint path ["
                      + entry.getKey()
                      + "] is not unique. It is also used by ["
                      + otherClassNames
                      + "]."));
        }
      }
    }
    return errors;
  }

  /**
   * Validates the {@code @Acl} matchers on the class and its methods. A {@code **} (cross-segment
   * wildcard) is only valid as the final token of a SPIFFE pattern; mirrors the runtime glob
   * compiler in akka-runtime's {@code PrincipalMatcher.compileSegmentGlob}. A {@code scope} and a
   * {@code project} are only valid together with {@code service}, and a {@code project} is not
   * valid with the scope {@code PARENT_PROJECT}.
   *
   * @param typeDef the class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation aclMatcherValidation(TypeDef typeDef) {
    List<String> errors = new ArrayList<>();

    typeDef
        .findAnnotation(ACL_ANNOTATION)
        .ifPresent(
            acl ->
                invalidMatcherMessages(acl).forEach(msg -> errors.add(errorMessage(typeDef, msg))));

    for (MethodDef method : typeDef.getMethods()) {
      method
          .findAnnotation(ACL_ANNOTATION)
          .ifPresent(
              acl ->
                  invalidMatcherMessages(acl)
                      .forEach(msg -> errors.add(errorMessage(method, msg))));
    }

    return Validation.of(errors);
  }

  private static List<String> invalidMatcherMessages(AnnotationDef aclAnnotation) {
    List<String> invalid = new ArrayList<>();
    List<AnnotationDef> matchers = new ArrayList<>();
    matchers.addAll(aclAnnotation.getAnnotationArrayValue("allow"));
    matchers.addAll(aclAnnotation.getAnnotationArrayValue("deny"));
    for (AnnotationDef matcher : matchers) {
      String spiffe = matcher.getStringValue("spiffe").orElse("");
      if (!spiffe.isEmpty() && !isValidSpiffePattern(spiffe)) {
        invalid.add(badSpiffePatternMessage(spiffe));
      }
      String scope = matcher.getEnumValue("scope").orElse("LOCAL");
      if (!scope.equals("LOCAL") && matcher.getStringValue("service").orElse("").isEmpty()) {
        invalid.add("@Acl.Matcher has 'scope' defined without 'service'.");
      }
      if (!matcher.getStringValue("project").orElse("").isEmpty()) {
        if (matcher.getStringValue("service").orElse("").isEmpty()) {
          invalid.add("@Acl.Matcher has 'project' defined without 'service'.");
        }
        if (scope.equals("PARENT_PROJECT")) {
          invalid.add("@Acl.Matcher cannot have both 'project' and scope PARENT_PROJECT.");
        }
      }
    }
    return invalid;
  }

  // same rules as ServiceAddress in akka-javasdk, which the runtime also applies
  private static final int MAX_PLATFORM_SERVICE_NAME_LENGTH = 26;
  private static final Pattern PLATFORM_SERVICE_NAME =
      Pattern.compile("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?");

  /**
   * Validates the {@code platformService} of a {@code @Consume.FromServiceStream} annotation. The
   * name must be a valid platform service name, and the {@code service} must then be a bare service
   * name.
   *
   * @param typeDef the consumer or table updater class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation serviceStreamPlatformServiceValidation(TypeDef typeDef) {
    Optional<AnnotationDef> stream =
        typeDef.findAnnotation("akka.javasdk.annotations.Consume.FromServiceStream");
    if (stream.isEmpty()) {
      return Validation.Valid.instance();
    }
    String platformService = stream.get().getStringValue("platformService").orElse("");
    if (platformService.isEmpty()) {
      return Validation.Valid.instance();
    }
    List<String> errors = new ArrayList<>();
    if (platformService.length() > MAX_PLATFORM_SERVICE_NAME_LENGTH
        || !PLATFORM_SERVICE_NAME.matcher(platformService).matches()
        || platformService.equals("svc")) {
      errors.add(
          errorMessage(
              typeDef,
              "Invalid platform service name ["
                  + platformService
                  + "] in @Consume.FromServiceStream, must be a lowercase DNS label of at most ["
                  + MAX_PLATFORM_SERVICE_NAME_LENGTH
                  + "] characters, other than [svc]."));
    }
    String service = stream.get().getStringValue("service").orElse("");
    if (service.contains(".") || service.contains(":") || service.contains("${")) {
      errors.add(
          errorMessage(
              typeDef,
              "Service ["
                  + service
                  + "] in @Consume.FromServiceStream must be a bare service name when a platform"
                  + " service is defined."));
    }
    return Validation.of(errors);
  }

  /** A {@code **} (cross-segment wildcard) is only valid as the final token of the pattern. */
  public static boolean isValidSpiffePattern(String pattern) {
    int i = 0;
    while (i < pattern.length()) {
      if (pattern.charAt(i) == '*' && i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
        if (i + 2 != pattern.length()) {
          return false;
        }
        i += 2;
      } else {
        i++;
      }
    }
    return true;
  }

  private static String badSpiffePatternMessage(String pattern) {
    return "Invalid SPIFFE ACL pattern ["
        + pattern
        + "]: `**` is only allowed as the final token (matches everything below).";
  }

  private static Validation validateComponent(TypeDef typeDef) {
    return componentMustBePublic(typeDef)
        .combine(mustHaveValidComponentId(typeDef))
        .combine(aclValidation(typeDef))
        .combine(jwtValidation(typeDef))
        .combine(TimedActionValidations.validate(typeDef))
        .combine(ConsumerValidations.validate(typeDef))
        .combine(startFromOnlyOnConsumerComponent(typeDef))
        .combine(WorkflowValidations.validate(typeDef))
        .combine(KeyValueEntityValidations.validate(typeDef))
        .combine(EventSourcedEntityValidations.validate(typeDef))
        .combine(AgentValidations.validate(typeDef))
        .combine(AutonomousAgentValidations.validate(typeDef))
        .combine(ViewValidations.validate(typeDef));
  }

  private static Validation startFromOnlyOnConsumerComponent(TypeDef typeDef) {
    if (typeDef.extendsType("akka.javasdk.consumer.Consumer")) {
      return Validation.Valid.instance();
    }
    return startFromOnlyOnConsumer(typeDef);
  }

  /**
   * Validates that @Acl annotation is not used on non-endpoint components.
   *
   * <p>@Acl is only allowed on classes annotated
   * with @HttpEndpoint, @GrpcEndpoint, @McpEndpoint, @A2aEndpoint or @Produce.ServiceStream, and on
   * methods within such classes, except @A2aEndpoint. For @Produce.ServiceStream it is only allowed
   * on the class.
   *
   * @param typeDef the component class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation aclValidation(TypeDef typeDef) {
    List<String> errors = new ArrayList<>();

    // @Acl is allowed on the class of consumers with @Produce.ServiceStream, the ACL is per stream
    if (typeDef.hasAnnotation("akka.javasdk.annotations.Produce.ServiceStream")) {
      for (MethodDef method : typeDef.getMethods()) {
        if (method.hasAnnotation(ACL_ANNOTATION)) {
          errors.add(
              errorMessage(
                  method,
                  "@Acl annotation is not allowed on methods of classes annotated with"
                      + " @Produce.ServiceStream, the ACL applies to the whole stream and is"
                      + " declared on the class."));
        }
      }
      return Validation.of(errors);
    }

    if (typeDef.hasAnnotation(ACL_ANNOTATION)) {
      errors.add(
          errorMessage(
              typeDef,
              "@Acl annotation is only allowed on classes annotated with @HttpEndpoint,"
                  + " @GrpcEndpoint, @McpEndpoint, @A2aEndpoint or @Produce.ServiceStream."));
    }

    for (MethodDef method : typeDef.getMethods()) {
      if (method.hasAnnotation(ACL_ANNOTATION)) {
        errors.add(
            errorMessage(
                method,
                "@Acl annotation is only allowed on methods of classes annotated with"
                    + " @HttpEndpoint, @GrpcEndpoint, @McpEndpoint or @Produce.ServiceStream."));
      }
    }

    return Validation.of(errors);
  }

  /**
   * Validates that @JWT annotation is not used on non-endpoint components.
   *
   * <p>@JWT is only allowed on classes annotated with @HttpEndpoint, @GrpcEndpoint, @McpEndpoint
   * or @A2aEndpoint, and on methods within such classes, except @A2aEndpoint.
   *
   * @param typeDef the component class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation jwtValidation(TypeDef typeDef) {
    List<String> errors = new ArrayList<>();

    if (typeDef.hasAnnotation(JWT_ANNOTATION)) {
      errors.add(
          errorMessage(
              typeDef,
              "@JWT annotation is only allowed on classes annotated with @HttpEndpoint,"
                  + " @GrpcEndpoint, @McpEndpoint or @A2aEndpoint."));
    }

    for (MethodDef method : typeDef.getMethods()) {
      if (method.hasAnnotation(JWT_ANNOTATION)) {
        errors.add(
            errorMessage(
                method,
                "@JWT annotation is only allowed on methods of classes annotated with"
                    + " @HttpEndpoint, @GrpcEndpoint or @McpEndpoint."));
      }
    }

    return Validation.of(errors);
  }

  // ==================== Subscription Helper Methods ====================

  /**
   * Checks if a component has a KeyValueEntity subscription.
   *
   * @param typeDef the component class to check
   * @return true if the component has @Consume.FromKeyValueEntity
   */
  public static boolean hasKeyValueEntitySubscription(TypeDef typeDef) {
    return typeDef.hasAnnotation("akka.javasdk.annotations.Consume.FromKeyValueEntity");
  }

  /**
   * Checks if a component has a Workflow subscription.
   *
   * @param typeDef the component class to check
   * @return true if the component has @Consume.FromWorkflow
   */
  public static boolean hasWorkflowSubscription(TypeDef typeDef) {
    return typeDef.hasAnnotation("akka.javasdk.annotations.Consume.FromWorkflow");
  }

  /**
   * Checks if a component has an EventSourcedEntity subscription.
   *
   * @param typeDef the component class to check
   * @return true if the component has @Consume.FromEventSourcedEntity
   */
  public static boolean hasEventSourcedEntitySubscription(TypeDef typeDef) {
    return typeDef.hasAnnotation("akka.javasdk.annotations.Consume.FromEventSourcedEntity");
  }

  /**
   * Checks if a component has a ServiceStream subscription.
   *
   * @param typeDef the component class to check
   * @return true if the component has @Consume.FromServiceStream
   */
  public static boolean hasServiceStreamSubscription(TypeDef typeDef) {
    return typeDef.hasAnnotation("akka.javasdk.annotations.Consume.FromServiceStream");
  }

  /** Checks if a component has @Consume.FromLedger. */
  public static boolean hasLedgerSubscription(TypeDef typeDef) {
    return typeDef.hasAnnotation("akka.javasdk.annotations.Consume.FromLedger");
  }

  /**
   * Checks if a component does not have any subscription annotation.
   *
   * @param typeDef the component class to check
   * @return true if the component has no subscription annotations
   */
  public static boolean doesNotHaveSubscription(TypeDef typeDef) {
    return typeDef.getAnnotations().stream()
        .map(AnnotationDef::getAnnotationType)
        .noneMatch(t -> t.startsWith("akka.javasdk.annotations.Consume") && !t.equals(START_FROM));
  }

  /**
   * Checks if a component has a @Consume.StartFrom annotation.
   *
   * @param typeDef the component class to check
   * @return true if the component has @Consume.StartFrom
   */
  public static boolean hasStartFrom(TypeDef typeDef) {
    return typeDef.hasAnnotation(START_FROM);
  }

  /**
   * Validates that a class does not have @Consume.StartFrom, which only applies to a Consumer.
   *
   * @param typeDef the class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation startFromOnlyOnConsumer(TypeDef typeDef) {
    if (hasStartFrom(typeDef)) {
      return Validation.of(
          errorMessage(typeDef, "@Consume.StartFrom is only supported on a Consumer."));
    }
    return Validation.Valid.instance();
  }

  /**
   * Checks if a method has @DeleteHandler annotation.
   *
   * @param method the method to check
   * @return true if the method has @DeleteHandler
   */
  public static boolean hasHandleDeletes(MethodDef method) {
    return method.hasAnnotation("akka.javasdk.annotations.DeleteHandler");
  }

  /**
   * Checks if a method has @SnapshotHandler annotation.
   *
   * @param method the method to check
   * @return true if the method has @SnapshotHandler
   */
  public static boolean hasSnapshotHandler(MethodDef method) {
    return method.hasAnnotation("akka.javasdk.annotations.SnapshotHandler");
  }

  /**
   * Validates @SnapshotHandler usage. The annotation is only valid on methods in classes
   * with @Consume.FromEventSourcedEntity annotation.
   *
   * @param typeDef the component class to validate
   * @param effectTypeName the effect type name to identify handler methods
   * @return a Validation result indicating success or failure
   */
  public static Validation snapshotHandlerValidation(TypeDef typeDef, String effectTypeName) {
    List<MethodDef> snapshotHandlers =
        typeDef.getPublicMethods().stream().filter(Validations::hasSnapshotHandler).toList();

    if (snapshotHandlers.isEmpty()) {
      return Validation.Valid.instance();
    }

    List<String> errors = new ArrayList<>();

    // @SnapshotHandler is only allowed with @Consume.FromEventSourcedEntity
    if (!hasEventSourcedEntitySubscription(typeDef)) {
      for (MethodDef method : snapshotHandlers) {
        // Provide a more specific error message for service-to-service consumers
        if (hasServiceStreamSubscription(typeDef)) {
          errors.add(
              errorMessage(
                  method,
                  "@SnapshotHandler cannot be used with @Consume.FromServiceStream. For"
                      + " service-to-service communication, define the @SnapshotHandler on the"
                      + " producer side (with @Produce.ServiceStream), which will transform the"
                      + " snapshot to an event that the consumer receives like any other event."));
        } else {
          errors.add(
              errorMessage(
                  method,
                  "@SnapshotHandler can only be used in classes annotated with"
                      + " @Consume.FromEventSourcedEntity."));
        }
      }
      return Validation.of(errors);
    }

    // Only one @SnapshotHandler method is allowed
    if (snapshotHandlers.size() > 1) {
      List<String> methodNames = snapshotHandlers.stream().map(MethodDef::getName).toList();
      errors.add(
          errorMessage(
              typeDef,
              "Only one method can be annotated with @SnapshotHandler. Found: ["
                  + String.join(", ", methodNames)
                  + "]."));
    }

    // Each @SnapshotHandler method must have exactly one parameter
    for (MethodDef method : snapshotHandlers) {
      int paramCount = method.getParameters().size();
      if (paramCount != 1) {
        errors.add(
            errorMessage(
                method,
                "@SnapshotHandler method must have exactly one parameter (the snapshot type)."
                    + " Found "
                    + paramCount
                    + " parameters."));
      }

      // Must return the correct Effect type
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (!returnTypeName.equals(effectTypeName)) {
        errors.add(
            errorMessage(method, "@SnapshotHandler method must return " + effectTypeName + "."));
      }
    }

    return Validation.of(errors);
  }

  // ==================== Subscription Validation Methods ====================

  /**
   * Validates that subscription methods have exactly one parameter (unless marked
   * with @DeleteHandler).
   *
   * @param typeDef the component class to validate
   * @param effectTypeName the effect type name to identify subscription methods
   * @return a Validation result indicating success or failure
   */
  public static Validation subscriptionMethodMustHaveOneParameter(
      TypeDef typeDef, String effectTypeName) {
    if (doesNotHaveSubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    List<String> errors = new ArrayList<>();

    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      // Use startsWith to handle generic types like Effect<T>
      if (returnTypeName.equals(effectTypeName)) {
        // Skip methods marked with @DeleteHandler
        if (hasHandleDeletes(method)) {
          continue;
        }

        int paramCount = method.getParameters().size();
        if (paramCount != 1) {
          errors.add(
              Validations.errorMessage(
                  method,
                  "Subscription method must have exactly one parameter, unless it's marked with"
                      + " @DeleteHandler."));
        }
      }
    }

    return Validation.of(errors);
  }

  /**
   * Validates that subscription methods are not annotated with @Acl.
   *
   * @param typeDef the component class to validate
   * @param effectTypeName the effect type name to identify subscription methods
   * @return a Validation result indicating success or failure
   */
  public static Validation noSubscriptionMethodWithAcl(TypeDef typeDef, String effectTypeName) {
    if (doesNotHaveSubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    // method-level @Acl on consumers with @Produce.ServiceStream is rejected by aclValidation
    if (typeDef.hasAnnotation("akka.javasdk.annotations.Produce.ServiceStream")) {
      return Validation.Valid.instance();
    }

    List<String> errors = new ArrayList<>();

    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(effectTypeName)) {
        if (method.hasAnnotation("akka.javasdk.annotations.Acl")) {
          errors.add(
              Validations.errorMessage(
                  method,
                  "Methods from classes annotated with Akka @Consume annotations are for internal"
                      + " use only and cannot be annotated with ACL annotations."));
        }
      }
    }

    return Validation.of(errors);
  }

  /**
   * Validates that there are no ambiguous handlers (multiple methods with the same parameter type).
   *
   * @param typeDef the component class to validate
   * @param effectTypeName the effect type name to identify subscription methods
   * @return a Validation result indicating success or failure
   */
  public static Validation ambiguousHandlerValidations(TypeDef typeDef, String effectTypeName) {
    if (doesNotHaveSubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    // Group handlers by their last parameter type
    java.util.Map<String, List<MethodDef>> handlersByType = new java.util.HashMap<>();

    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      // Use startsWith to handle generic types like Effect<T>
      if (returnTypeName.equals(effectTypeName)) {
        // Get the last parameter type (or empty string for parameterless methods)
        String paramType = "";
        if (!method.getParameters().isEmpty()) {
          paramType = method.getParameters().getLast().getType().getQualifiedName();
        }

        handlersByType.computeIfAbsent(paramType, k -> new ArrayList<>()).add(method);
      }
    }

    List<String> errors = new ArrayList<>();

    // Check for ambiguous handlers
    for (java.util.Map.Entry<String, List<MethodDef>> entry : handlersByType.entrySet()) {
      if (entry.getValue().size() > 1) {
        String paramType = entry.getKey();
        List<String> methodNames = entry.getValue().stream().map(MethodDef::getName).toList();

        if (paramType.isEmpty()) {
          // Multiple delete handlers
          errors.add(
              Validations.errorMessage(
                  typeDef, "Ambiguous delete handlers: [" + String.join(", ", methodNames) + "]."));
        } else {
          // Multiple handlers for the same type
          errors.add(
              Validations.errorMessage(
                  typeDef,
                  "Ambiguous handlers for "
                      + paramType
                      + ", methods: ["
                      + String.join(", ", methodNames)
                      + "] consume the same type."));
        }
      }
    }

    return Validation.of(errors).combine(sealedTypeHandlerValidations(typeDef, effectTypeName));
  }

  /**
   * Validates that there are no ambiguous handlers for sealed event types.
   *
   * @param typeDef the component class to validate
   * @param effectTypeName the effect type name to identify subscription methods
   * @return a Validation result indicating success or failure
   */
  private static Validation sealedTypeHandlerValidations(TypeDef typeDef, String effectTypeName) {
    if (!hasEventSourcedEntitySubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    // Check if ignoreUnknown is true
    Optional<AnnotationDef> subscriptionAnnotation =
        typeDef.findAnnotation("akka.javasdk.annotations.Consume.FromEventSourcedEntity");
    if (subscriptionAnnotation.isPresent()) {
      Optional<Boolean> ignoreUnknown =
          subscriptionAnnotation.get().getBooleanValue("ignoreUnknown");
      if (ignoreUnknown.isPresent() && ignoreUnknown.get()) {
        return Validation.Valid.instance();
      }
    }

    List<String> errors = new ArrayList<>();

    // Check for raw byte array handler
    boolean hasRawHandler = false;
    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(effectTypeName)) {
        if (method.getParameters().size() == 1) {
          String paramType = method.getParameters().getFirst().getType().getQualifiedName();
          if (paramType.equals("byte[]")) {
            hasRawHandler = true;
            break;
          }
        }
      }
    }

    // Collect all handler parameter types (excluding raw handler and DeleteHandler)
    List<TypeRefDef> handlerParamTypes = new ArrayList<>();
    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(effectTypeName)) {
        if (!hasHandleDeletes(method) && method.getParameters().size() == 1) {
          TypeRefDef paramType = method.getParameters().getFirst().getType();
          if (!paramType.getQualifiedName().equals("byte[]")) {
            handlerParamTypes.add(paramType);
          }
        }
      }
    }

    // Check for sealed types and validate coverage
    for (TypeRefDef paramType : handlerParamTypes) {
      Optional<TypeDef> resolvedType = paramType.resolveTypeDef();
      if (resolvedType.isPresent() && resolvedType.get().isSealed()) {
        TypeDef sealedType = resolvedType.get();
        String sealedTypeName = sealedType.getQualifiedName();
        List<TypeRefDef> permittedSubclasses = sealedType.getPermittedSubclasses();

        // If there's a raw handler, sealed type validation is relaxed
        if (hasRawHandler) {
          continue;
        }

        // Check if there's a single handler for the sealed interface itself
        boolean hasSealedInterfaceHandler =
            handlerParamTypes.stream().anyMatch(t -> t.getQualifiedName().equals(sealedTypeName));

        if (hasSealedInterfaceHandler) {
          // Single sealed interface handler is valid
          continue;
        }

        // Check if all permitted subclasses have handlers
        List<String> missingHandlers = new ArrayList<>();
        for (TypeRefDef subclass : permittedSubclasses) {
          String subclassName = subclass.getRawQualifiedName();
          boolean hasHandler =
              handlerParamTypes.stream()
                  .anyMatch(t -> t.getRawQualifiedName().equals(subclassName));
          if (!hasHandler) {
            missingHandlers.add("missing an event handler for '" + subclassName + "'.");
          }
        }

        if (!missingHandlers.isEmpty()) {
          errors.addAll(missingHandlers);
        }
      }
    }

    return Validation.of(errors);
  }

  /**
   * Validates that all necessary handlers are present for sealed event types and state
   * subscriptions.
   *
   * @param typeDef the component class to validate
   * @param effectTypeName the effect type name to identify subscription methods
   * @return a Validation result indicating success or failure
   */
  public static Validation missingHandlerValidations(TypeDef typeDef, String effectTypeName) {
    Validation kveValidation = validateKeyValueEntitySubscriptionHandlers(typeDef, effectTypeName);
    Validation workflowValidation = validateWorkflowSubscriptionHandlers(typeDef, effectTypeName);
    Validation esValidation =
        validateEventSourcedEntitySubscriptionHandlers(typeDef, effectTypeName);

    return kveValidation.combine(workflowValidation).combine(esValidation);
  }

  /** Validates that a Consumer with KeyValueEntity subscription has appropriate handlers. */
  private static Validation validateKeyValueEntitySubscriptionHandlers(
      TypeDef typeDef, String effectTypeName) {
    if (!hasKeyValueEntitySubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    // Get the subscribed entity class from @Consume.FromKeyValueEntity
    Optional<AnnotationDef> subscriptionAnnotation =
        typeDef.findAnnotation("akka.javasdk.annotations.Consume.FromKeyValueEntity");
    if (subscriptionAnnotation.isEmpty()) {
      return Validation.Valid.instance();
    }

    Optional<TypeRefDef> entityClassRef = subscriptionAnnotation.get().getClassValue("value");
    if (entityClassRef.isEmpty()) {
      return Validation.Valid.instance();
    }

    // Resolve the entity class to get its TypeDef
    Optional<TypeDef> entityClassDef = entityClassRef.get().resolveTypeDef();
    if (entityClassDef.isEmpty()) {
      return Validation.Valid.instance();
    }

    // Extract the state type from KeyValueEntity<State>
    List<TypeRefDef> typeArgs = entityClassDef.get().getSuperclassTypeArguments();
    if (typeArgs.isEmpty()) {
      return Validation.Valid.instance();
    }
    String expectedStateType = typeArgs.getFirst().getQualifiedName();

    // Check for handlers with the correct state type, delete handler, or raw handler
    boolean hasCorrectStateHandler = false;
    boolean hasDeleteHandler = false;
    boolean hasRawHandler = false;

    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(effectTypeName)) {
        if (hasHandleDeletes(method)) {
          hasDeleteHandler = true;
        } else if (!method.getParameters().isEmpty()) {
          String paramType = method.getParameters().getFirst().getType().getQualifiedName();
          if (paramType.equals("byte[]")) {
            hasRawHandler = true;
          } else if (paramType.equals(expectedStateType)) {
            hasCorrectStateHandler = true;
          }
        }
      }
    }

    if (!hasCorrectStateHandler && !hasDeleteHandler && !hasRawHandler) {
      return Validation.of(
          Validations.errorMessage(
              typeDef,
              "missing handlers. The class must have one public handler with '"
                  + expectedStateType
                  + "' parameter and/or one parameterless method annotated with"
                  + " '@DeleteHandler'."));
    }

    return Validation.Valid.instance();
  }

  /** Validates that a Consumer with Workflow subscription has appropriate handlers. */
  private static Validation validateWorkflowSubscriptionHandlers(
      TypeDef typeDef, String effectTypeName) {
    if (!hasWorkflowSubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    // Get the subscribed workflow class from @Consume.FromWorkflow
    Optional<AnnotationDef> subscriptionAnnotation =
        typeDef.findAnnotation("akka.javasdk.annotations.Consume.FromWorkflow");
    if (subscriptionAnnotation.isEmpty()) {
      return Validation.Valid.instance();
    }

    Optional<TypeRefDef> workflowClassRef = subscriptionAnnotation.get().getClassValue("value");
    if (workflowClassRef.isEmpty()) {
      return Validation.Valid.instance();
    }

    // Resolve the workflow class to get its TypeDef
    Optional<TypeDef> workflowClassDef = workflowClassRef.get().resolveTypeDef();
    if (workflowClassDef.isEmpty()) {
      return Validation.Valid.instance();
    }

    // Extract the state type from Workflow<State>
    List<TypeRefDef> typeArgs = workflowClassDef.get().getSuperclassTypeArguments();
    if (typeArgs.isEmpty()) {
      return Validation.Valid.instance();
    }
    String expectedStateType = typeArgs.getFirst().getQualifiedName();

    // Check for handlers with the correct state type, delete handler, or raw handler
    boolean hasCorrectStateHandler = false;
    boolean hasDeleteHandler = false;
    boolean hasRawHandler = false;

    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(effectTypeName)) {
        if (hasHandleDeletes(method)) {
          hasDeleteHandler = true;
        } else if (!method.getParameters().isEmpty()) {
          String paramType = method.getParameters().getFirst().getType().getQualifiedName();
          if (paramType.equals("byte[]")) {
            hasRawHandler = true;
          } else if (paramType.equals(expectedStateType)) {
            hasCorrectStateHandler = true;
          }
        }
      }
    }

    if (!hasCorrectStateHandler && !hasDeleteHandler && !hasRawHandler) {
      return Validation.of(
          Validations.errorMessage(
              typeDef,
              "missing handlers. The class must have one handler with '"
                  + expectedStateType
                  + "' parameter and/or one parameterless method annotated with"
                  + " '@DeleteHandler'."));
    }

    return Validation.Valid.instance();
  }

  /**
   * Validates that a Consumer/View with EventSourcedEntity subscription has handlers for event
   * types.
   */
  private static Validation validateEventSourcedEntitySubscriptionHandlers(
      TypeDef typeDef, String effectTypeName) {
    if (!hasEventSourcedEntitySubscription(typeDef)) {
      return Validation.Valid.instance();
    }

    // Get the subscribed entity class from @Consume.FromEventSourcedEntity
    Optional<AnnotationDef> subscriptionAnnotation =
        typeDef.findAnnotation("akka.javasdk.annotations.Consume.FromEventSourcedEntity");
    if (subscriptionAnnotation.isEmpty()) {
      return Validation.Valid.instance();
    }

    // Check if ignoreUnknown is true
    Optional<Boolean> ignoreUnknown = subscriptionAnnotation.get().getBooleanValue("ignoreUnknown");
    if (ignoreUnknown.isPresent() && ignoreUnknown.get()) {
      return Validation.Valid.instance();
    }

    // Check if there's a raw event handler
    boolean hasRawHandler = false;
    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if ((returnTypeName.equals(effectTypeName)) && !method.getParameters().isEmpty()) {
        String paramType = method.getParameters().getFirst().getType().getQualifiedName();
        if (paramType.equals("byte[]")) {
          hasRawHandler = true;
          break;
        }
      }
    }

    if (hasRawHandler) {
      return Validation.Valid.instance();
    }

    // Get the entity class and extract the event type
    Optional<TypeRefDef> entityClassRef = subscriptionAnnotation.get().getClassValue("value");
    if (entityClassRef.isEmpty()) {
      return Validation.Valid.instance();
    }

    Optional<TypeDef> entityClassDef = entityClassRef.get().resolveTypeDef();
    if (entityClassDef.isEmpty()) {
      return Validation.Valid.instance();
    }

    // Extract the event type from EventSourcedEntity<State, Event> (second type argument)
    List<TypeRefDef> typeArgs = entityClassDef.get().getSuperclassTypeArguments();
    if (typeArgs.size() < 2) {
      return Validation.Valid.instance();
    }

    // Check if the event type is sealed - if not, we don't validate
    TypeRefDef eventTypeRef = typeArgs.get(1);
    Optional<TypeDef> eventTypeDef = eventTypeRef.resolveTypeDef();
    if (eventTypeDef.isEmpty() || !eventTypeDef.get().isSealed()) {
      return Validation.Valid.instance();
    }

    // Collect all handler parameter types (excluding raw handler)
    List<String> handlerParamTypes = getHandlerParamTypes(typeDef, effectTypeName);

    // Check if there's a handler for the sealed interface itself
    String eventTypeName = eventTypeRef.getQualifiedName();
    if (handlerParamTypes.contains(eventTypeName)) {
      // Single sealed interface handler is valid
      return Validation.Valid.instance();
    }

    // Get all permitted subclasses and check for missing handlers
    List<TypeRefDef> permittedSubclasses = eventTypeDef.get().getPermittedSubclasses();
    List<String> missingHandlers = new ArrayList<>();

    for (TypeRefDef subclass : permittedSubclasses) {
      String subclassName = subclass.getRawQualifiedName();
      if (!handlerParamTypes.contains(subclassName)) {
        missingHandlers.add("missing an event handler for '" + subclassName + "'.");
      }
    }

    return Validation.of(missingHandlers);
  }

  private static List<String> getHandlerParamTypes(TypeDef typeDef, String effectTypeName) {
    List<String> handlerParamTypes = new ArrayList<>();
    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (returnTypeName.equals(effectTypeName)) {
        if (!method.getParameters().isEmpty()) {
          String paramType = method.getParameters().getFirst().getType().getQualifiedName();
          if (!paramType.equals("byte[]")) {
            handlerParamTypes.add(paramType);
          }
        }
      }
    }
    return handlerParamTypes;
  }

  /**
   * Validates that the component class is public.
   *
   * @param typeDef the component class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation componentMustBePublic(TypeDef typeDef) {
    if (typeDef.isPublic()) {
      return Validation.Valid.instance();
    } else {
      return Validation.of(
          errorMessage(
              typeDef,
              typeDef.getSimpleName()
                  + " is not marked with `public` modifier. Components must be public."));
    }
  }

  /**
   * Validates that a component has a valid component ID. Checks for: - Non-empty component ID - No
   * pipe character '|' in component ID
   *
   * @param typeDef the component class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation mustHaveValidComponentId(TypeDef typeDef) {
    Optional<AnnotationDef> componentAnn =
        typeDef.findAnnotation("akka.javasdk.annotations.Component");

    if (componentAnn.isPresent()) {
      Optional<String> componentId = componentAnn.get().getStringValue("id");
      if (componentId.isEmpty() || componentId.get().isBlank()) {
        return Validation.of(
            errorMessage(typeDef, "@Component id is empty, must be a non-empty string."));
      } else if (componentId.get().contains("|")) {
        return Validation.of(
            errorMessage(typeDef, "@Component id must not contain the pipe character '|'."));
      } else {
        return Validation.Valid.instance();
      }
    } else {
      // A missing annotation means that the component is disabled
      return Validation.Valid.instance();
    }
  }

  /**
   * Returns one error per class that shares its {@code @Component} id with another class.
   *
   * <p>The map key is the qualified class name. Entries are ordered by id, then by class name.
   * Classes without {@code @Component} or with a blank id are ignored.
   *
   * @param typeDefs the component classes to check
   * @param allowDuplicates when true, the method returns an empty map
   * @return the error message for each class with a duplicate id
   */
  public static Map<String, String> duplicateComponentIdErrors(
      Collection<? extends TypeDef> typeDefs, boolean allowDuplicates) {
    if (allowDuplicates) {
      return Map.of();
    }

    Map<String, Map<String, TypeDef>> classesById = new TreeMap<>();

    for (TypeDef typeDef : typeDefs) {
      typeDef
          .findAnnotation("akka.javasdk.annotations.Component")
          .flatMap(componentAnn -> componentAnn.getStringValue("id"))
          .filter(id -> !id.isBlank())
          .ifPresent(
              id ->
                  classesById
                      .computeIfAbsent(id, key -> new TreeMap<>())
                      .putIfAbsent(typeDef.getQualifiedName(), typeDef));
    }

    Map<String, String> errors = new LinkedHashMap<>();

    for (Map.Entry<String, Map<String, TypeDef>> entry : classesById.entrySet()) {
      String id = entry.getKey();
      Map<String, TypeDef> classes = entry.getValue();

      if (classes.size() > 1) {
        for (TypeDef typeDef : classes.values()) {
          String className = typeDef.getQualifiedName();
          String otherClassNames =
              classes.keySet().stream()
                  .filter(name -> !name.equals(className))
                  .collect(Collectors.joining(", "));

          errors.put(
              className,
              errorMessage(
                  typeDef,
                  "@Component id ["
                      + id
                      + "] is not unique. It is also used by ["
                      + otherClassNames
                      + "]."));
        }
      }
    }

    return errors;
  }

  /**
   * Validates that no two classes share a {@code @Component} id.
   *
   * @param typeDefs the component classes to check
   * @param allowDuplicates when true, the method returns {@code Valid}
   * @return a Validation result with one error per class with a duplicate id
   */
  public static Validation uniqueComponentIds(
      Collection<? extends TypeDef> typeDefs, boolean allowDuplicates) {
    return Validation.of(
        new ArrayList<>(duplicateComponentIdErrors(typeDefs, allowDuplicates).values()));
  }

  /**
   * Validates that a component has at least one public method returning one of the specified effect
   * types.
   *
   * @param typeDef the component class to validate
   * @param effectTypeNames the fully qualified effect type names
   * @return a Validation result indicating success or failure
   */
  public static Validation hasEffectMethod(TypeDef typeDef, String... effectTypeNames) {

    if (effectMethods(typeDef, effectTypeNames).isEmpty()) {
      var names = String.join(", ", effectTypeNames);
      return Validation.of(
          "No public method returning " + names + " found in " + typeDef.getQualifiedName());
    } else {
      return Validation.Valid.instance();
    }
  }

  public static List<MethodDef> effectMethods(TypeDef typeDef, String[] effectTypeNames) {
    List<MethodDef> methodDefs = new ArrayList<>();

    for (MethodDef method : typeDef.getPublicMethods()) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (Arrays.asList(effectTypeNames).contains(returnTypeName)) {
        methodDefs.add(method);
      }
    }
    return methodDefs;
  }

  /**
   * Validates that strictly public command handlers have zero or one the parameter.
   *
   * @param typeDef the component class to validate
   * @param effectTypeNames the fully qualified effect type names
   * @return a Validation result indicating success or failure
   */
  public static Validation strictlyPublicCommandHandlerArityShouldBeZeroOrOne(
      TypeDef typeDef, String... effectTypeNames) {
    return commandHandlerArityShouldBeZeroOrOne(
        typeDef, typeDef.getPublicMethods(), effectTypeNames);
  }

  /**
   * Validates that command handlers have zero or one the parameter. We mostly validate again public
   * method, but workflows may have private StepEffect methods
   *
   * @param typeDef the component class to validate
   * @param effectTypeNames the fully qualified effect type names
   * @return a Validation result indicating success or failure
   */
  public static Validation commandHandlerArityShouldBeZeroOrOne(
      TypeDef typeDef, String... effectTypeNames) {
    return commandHandlerArityShouldBeZeroOrOne(typeDef, typeDef.getMethods(), effectTypeNames);
  }

  private static Validation commandHandlerArityShouldBeZeroOrOne(
      TypeDef typeDef, List<MethodDef> methods, String... effectTypeNames) {
    List<String> errors = new ArrayList<>();

    for (MethodDef method : methods) {
      String returnTypeName = method.getReturnType().getRawQualifiedName();
      if (Arrays.asList(effectTypeNames).contains(returnTypeName)) {
        int paramCount = method.getParameters().size();
        if (paramCount > 1) {
          errors.add(
              errorMessage(
                  typeDef,
                  "Method ["
                      + method.getName()
                      + "] must have zero or one argument. If you need to pass more arguments,"
                      + " wrap them in a class."));
        }
      }
    }

    return Validation.of(errors);
  }

  /**
   * Validates that @FunctionTool is not used on non-public methods.
   *
   * <p>This validation applies to all components except Agents. Agents have their own validation
   * logic that allows @FunctionTool on private methods but not on command handlers.
   *
   * @param typeDef the component class to validate
   * @return a Validation result indicating success or failure
   */
  public static Validation functionToolMustNotBeOnNonPublicMethods(TypeDef typeDef) {
    List<String> errors = new ArrayList<>();

    for (MethodDef method : typeDef.getNonPublicMethods()) {
      if (method.hasAnnotation("akka.javasdk.annotations.FunctionTool")) {
        errors.add(
            errorMessage(
                method,
                "Methods annotated with @FunctionTool must be public. "
                    + "Method ["
                    + method.getName()
                    + "] cannot be annotated with @FunctionTool."));
      }
    }

    return Validation.of(errors);
  }

  /**
   * Creates a formatted error message for a type.
   *
   * @param typeDef the type to create an error message for
   * @param message the error message
   * @return a formatted error message string
   */
  public static String errorMessage(TypeDef typeDef, String message) {
    return "On '" + typeDef.getQualifiedName() + "': " + message;
  }

  /**
   * Creates a formatted error message for a method.
   *
   * @param method the method to create an error message for
   * @param message the error message
   * @return a formatted error message string
   */
  public static String errorMessage(MethodDef method, String message) {
    return "On method '" + method.getName() + "': " + message;
  }
}
