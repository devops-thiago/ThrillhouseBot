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

import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.common.utils.StringUtil;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * Finds the {@code THRILLHOUSEBOT_AI_MODELS_*} variables that set nothing. A variable in the wrong
 * form leaves the model on its defaults, and the only other sign is a budget that looks too small.
 *
 * <p>SmallRye picks the form from how a model's key is written, not from the characters of its name
 * (#1871): two underscores on each side of the name when the key is quoted, one when it is not. A
 * quoted name wins over an unquoted one of the same model.
 *
 * <p>The mapping also holds models nobody named. A variable that matches no written key is turned
 * into one ({@code FOO_BAR} into {@code foo.bar}, {@code GPT_5_5} into {@code gpt[5]5}), so a key
 * that comes from a variable alone does not prove that the variable reached the model it was meant
 * for.
 *
 * <p>A variable that takes effect is never reported. One that sets nothing can be missed: a plain
 * name such as {@code gpt5}, which no key lists and the bot does not call, is taken for a model.
 */
final class ModelEnvCheck {

  /** What every per-model variable starts with. */
  private static final String VARIABLES = "THRILLHOUSEBOT_AI_MODELS_";

  /** What every per-model property starts with. */
  private static final String PROPERTIES = "thrillhousebot.ai.models.";

  /** The profile a source can put in front of a property name, such as {@code %prod.}. */
  private static final Pattern PROFILE = Pattern.compile("^%[^.]++\\.");

  /** The per-model setting names, in the form a variable has them. */
  static final List<String> SETTINGS =
      List.of(
          "MAX_INPUT_TOKENS",
          "CONTEXT_TOKENS",
          "OUTPUT_BUFFER_TOKENS",
          "TOKEN_SAFETY_MARGIN",
          "MAX_OUTPUT_TOKENS",
          "SEPARATE_OUTPUT_BUDGET",
          "FREQUENCY_PENALTY",
          "PRESENCE_PENALTY",
          "TEMPERATURE",
          "TOP_P",
          "SEED");

  private ModelEnvCheck() {}

  /** A model and whether its key is quoted in the configuration. */
  private record Model(String name, boolean quoted) {

    /** The variable that sets {@code setting} for this model. */
    String variable(String setting) {
      return quoted
          ? VARIABLES + "_" + inVariable(name) + "__" + setting
          : VARIABLES + inVariable(name) + "_" + setting;
    }
  }

  /**
   * One warning for each variable found to set nothing, sorted, with its name and never its value.
   *
   * @param mapped the models the configuration maps, those made from a variable included
   * @param inUse the models the bot is told to call
   * @param environment the process environment; variables in a .env file are read from {@code
   *     config}
   */
  static List<String> warnings(
      Config config, Set<String> mapped, Set<String> inUse, Map<String, String> environment) {
    var variables =
        Stream.concat(environment.keySet().stream(), variablesInSources(config))
            .filter(name -> name.startsWith(VARIABLES))
            .distinct()
            .sorted()
            .toList();
    if (variables.isEmpty()) {
      return List.of();
    }
    var names =
        StreamSupport.stream(config.getPropertyNames().spliterator(), false)
            .collect(Collectors.toSet());
    var models =
        realModels(mapped, inUse, writtenNames(config)).stream()
            .map(model -> new Model(model, anyStartsWith(names, quotedKey(model))))
            .toList();
    return variables.stream()
        .filter(variable -> !setsAny(variable, models))
        .map(variable -> warning(variable, models))
        .toList();
  }

  /** Whether a model reads {@code variable}. SmallRye does not regard the case of its name. */
  private static boolean setsAny(String variable, List<Model> models) {
    return models.stream()
        .anyMatch(
            model ->
                SETTINGS.stream()
                    .anyMatch(name -> model.variable(name).equalsIgnoreCase(variable)));
  }

  private static String warning(String variable, List<Model> models) {
    var loose = separatorInsensitive(variable);
    return models.stream()
        .flatMap(
            model ->
                SETTINGS.stream()
                    .map(model::variable)
                    .filter(working -> separatorInsensitive(working).equals(loose))
                    .map(working -> wrongForm(variable, model.name(), working)))
        .findFirst()
        .orElseGet(() -> unknownModel(variable, models));
  }

  private static String wrongForm(String variable, String model, String working) {
    return variable
        + " does not map to any model setting and is being ignored — model '"
        + model
        + "' is read as "
        + working
        + ". Fix the underscores or the setting will silently never apply.";
  }

  private static String unknownModel(String variable, List<Model> models) {
    return variable
        + " does not map to any configured model and is being ignored. Known models: "
        + models.stream().map(Model::name).toList()
        + ". Known settings: "
        + SETTINGS
        + ". An unlisted model needs an empty stub ("
        + PROPERTIES
        + "\"<model>\".max-input-tokens=) so its key exists, and its variables then take two"
        + " underscores on each side of the name ("
        + VARIABLES
        + "_<MODEL>__MAX_INPUT_TOKENS). In a properties file, a colon in the name is written \\:.";
  }

  /**
   * The mapped models without those only a stray variable made. One that no source writes stays
   * when the bot calls it. It also stays when its name has only letters and digits, which a
   * variable holds as it is, unless a written model or one in use has that name in another case.
   */
  private static List<String> realModels(
      Set<String> mapped, Set<String> inUse, Set<String> written) {
    var named =
        mapped.stream()
            .filter(model -> inUse.contains(model) || isWritten(written, model))
            .collect(Collectors.toSet());
    var taken =
        Stream.concat(named.stream(), inUse.stream())
            .map(ModelEnvCheck::inVariable)
            .collect(Collectors.toSet());
    return mapped.stream()
        .filter(
            model -> {
              var variable = inVariable(model);
              return named.contains(model)
                  || (variable.indexOf('_') < 0 && !taken.contains(variable));
            })
        .sorted()
        .toList();
  }

  /** The names the environment sources hold; a .env file is one the process does not see. */
  private static Stream<String> variablesInSources(Config config) {
    return StreamSupport.stream(config.getConfigSources().spliterator(), false)
        .filter(EnvConfigSource.class::isInstance)
        .flatMap(source -> literalNames(source).stream());
  }

  /** The names written in the sources, without their profile. */
  private static Set<String> writtenNames(Config config) {
    return StreamSupport.stream(config.getConfigSources().spliterator(), false)
        .flatMap(source -> literalNames(source).stream())
        .map(name -> PROFILE.matcher(name).replaceFirst(""))
        .collect(Collectors.toSet());
  }

  /**
   * The names as {@code source} holds them. The environment and a .env file, which SmallRye reads
   * the same way, also list the names made from their variables; their properties do not.
   */
  private static Set<String> literalNames(ConfigSource source) {
    return source instanceof EnvConfigSource environment
        ? environment.getProperties().keySet()
        : source.getPropertyNames();
  }

  private static boolean isWritten(Set<String> written, String model) {
    return anyStartsWith(written, quotedKey(model))
        || anyStartsWith(written, PROPERTIES + model + ".");
  }

  private static String quotedKey(String model) {
    return PROPERTIES + "\"" + model + "\".";
  }

  private static boolean anyStartsWith(Set<String> names, String prefix) {
    return names.stream().anyMatch(name -> name.startsWith(prefix));
  }

  /** A model's name as SmallRye looks for it in a variable's name. */
  private static String inVariable(String model) {
    return StringUtil.replaceNonAlphanumericByUnderscores(model).toUpperCase(Locale.ROOT);
  }

  /** A variable's name without its underscores, so both forms of one setting compare equal. */
  private static String separatorInsensitive(String variable) {
    return variable.toUpperCase(Locale.ROOT).replace("_", "");
  }
}
