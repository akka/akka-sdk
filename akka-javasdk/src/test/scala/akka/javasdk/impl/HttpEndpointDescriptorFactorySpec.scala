/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import akka.http.scaladsl.model.HttpMethods
import akka.http.scaladsl.model.StatusCodes.Forbidden
import akka.http.scaladsl.model.StatusCodes.NotFound
import akka.http.scaladsl.model.StatusCodes.Unauthorized
import akka.javasdk.impl.http.TestEndpoints.TestEndpointJwtClassAndMethodLevel
import akka.javasdk.impl.http.TestEndpoints.TestEndpointJwtOnlyMethodLevel
import akka.runtime.sdk.spi.All
import akka.runtime.sdk.spi.ClaimPattern
import akka.runtime.sdk.spi.ClaimValues
import akka.runtime.sdk.spi.HttpEndpointMethodSpec
import akka.runtime.sdk.spi.Internet
import akka.runtime.sdk.spi.ProjectServiceNamePattern
import akka.runtime.sdk.spi.ServiceNamePattern
import akka.runtime.sdk.spi.SpiJsonSchema
import akka.runtime.sdk.spi.SpiffePattern
import akka.runtime.sdk.spi.StaticClaim
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

object HttpEndpointDescriptorFactorySpec {
  object Spec {
    val empty = Spec()

    def apply(
        parameters: Seq[HttpEndpointMethodSpec.Parameter] = Seq.empty,
        requestBody: Option[HttpEndpointMethodSpec.RequestBody] = None): HttpEndpointMethodSpec =
      new HttpEndpointMethodSpec(parameters, requestBody)

    def parameter(name: String, schema: SpiJsonSchema.JsonSchemaDataType): HttpEndpointMethodSpec.Parameter =
      new HttpEndpointMethodSpec.PathParameter(name, schema)

    def jsonBody(schema: SpiJsonSchema.JsonSchemaDataType): Option[HttpEndpointMethodSpec.RequestBody] =
      Some(new HttpEndpointMethodSpec.JsonRequestBody(schema))

    def textBody(description: String = null): Option[HttpEndpointMethodSpec.RequestBody] =
      Some(new HttpEndpointMethodSpec.TextRequestBody(Option(description)))

    def lowLevelBody(
        description: String = null,
        required: Boolean = false): Option[HttpEndpointMethodSpec.RequestBody] =
      Some(new HttpEndpointMethodSpec.LowLevelRequestBody(Option(description), required))
  }
}

class HttpEndpointDescriptorFactorySpec extends AnyWordSpec with Matchers {
  import HttpEndpointDescriptorFactorySpec._
  import JsonSchemaSpec._

  "The HttpEndpointDescriptorFactory" should {
    "parse annotations on an endpoint class into a descriptor" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpoint], _ => null)
      val byMethodName = descriptor.methods.map(md => md.userMethod.getName -> md).toMap

      descriptor.mainPath should ===(Some("/prefix/"))
      descriptor.methods should have size 6
      descriptor.componentOptions.aclOpt shouldBe empty
      descriptor.componentOptions.jwtOpt shouldBe empty

      val itParameter = Spec.parameter("it", Schema.string())
      val aThingJsonBody = Spec.jsonBody(
        Schema.jsonObject(properties = Map("someProperty" -> Schema.string()), required = Seq("someProperty")))

      val list = byMethodName("list")
      list.pathExpression should ===("")
      list.httpMethod should ===(HttpMethods.GET)
      list.methodSpec should ===(Spec.empty)

      val get = byMethodName("get")
      get.pathExpression should ===("{it}")
      get.httpMethod should ===(HttpMethods.GET)
      get.methodSpec should ===(Spec(parameters = Seq(itParameter)))

      val create = byMethodName("create")
      create.pathExpression should ===("{it}")
      create.httpMethod should ===(HttpMethods.POST)
      create.methodSpec should ===(Spec(parameters = Seq(itParameter), requestBody = aThingJsonBody))

      val delete = byMethodName("delete")
      delete.pathExpression should ===("{it}")
      delete.httpMethod should ===(HttpMethods.DELETE)
      delete.methodSpec should ===(Spec(parameters = Seq(itParameter)))

      val update = byMethodName("update")
      update.pathExpression should ===("{it}")
      update.httpMethod should ===(HttpMethods.PUT)
      update.methodSpec should ===(Spec(parameters = Seq(itParameter), requestBody = aThingJsonBody))

      val patch = byMethodName("patch")
      patch.pathExpression should ===("{it}")
      patch.httpMethod should ===(HttpMethods.PATCH)
      patch.methodSpec should ===(Spec(parameters = Seq(itParameter), requestBody = aThingJsonBody))
    }

    "create endpoint method specs" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointSpecs], _ => null)
      val byMethodName = descriptor.methods.map(md => md.userMethod.getName -> md).toMap

      descriptor.mainPath shouldBe Some("/test-specs/")
      descriptor.methods should have size 10

      val parametersOnly = byMethodName("parametersOnly")
      parametersOnly.pathExpression shouldBe "parameters-only/{someString}/and/{someInt}"
      parametersOnly.httpMethod shouldBe HttpMethods.GET
      parametersOnly.methodSpec shouldBe Spec(parameters = Seq(
        Spec.parameter("someString", Schema.string("some string")),
        Spec.parameter("someInt", Schema.integer("some int"))))

      def someObjectBody(description: String = null): Option[HttpEndpointMethodSpec.RequestBody] =
        Spec.jsonBody(
          Schema.jsonObject(
            description = description,
            properties = Map(
              "someString" -> Schema.string("some string"),
              "optionalString" -> Schema.string(),
              "someBoolean" -> Schema.boolean(),
              "someInt" -> Schema.integer(),
              "optionalDouble" -> Schema.number("optional double")),
            required = Seq("someBoolean", "someInt", "someString")))

      val parametersAndBody = byMethodName("parametersAndBody")
      parametersAndBody.pathExpression shouldBe "parameters-and-body/{someString}/and/{someDouble}"
      parametersAndBody.httpMethod shouldBe HttpMethods.POST
      parametersAndBody.methodSpec shouldBe Spec(
        parameters = Seq(Spec.parameter("someString", Schema.string()), Spec.parameter("someDouble", Schema.number())),
        requestBody = someObjectBody())

      val bodyOnly = byMethodName("bodyOnly")
      bodyOnly.pathExpression shouldBe "body-only"
      bodyOnly.httpMethod shouldBe HttpMethods.POST
      bodyOnly.methodSpec shouldBe Spec(requestBody = someObjectBody("some body"))

      val parametersAndTextBody = byMethodName("parametersAndTextBody")
      parametersAndTextBody.pathExpression shouldBe "parameters-and-text-body/{someInt}"
      parametersAndTextBody.httpMethod shouldBe HttpMethods.POST
      parametersAndTextBody.methodSpec shouldBe Spec(
        parameters = Seq(Spec.parameter("someInt", Schema.integer())),
        requestBody = Spec.textBody("some body"))

      val textBodyOnly = byMethodName("textBodyOnly")
      textBodyOnly.pathExpression shouldBe "text-body-only"
      textBodyOnly.httpMethod shouldBe HttpMethods.POST
      textBodyOnly.methodSpec shouldBe Spec(requestBody = Spec.textBody("some body"))

      // the runtime parses a body that is not a String as JSON
      val instantBodyOnly = byMethodName("instantBodyOnly")
      instantBodyOnly.methodSpec shouldBe Spec(requestBody = Spec.jsonBody(Schema.string("some body")))

      val parametersAndArrayBody = byMethodName("parametersAndArrayBody")
      parametersAndArrayBody.pathExpression shouldBe "parameters-and-array-body/{someString}/and/{someInt}"
      parametersAndArrayBody.httpMethod shouldBe HttpMethods.POST
      parametersAndArrayBody.methodSpec shouldBe Spec(
        parameters = Seq(Spec.parameter("someString", Schema.string()), Spec.parameter("someInt", Schema.integer())),
        requestBody = Spec.jsonBody(Schema.array(Schema.string())))

      val arrayBodyOnly = byMethodName("arrayBodyOnly")
      arrayBodyOnly.pathExpression shouldBe "array-body-only"
      arrayBodyOnly.httpMethod shouldBe HttpMethods.POST
      arrayBodyOnly.methodSpec shouldBe Spec(requestBody = Spec.jsonBody(Schema.array(Schema.number(), "some body")))

      val parametersAndLowLevelBody = byMethodName("parametersAndLowLevelBody")
      parametersAndLowLevelBody.pathExpression shouldBe "parameters-and-low-level-body/{someBoolean}"
      parametersAndLowLevelBody.httpMethod shouldBe HttpMethods.POST
      parametersAndLowLevelBody.methodSpec shouldBe Spec(
        parameters = Seq(Spec.parameter("someBoolean", Schema.boolean("some boolean"))),
        requestBody = Spec.lowLevelBody("some body", required = true))

      val lowLevelBodyOnly = byMethodName("lowLevelBodyOnly")
      lowLevelBodyOnly.pathExpression shouldBe "low-level-body-only"
      lowLevelBodyOnly.httpMethod shouldBe HttpMethods.POST
      lowLevelBodyOnly.methodSpec shouldBe Spec(requestBody = Spec.lowLevelBody())
    }

    "pick up routes inherited from a base class" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.InheritingEndpoint], _ => null)
      val byMethodName = descriptor.methods.map(md => md.userMethod.getName -> md).toMap

      descriptor.mainPath should ===(Some("/inheriting/"))
      byMethodName.keySet should ===(Set("inherited", "inheritedPost", "own", "overridden"))

      val inherited = byMethodName("inherited")
      inherited.pathExpression should ===("inherited")
      inherited.httpMethod should ===(HttpMethods.GET)

      val inheritedPost = byMethodName("inheritedPost")
      inheritedPost.pathExpression should ===("inherited-post")
      inheritedPost.httpMethod should ===(HttpMethods.POST)

      val overridden = byMethodName("overridden")
      overridden.pathExpression should ===("overridden")
      overridden.httpMethod should ===(HttpMethods.GET)
      overridden.userMethod.getDeclaringClass should ===(classOf[http.TestEndpoints.InheritingEndpoint])
    }

    "hide double slash when combining prefix with method path" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.WithRootPrefix], _ => null)
      val byMethodName = descriptor.methods.map(md => md.userMethod.getName -> md).toMap
      byMethodName("root").pathExpression shouldEqual ""
      byMethodName("a").pathExpression shouldEqual "a"
      byMethodName("b").pathExpression shouldEqual "b"
    }

    "parse ACL annotations into descriptor" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointAcls], _ => null)

      descriptor.mainPath should ===(Some("/acls/"))
      descriptor.methods should have size 5

      descriptor.componentOptions.aclOpt should not be empty
      descriptor.componentOptions.aclOpt.get.deny shouldBe List(All)
      descriptor.componentOptions.aclOpt.get.denyHttpCode should contain(NotFound)

      val byMethodName = descriptor.methods.map(md => md.userMethod.getName -> md).toMap

      val get = byMethodName("secret")
      get.methodOptions.acl should not be empty
      get.methodOptions.acl.get.allow.collect { case p: ServiceNamePattern => p.pattern } shouldEqual Seq(
        "backoffice-service")
      get.methodOptions.acl.get.deny shouldBe List(Internet)
      get.methodOptions.acl.get.denyHttpCode should contain(Unauthorized)

      val noAcl = byMethodName("noAcl")
      noAcl.methodOptions.acl shouldBe empty

      val thisAndThat = byMethodName("thisAndThat")
      thisAndThat.methodOptions.acl should not be empty
      thisAndThat.methodOptions.acl.get.allow.collect { case p: ServiceNamePattern => p.pattern } shouldBe Seq(
        "this",
        "that")
      thisAndThat.methodOptions.acl.get.deny shouldBe empty
      thisAndThat.methodOptions.acl.get.denyHttpCode should contain(Forbidden)

      val spiffe = byMethodName("spiffe")
      spiffe.methodOptions.acl should not be empty
      spiffe.methodOptions.acl.get.allow.collect { case p: SpiffePattern => p.pattern } shouldBe Seq("svc/checkout/*")

      val projectServices = byMethodName("projectServices")
      projectServices.methodOptions.acl.get.allow.collect { case p: ProjectServiceNamePattern =>
        p.pattern
      } shouldBe Seq("*")
      projectServices.methodOptions.acl.get.allow.collect { case p: ServiceNamePattern => p.pattern } shouldBe empty
    }

    "parse PARENT_PROJECT ACL rules at class level and in deny lists" in {
      val descriptor =
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointParentProjectAcls], _ => null)

      descriptor.componentOptions.aclOpt.get.allow.collect { case p: ProjectServiceNamePattern =>
        p.pattern
      } shouldBe Seq("parent-service")

      val denied = descriptor.methods.find(_.userMethod.getName == "denied").get
      denied.methodOptions.acl.get.deny.collect { case p: ProjectServiceNamePattern => p.pattern } shouldBe Seq(
        "other-service")
      denied.methodOptions.acl.get.deny.collect { case p: ServiceNamePattern => p.pattern } shouldBe empty
    }

    "parse ACL rules for services in other projects" in {
      val descriptor =
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointOtherProjectAcls], _ => null)

      descriptor.componentOptions.aclOpt.get.allow.collect { case p: ServiceNamePattern =>
        p.pattern -> p.project
      } shouldBe Seq("frontend" -> Some("other-project"))

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAclProject], _ => null)
      }.getMessage shouldBe AclDescriptorFactory.invalidProjectUsage

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAclProjectScope], _ => null)
      }.getMessage shouldBe AclDescriptorFactory.invalidProjectScopeUsage
    }

    "replace env vars in ACL service and project names" in {
      val descriptor =
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointEnvVarAcls], _ => null)

      descriptor.componentOptions.aclOpt.get.allow.collect { case p: ServiceNamePattern =>
        p.pattern -> p.project
      } shouldBe Seq("value1-frontend" -> Some("value2"))

      val parent = descriptor.methods.find(_.userMethod.getName == "parent").get
      parent.methodOptions.acl.get.deny.collect { case p: ProjectServiceNamePattern => p.pattern } shouldBe Seq(
        "value1")
    }

    "replace env vars in ACL SPIFFE patterns and check the result" in {
      val descriptor =
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointEnvVarSpiffeAcl], _ => null)

      descriptor.componentOptions.aclOpt.get.allow.collect { case p: SpiffePattern => p.pattern } shouldBe Seq(
        "svc/value1-checkout/**")

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidEnvVarSpiffeAcl], _ => null)
      }.getMessage should include("Invalid SPIFFE ACL pattern [svc/**/agent]")
    }

    "fail on a missing or empty env var in an ACL" in {
      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointMissingEnvVarAcl], _ => null)
      }.getMessage should include("env var is missing but it is used in ACL project [${MISSING_ENV}]")

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointEmptyEnvVarAcl], _ => null)
      }.getMessage should include("Empty ACL project after replacing env vars in [${EMPTY_ENV}]")

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointBlankEnvVarAcl], _ => null)
      }.getMessage should include("Empty ACL service after replacing env vars in [${BLANK_ENV}]")

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointPaddedEnvVarAcl], _ => null)
      }.getMessage should include("leading or trailing whitespace after replacing env vars in [${PADDED_ENV}]")
    }

    "fail on literal blank or padded ACL values" in {
      Seq(
        classOf[http.TestEndpoints.TestEndpointLiteralPaddedAcl],
        classOf[http.TestEndpoints.TestEndpointLiteralBlankAcl],
        classOf[http.TestEndpoints.TestEndpointDefaultMatcherAcl]).foreach { endpoint =>
        intercept[IllegalArgumentException] {
          HttpEndpointDescriptorFactory(endpoint, _ => null)
        }.getMessage should (include("Empty ACL service").or(include("leading or trailing whitespace")))
      }
    }

    "fail on an ACL env var value that contains a placeholder" in {
      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointNestedEnvVarAcl], _ => null)
      }.getMessage should include("contains a placeholder after replacing env vars in [${NESTED_ENV}]")
    }

    "replace env vars in bearer token issuers and reject invalid placeholders" in {
      val descriptor =
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointJwtIssuerEnvVar], _ => null)
      descriptor.componentOptions.jwtOpt.get.bearerTokenIssuers shouldBe List("value1-issuer", "b")

      intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointJwtIssuerInvalidPlaceholder], _ => null)
      }.getMessage should (include("bearer token issuer [${bad-name}]") and include("TestEndpointJwtIssuerInvalid"))
    }

    "throw error if annotations are not valid" in {
      assertThrows[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAcl], _ => null)
      }

      assertThrows[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAclSpiffe], _ => null)
      }

      val caught = intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAclDenyCode], _ => null)
      }
      caught.getMessage should include("Invalid HTTP status code: 123123")

      val spiffeCaught = intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAclSpiffePattern], _ => null)
      }
      spiffeCaught.getMessage should include("`**` is only allowed as the final token")

      val scopeCaught = intercept[IllegalArgumentException] {
        HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointInvalidAclScope], _ => null)
      }
      scopeCaught.getMessage shouldBe AclDescriptorFactory.invalidScopeUsage
    }

    // Utility to compare StaticClaim to avoid creating `equals` in the original.
    implicit class ClaimValuesWrapper(staticClaim: StaticClaim) {
      override def equals(obj: Any): Boolean = obj match {
        case sc: StaticClaim if sc.name == staticClaim.name =>
          (sc.content, staticClaim.content) match {
            case (cv0: ClaimValues, cv1: ClaimValues)   => cv0.content == cv1.content
            case (cp0: ClaimPattern, cp1: ClaimPattern) => cp0.content == cp1.content
            case _                                      => false
          }
        case _ => false
      }
      def toWrapper: ClaimValuesWrapper = this
    }

    "parse JWT class level annotations into the descriptor" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[http.TestEndpoints.TestEndpointJwtClassLevel], _ => null)
      val jwtComponentOptions = descriptor.componentOptions.jwtOpt.get

      jwtComponentOptions.validate shouldBe true
      jwtComponentOptions.bearerTokenIssuers shouldBe List("a", "b")
      (jwtComponentOptions.claims.map(_.toWrapper).toList should contain).allOf(
        new StaticClaim("aud", new ClaimValues(Set("value1.kalix.io"))),
        new StaticClaim("roles", new ClaimValues(Set("viewer", "editor"))),
        new StaticClaim("sub", new ClaimPattern("^sub-\\S+$")))

      descriptor.methods.head.methodOptions.jwtOpt shouldBe None
    }

    "parse JWT class and method level annotations into the descriptor" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[TestEndpointJwtClassAndMethodLevel], _ => null)
      val jwtComponentOptions = descriptor.componentOptions.jwtOpt.get

      jwtComponentOptions.validate shouldBe true
      jwtComponentOptions.bearerTokenIssuers shouldBe List("a", "b")
      (jwtComponentOptions.claims.map(_.toWrapper).toList should contain).allOf(
        new StaticClaim("aud", new ClaimValues(Set("value1.kalix.value2.io"))),
        new StaticClaim("roles", new ClaimValues(Set("viewer", "editor"))),
        new StaticClaim("sub", new ClaimPattern("^sub-\\S+$")))

      val jwtMethodOptions = descriptor.methods.head.methodOptions.jwtOpt.get
      jwtMethodOptions.validate shouldBe true
      jwtMethodOptions.bearerTokenIssuers shouldBe List("c", "d")
      (jwtMethodOptions.claims.map(_.toWrapper).toList should contain).allOf(
        new StaticClaim("aud", new ClaimValues(Set("value1.kalix.dev"))),
        new StaticClaim("roles", new ClaimValues(Set("admin"))),
        new StaticClaim("sub", new ClaimPattern("^-\\S+$")))
    }

    "parse JWT only method level annotations into the descriptor" in {
      val descriptor = HttpEndpointDescriptorFactory(classOf[TestEndpointJwtOnlyMethodLevel], _ => null)
      val jwtComponentOptions = descriptor.componentOptions.jwtOpt

      jwtComponentOptions shouldBe None

      val jwtMethodOptions = descriptor.methods.head.methodOptions.jwtOpt.get
      jwtMethodOptions.validate shouldBe true
      jwtMethodOptions.bearerTokenIssuers shouldBe List("c", "d")

      (jwtMethodOptions.claims.map(_.toWrapper).toList should contain).allOf(
        new StaticClaim("aud", new ClaimValues(Set("value1.kalix.dev"))),
        new StaticClaim("roles", new ClaimValues(Set("admin"))),
        new StaticClaim("sub", new ClaimPattern("^-\\S+$")))
    }

    "replace env vars with lower case names" in {
      HttpEndpointDescriptorFactory.extractEnvVars("one-${lower_env}-two", "origin-ref") shouldBe "one-lower-value-two"
    }

    "use the value of an env var as it is, including $ and \\" in {
      HttpEndpointDescriptorFactory.extractEnvVars("${DOLLAR_ENV}", "origin-ref") shouldBe "a$1\\b"
    }

    "complain about a placeholder that is not a valid env var name" in {
      Seq("${VAR:-x}", "${}", "${1ENV}", "one-${ENV}-${bad-name}").foreach { value =>
        intercept[IllegalArgumentException] {
          HttpEndpointDescriptorFactory.extractEnvVars(value, "origin-ref")
        }.getMessage should include(s"Invalid env var placeholder in claim [$value] in [origin-ref]")
      }
    }

    "complain if an ENV is missing in component level" in {
      val exception = intercept[IllegalArgumentException] {
        val valueClaimContent = "one-${ENV}-two-${ENV3}-three"
        HttpEndpointDescriptorFactory.extractEnvVars(
          valueClaimContent,
          "origin-ref") shouldBe "one-value1-two-value1-three"
      }
      exception.getMessage shouldBe "[ENV3] env var is missing but it is used in claim [one-${ENV}-two-${ENV3}-three] in [origin-ref]."
    }
  }
}
