/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.a2a;

/** The response of an A2A endpoint to a message. */
public sealed interface A2aResponse permits A2aAgentMessage, A2aTask {}
