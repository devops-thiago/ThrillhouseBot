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
package dev.thiagogonzaga.thrillhousebot.nativeimage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.dashboard.ReviewSession;
import dev.thiagogonzaga.thrillhousebot.dashboard.SessionEventBroadcaster;
import dev.thiagogonzaga.thrillhousebot.review.ReviewLearningService;
import dev.thiagogonzaga.thrillhousebot.review.ai.VerificationResponse;
import dev.thiagogonzaga.thrillhousebot.webhook.WebhookPayload;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The project types found on their way to JSON out of Quarkus's sight are registered for
 * reflection. On the JVM a missing registration shows nowhere. In the native image the endpoint
 * answers 500, and only once it has such a value to write (#1881). This is a guard, not a proof:
 * {@link JsonBoundTypes} reads the ordinary shapes and says what it misses.
 */
class JsonReflectionRegistrationTest {

  private static final Path MAIN = Path.of("src/main/java");

  /** Types the fixtures hand to Jackson. Only {@code Known} and its nested type are registered. */
  private static final String FIXTURE =
      """
      package dev.thiagogonzaga.fixture;

      import com.fasterxml.jackson.annotation.JsonIgnore;
      import io.quarkus.runtime.annotations.RegisterForReflection;
      import jakarta.ws.rs.core.Response;
      import java.util.*;
      import java.util.function.Supplier;
      import tools.jackson.core.type.TypeReference;
      import tools.jackson.databind.ObjectMapper;

      class Fixture {
        record Row(int id) {}
        record Other(int id) {}
        record Outer(List<Row> rows, @JsonIgnore Other ignored) {}
        static class Base {}
        static class Bean extends Base {
          public Row[] field;
          Other hidden;
          public static Other constant() { return null; }
          public Optional<Level> getLevel() { return null; }
        }
        enum Level { LOW; public Other getOther() { return null; } }
        sealed interface Shape permits Square {}
        record Square(int side) implements Shape {}
        @RegisterForReflection record Known(Nested nested) { record Nested(int id) {} }
        @RegisterForReflection(ignoreNested = true) record Alone(Inner inner) {
          record Inner(int id) {}
        }
        record Task(int id) implements Runnable, AutoCloseable {
          public void run() {}
          public void close() {}
        }

        ObjectMapper mapper;
        List<Row> rows;
        List<Other> others;
        List<Map<String, String>> plain;
        Row row;
        int size;
        List<Object> objects;
        Deque<Object> deque;
        Map<String, Object> map;
        List<AutoCloseable> closeables;
        Queue<Runnable> tasks;

        Object run() throws Exception {
          return %s;
        }

      }
      """;

  @Test
  void everyTypeTheSourcesHandToJacksonIsRegistered() throws IOException {
    var found = JsonBoundTypes.in(mainSources());

    // One type from each way the bot reads or writes JSON, so a scan that went blind fails.
    for (var known :
        List.of(
            ReviewSession.class,
            ReviewLearningService.LearningView.class,
            SessionEventBroadcaster.SessionEvent.class,
            VerificationResponse.Verdict.class,
            WebhookPayload.PullRequest.class)) {
      assertTrue(found.containsKey(known.getName()), () -> "the scan missed " + known);
    }
    assertEquals(
        List.of(),
        unregistered(found),
        "These types may reach JSON out of Quarkus's sight, and the native image has no reflection"
            + " data for them. Annotate each that does with @RegisterForReflection, and give a"
            + " collection that does not a narrower element type");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Response.ok(new Row(1)).build()",
        "Response.status(200).entity(rows).build()",
        // What the feedback endpoint did: the two lists share no type, so the map names neither.
        "Response.ok(Map.of(\"totals\", plain, \"recent\", rows)).build()",
        "Response.ok(Map.ofEntries(Map.entry(\"a\", plain), Map.entry(\"b\", rows))).build()",
        "new HashMap<String, Object>().put(\"rows\", rows)",
        "new ArrayList<Object>().addAll(rows)",
        "mapper.writeValueAsString(rows)",
        "mapper.writer().writeValueAsString(rows)",
        "mapper.readValue(\"\", Row.class)",
        "mapper.readValue(\"\", new TypeReference<List<? extends Row>>() {})",
        // The compiler types these arguments by the parameter, which is Object.
        "Response.ok(size > 0 ? row : Map.of()).build()",
        "Response.ok(size > 0 ? Map.of() : row).build()",
        "map.put(\"r\", size > 0 ? row : null)",
        "Response.ok((size > 0 ? row : plain)).build()",
        "Response.ok((Object) row).build()",
        "Response.ok(switch (size) { case 0 -> row; default -> plain; }).build()",
        "Response.ok(switch (size) { case 0 -> plain; default -> { yield row; } }).build()",
        "Response.ok(switch (size) { case 0: yield plain; default: yield row; }).build()",
        "rows.stream().map(Response::ok).toList()",
        "rows.stream().map(mapper::writeValueAsString).toList()",
        "map.replace(\"r\", row)",
        "map.merge(\"r\", row, (a, b) -> a)",
        "objects.set(0, row)",
        "deque.offerLast(row)",
        "Set.<Object>copyOf(rows)",
        "Collections.addAll(objects, row)",
      })
  void aTypeThatOnlyAnArgumentNamesIsFound(String expression) throws IOException {
    assertEquals(List.of("Row"), unregisteredIn(expression));
  }

  @Test
  void theTypesInsideOneAreFoundWithIt() throws IOException {
    assertEquals(
        List.of("Outer", "Row"), unregisteredIn("mapper.writeValueAsString((Outer) null)"));
    assertEquals(
        List.of("Base", "Bean", "Level", "Row"),
        unregisteredIn("mapper.writeValueAsString(new Bean())"));
    assertEquals(
        List.of("Shape", "Square"), unregisteredIn("mapper.writeValueAsString((Shape) null)"));
  }

  @Test
  void aRecordDeclaredInAMethodIsFoundWithItsComponents() throws IOException {
    assertEquals(
        List.of("1Local", "Row"),
        unregisteredIn(
            """
            ((Supplier<Object>) () -> {
              record Local(Row row) {}
              return Response.ok(new Local(row)).build();
            }).get()"""));
  }

  @Test
  void anAnnotationCoversTheClassesDeclaredInsideUnlessItSaysNot() throws IOException {
    assertEquals(List.of(), unregisteredIn("mapper.writeValueAsString((Known) null)"));
    assertEquals(List.of("Alone$Inner"), unregisteredIn("mapper.writeValueAsString((Alone) null)"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "new HashMap<String, Row>().put(\"row\", new Row(1))",
        "Map.of(\"id\", new Row(1).id())",
        "rows.contains(new Row(1))",
        "String.valueOf(new Row(1))",
        "closeables.add(new Task(1))",
        "closeables.addAll(List.of(new Task(1)))",
        "tasks.offer(new Task(1))",
        "Map.<String, Runnable>of(\"task\", new Task(1))",
        "rows.stream().map(String::valueOf).toList()",
        "switch (size) { case 0 -> row; default -> plain; }",
      })
  void aTypeThatStaysNamedOrNeverReachesJsonIsNotFound(String expression) throws IOException {
    assertEquals(List.of(), unregisteredIn(expression));
  }

  @Test
  void sourcesThatDoNotCompileAreRefused() {
    var broken = List.of(source(URI.create("mem:///Broken.java"), "class Broken extends Gone {}"));

    assertThrows(IllegalArgumentException.class, () -> JsonBoundTypes.in(broken));
  }

  private static List<String> unregistered(Map<String, Boolean> found) {
    return found.entrySet().stream()
        .filter(type -> !type.getValue())
        .map(Map.Entry::getKey)
        .toList();
  }

  /** The unregistered types of the fixture that {@code expression} hands to Jackson. */
  private static List<String> unregisteredIn(String expression) throws IOException {
    var fixture = source(URI.create("mem:///Fixture.java"), FIXTURE.formatted(expression));
    return unregistered(JsonBoundTypes.in(List.of(fixture))).stream()
        .map(name -> name.substring("dev.thiagogonzaga.fixture.Fixture$".length()))
        .toList();
  }

  private static List<JavaFileObject> mainSources() throws IOException {
    var sources = new ArrayList<JavaFileObject>();
    try (Stream<Path> files = Files.walk(MAIN)) {
      for (var file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        sources.add(source(file.toUri(), Files.readString(file)));
      }
    }
    return sources;
  }

  private static JavaFileObject source(URI uri, String text) {
    return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
      @Override
      public CharSequence getCharContent(boolean ignoreEncodingErrors) {
        return text;
      }
    };
  }
}
