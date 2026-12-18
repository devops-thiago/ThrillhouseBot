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
package dev.thiagogonzaga.thrillhousebot;

import dev.thiagogonzaga.thrillhousebot.config.JsonMappers;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** JSON mappers for tests that build their own instead of injecting the application's. */
public final class TestMappers {

  private TestMappers() {}

  /**
   * The shared settings of {@link JsonMappers}, plus a failure on a property the target type does
   * not declare. The application's mapper ignores such a property; a test that hands a class this
   * mapper also finds a field its fixture misspells.
   */
  public static JsonMapper strict() {
    return JsonMappers.configure(JsonMapper.builder())
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();
  }
}
