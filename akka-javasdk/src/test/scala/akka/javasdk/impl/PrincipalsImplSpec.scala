/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import akka.javasdk.Principal
import akka.runtime.sdk.spi.RequestPrincipalService
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class PrincipalsImplSpec extends AnyWordSpec with Matchers {

  private def from(service: String, project: String, local: Boolean) =
    PrincipalsImpl(None, Some(new RequestPrincipalService(service, project, local)))

  "PrincipalsImpl" should {

    "expose a service in the local project" in {
      val principals = from("cart", "p1", local = true)

      principals.isLocalService("cart") shouldBe true
      principals.isAnyLocalService shouldBe true
      principals.getLocalService.toScala shouldBe Some("cart")
      principals.isService("cart", "p1") shouldBe true
      principals.isService("cart", "p2") shouldBe false
      principals.isAnyService shouldBe true

      val service = principals.getService.get
      service.isLocal shouldBe true
      service.getProject shouldBe "p1"
      // a principal created without a project matches the principal of a request
      principals.get.asScala.toList shouldBe List(Principal.localService("cart"))
      service.hashCode shouldBe Principal.localService("cart").hashCode
    }

    "not expose a service in another project as local" in {
      val principals = from("cart", "p2", local = false)

      principals.isLocalService("cart") shouldBe false
      principals.isAnyLocalService shouldBe false
      principals.getLocalService.toScala shouldBe None
      principals.isService("cart", "p2") shouldBe true
      principals.isService("cart", "p1") shouldBe false
      principals.isAnyService shouldBe true
      principals.getService.toScala shouldBe Some(Principal.service("cart", "p2"))
      principals.getService.get.isLocal shouldBe false
      principals.get.asScala.toList shouldBe List(Principal.service("cart", "p2"))
      principals.get.asScala should not contain Principal.localService("cart")
    }

    "have no service for a self request" in {
      val principals = PrincipalsImpl(Some("self"), None)

      principals.isAnyService shouldBe false
      principals.getService.toScala shouldBe None
      principals.get.asScala.toList shouldBe List(Principal.SELF)
    }
  }
}
