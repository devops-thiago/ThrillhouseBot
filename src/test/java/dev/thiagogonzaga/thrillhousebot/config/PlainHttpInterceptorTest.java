/*
 * Copyright 2026 Thiago Gonzaga
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.thiagogonzaga.thrillhousebot.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The plain port is closed unless the bot's own setting, read as it stands, is true. */
class PlainHttpInterceptorTest {

  private final PlainHttpInterceptor interceptor = new PlainHttpInterceptor();
  private final ConfigSourceInterceptorContext context = mock(ConfigSourceInterceptorContext.class);

  private static ConfigValue value(String name, String text) {
    return ConfigValue.builder().withName(name).withValue(text).build();
  }

  private String derived() {
    return interceptor.getValue(context, ListenerSettings.INSECURE_REQUESTS).getValue();
  }

  @Test
  void closesThePlainPortWhenTheBotsSettingIsMissing() {
    assertEquals("disabled", derived());
  }

  @Test
  void closesThePlainPortWhenTheBotsSettingHasNoValue() {
    when(context.restart(ListenerSettings.ALLOW_PLAIN_HTTP))
        .thenReturn(value(ListenerSettings.ALLOW_PLAIN_HTTP, null));

    assertEquals("disabled", derived());
  }

  @ParameterizedTest
  @CsvSource({"true, enabled", "' true ', enabled", "false, disabled", "'  ', disabled"})
  void followsTheBotsSetting(String allowed, String expected) {
    when(context.restart(ListenerSettings.ALLOW_PLAIN_HTTP))
        .thenReturn(value(ListenerSettings.ALLOW_PLAIN_HTTP, allowed));

    assertEquals(expected, derived());
  }

  @Test
  void aBlankQuarkusSettingIsAnsweredLikeAnUnsetOne() {
    when(context.proceed(ListenerSettings.INSECURE_REQUESTS))
        .thenReturn(value(ListenerSettings.INSECURE_REQUESTS, " "));
    when(context.restart(ListenerSettings.ALLOW_PLAIN_HTTP))
        .thenReturn(value(ListenerSettings.ALLOW_PLAIN_HTTP, "true"));

    assertEquals("enabled", derived());
  }

  @Test
  void aQuarkusSettingThatIsSetIsLeftAlone() {
    when(context.proceed(ListenerSettings.INSECURE_REQUESTS))
        .thenReturn(value(ListenerSettings.INSECURE_REQUESTS, "redirect"));

    assertEquals("redirect", derived());
  }

  @Test
  void anotherPropertyIsNotAnswered() {
    assertNull(interceptor.getValue(context, "quarkus.http.port"));
  }
}
