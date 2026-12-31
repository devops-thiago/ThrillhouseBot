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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #1959: how {@code thrillhousebot.review.withheld-files} is read from the shipped properties and
 * the environment: the default list, a list an operator sets in its place, and an empty value,
 * which withholds nothing.
 */
class WithheldFilesConfigTest {

  private static final String KEY = "thrillhousebot.review.withheld-files";
  private static final String ENV = "REVIEW_WITHHELD_FILES";

  /** The key as {@code ThrillhouseConfig} declares it: optional, with the same default. */
  @ConfigMapping(prefix = "thrillhousebot.review")
  interface Probe {
    @WithDefault(
        ".env,.env.*,.npmrc,.netrc,.pypirc,id_rsa,id_dsa,id_ecdsa,id_ed25519,"
            + "*.key,*.p12,*.pfx,*.jks")
    @WithName("withheld-files")
    Optional<List<String>> withheldFiles();
  }

  private static SmallRyeConfig shipped(Map<String, String> env) throws IOException {
    return new SmallRyeConfigBuilder()
        .addDefaultInterceptors()
        .withValidateUnknown(false)
        .withMapping(Probe.class)
        .withSources(
            new PropertiesConfigSource(
                Paths.get("src/main/resources/application.properties").toUri().toURL()))
        .withSources(new EnvConfigSource(new HashMap<>(env), 300))
        .build();
  }

  private static List<String> declaredDefault() throws NoSuchMethodException {
    return List.of(
        ThrillhouseConfig.ReviewConfig.class
            .getMethod("withheldFiles")
            .getAnnotation(WithDefault.class)
            .value()
            .split(","));
  }

  @Test
  void theShippedDefaultIsTheDeclaredOne() throws Exception {
    var files = shipped(Map.of()).getConfigMapping(Probe.class).withheldFiles().orElseThrow();

    assertEquals(declaredDefault(), files);
    assertEquals(
        List.of(
            ".env",
            ".env.*",
            ".npmrc",
            ".netrc",
            ".pypirc",
            "id_rsa",
            "id_dsa",
            "id_ecdsa",
            "id_ed25519",
            "*.key",
            "*.p12",
            "*.pfx",
            "*.jks"),
        files);
    assertEquals(
        declaredDefault(),
        List.of(
            Probe.class
                .getMethod("withheldFiles")
                .getAnnotation(WithDefault.class)
                .value()
                .split(",")));
  }

  @Test
  void anOperatorsListReplacesTheDefault() throws Exception {
    var config = shipped(Map.of(ENV, "*.tfvars,secrets/**"));

    assertEquals(
        List.of("*.tfvars", "secrets/**"),
        config.getConfigMapping(Probe.class).withheldFiles().orElseThrow());
  }

  @Test
  void anEmptyValueWithholdsNothing() throws Exception {
    var config = shipped(Map.of(ENV, ""));

    assertTrue(config.getConfigMapping(Probe.class).withheldFiles().isEmpty());
    assertTrue(config.getOptionalValues(KEY, String.class).isEmpty());
  }
}
