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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Refuses a listener that would serve plain HTTP without having been asked to. Webhook deliveries,
 * the dashboard's session cookie and its API calls all arrive on this listener, so it serves HTTPS
 * with the configured certificate, or plain HTTP only when {@code ALLOW_PLAIN_HTTP=true} says a
 * proxy in front of it terminates TLS.
 *
 * <p>It reads the properties Quarkus itself reads, so a certificate or the plain port set there
 * directly is judged like one set through the bot's own variables. A problem names settings and
 * never repeats a path.
 */
final class ListenerSettings {

  static final String INSECURE_REQUESTS = "quarkus.http.insecure-requests";
  static final String ALLOW_PLAIN_HTTP = "thrillhousebot.listener.allow-plain-http";

  private static final String CERTIFICATE = "quarkus.http.ssl.certificate.files";
  private static final String KEY = "quarkus.http.ssl.certificate.key-files";

  /** Other ways Quarkus is given the listener's certificate. */
  private static final List<String> OTHER_CERTIFICATE_SOURCES =
      List.of(
          "quarkus.http.ssl.certificate.key-store-file",
          "quarkus.http.tls-configuration-name",
          "quarkus.tls.key-store.pem.0.cert",
          "quarkus.tls.key-store.p12.path",
          "quarkus.tls.key-store.jks.path");

  private static final String ENABLED = "enabled";
  private static final String REDIRECT = "redirect";

  private ListenerSettings() {}

  /** What stops the listener from starting, empty when it may. */
  static List<String> problems(Function<String, Optional<String>> property) {
    var problems = new ArrayList<String>();
    var certificate = text(property, CERTIFICATE).isPresent();
    var key = text(property, KEY).isPresent();
    if (certificate != key) {
      problems.add(
          "TLS_CERT_FILE and TLS_KEY_FILE go together: "
              + (certificate ? "TLS_CERT_FILE" : "TLS_KEY_FILE")
              + " is set and "
              + (certificate ? "TLS_KEY_FILE" : "TLS_CERT_FILE")
              + " is not");
    } else if (!servesHttps(property) && !servesPlainHttp(property)) {
      problems.add(
          "The listener has no TLS certificate and plain HTTP is not allowed: set TLS_CERT_FILE"
              + " and TLS_KEY_FILE to serve HTTPS, or set ALLOW_PLAIN_HTTP=true when a proxy in"
              + " front of the bot terminates TLS");
    }
    return problems;
  }

  /** One line for the start-up log saying what the listener serves. */
  static String status(Function<String, Optional<String>> property) {
    if (!servesHttps(property)) {
      return "Listener: plain HTTP (ALLOW_PLAIN_HTTP=true). The proxy in front of the bot is"
          + " expected to terminate TLS.";
    }
    if (servesPlainHttp(property)) {
      return "Listener: HTTPS with the configured certificate, and plain HTTP"
          + " (ALLOW_PLAIN_HTTP=true).";
    }
    return insecureRequests(property).filter(REDIRECT::equals).isPresent()
        ? "Listener: HTTPS with the configured certificate. The plain HTTP port is open only to"
            + " redirect to it."
        : "Listener: HTTPS with the configured certificate. The plain HTTP port is closed.";
  }

  /** Whether a certificate is configured, by the bot's variables or on Quarkus directly. */
  static boolean servesHttps(Function<String, Optional<String>> property) {
    return (text(property, CERTIFICATE).isPresent() && text(property, KEY).isPresent())
        || OTHER_CERTIFICATE_SOURCES.stream().anyMatch(name -> text(property, name).isPresent());
  }

  /**
   * Whether the plain HTTP port answers requests. {@code redirect} opens it only to send the
   * request to the HTTPS port, which is not serving plain HTTP.
   */
  static boolean servesPlainHttp(Function<String, Optional<String>> property) {
    return insecureRequests(property).filter(ENABLED::equals).isPresent();
  }

  /** What Quarkus is told to do with the plain HTTP port, in lower case. */
  private static Optional<String> insecureRequests(Function<String, Optional<String>> property) {
    return text(property, INSECURE_REQUESTS).map(value -> value.toLowerCase(Locale.ROOT));
  }

  private static Optional<String> text(Function<String, Optional<String>> property, String name) {
    return property.apply(name).map(String::strip).filter(value -> !value.isEmpty());
  }
}
