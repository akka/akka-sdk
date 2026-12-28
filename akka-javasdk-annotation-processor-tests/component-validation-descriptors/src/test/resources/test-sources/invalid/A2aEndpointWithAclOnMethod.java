/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package com.example;

import akka.javasdk.a2a.A2aUserMessage;
import akka.javasdk.a2a.A2aAgentMessage;
import akka.javasdk.a2a.AbstractA2aEndpoint;
import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.JWT;
import akka.javasdk.annotations.a2a.A2aEndpoint;

@A2aEndpoint(name = "Test", description = "A test agent", version = "1.0.0")
@Acl(allow = @Acl.Matcher(principal = Acl.Principal.ALL))
public class A2aEndpointWithAclOnMethod extends AbstractA2aEndpoint {
  @Override
  @Acl(deny = @Acl.Matcher(principal = Acl.Principal.INTERNET))
  public A2aAgentMessage onMessage(A2aUserMessage message) {
    return A2aAgentMessage.text("ok");
  }
}
