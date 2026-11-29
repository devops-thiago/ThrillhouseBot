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
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.smallrye.certs.CertificateGenerator;
import io.smallrye.certs.CertificateRequest;
import io.smallrye.certs.Format;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.util.Map;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * The application as an operator runs it without a proxy: a certificate and its key, and plain HTTP
 * not asked for. It answers over HTTPS and nothing listens on the plain port.
 */
@QuarkusTest
@TestProfile(HttpsListenerTest.CertificateOnly.class)
class HttpsListenerTest {

  public static class CertificateOnly implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      try {
        var directory = Files.createTempDirectory("listener-tls");
        new CertificateGenerator(directory, true)
            .generate(new CertificateRequest().withName("listener").withFormat(Format.PEM));
        return Map.of(
            "thrillhousebot.listener.allow-plain-http", "false",
            "quarkus.http.ssl.certificate.files", directory.resolve("listener.crt").toString(),
            "quarkus.http.ssl.certificate.key-files", directory.resolve("listener.key").toString(),
            "quarkus.http.test-port", String.valueOf(freePort()));
      } catch (Exception e) {
        throw new IllegalStateException("could not make the test certificate", e);
      }
    }

    private static int freePort() {
      try (var socket = new ServerSocket(0)) {
        return socket.getLocalPort();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  @TestHTTPResource(value = "/q/health/live", tls = true)
  URL health;

  @Test
  void answersOverHttps() {
    assertEquals("https", health.getProtocol());

    RestAssured.given().relaxedHTTPSValidation().when().get(health).then().statusCode(200);
  }

  @Test
  void nothingListensOnThePlainPort() {
    var config = ConfigProvider.getConfig();
    int plainPort = config.getValue("quarkus.http.test-port", Integer.class);

    assertEquals("disabled", config.getValue(ListenerSettings.INSECURE_REQUESTS, String.class));
    assertThrows(
        ConnectException.class,
        () -> {
          try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", plainPort), 2000);
          }
        });
  }
}
