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
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.TokenCounter;
import io.quarkus.runtime.StartupEvent;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The start-up warning for an input budget the review prompt does not fit in (#1852). The
 * configuration is the shipped {@code application.properties} read through environment variables,
 * so each case sets what an operator sets.
 */
class PromptBudgetCheckTest {

  private static final Path SHIPPED = Path.of("src/main/resources/application.properties");

  private static final String MODEL = "deepseek-v4-pro";
  private static final String MODEL_SETTINGS = "thrillhousebot.ai.models." + MODEL + ".";

  /** 5200 tokens left for input, far below any review prompt this bot has had. */
  private static final Map<String, String> TOO_SMALL =
      Map.of("REVIEW_MAX_INPUT_TOKENS", "128000", "REVIEW_OUTPUT_BUFFER_TOKENS", "110000");

  /** What the rules sent with previous findings add to their share. */
  private static final int PREVIOUS_FINDINGS_RULES_TOKENS =
      new TokenCounter().estimateTokens(PrReviewPrompts.PREVIOUS_FINDINGS_RULES);

  private static final Pattern PROMPT_TOKENS = Pattern.compile("takes about (\\d+) tokens");

  /** A setting as the warning names it: a variable, or a per-model property. */
  private static final Pattern NAMED_SETTING =
      Pattern.compile(
          "REVIEW_[A-Z_]+|thrillhousebot\\.ai\\.models\\.(\"[^\"]+\"|[a-z0-9-]+)\\.[a-z-]+");

  private static final Pattern PLANNED_OVERHEAD =
      Pattern.compile("Shared prompt overhead \\((\\d+) tokens\\)");

  /** One boot: the check and the beans it reads, over the shipped configuration and {@code env}. */
  private record Boot(
      SmallRyeConfig settings,
      ThrillhouseConfig config,
      ActiveModelSettings activeModel,
      DiffBudgetPlanner planner,
      ReviewPromptAssembler assembler) {

    static Boot with(String model, TokenCounter counter, Map<String, String> env) {
      var settings = settings(env);
      var config = settings.getConfigMapping(ThrillhouseConfig.class);
      var activeModel = new ActiveModelSettings(config, model);
      var formatter = new ReviewDiffFormatter(List.of(), 5000);
      return new Boot(
          settings,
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
      var check = new PromptBudgetCheck(config, settings, activeModel, planner, assembler);
      return warningsOf(PromptBudgetCheck.class, () -> check.onStart(new StartupEvent()));
    }

    private static SmallRyeConfig settings(Map<String, String> settings) {
      var properties =
          new HashMap<>(
              Map.of(
                  "thrillhousebot.github.app-id", "1",
                  "thrillhousebot.github.private-key", "unused",
                  "thrillhousebot.github.webhook-secret", "unused"));
      settings.forEach(
          (name, value) -> {
            if (name.startsWith("thrillhousebot.")) {
              properties.put(name, value);
            }
          });
      try {
        return new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .addDiscoveredConverters()
            // A name the mapping does not know fails the build, as it fails a start.
            .withValidateUnknown(true)
            .withMapping(ThrillhouseConfig.class)
            .withSources(new PropertiesConfigSource(SHIPPED.toUri().toURL(), 100))
            .withSources(new PropertiesConfigSource(properties, "operator", 200))
            .withSources(new EnvConfigSource(new HashMap<>(settings), 300))
            .build();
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
  void aModelWith128kOfInputAnd105000ReservedIsWarnedAboutOnce() {
    var warnings =
        Boot.with(
                Map.of(
                    "REVIEW_MAX_INPUT_TOKENS", "128000", "REVIEW_OUTPUT_BUFFER_TOKENS", "105000"))
            .warnings();

    assertEquals(
        1,
        warnings.size(),
        "this configuration no longer warns: the fixed review prompt got shorter, so"
            + " 10200 tokens may now hold it with its shares. If that is meant, change this case"
            + " and the example in README.md. Warnings: "
            + warnings);
    var warning = warnings.getFirst();
    assertTrue(warning.contains("'" + MODEL + "'"), warning);
    assertTrue(warning.contains("10200 tokens are left for input"), warning);
    assertTrue(number(PROMPT_TOKENS, warning) > 0, warning);
    assertTrue(
        warning.contains(
            (3570 + PREVIOUS_FINDINGS_RULES_TOKENS)
                + " more are set aside for previous findings and the description"),
        warning);
    assertTrue(
        warning.contains(
            "The budget comes from REVIEW_MAX_INPUT_TOKENS=128000 and "
                + MODEL_SETTINGS
                + "max-input-tokens=128000 (the smaller applies), REVIEW_TOKEN_SAFETY_MARGIN=0.9"
                + " and REVIEW_OUTPUT_BUFFER_TOKENS=105000."),
        warning);
    assertTrue(warning.contains("More than one may need to change."), warning);
    assertTrue(
        warning.endsWith(
            "The bot does not start with an output buffer below REVIEW_CONCISE_MAX_OUTPUT_TOKENS or "
                + MODEL_SETTINGS
                + "max-output-tokens."),
        warning);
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
  void itWarnsUntilOneTokenIsLeftForTheDiff() {
    var estimate = number(PROMPT_TOKENS, onlyWarning(TOO_SMALL));

    var nothingLeft = Boot.with(exactBudget(budgetLeaving(0, estimate)));
    assertEquals(nothingLeft.planner().perCallInputBudget(), estimate + allowance(nothingLeft));
    assertEquals(1, nothingLeft.warnings().size(), "prompt and allowance take the whole budget");

    var oneLeft = Boot.with(exactBudget(budgetLeaving(1, estimate)));
    assertEquals(oneLeft.planner().perCallInputBudget(), estimate + allowance(oneLeft) + 1);
    assertEquals(List.of(), oneLeft.warnings(), "one token is left for the diff");
  }

  private static int allowance(Boot boot) {
    return boot.planner().pullRequestTextAllowance();
  }

  /**
   * The smallest budget that leaves {@code tokens} beside the prompt, the rules, a quarter and a
   * tenth.
   */
  private static int budgetLeaving(int tokens, int prompt) {
    return IntStream.iterate(prompt, budget -> budget + 1)
        .filter(
            budget ->
                budget - (int) (budget * 0.25) - (int) (budget * 0.10)
                    == prompt + PREVIOUS_FINDINGS_RULES_TOKENS + tokens)
        .findFirst()
        .orElseThrow();
  }

  private static Map<String, String> exactBudget(int tokens) {
    return Map.of(
        "REVIEW_MAX_INPUT_TOKENS", String.valueOf(tokens),
        "REVIEW_OUTPUT_BUFFER_TOKENS", "0",
        "REVIEW_TOKEN_SAFETY_MARGIN", "1.0");
  }

  @Test
  void aPerModelSettingIsNamedWhereItSuppliesTheValue() {
    var warning =
        onlyWarning(
            Map.of(
                "REVIEW_MAX_INPUT_TOKENS",
                "200000",
                MODEL_SETTINGS + "max-input-tokens",
                "100000",
                MODEL_SETTINGS + "output-buffer-tokens",
                "79000",
                MODEL_SETTINGS + "token-safety-margin",
                "0.8"));

    assertTrue(
        warning.contains(
            "The budget comes from REVIEW_MAX_INPUT_TOKENS=200000 and "
                + MODEL_SETTINGS
                + "max-input-tokens=100000 (the smaller applies), "
                + MODEL_SETTINGS
                + "token-safety-margin=0.8 and "
                + MODEL_SETTINGS
                + "output-buffer-tokens=79000."),
        warning);
  }

  /**
   * A per-model property is named as the operator's configuration, or the shipped one, writes the
   * model: quoted and unquoted forms of one name together stop the start.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        MODEL,
        "\"gpt-5.5\"",
        "\"openai/gpt-oss-20b\"",
        "\"qwen3:32b\"",
        "\"own-model\"",
        "own-model"
      })
  void everySettingNamedExistsInTheConfiguration(String written) throws IOException {
    var shipped = Files.readString(SHIPPED);
    var model = written.replace("\"", "");
    var prefix = "thrillhousebot.ai.models." + written + ".";
    var entry = prefix + "max-input-tokens";
    var overrides =
        Map.of(
            "REVIEW_MAX_INPUT_TOKENS",
            "128000",
            entry,
            "",
            prefix + "output-buffer-tokens",
            "110000",
            prefix + "token-safety-margin",
            "0.9");
    var named = new TreeSet<String>();
    for (var settings : List.of(and(TOO_SMALL, entry, ""), overrides)) {
      var warning = Boot.with(model, new TokenCounter(), settings).warnings().getFirst();
      NAMED_SETTING.matcher(warning).results().map(MatchResult::group).forEach(named::add);
    }

    assertEquals(
        Set.of(
            "REVIEW_MAX_INPUT_TOKENS",
            "REVIEW_OUTPUT_BUFFER_TOKENS",
            "REVIEW_TOKEN_SAFETY_MARGIN",
            "REVIEW_CONCISE_MAX_OUTPUT_TOKENS",
            prefix + "max-input-tokens",
            prefix + "max-output-tokens",
            prefix + "output-buffer-tokens",
            prefix + "token-safety-margin"),
        named);
    for (var name : named) {
      if (name.startsWith("REVIEW_")) {
        assertTrue(shipped.contains("=${" + name + ":"), name + " sets no shipped property");
      } else {
        var bound = Boot.with(and(Map.of(entry, ""), name, "1")).config().ai().models().get(model);
        assertTrue(
            Stream.of(
                    bound.maxInputTokens(),
                    bound.maxOutputTokens(),
                    bound.outputBufferTokens(),
                    bound.tokenSafetyMargin())
                .anyMatch(Optional::isPresent),
            name + " does not bind");
      }
    }
  }

  @Test
  void aModelWrittenNowhereIsNamedQuoted() {
    var warning = Boot.with("made.up", new TokenCounter(), TOO_SMALL).warnings().getFirst();

    assertTrue(
        warning.contains("thrillhousebot.ai.models.\"made.up\".max-input-tokens=128000"), warning);
  }

  /**
   * SmallRye lists an unquoted property for a single-underscore variable even where the model is
   * written quoted and the variable is ignored.
   */
  @ParameterizedTest
  @CsvSource({"mymodel,true", "foo.bar,true", "foo.bar,false"})
  void anIgnoredVariableDoesNotMakeTheNameUnquoted(String model, boolean writtenQuoted) {
    var prefix = "thrillhousebot.ai.models.\"" + model + "\".";
    var variable =
        "THRILLHOUSEBOT_AI_MODELS_"
            + model.replace('.', '_').toUpperCase(Locale.ROOT)
            + "_MAX_INPUT_TOKENS";
    var settings = and(TOO_SMALL, variable, "100000");
    if (writtenQuoted) {
      settings = and(settings, prefix + "max-input-tokens", "");
    }

    var warning = Boot.with(model, new TokenCounter(), settings).warnings().getFirst();

    assertTrue(warning.contains(prefix + "max-input-tokens="), warning);
    assertFalse(warning.contains("thrillhousebot.ai.models." + model), warning);
    // The form named is one the operator can set: the other stops the start.
    var bound = Boot.with(and(settings, prefix + "output-buffer-tokens", "5")).config();
    assertEquals(Optional.of(5), bound.ai().models().get(model).outputBufferTokens());
  }

  @Test
  void aSeparateOutputBudgetIsMeasuredOnTheInputWindowAlone() {
    var separate = MODEL_SETTINGS + "separate-output-budget";
    assertEquals(List.of(), Boot.with(and(TOO_SMALL, separate, "true")).warnings());

    var warning =
        onlyWarning(
            Map.of(
                "REVIEW_MAX_INPUT_TOKENS",
                "8000",
                "REVIEW_OUTPUT_BUFFER_TOKENS",
                "110000",
                separate,
                "true"));
    assertTrue(warning.contains("7200 tokens are left for input"), warning);
    assertFalse(warning.contains("OUTPUT"), warning);
    assertFalse(warning.contains("output"), warning);
  }

  @Test
  void eachModelThatCanRunTheReviewCallIsWarnedAboutOnce() {
    var routed = and(TOO_SMALL, "AI_ROUTING_LOW_RISK_MODEL", "small-model");

    var distinct = Boot.with(and(routed, "AI_FALLBACK_MODEL", "other-model")).warnings();
    assertEquals(3, distinct.size(), distinct.toString());
    assertTrue(distinct.get(0).contains("model '" + MODEL + "'"), distinct.get(0));
    assertTrue(distinct.get(1).contains("model 'small-model'"), distinct.get(1));
    assertTrue(distinct.get(2).contains("model 'other-model'"), distinct.get(2));
    // A routed model gets the prompt sized for AI_MODEL, so that model's settings are the ones
    // named.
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
