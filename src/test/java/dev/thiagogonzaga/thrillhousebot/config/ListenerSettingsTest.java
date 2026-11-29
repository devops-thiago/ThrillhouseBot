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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The listener starts with a certificate, or with plain HTTP asked for, and with neither it does
 * not start. The properties are the ones Quarkus reads.
 */
class ListenerSettingsTest {

  private static final String CERTIFICATE = "quarkus.http.ssl.certificate.files";
  private static final String KEY = "quarkus.http.ssl.certificate.key-files";
  private static final String NEITHER =
      "The listener has no TLS certificate and plain HTTP is not allowed: set TLS_CERT_FILE and"
          + " TLS_KEY_FILE to serve HTTPS, or set ALLOW_PLAIN_HTTP=true when a proxy in front of"
          + " the bot terminates TLS";

  private static Function<String, Optional<String>> properties(String... pairs) {
    var values = new HashMap<String, String>();
    for (int i = 0; i < pairs.length; i += 2) {
      values.put(pairs[i], pairs[i + 1]);
    }
    return name -> Optional.ofNullable(values.get(name));
  }

  @ParameterizedTest
  @ValueSource(strings = {"disabled", "DISABLED", "redirect", "", "  ", "yes"})
  void refusesNoCertificateUnlessPlainHttpIsEnabled(String insecureRequests) {
    var property = properties(ListenerSettings.INSECURE_REQUESTS, insecureRequests);

    assertEquals(List.of(NEITHER), ListenerSettings.problems(property));
  }

  @Test
  void refusesNoCertificateWhenNothingIsSetAtAll() {
    assertEquals(List.of(NEITHER), ListenerSettings.problems(properties()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"enabled", "ENABLED", " enabled "})
  void acceptsPlainHttpThatWasAskedFor(String insecureRequests) {
    var property = properties(ListenerSettings.INSECURE_REQUESTS, insecureRequests);

    assertEquals(List.of(), ListenerSettings.problems(property));
    assertTrue(ListenerSettings.servesPlainHttp(property));
    assertFalse(ListenerSettings.servesHttps(property));
  }

  @ParameterizedTest
  @ValueSource(strings = {"disabled", "redirect", "enabled"})
  void acceptsACertificateAndItsKeyWhateverThePlainPortDoes(String insecureRequests) {
    var property =
        properties(
            ListenerSettings.INSECURE_REQUESTS,
            insecureRequests,
            CERTIFICATE,
            "a.crt",
            KEY,
            "a.key");

    assertEquals(List.of(), ListenerSettings.problems(property));
    assertTrue(ListenerSettings.servesHttps(property));
    assertEquals("enabled".equals(insecureRequests), ListenerSettings.servesPlainHttp(property));
  }

  @ParameterizedTest
  @CsvSource({
    "quarkus.http.ssl.certificate.files, TLS_CERT_FILE, TLS_KEY_FILE",
    "quarkus.http.ssl.certificate.key-files, TLS_KEY_FILE, TLS_CERT_FILE"
  })
  void refusesHalfOfTheCertificatePairEvenWithPlainHttpAllowed(
      String set, String named, String missing) {
    var property = properties(ListenerSettings.INSECURE_REQUESTS, "enabled", set, "/secret/path");

    var problems = ListenerSettings.problems(property);

    assertEquals(
        List.of(
            "TLS_CERT_FILE and TLS_KEY_FILE go together: "
                + named
                + " is set and "
                + missing
                + " is not"),
        problems);
    assertFalse(problems.getFirst().contains("/secret/path"), "a path is never repeated");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "quarkus.http.ssl.certificate.key-store-file",
        "quarkus.http.tls-configuration-name",
        "quarkus.tls.key-store.pem.0.cert",
        "quarkus.tls.key-store.p12.path",
        "quarkus.tls.key-store.jks.path"
      })
  void acceptsACertificateGivenToQuarkusAnotherWay(String name) {
    var property = properties(ListenerSettings.INSECURE_REQUESTS, "disabled", name, "value");

    assertEquals(List.of(), ListenerSettings.problems(property));
    assertTrue(ListenerSettings.servesHttps(property));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "enabled | false | Listener: plain HTTP (ALLOW_PLAIN_HTTP=true). The proxy in front of the"
            + " bot is expected to terminate TLS.",
        "enabled | true | Listener: HTTPS with the configured certificate, and plain HTTP"
            + " (ALLOW_PLAIN_HTTP=true).",
        "disabled | true | Listener: HTTPS with the configured certificate. The plain HTTP port is"
            + " closed.",
        "Redirect | true | Listener: HTTPS with the configured certificate. The plain HTTP port is"
            + " open only to redirect to it."
      })
  void theStartUpLogSaysWhatTheListenerServes(
      String insecureRequests, boolean certificate, String expected) {
    var property =
        certificate
            ? properties(
                ListenerSettings.INSECURE_REQUESTS,
                insecureRequests,
                CERTIFICATE,
                "a.crt",
                KEY,
                "a.key")
            : properties(ListenerSettings.INSECURE_REQUESTS, insecureRequests);

    assertEquals(expected, ListenerSettings.status(property));
  }

  @Test
  void aCertificateWithoutItsKeyServesNoHttps() {
    assertFalse(ListenerSettings.servesHttps(properties(CERTIFICATE, "a.crt")));
    assertFalse(ListenerSettings.servesHttps(properties(KEY, "a.key")));
  }

  @Test
  void aBlankCertificateSettingIsNoCertificate() {
    var blank = Map.of(CERTIFICATE, " ", KEY, "");

    assertFalse(ListenerSettings.servesHttps(name -> Optional.ofNullable(blank.get(name))));
  }
}
