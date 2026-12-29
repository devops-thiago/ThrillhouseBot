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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.AgroalConnectionFactoryConfiguration.TransactionIsolation;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.exceptionsorter.PostgreSQLExceptionSorter;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.Driver;

/**
 * The read timeout of the production database connections, bound from the shipped {@code
 * application.properties} and handed to the PostgreSQL driver the way Quarkus hands it over: as the
 * properties of {@code quarkus.datasource.jdbc.additional-jdbc-properties}.
 *
 * <p>The suite has no PostgreSQL server, so the driver talks to a socket that completes the
 * start-up exchange and then stays silent, as a half-open connection or a commit that never answers
 * does.
 */
class DatabaseSocketTimeoutTest {

  private static final String DRIVER_PROPERTIES =
      "quarkus.datasource.jdbc.additional-jdbc-properties.";
  private static final String VARIABLE = "DATABASE_SOCKET_TIMEOUT_SECONDS";
  private static final Duration NEVER_GAVE_UP = Duration.ofSeconds(5);

  @Test
  void prodBoundsEveryReadFromTheDatabase() throws Exception {
    assertEquals("300", driverProperties("prod", Map.of()).getProperty("socketTimeout"));
  }

  @Test
  void anOperatorChangesItOrSwitchesItOffThroughOneVariable() throws Exception {
    assertEquals(
        "45", driverProperties("prod", Map.of(VARIABLE, "45")).getProperty("socketTimeout"));
    assertEquals("0", driverProperties("prod", Map.of(VARIABLE, "0")).getProperty("socketTimeout"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"dev", "test"})
  void h2ProfilesGetNoDriverProperty(String profile) throws Exception {
    // H2 refuses a connection property it does not know, so the variable must not reach it.
    assertTrue(driverProperties(profile, Map.of(VARIABLE, "45")).isEmpty());
  }

  @Test
  void aReadTheServerNeverAnswersFailsAfterTheConfiguredTime() throws Exception {
    try (var server = new SilentPostgres();
        var connection = connect(server.url(""), driverProperties("prod", Map.of(VARIABLE, "1")))) {
      var failure = queryFailure(server, connection);

      assertEquals("08006", failure.getSQLState());
      assertTrue(connection.isClosed(), "the driver closes a connection whose read timed out");
    }
  }

  @Test
  void aValueInTheUrlWinsOverTheVariable() throws Exception {
    try (var server = new SilentPostgres();
        var connection =
            connect(
                server.url("&socketTimeout=1"),
                driverProperties("prod", Map.of(VARIABLE, "3600")))) {
      assertEquals("08006", queryFailure(server, connection).getSQLState());
    }
  }

  @Test
  void thePoolDropsATimedOutConnectionAndHandsOutAWorkingOne() throws Exception {
    try (var server = new SilentPostgres();
        var pool = pool(server.url(""), driverProperties("prod", Map.of(VARIABLE, "1")))) {
      try (var connection = pool.getConnection()) {
        queryFailure(server, connection);
      }

      try (var connection = pool.getConnection()) {
        assertTrue(connection.isValid(5), "the next caller gets a connection that answers");
      }
      assertEquals(2, server.connections(), "the timed-out connection was replaced, not reused");
      assertEquals(1, pool.getMetrics().flushCount());
    }
  }

  private static SQLException queryFailure(SilentPostgres server, Connection connection)
      throws IOException {
    try {
      return assertTimeoutPreemptively(
          NEVER_GAVE_UP,
          () ->
              assertThrows(
                  SQLException.class,
                  () -> {
                    try (var statement = connection.createStatement()) {
                      statement.execute("SELECT 1");
                    }
                  }),
          "the read waited on a silent server with no limit");
    } catch (AssertionError stillWaiting) {
      // Ends the abandoned read, which holds the connection's lock and would block its close.
      server.close();
      throw stillWaiting;
    }
  }

  private static Connection connect(String url, Properties properties) throws SQLException {
    return new Driver().connect(url, properties);
  }

  /**
   * A pool of one connection, set up for PostgreSQL as Quarkus sets up the datasource's. The
   * isolation level is given so that the pool sets it instead of asking the server for it.
   */
  private static AgroalDataSource pool(String url, Properties properties) throws SQLException {
    var configuration = new AgroalDataSourceConfigurationSupplier().metricsEnabled();
    var poolConfiguration =
        configuration
            .connectionPoolConfiguration()
            .maxSize(1)
            .exceptionSorter(new PostgreSQLExceptionSorter());
    var factory =
        poolConfiguration
            .connectionFactoryConfiguration()
            .jdbcUrl(url)
            .jdbcTransactionIsolation(TransactionIsolation.READ_COMMITTED);
    properties
        .stringPropertyNames()
        .forEach(n -> factory.jdbcProperty(n, properties.getProperty(n)));
    return AgroalDataSource.from(configuration);
  }

  /**
   * What Quarkus passes to the driver for a profile: every key under {@code
   * additional-jdbc-properties}, with the given environment variables set.
   */
  private static Properties driverProperties(String profile, Map<String, String> environment)
      throws Exception {
    var sources = new ArrayList<URL>();
    sources.add(Paths.get("src/main/resources/application.properties").toUri().toURL());
    if ("test".equals(profile)) {
      sources.add(Paths.get("src/test/resources/application.properties").toUri().toURL());
    }
    var builder =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withValidateUnknown(false)
            .withProfile(profile)
            .withSources(new PropertiesConfigSource(environment, "environment", 400));
    for (int i = 0; i < sources.size(); i++) {
      builder.withSources(new PropertiesConfigSource(sources.get(i), 250 + i));
    }
    SmallRyeConfig config = builder.build();
    var properties = new Properties();
    for (String name : config.getPropertyNames()) {
      if (name.startsWith(DRIVER_PROPERTIES)) {
        properties.setProperty(
            name.substring(DRIVER_PROPERTIES.length()), config.getValue(name, String.class));
      }
    }
    return properties;
  }

  /**
   * Speaks enough of the PostgreSQL protocol for the driver to connect and for the pool to set a
   * connection up. It reports a {@code SET} and the driver's validity check, an empty query, as
   * done, and reads every other statement without ever answering it.
   */
  private static final class SilentPostgres implements AutoCloseable {

    private static final byte[] AUTHENTICATED = {'R', 0, 0, 0, 8, 0, 0, 0, 0};
    private static final byte[] SERVER_VERSION = "server_version\00016.0\000".getBytes(US_ASCII);
    private static final byte[] READY = {'Z', 0, 0, 0, 5, 'I'};
    private static final byte[] EMPTY_QUERY = {'I', 0, 0, 0, 4};
    private static final byte[] SET_DONE = {'C', 0, 0, 0, 8, 'S', 'E', 'T', 0};
    private static final int QUERY = 'Q';

    private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    private final List<Socket> accepted = new CopyOnWriteArrayList<>();

    SilentPostgres() throws IOException {
      Thread.ofVirtual().start(this::accept);
    }

    /** Simple query mode, so that every statement arrives as one message holding its text. */
    String url(String parameters) {
      return "jdbc:postgresql://localhost:"
          + listener.getLocalPort()
          + "/bot?user=bot&sslmode=disable&gssEncMode=disable&assumeMinServerVersion=16"
          + "&preferQueryMode=simple"
          + parameters;
    }

    int connections() {
      return accepted.size();
    }

    private void accept() {
      while (!listener.isClosed()) {
        try {
          Socket socket = listener.accept();
          accepted.add(socket);
          Thread.ofVirtual().start(() -> serve(socket));
        } catch (IOException closed) {
          return;
        }
      }
    }

    private static void serve(Socket socket) {
      try (socket) {
        var in = new DataInputStream(socket.getInputStream());
        var out = new DataOutputStream(socket.getOutputStream());
        in.skipNBytes(in.readInt() - 4L);
        out.write(AUTHENTICATED);
        out.writeByte('S');
        out.writeInt(SERVER_VERSION.length + 4);
        out.write(SERVER_VERSION);
        out.write(READY);
        out.flush();
        while (true) {
          int type = in.readUnsignedByte();
          String text = new String(in.readNBytes(in.readInt() - 4), US_ASCII).trim();
          if (type == QUERY && (text.isEmpty() || text.startsWith("SET "))) {
            out.write(text.isEmpty() ? EMPTY_QUERY : SET_DONE);
            out.write(READY);
            out.flush();
          }
        }
      } catch (IOException disconnected) {
        // The driver closed its end.
      }
    }

    @Override
    public void close() throws IOException {
      listener.close();
      for (Socket socket : accepted) {
        socket.close();
      }
    }
  }
}
