/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package com.example

import com.example.CompilationTestSupport.CompileTimeValidation
import com.example.CompilationTestSupport.RuntimeValidation
import com.example.CompilationTestSupport.ValidationMode
import org.scalatest.wordspec.AnyWordSpec

class CompileTimeAclAnnotationValidationSpec extends AbstractAclAnnotationValidationSpec(CompileTimeValidation)
class RuntimeAclAnnotationValidationSpec extends AbstractAclAnnotationValidationSpec(RuntimeValidation)

abstract class AbstractAclAnnotationValidationSpec(val validationMode: ValidationMode)
    extends AnyWordSpec
    with CompilationTestSupport {

  s"AclAnnotationValidation ($validationMode)" should {

    "accept @Acl on class and method of HttpEndpoint" in {
      assertValid("valid/ValidHttpEndpointWithAcl.java")
    }

    "accept @Acl on class and method of GrpcEndpoint" in {
      assertValid("valid/ValidGrpcEndpointWithAcl.java")
    }

    "accept @Acl on class and method of McpEndpoint" in {
      assertValid("valid/ValidMcpEndpointWithAcl.java")
    }

    "accept @Acl on class of Consumer with @Produce.ServiceStream" in {
      assertValid("valid/ValidConsumerWithServiceStreamAndAcl.java")
    }

    "reject @Acl on method of Consumer with @Produce.ServiceStream" in {
      assertInvalid(
        "invalid/AclOnMethodOfServiceStreamConsumer.java",
        "@Acl annotation is not allowed on methods of classes annotated with @Produce.ServiceStream, the ACL applies to the whole stream and is declared on the class")
    }

    "accept a SPIFFE @Acl pattern with a trailing ** and single-segment wildcards" in {
      assertValid("valid/ValidHttpEndpointWithSpiffeAcl.java")
    }

    "reject a SPIFFE @Acl pattern with a non-final ** on an HttpEndpoint" in {
      assertInvalid("invalid/HttpEndpointAclSpiffeWildcardNotLast.java", "`**` is only allowed as the final token")
    }

    "reject a SPIFFE @Acl pattern with a non-final ** on a GrpcEndpoint" in {
      assertInvalid("invalid/GrpcEndpointAclSpiffeWildcardNotLast.java", "`**` is only allowed as the final token")
    }

    "accept @Acl rules with scope PARENT_PROJECT" in {
      assertValid("valid/ValidHttpEndpointWithParentProjectAcl.java")
    }

    "reject an @Acl scope without service" in {
      assertInvalid("invalid/HttpEndpointAclScopeWithoutService.java", "has 'scope' defined without 'service'")
    }

    "accept @Acl rules with a project" in {
      assertValid("valid/ValidHttpEndpointWithOtherProjectAcl.java")
    }

    "reject an @Acl project without service" in {
      assertInvalid("invalid/HttpEndpointAclProjectWithoutService.java", "has 'project' defined without 'service'")
    }

    "reject an @Acl project with scope PARENT_PROJECT" in {
      assertInvalid(
        "invalid/HttpEndpointAclProjectWithParentProjectScope.java",
        "cannot have both 'project' and scope PARENT_PROJECT")
    }

    "reject @Acl on a Consumer without @Produce.ServiceStream" in {
      assertInvalid(
        "invalid/AclOnConsumer.java",
        "@Acl annotation is only allowed on classes annotated with @HttpEndpoint, @GrpcEndpoint, @McpEndpoint, @A2aEndpoint or @Produce.ServiceStream")
    }

    "reject @Acl on a non-endpoint component class" in {
      assertInvalid(
        "invalid/AclOnComponent.java",
        "@Acl annotation is only allowed on classes annotated with @HttpEndpoint, @GrpcEndpoint, @McpEndpoint, @A2aEndpoint or @Produce.ServiceStream")
    }

    "reject @Acl on a method of a non-endpoint component" in {
      assertInvalid(
        "invalid/AclOnComponentMethod.java",
        "@Acl annotation is only allowed on methods of classes annotated with @HttpEndpoint, @GrpcEndpoint, @McpEndpoint or @Produce.ServiceStream")
    }

    "accept @JWT on class and method of HttpEndpoint" in {
      assertValid("valid/ValidHttpEndpointWithJwt.java")
    }

    "accept @JWT on class and method of GrpcEndpoint" in {
      assertValid("valid/ValidGrpcEndpointWithJwt.java")
    }

    "reject @JWT on a non-endpoint component class" in {
      assertInvalid(
        "invalid/JwtOnComponent.java",
        "@JWT annotation is only allowed on classes annotated with @HttpEndpoint, @GrpcEndpoint, @McpEndpoint or @A2aEndpoint")
    }

    "reject @JWT on a method of a non-endpoint component" in {
      assertInvalid(
        "invalid/JwtOnComponentMethod.java",
        "@JWT annotation is only allowed on methods of classes annotated with @HttpEndpoint, @GrpcEndpoint or @McpEndpoint")
    }
  }
}
