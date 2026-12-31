/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class PrincipalSpec extends AnyWordSpec with Matchers {

  private def local(name: String, project: String): Principal.Service = Principal.localService(name, project)
  private def localWithoutProject(name: String): Principal.Service = Principal.localService(name)
  private def other(name: String, project: String): Principal.Service = Principal.service(name, project)

  // covers each combination of name, project and locality, with a separate instance for each call
  private def services: Seq[Principal.Service] =
    for {
      name <- Seq("cart", "payment")
      service <- Seq(
        localWithoutProject(name),
        local(name, "p1"),
        local(name, "p2"),
        other(name, "p1"),
        other(name, "p2"))
    } yield service

  "Principal.Service" should {

    "be equal to the same service" in {
      other("cart", "p1") shouldBe other("cart", "p1")
      local("cart", "p1") shouldBe local("cart", "p1")
      localWithoutProject("cart") shouldBe localWithoutProject("cart")
    }

    "ignore the project when comparing local services" in {
      local("cart", "p1") shouldBe local("cart", "p2")
      local("cart", "p1") shouldBe localWithoutProject("cart")
      local("cart", "p1").hashCode shouldBe local("cart", "p2").hashCode
      local("cart", "p1").hashCode shouldBe localWithoutProject("cart").hashCode
    }

    "not be equal to a local service when it is not local, even with the same project" in {
      other("cart", "p1") should not be local("cart", "p1")
      local("cart", "p1") should not be other("cart", "p1")
      other("cart", "p1") should not be localWithoutProject("cart")
      localWithoutProject("cart") should not be other("cart", "p1")
    }

    "compare the project of services that are not local" in {
      other("cart", "p1") should not be other("cart", "p2")
    }

    "compare the name" in {
      other("cart", "p1") should not be other("payment", "p1")
      local("cart", "p1") should not be local("payment", "p1")
    }

    "not be equal to null or to other types" in {
      for (service <- services) {
        service.equals(null) shouldBe false
        service.equals("cart") shouldBe false
        service.equals(Principal.SELF) shouldBe false
        Principal.SELF.equals(service) shouldBe false
      }
    }

    "follow the equals and hashCode contract" in {
      for (a <- services) {
        a.equals(a) shouldBe true
        a.hashCode shouldBe a.hashCode
        for (b <- services) {
          withClue(s"$a and $b: ") {
            a.equals(b) shouldBe b.equals(a)
            if (a.equals(b)) a.hashCode shouldBe b.hashCode
            for (c <- services if a.equals(b) && b.equals(c))
              a.equals(c) shouldBe true
          }
        }
      }
    }

    "be found in a hash based collection" in {
      val principals = Set[Principal](local("cart", "p1"), other("payment", "p2"))

      principals should contain(localWithoutProject("cart"))
      principals should contain(other("payment", "p2"))
      principals should not contain other("cart", "p1")
      principals should not contain localWithoutProject("payment")
    }

    "expose the name, project and locality" in {
      val service = other("cart", "p1")
      service.getName shouldBe "cart"
      service.getProject shouldBe "p1"
      service.isLocal shouldBe false

      local("cart", "p1").getProject shouldBe "p1"
      local("cart", "p1").isLocal shouldBe true
      localWithoutProject("cart").getProject shouldBe ""
      localWithoutProject("cart").isLocal shouldBe true
    }

    "require a name and a project" in {
      a[NullPointerException] should be thrownBy Principal.localService(null)
      a[NullPointerException] should be thrownBy Principal.localService(null, "p1")
      a[NullPointerException] should be thrownBy Principal.localService("cart", null)
      a[NullPointerException] should be thrownBy Principal.service(null, "p1")
      a[NullPointerException] should be thrownBy Principal.service("cart", null)
    }

    "reject an empty project for a service that is not local" in {
      an[IllegalArgumentException] should be thrownBy Principal.service("cart", "")
    }
  }
}
