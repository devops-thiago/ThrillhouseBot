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

import dev.thiagogonzaga.thrillhousebot.config.ActiveModelSettings;
import dev.thiagogonzaga.thrillhousebot.config.StartupConfigValidator;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.AiPricingConfig.ModelSettings;
import io.quarkus.logging.Log;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Warns at start-up when the input budget is too small for the review prompt (#1852). Such a
 * configuration starts, and its reviews then skip files or their whole review call.
 *
 * <p>The prompt is an empty review's, assembled by {@link ReviewPromptAssembler} and sized by
 * {@link DiffBudgetPlanner} as any other, so the figure is the overhead the planner would find. The
 * warning is due when that overhead, plus what the previous findings and the description may take
 * ({@link DiffBudgetPlanner#pullRequestTextAllowance}), leaves nothing of the budget for the diff.
 *
 * <p>It only warns. {@link StartupConfigValidator} refuses a budget of zero or less, and it
 * observes the start first, so a start it refuses never gets here. Nothing is sent anywhere, and an
 * estimate that fails is logged by type and leaves the start alone.
 */
@ApplicationScoped
public class PromptBudgetCheck {

  private final ThrillhouseConfig config;
  private final ActiveModelSettings activeModel;
  private final DiffBudgetPlanner planner;
  private final ReviewPromptAssembler assembler;

  @Inject
  public PromptBudgetCheck(
      ThrillhouseConfig config,
      ActiveModelSettings activeModel,
      DiffBudgetPlanner planner,
      ReviewPromptAssembler assembler) {
    this.config = config;
    this.activeModel = activeModel;
    this.planner = planner;
    this.assembler = assembler;
  }

  /** Left at the default priority, which is after {@link StartupConfigValidator}'s. */
  void onStart(@Observes StartupEvent event) {
    try {
      for (var warning : warnings()) {
        Log.warn(warning);
      }
    } catch (RuntimeException | LinkageError e) {
      // The type alone: a message from the tokenizer could quote the prompt it was given.
      Log.warnf(
          "Could not check that the review prompt fits the input budget: %s",
          e.getClass().getSimpleName());
    }
  }

  private List<String> warnings() {
    if (activeModel.maxInputTokens() <= 0) {
      return List.of();
    }
    var budget = planner.perCallInputBudget();
    var prompt = planner.sharedOverheadTokens(assembler.assembleEmpty());
    var allowance = planner.pullRequestTextAllowance();
    if (prompt + allowance < budget) {
      return List.of();
    }
    return reviewModels().stream().map(model -> warning(model, budget, prompt, allowance)).toList();
  }

  /** Every model a review call can go to, each once: the active, the low-risk and the fallback. */
  private Set<String> reviewModels() {
    var routing = config.ai().routing();
    var models = new LinkedHashSet<String>();
    models.add(activeModel.modelName());
    Stream.of(routing.lowRiskModel(), routing.fallbackModel())
        .flatMap(Optional::stream)
        .filter(model -> !model.isBlank())
        .forEach(models::add);
    return models;
  }

  private String warning(String model, int budget, int prompt, int allowance) {
    var active = activeModel.modelName();
    return "The input budget for model '"
        + model
        + "' is too small for the review prompt: "
        + budget
        + " tokens are left for input"
        + (model.equals(active) ? "" : " (the budget of '" + active + "' applies to it)")
        + ", the fixed prompt takes about "
        + prompt
        + " tokens, and previous findings and the description may take "
        + allowance
        + " more, which leaves none for the diff. Reviews can skip files or the whole review"
        + " call. To fix it, "
        + String.join(", or ", remedies())
        + ".";
  }

  /** The changes that enlarge the budget, each naming the setting its value comes from. */
  private List<String> remedies() {
    var settings = Optional.ofNullable(config.ai().models().get(activeModel.modelName()));
    var remedies = new ArrayList<String>();
    if (activeModel.reservedOutputTokens() > 0) {
      var buffer =
          settings.flatMap(ModelSettings::outputBufferTokens).isPresent()
              ? modelSetting("OUTPUT_BUFFER_TOKENS")
              : "REVIEW_OUTPUT_BUFFER_TOKENS";
      // The validator refuses a buffer below the response cap, so the two go down together.
      remedies.add(
          activeModel.maxOutputTokens().isPresent()
              ? "lower " + buffer + " and " + modelSetting("MAX_OUTPUT_TOKENS") + " together"
              : "lower " + buffer);
    }
    remedies.add("raise " + inputSetting() + " if the model's context window allows it");
    if (activeModel.tokenSafetyMargin() < 1.0) {
      remedies.add(
          settings.flatMap(ModelSettings::tokenSafetyMargin).isPresent()
              ? "raise " + modelSetting("TOKEN_SAFETY_MARGIN")
              : "raise REVIEW_TOKEN_SAFETY_MARGIN");
    }
    return remedies;
  }

  /** The effective input is the smaller of two settings, so both are named when they are equal. */
  private String inputSetting() {
    var budget = config.review().maxInputTokens();
    var cap = activeModel.modelInputCap();
    if (budget < cap) {
      return "REVIEW_MAX_INPUT_TOKENS";
    }
    var modelCap = modelSetting("MAX_INPUT_TOKENS");
    return budget > cap ? modelCap : "REVIEW_MAX_INPUT_TOKENS and " + modelCap;
  }

  /**
   * The active model's setting as its environment variable, or as its property for a model with no
   * entry, which no environment variable can reach.
   */
  private String modelSetting(String variable) {
    var model = activeModel.modelName();
    if (config.ai().models().containsKey(model)) {
      return StartupConfigValidator.modelEnvPrefix(model) + variable;
    }
    var property = variable.toLowerCase(Locale.ROOT).replace('_', '-');
    return "thrillhousebot.ai.models.\"" + model + "\"." + property;
  }
}
