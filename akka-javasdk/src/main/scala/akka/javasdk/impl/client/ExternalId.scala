/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.impl.client

import akka.annotation.InternalApi
import io.opentelemetry.api.baggage.Baggage
import io.opentelemetry.context.{ Context => OtelContext }

/**
 * INTERNAL API
 */
@InternalApi
private[javasdk] object ExternalId {

  /** The baggage key that carries the external id to the runtime. */
  val BaggageKey = "akka.external.id"

  /** The longest external id that the runtime lists ledger records by. */
  val MaxLength = 256

  /** The external id in the baggage of the context. */
  def get(context: OtelContext): Option[String] =
    Option(Baggage.fromContext(context).getEntryValue(BaggageKey))

  /**
   * The context with the external id in its baggage. An external id that the context already carries stays in place.
   */
  def set(context: Option[OtelContext], externalId: String): OtelContext = {
    if (externalId eq null) throw new NullPointerException("External id is null")
    if (externalId.isEmpty) throw new IllegalArgumentException("Empty external id not allowed")
    if (externalId.length > MaxLength)
      throw new IllegalArgumentException(s"External id is longer than $MaxLength characters")
    if (externalId.indexOf('\u0000') >= 0)
      throw new IllegalArgumentException("External id with the null character U+0000 not allowed")
    val current = context.getOrElse(OtelContext.root())
    val baggage = Baggage.fromContext(current)
    if (baggage.getEntryValue(BaggageKey) ne null) current
    else current.`with`(baggage.toBuilder.put(BaggageKey, externalId).build())
  }
}
