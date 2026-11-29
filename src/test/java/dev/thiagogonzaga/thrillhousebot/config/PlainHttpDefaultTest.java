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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Pins what the shipped {@code application.properties} does to the plain HTTP port. Every test that
 * boots the application allows plain HTTP, so only this one sees the default an operator gets:
 * Quarkus opens the port unless told not to, and a mistake in how the bot tells it would leave the
 * port open with nothing failing.
 */
class PlainHttpDefaultTest {

  private static final Path PROPERTIES = Path.of("src/main/resources/application.properties");

  /** The shipped properties under the production profile, with {@code overrides} on top. */
  private static SmallRyeConfig shipped(Map<String, String> overrides) throws IOException {
    var properties = new Properties();
    try (var reader = Files.newBufferedReader(PROPERTIES)) {
      properties.load(reader);
    }
    var shipped = new HashMap<String, String>();
    properties.forEach((key, value) -> shipped.put(key.toString(), value.toString()));
    return new SmallRyeConfigBuilder()
        .withProfile("prod")
        .withSources(new PropertiesConfigSource(shipped, "application.properties", 250))
        .withSources(new PropertiesConfigSource(overrides, "overrides", 300))
        .withInterceptors(new PlainHttpInterceptor())
        .addDefaultInterceptors()
        .build();
  }

  /** The value of {@code name} with its expressions expanded, or null when it has none. */
  private static String valueOf(SmallRyeConfig config, String name) {
    return config.getConfigValue(name).getValue();
  }

  @Test
  void thePlainPortShipsClosedAndTheBotThenRefusesToStart() throws IOException {
    var config = shipped(Map.of());

    assertEquals("false", valueOf(config, ListenerSettings.ALLOW_PLAIN_HTTP));
    assertEquals("disabled", valueOf(config, ListenerSettings.INSECURE_REQUESTS));
    assertEquals(
        1, ListenerSettings.problems(name -> config.getOptionalValue(name, String.class)).size());
  }

  @ParameterizedTest
  @CsvSource({"true, enabled", "TRUE, enabled", "false, disabled", "yes, disabled", "1, disabled"})
  void thePlainPortFollowsTheBotsOwnSetting(String allowed, String expected) throws IOException {
    var config = shipped(Map.of(ListenerSettings.ALLOW_PLAIN_HTTP, allowed));

    assertEquals(expected, valueOf(config, ListenerSettings.INSECURE_REQUESTS));
  }

  @Test
  void aValueSetOnTheQuarkusSettingWins() throws IOException {
    var config =
        shipped(
            Map.of(
                ListenerSettings.ALLOW_PLAIN_HTTP,
                "true",
                ListenerSettings.INSECURE_REQUESTS,
                "redirect"));

    assertEquals("redirect", valueOf(config, ListenerSettings.INSECURE_REQUESTS));
  }

  @Test
  void aCertificateOpensHttpsWithThePlainPortStillClosed() throws IOException {
    var config =
        shipped(
            Map.of(
                "quarkus.http.ssl.certificate.files", "tls.crt",
                "quarkus.http.ssl.certificate.key-files", "tls.key"));
    var problems = ListenerSettings.problems(name -> config.getOptionalValue(name, String.class));

    assertEquals(List.of(), problems);
    assertEquals("disabled", valueOf(config, ListenerSettings.INSECURE_REQUESTS));
  }

  @Test
  void developmentModeAllowsPlainHttpAndNoOtherProfileDoes() throws IOException {
    var lines = Files.readAllLines(PROPERTIES);

    assertEquals(
        List.of("%dev.thrillhousebot.listener.allow-plain-http=true"),
        lines.stream()
            .filter(line -> line.contains(".allow-plain-http=") && line.startsWith("%"))
            .toList());
    assertFalse(lines.stream().anyMatch(line -> line.contains("insecure-requests=")));
  }

  @Test
  void anotherPropertyIsLeftAsItIs() throws IOException {
    assertNull(valueOf(shipped(Map.of()), "thrillhousebot.no-such-setting"));
  }
}
