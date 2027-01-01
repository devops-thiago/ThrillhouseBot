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

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.postgresql.PGProperty;

/**
 * The production datasource gives pgjdbc a socket timeout (#1794), whose own default waits forever.
 * Read through the shipped {@code application.properties} under the {@code prod} profile and handed
 * to the driver as Quarkus hands it, so a misspelt property name fails here.
 */
class DatabaseSocketTimeoutTest {

  private static final String PREFIX = "quarkus.datasource.jdbc.additional-jdbc-properties.";

  @Test
  void theBotStopsWaitingForPostgreSqlAfterFiveMinutes() throws Exception {
    assertEquals(300, socketTimeout(Map.of()));
  }

  @Test
  void theOperatorCanChangeTheLimitOrRemoveIt() throws Exception {
    assertEquals(1800, socketTimeout(Map.of("DATABASE_SOCKET_TIMEOUT", "1800")));
    assertEquals(0, socketTimeout(Map.of("DATABASE_SOCKET_TIMEOUT", "0")));
  }

  @Test
  void aTimeoutInTheDatabaseUrlWins() throws Exception {
    assertEquals(
        45,
        socketTimeout(
            Map.of(
                "DATABASE_URL",
                "jdbc:postgresql://db:5432/thrillhouse?socketTimeout=45",
                "DATABASE_SOCKET_TIMEOUT",
                "1800")));
  }

  /** The seconds the driver would use for a connection under {@code environment}. */
  private static int socketTimeout(Map<String, String> environment) throws Exception {
    var shipped = Path.of("src/main/resources/application.properties").toUri().toURL();
    var config =
        new SmallRyeConfigBuilder()
            .withProfile("prod")
            .addDefaultInterceptors()
            .withSources(new PropertiesConfigSource(shipped, 250))
            .withSources(new PropertiesConfigSource(environment, "environment", 300))
            .build();
    var properties = new Properties();
    for (var name : config.getPropertyNames()) {
      if (name.startsWith(PREFIX)) {
        properties.setProperty(
            name.substring(PREFIX.length()), config.getValue(name, String.class));
      }
    }
    var url = config.getValue("quarkus.datasource.jdbc.url", String.class);
    return PGProperty.SOCKET_TIMEOUT.getInt(Driver.parseURL(url, properties));
  }
}
