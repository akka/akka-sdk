/*
 * Copyright (C) 2021-2026 Lightbend Inc. <https://www.lightbend.com>
 */

package akka.javasdk.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

public class MockA2aAgentSettingsTest {

  @Test
  public void shouldKeepTheLastMockOfAName() {
    var first = MockA2aAgent.named("claims").withSkill("a", "A", message -> "first");
    var other = MockA2aAgent.named("billing").withSkill("b", "B", message -> "other");
    var second = MockA2aAgent.named("claims").withSkill("a", "A", message -> "second");

    var settings =
        TestKit.Settings.DEFAULT
            .withMockedA2aAgent(first)
            .withMockedA2aAgent(other)
            .withMockedA2aAgent(second);

    assertThat(settings.a2aMocks).containsExactly(other, second);
  }
}
