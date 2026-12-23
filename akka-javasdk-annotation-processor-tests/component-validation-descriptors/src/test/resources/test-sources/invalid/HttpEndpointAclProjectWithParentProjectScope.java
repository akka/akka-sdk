package com.example;

import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.http.Get;
import akka.javasdk.annotations.http.HttpEndpoint;

@HttpEndpoint("/api")
public class HttpEndpointAclProjectWithParentProjectScope {

  @Acl(
      allow = @Acl.Matcher(
          service = "frontend",
          project = "other-project",
          scope = Acl.Scope.PARENT_PROJECT))
  @Get("/")
  public String list() {
    return "list";
  }
}
