/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl

import java.util
import java.util.Optional

import scala.jdk.CollectionConverters.IterableHasAsJava
import scala.jdk.OptionConverters._

import akka.annotation.InternalApi
import akka.javasdk.Principal
import akka.javasdk.Principals
import akka.runtime.sdk.spi.RequestPrincipalService

/**
 * INTERNAL API
 */
@InternalApi
private[akka] final case class PrincipalsImpl(source: Option[String], callerService: Option[RequestPrincipalService])
    extends Principals {

  override def isInternet: Boolean = source.contains("internet")
  override def isSelf: Boolean = source.contains("self")
  override def isBackoffice: Boolean = source.contains("backoffice")

  private def localService: Option[String] = callerService.filter(_.local).map(_.service)

  override def isLocalService(name: String): Boolean = localService.contains(name)

  override def isAnyLocalService: Boolean = localService.nonEmpty

  override def getLocalService: Optional[String] = localService.toJava

  override def isService(name: String, project: String): Boolean =
    callerService.exists(caller => caller.service == name && caller.project == project)

  override def isAnyService: Boolean = callerService.nonEmpty

  override def getService: Optional[Principal.Service] = callerService.map(toPrincipal).toJava

  override def get(): util.Collection[Principal] = (source.collect {
    case "internet"   => Principal.INTERNET
    case "self"       => Principal.SELF
    case "backoffice" => Principal.BACKOFFICE
  } ++ callerService.map(toPrincipal)).asJavaCollection

  private def toPrincipal(caller: RequestPrincipalService): Principal.Service =
    if (caller.local) Principal.localService(caller.service, caller.project)
    else Principal.service(caller.service, caller.project)
}
