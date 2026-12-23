package com.example;

import akka.javasdk.annotations.Acl;
import akka.javasdk.annotations.http.Get;
import akka.javasdk.annotations.http.HttpEndpoint;

@HttpEndpoint("/api")
public class ValidHttpEndpointWithOtherProjectAcl {

  @Acl(allow = @Acl.Matcher(service = "*", project = "*"))
  @Get("/")
  public String list() {
    return "list";
  }
}
