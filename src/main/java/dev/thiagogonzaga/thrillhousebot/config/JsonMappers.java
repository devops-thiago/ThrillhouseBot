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

import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON mapper settings every mapper of the bot shares, the injected one included.
 *
 * <p>Jackson 3 changed defaults this code base was written against. Each one below is set back to
 * what Jackson 2 did, because stored rows, prompts and model output depend on it:
 *
 * <ul>
 *   <li>properties are written in declaration order, not alphabetically: the stored {@code
 *       ReviewResponse} JSON and the findings JSON a prompt carries keep their shape;
 *   <li>enums are read and written by name, not by {@code toString()};
 *   <li>text after the first JSON value is not an error, and a {@code null} for a primitive reads
 *       as its default: a model's answer is often followed by prose, and may send {@code null} for
 *       a number or a boolean.
 * </ul>
 */
public final class JsonMappers {

  private JsonMappers() {}

  /** A mapper with the shared settings, for code that is not handed the injected one. */
  public static JsonMapper create() {
    return configure(JsonMapper.builder()).build();
  }

  /** Applies the shared settings to {@code builder} and returns it. */
  public static JsonMapper.Builder configure(JsonMapper.Builder builder) {
    return builder
        .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .disable(EnumFeature.READ_ENUMS_USING_TO_STRING, EnumFeature.WRITE_ENUMS_USING_TO_STRING)
        .disable(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
  }

  /**
   * Applies the shared settings to the mapper Quarkus produces. It runs after the customizer that
   * applies {@code quarkus.jackson.*}, which has the highest priority, so these settings win.
   */
  @ApplicationScoped
  public static class Customizer implements JsonMapperBuilderCustomizer {

    @Override
    public void customize(JsonMapper.Builder builder) {
      configure(builder);
    }
  }
}
