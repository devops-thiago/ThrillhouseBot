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
package dev.thiagogonzaga.thrillhousebot.restart;

import io.quarkus.bootstrap.BootstrapAppModelFactory;
import io.quarkus.bootstrap.BootstrapException;
import io.quarkus.bootstrap.app.QuarkusBootstrap;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The bot as an operator runs it: the packaged JVM application, in a process of its own, so a test
 * can stop it with a signal and start it again. It is packaged once from the compiled classes, with
 * the H2 driver in place of PostgreSQL's.
 */
final class PackagedBot implements AutoCloseable {

  static final String WEBHOOK_SECRET = "restart-test-webhook-secret";

  private static final Duration START_LIMIT = Duration.ofSeconds(90);

  private final HttpClient http = HttpClient.newHttpClient();
  private final Process process;
  private final int port;
  private final Path log;

  private PackagedBot(Process process, int port, Path log) {
    this.process = process;
    this.port = port;
    this.log = log;
  }

  /** Packages the application into {@code target} and returns the jar to run. */
  static Path build(Path target) throws BootstrapException {
    var root = Path.of("").toAbsolutePath();
    var model =
        BootstrapAppModelFactory.newInstance()
            .setTest(true)
            .setProjectRoot(root)
            .resolveAppModel()
            .getApplicationModel();
    var properties = new Properties();
    properties.setProperty("DATASOURCE_DB_KIND", "h2");
    properties.setProperty("quarkus.package.jar.type", "fast-jar");
    try (var curated =
        QuarkusBootstrap.builder()
            .setExistingModel(model)
            .setApplicationRoot(root.resolve("target/classes"))
            .setProjectRoot(root)
            .setTargetDirectory(target)
            .setMode(QuarkusBootstrap.Mode.PROD)
            .setIsolateDeployment(true)
            .setBaseName("restart-test")
            .setBuildSystemProperties(properties)
            .build()
            .bootstrap()) {
      return curated.createAugmentor().createProductionApplication().getJar().getPath();
    }
  }

  /**
   * Starts the jar with {@code settings} as its environment, trusting {@code certificate}, and
   * waits until it is ready.
   */
  static PackagedBot start(
      Path jar, Path log, TestCertificate certificate, Map<String, String> settings)
      throws Exception {
    int port;
    try (var socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    var command =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx512m",
                "-Djavax.net.ssl.trustStore=" + certificate.trust(),
                "-Djavax.net.ssl.trustStorePassword=" + TestCertificate.PASSWORD,
                "-jar",
                jar.toString())
            .directory(jar.getParent().toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
    // Nothing of the machine's own environment reaches the bot.
    command.environment().clear();
    command.environment().putAll(settings);
    command.environment().put("PORT", Integer.toString(port));
    command.environment().put("ALLOW_PLAIN_HTTP", "true");
    command.environment().put("GITHUB_WEBHOOK_SECRET", WEBHOOK_SECRET);
    var bot = new PackagedBot(command.start(), port, log);
    bot.endWithThisProcess();
    try {
      Eventually.within(START_LIMIT, "the bot is ready", bot::isReady);
      return bot;
    } catch (AssertionError e) {
      bot.kill();
      throw new AssertionError(e.getMessage() + "\n" + Files.readString(log), e);
    }
  }

  /** Kills the bot when this JVM is gone, however it went: a killed one runs no cleanup. */
  private void endWithThisProcess() throws IOException {
    var test = ProcessHandle.current().pid();
    var bot = process.pid();
    var watch =
        """
        while kill -0 %1$d && kill -0 %2$d; do sleep 1; done
        kill -0 %1$d || kill -9 %2$d"""
            .formatted(test, bot);
    new ProcessBuilder("sh", "-c", watch)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .start();
  }

  private boolean isReady() throws InterruptedException {
    if (!process.isAlive()) {
      throw new AssertionError("the bot stopped while starting");
    }
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/q/health/ready"))
            .timeout(Duration.ofSeconds(5))
            .build();
    try {
      return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
    } catch (IOException _) {
      return false;
    }
  }

  /** Delivers a signed webhook and returns the status the bot answered. */
  int deliver(String event, String payload)
      throws IOException, InterruptedException, GeneralSecurityException {
    var body = payload.getBytes(StandardCharsets.UTF_8);
    var mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/webhook"))
            .header("Content-Type", "application/json")
            .header("X-GitHub-Event", event)
            .header("X-GitHub-Delivery", UUID.randomUUID().toString())
            .header("X-Hub-Signature-256", "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  /** Sends SIGTERM and waits for the process to end. */
  void stop() throws InterruptedException {
    process.destroy();
    end();
  }

  /** Sends SIGKILL: nothing in the process runs after it. */
  void kill() throws InterruptedException {
    process.destroyForcibly();
    end();
  }

  private void end() throws InterruptedException {
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("the bot did not stop");
    }
  }

  String log() throws IOException {
    return Files.readString(log);
  }

  @Override
  public void close() {
    process.destroyForcibly();
    http.close();
  }
}
