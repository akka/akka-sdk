package com.example.sanitizer;

// tag::all[]
import akka.javasdk.LogSanitizer;
import akka.javasdk.SanitizerContext;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TokenLogSanitizer implements LogSanitizer {

  private final Pattern keyValue;
  private final String replacement;

  public TokenLogSanitizer(SanitizerContext context) {
    var key = context.config().getString("key");
    this.keyValue = Pattern.compile(Pattern.quote(key) + "=\\S+");
    this.replacement = Matcher.quoteReplacement(key + "=[" + context.name() + "]");
  }

  @Override
  public String sanitize(String message) {
    // keeps the key and masks the value, for example token=[session-tokens]
    return keyValue.matcher(message).replaceAll(replacement);
  }
}
// end::all[]
