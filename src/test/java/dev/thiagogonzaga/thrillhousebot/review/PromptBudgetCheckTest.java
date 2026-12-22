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
package dev.thiagogonzaga.thrillhousebot.review;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient.FileDiff;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import io.quarkus.runtime.StartupEvent;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The start-up warning for an input budget the review prompt does not fit in (#1852). The
 * configuration is the shipped {@code application.properties} read through environment variables,
 * so each case sets what an operator sets.
 */
class PromptBudgetCheckTest {

  private static final Path SHIPPED = Path.of("src/main/resources/application.properties");

  private static final String MODEL = "deepseek-v4-pro";
  private static final String MODEL_BUFFER =
      "THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_OUTPUT_BUFFER_TOKENS";
  private static final String MODEL_OUTPUT =
      "THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_MAX_OUTPUT_TOKENS";
  private static final String MODEL_INPUT =
      "THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_MAX_INPUT_TOKENS";
  private static final String MODEL_MARGIN =
      "THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_TOKEN_SAFETY_MARGIN";
  private static final String MODEL_SEPARATE =
      "THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_SEPARATE_OUTPUT_BUDGET";

  /** 128k of input with 96000 reserved for the response at the shipped 0.9 margin (#1852). */
  private static final Map<String, String> TOO_SMALL =
      Map.of("REVIEW_MAX_INPUT_TOKENS", "128000", "REVIEW_OUTPUT_BUFFER_TOKENS", "96000");

  private static final Pattern PROMPT_TOKENS = Pattern.compile("takes about (\\d+) tokens");
  private static final Pattern PLANNED_OVERHEAD =
      Pattern.compile("Shared prompt overhead \\((\\d+) tokens\\)");

  /** One boot: the check and the beans it reads, over the shipped configuration and {@code env}. */
  private record Boot(
      ThrillhouseConfig config,
      ActiveModelSettings activeModel,
      DiffBudgetPlanner planner,
      ReviewPromptAssembler assembler) {

    static Boot with(String model, TokenCounter counter, Map<String, String> env) {
      var config = config(env);
      var activeModel = new ActiveModelSettings(config, model);
      var formatter = new ReviewDiffFormatter(List.of(), 5000);
      return new Boot(
          config,
          activeModel,
          new DiffBudgetPlanner(formatter, counter, config, activeModel),
          new ReviewPromptAssembler(
              config,
              new PrLabeler(config, null, null, null, null),
              formatter,
              ReviewDimensionRouter.disabled()));
    }

    static Boot with(Map<String, String> env) {
      return with(MODEL, new TokenCounter(), env);
    }

    List<String> warnings() {
      var check = new PromptBudgetCheck(config, activeModel, planner, assembler);
      return warningsOf(PromptBudgetCheck.class, () -> check.onStart(new StartupEvent()));
    }

    private static ThrillhouseConfig config(Map<String, String> env) {
      var credentials =
          Map.of(
              "thrillhousebot.github.app-id", "1",
              "thrillhousebot.github.private-key", "unused",
              "thrillhousebot.github.webhook-secret", "unused");
      try {
        return new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .addDiscoveredConverters()
            .withValidateUnknown(false)
            .withMapping(ThrillhouseConfig.class)
            .withSources(new PropertiesConfigSource(SHIPPED.toUri().toURL(), 100))
            .withSources(new PropertiesConfigSource(credentials, "credentials", 200))
            .withSources(new EnvConfigSource(new HashMap<>(env), 300))
            .build()
            .getConfigMapping(ThrillhouseConfig.class);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private static Map<String, String> and(Map<String, String> env, String name, String value) {
    var joined = new HashMap<>(env);
    joined.put(name, value);
    return joined;
  }

  /** The records of {@code source}'s logger at WARNING or above while {@code body} runs. */
  private static List<String> warningsOf(Class<?> source, Runnable body) {
    var captured = new ArrayList<String>();
    var logger = Logger.getLogger(source.getName());
    var handler =
        new Handler() {
          @Override
          public void publish(LogRecord entry) {
            if (entry.getLevel().intValue() >= Level.WARNING.intValue()) {
              captured.add(String.valueOf(entry.getMessage()));
            }
          }

          @Override
          public void flush() {
            // nothing is buffered
          }

          @Override
          public void close() {
            // nothing to release
          }
        };
    logger.addHandler(handler);
    try {
      body.run();
    } finally {
      logger.removeHandler(handler);
    }
    return captured;
  }

  private static String onlyWarning(Map<String, String> env) {
    var warnings = Boot.with(env).warnings();
    assertEquals(1, warnings.size(), warnings.toString());
    return warnings.getFirst();
  }

  private static int number(Pattern pattern, String text) {
    var match = pattern.matcher(text);
    assertTrue(match.find(), text);
    return Integer.parseInt(match.group(1));
  }

  @Test
  void aReservationThatLeavesNoRoomForThePromptIsWarnedAboutOnce() {
    var warning = onlyWarning(TOO_SMALL);

    assertTrue(warning.contains("'" + MODEL + "'"), warning);
    assertTrue(warning.contains("19200 tokens"), warning);
    assertTrue(number(PROMPT_TOKENS, warning) > 1000, warning);
    assertTrue(warning.contains("lower REVIEW_OUTPUT_BUFFER_TOKENS"), warning);
    assertTrue(warning.contains("raise REVIEW_TOKEN_SAFETY_MARGIN"), warning);
    // The shipped cap is 128000 too, so raising one of the two alone changes nothing.
    assertTrue(warning.contains("raise REVIEW_MAX_INPUT_TOKENS and " + MODEL_INPUT), warning);
  }

  @Test
  void theEstimateIsTheOverheadThePlannerFindsForAnEmptyReview() {
    var boot = Boot.with(TOO_SMALL);
    var estimate = number(PROMPT_TOKENS, boot.warnings().getFirst());

    // A budget the prompt overruns makes the planner log the overhead it measured.
    var planning = Boot.with(Map.of("REVIEW_MAX_INPUT_TOKENS", "10000"));
    var file = FileDiff.builder("a.txt").status("modified").additions(1).patch("+a").build();
    var context =
        ReviewContextLoader.ReviewContext.builder(List.of(), () -> new DiffLineResolver(Map.of()))
            .build();
    var request =
        ReviewOrchestrator.ReviewRequest.builder("owner", "repo", 1)
            .installationId(1)
            .repositoryId(1)
            .defaultBranch("main")
            .build();
    var planned =
        warningsOf(
            DiffBudgetPlanner.class,
            () ->
                planning
                    .planner()
                    .plan(List.of(file), planning.assembler().assemble(context, request)));

    assertEquals(number(PLANNED_OVERHEAD, planned.getFirst()), estimate);
  }

  @Test
  void aConfigurationWithRoomLogsNothing() {
    assertEquals(List.of(), Boot.with(Map.of()).warnings(), "the shipped defaults");
    assertEquals(
        List.of(),
        Boot.with(and(TOO_SMALL, "REVIEW_OUTPUT_BUFFER_TOKENS", "8192")).warnings(),
        "a small reservation");
  }

  @Test
  void theThresholdIsThePromptPlusWhatPreviousFindingsAndDescriptionMayTake() {
    var estimate = number(PROMPT_TOKENS, onlyWarning(TOO_SMALL));
    // A quarter for previous findings and a tenth for the description leave 65 percent.
    var enough = (int) Math.ceil(estimate / 0.65) + 2;

    assertEquals(List.of(), Boot.with(exactBudget(enough)).warnings());
    assertEquals(1, Boot.with(exactBudget(enough - 5)).warnings().size());
  }

  private static Map<String, String> exactBudget(int tokens) {
    return Map.of(
        "REVIEW_MAX_INPUT_TOKENS", String.valueOf(tokens),
        "REVIEW_OUTPUT_BUFFER_TOKENS", "0",
        "REVIEW_TOKEN_SAFETY_MARGIN", "1.0");
  }

  @Test
  void onlySettingsThatWouldHelpAreNamed() {
    var warning = onlyWarning(exactBudget(9000));

    assertTrue(warning.contains("raise REVIEW_MAX_INPUT_TOKENS"), warning);
    assertFalse(warning.contains("OUTPUT_BUFFER_TOKENS"), warning);
    assertFalse(warning.contains("SAFETY_MARGIN"), warning);
    assertFalse(warning.contains(MODEL_INPUT), warning);
  }

  @Test
  void thePerModelVariablesAreNamedWhereTheySupplyTheValue() {
    var warning =
        onlyWarning(
            Map.of(
                "REVIEW_MAX_INPUT_TOKENS",
                "200000",
                MODEL_BUFFER,
                "96000",
                MODEL_OUTPUT,
                "96000",
                MODEL_MARGIN,
                "0.9"));

    assertTrue(
        warning.contains("lower " + MODEL_BUFFER + " and " + MODEL_OUTPUT + " together"), warning);
    assertTrue(warning.contains("raise " + MODEL_INPUT), warning);
    assertTrue(warning.contains("raise " + MODEL_MARGIN), warning);
    assertFalse(warning.contains("REVIEW_"), warning);
  }

  @Test
  void aModelWithNoEntryIsNamedByItsPropertySinceNoVariableMapsToIt() {
    var warnings = Boot.with("made-up", new TokenCounter(), TOO_SMALL).warnings();

    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(
        warnings.getFirst().contains("thrillhousebot.ai.models.\"made-up\".max-input-tokens"),
        warnings.getFirst());
  }

  @Test
  void aSeparateOutputBudgetIsMeasuredOnTheInputWindowAlone() {
    assertEquals(List.of(), Boot.with(and(TOO_SMALL, MODEL_SEPARATE, "true")).warnings());

    var warning =
        onlyWarning(
            Map.of(
                "REVIEW_MAX_INPUT_TOKENS",
                "16000",
                "REVIEW_OUTPUT_BUFFER_TOKENS",
                "96000",
                MODEL_SEPARATE,
                "true"));
    assertTrue(warning.contains("14400 tokens"), warning);
    assertFalse(warning.contains("OUTPUT_BUFFER_TOKENS"), warning);
  }

  @Test
  void eachModelThatCanRunTheReviewCallIsWarnedAboutOnce() {
    var routed = and(TOO_SMALL, "AI_ROUTING_LOW_RISK_MODEL", "small-model");

    var distinct = Boot.with(and(routed, "AI_FALLBACK_MODEL", "other-model")).warnings();
    assertEquals(3, distinct.size(), distinct.toString());
    assertTrue(distinct.get(0).contains("model '" + MODEL + "'"), distinct.get(0));
    assertTrue(distinct.get(1).contains("model 'small-model'"), distinct.get(1));
    assertTrue(distinct.get(2).contains("model 'other-model'"), distinct.get(2));
    // A routed model gets the prompt sized for AI_MODEL, so that model's settings are the remedy.
    assertTrue(distinct.get(2).contains("the budget of '" + MODEL + "'"), distinct.get(2));

    var shared = Boot.with(and(routed, "AI_FALLBACK_MODEL", "small-model")).warnings();
    assertEquals(2, shared.size(), shared.toString());

    var blank = Boot.with(and(routed, "AI_FALLBACK_MODEL", " ")).warnings();
    assertEquals(2, blank.size(), "a blank fallback is none: " + blank);
  }

  @Test
  void budgetingTurnedOffIsNotMeasured() {
    var counter =
        new TokenCounter() {
          @Override
          public int estimateTokens(String text) {
            throw new AssertionError("nothing to measure without a budget");
          }
        };

    var warnings = Boot.with(MODEL, counter, Map.of("REVIEW_MAX_INPUT_TOKENS", "0")).warnings();

    assertEquals(List.of(), warnings);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFailedEstimateIsLoggedByTypeAndNeverStopsTheStart(boolean missingTable) {
    var counter =
        new TokenCounter() {
          @Override
          public int estimateTokens(String text) {
            if (missingTable) {
              throw new IllegalStateException(text);
            }
            throw new ExceptionInInitializerError(text);
          }
        };
    var boot = Boot.with(MODEL, counter, TOO_SMALL);

    var warnings = assertDoesNotThrow(boot::warnings);

    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(
        warnings
            .getFirst()
            .endsWith(missingTable ? "IllegalStateException" : "ExceptionInInitializerError"),
        "the type alone, never the message, which may hold prompt text: " + warnings.getFirst());
  }
}
