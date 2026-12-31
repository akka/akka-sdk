package com.example;

import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.http.Get;
import akka.javasdk.annotations.http.HttpEndpoint;

@HttpEndpoint("/api")
public class HttpEndpointAclProjectWithoutService {

  @Acl(allow = @Acl.Matcher(spiffe = "svc/checkout/*", project = "other-project"))
  @Get("/")
  public String list() {
    return "list";
  }
}
