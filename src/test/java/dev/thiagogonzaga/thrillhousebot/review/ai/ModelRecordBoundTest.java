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
package dev.thiagogonzaga.thrillhousebot.review.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Every record a model's answer is read into cuts the runs of combining marks in its text, but for
 * the fields listed here, which are compared with the diff or posted as code. A text field added to
 * one of these records, or a record added to them, is checked without being named.
 */
class ModelRecordBoundTest {

  private static final String RUN = "a" + "\u0301".repeat(200) + " end";

  private static final String CUT = "a" + "\u0301".repeat(CombiningMarks.MAX_RUN) + " end";

  /** The answers a model's reply is parsed into: each is searched for the records it nests. */
  private static final List<Class<?>> ANSWERS =
      List.of(
          ReviewResponse.class,
          VerificationResponse.class,
          DocGenerationResponse.class,
          ImprovementResponse.class,
          UnitTestGenerationResponse.class,
          FixResponse.class,
          SummaryVerificationService.Verdict.class);

  /**
   * Compared with the diff or posted as code, or not text of an answer at all: {@code carriedId},
   * {@code issueKey} and {@code verdictHead} are identifiers the bot writes (a carried record's id,
   * a linked issue's key, a commit), never read from a model's answer and compared as they are.
   */
  private static final Set<String> AS_WRITTEN =
      Set.of(
          "ReviewResponse.CriterionVerdict.issueKey",
          "ReviewResponse.CriterionVerdict.verdictHead",
          "ReviewResponse.Finding.carriedId",
          "ReviewResponse.Finding.file",
          "ReviewResponse.Finding.suggestionOld",
          "ReviewResponse.Finding.suggestionNew",
          "ReviewResponse.FileSummary.path",
          "VerificationResponse.Verdict.suggestionNew",
          "FixResponse.FileEdit.file",
          "FixResponse.FileEdit.search",
          "FixResponse.FileEdit.replace",
          "DocGenerationResponse.DocSuggestion.file",
          "DocGenerationResponse.DocSuggestion.suggestionOld",
          "DocGenerationResponse.DocSuggestion.suggestionNew",
          "ImprovementResponse.Improvement.file",
          "ImprovementResponse.Improvement.suggestionOld",
          "ImprovementResponse.Improvement.suggestionNew",
          "UnitTestGenerationResponse.GeneratedTestFile.path",
          "UnitTestGenerationResponse.GeneratedTestFile.code");

  private static List<Class<?>> records() {
    var found = new ArrayList<Class<?>>();
    for (var answer : ANSWERS) {
      if (answer.isRecord()) {
        found.add(answer);
      }
      for (var nested : answer.getDeclaredClasses()) {
        if (nested.isRecord()) {
          found.add(nested);
        }
      }
    }
    return found;
  }

  /** A record's name under the class it is declared in, so two of one name are told apart. */
  private static String named(Class<?> record) {
    var outer = record.getEnclosingClass();
    return (outer == null ? "" : outer.getSimpleName() + ".") + record.getSimpleName();
  }

  private static boolean listOfText(RecordComponent component) {
    return component.getGenericType() instanceof ParameterizedType list
        && list.getRawType() == List.class
        && list.getActualTypeArguments()[0] == String.class;
  }

  /** What a component of {@code type} is given: the run wherever it takes text. */
  private static Object given(RecordComponent component) {
    var type = component.getType();
    if (type == String.class) {
      return RUN;
    }
    if (listOfText(component)) {
      return List.of(RUN);
    }
    if (type == int.class) {
      return 0;
    }
    if (type == boolean.class) {
      return false;
    }
    return type == List.class ? List.of() : null;
  }

  @Test
  void everyTextFieldOfAModelAnswerIsCutOrListedAsWritten() throws Exception {
    var uncut = new TreeSet<String>();
    var kept = new TreeSet<String>();
    for (var record : records()) {
      var components = record.getRecordComponents();
      var types = new Class<?>[components.length];
      var values = new Object[components.length];
      for (int i = 0; i < components.length; i++) {
        types[i] = components[i].getType();
        values[i] = given(components[i]);
      }
      var constructor = record.getDeclaredConstructor(types);
      constructor.setAccessible(true);
      var built = constructor.newInstance(values);
      for (var component : components) {
        var name = named(record) + "." + component.getName();
        var accessor = component.getAccessor();
        accessor.setAccessible(true);
        var value = accessor.invoke(built);
        if (RUN.equals(value) || List.of(RUN).equals(value)) {
          uncut.add(name);
        } else if (component.getType() == String.class || listOfText(component)) {
          assertTrue(CUT.equals(value) || List.of(CUT).equals(value), name + " = " + value);
          kept.add(name);
        }
      }
    }

    assertEquals(new TreeSet<>(AS_WRITTEN), uncut);
    assertTrue(
        kept.containsAll(
            Set.of(
                "ReviewResponse.Finding.title",
                "VerificationResponse.Verdict.reason",
                "VerificationResponse.Verdict.cut",
                "FixResponse.summary",
                "FixResponse.notes",
                "FixResponse.FileEdit.operation",
                "SummaryVerificationService.Verdict.evidence")),
        "" + kept);
  }
}
