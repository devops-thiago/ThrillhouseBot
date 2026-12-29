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
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** The mapper Quarkus injects carries the settings {@link JsonMappers.Customizer} applies. */
@QuarkusTest
class JsonMappersCustomizerTest {

  enum Shade {
    DARK;

    @Override
    public String toString() {
      return "dark";
    }
  }

  record Pair(String zeta, String alpha) {}

  record Count(int value) {}

  @Inject JsonMapper mapper;

  @Test
  void theInjectedMapperTakesTheSharedSettings() {
    assertFalse(mapper.isEnabled(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY));
    assertFalse(mapper.isEnabled(DeserializationFeature.FAIL_ON_TRAILING_TOKENS));
    assertFalse(mapper.isEnabled(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES));
  }

  @Test
  void theInjectedMapperWritesDeclarationOrderAndEnumNames() {
    assertEquals("{\"zeta\":\"z\",\"alpha\":\"a\"}", mapper.writeValueAsString(new Pair("z", "a")));
    assertEquals("\"DARK\"", mapper.writeValueAsString(Shade.DARK));
  }

  @Test
  void theInjectedMapperReadsANullPrimitiveAndIgnoresTrailingText() {
    assertEquals(new Count(0), mapper.readValue("{\"value\":null} trailing", Count.class));
  }

  @Test
  void everyMapperReadsAndWritesAThousandLevelsOfNestingAndReadsNoMore() {
    for (var reader : List.of(mapper, JsonMappers.create())) {
      var deepest = nested(1_000);
      assertEquals(deepest, reader.writeValueAsString(reader.readTree(deepest)));

      var tooDeep = nested(1_001);
      assertThrows(StreamConstraintsException.class, () -> reader.readTree(tooDeep));
    }
  }

  private static String nested(int levels) {
    return "[".repeat(levels) + "]".repeat(levels);
  }
}
