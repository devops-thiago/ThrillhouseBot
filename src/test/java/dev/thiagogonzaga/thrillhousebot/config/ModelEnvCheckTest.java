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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig.AiPricingConfig.ModelSettings;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.DotEnvConfigSourceProvider;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Holds the check to what the configuration library does: each case sets variables, reads the value
 * the real mapping gives the model, and expects a warning for exactly the variables whose value did
 * not arrive.
 */
class ModelEnvCheckTest {

  private static final String MODELS = "thrillhousebot.ai.models.";
  private static final String MAX_INPUT = "MAX_INPUT_TOKENS";
  private static final String SEED = "SEED";
  private static final String FOO_BAR = "foo-bar";
  private static final String GLM_SEED = "THRILLHOUSEBOT_AI_MODELS__GLM_5_3_FLASH__SEED";

  /** Where a warning names the variable that works. */
  private static final Pattern NAMED = Pattern.compile("is read as (\\w+)\\.");

  /** The mapping under test, over the settings interface the bot itself maps. */
  @ConfigMapping(prefix = "thrillhousebot.ai")
  interface Models {
    Map<String, ModelSettings> models();
  }

  /** How the properties file writes the model's key. */
  enum Key {
    QUOTED,
    UNQUOTED,
    ABSENT;

    /** The empty {@code max-input-tokens} line the configuration guide asks for, in this form. */
    Map<String, String> stub(String model) {
      return switch (this) {
        case QUOTED -> Map.of(MODELS + "\"" + model + "\".max-input-tokens", "");
        case UNQUOTED -> Map.of(MODELS + model + ".max-input-tokens", "");
        case ABSENT -> Map.of();
      };
    }
  }

  static Stream<Arguments> matrix() {
    return Stream.of("qwen3:32b", FOO_BAR, "a/b", "gpt-5.5", "mymodel", "deepseek-v4-pro")
        .flatMap(
            model ->
                Stream.of(Key.values())
                    .flatMap(
                        key ->
                            Stream.of(MAX_INPUT, SEED)
                                .map(setting -> Arguments.of(model, key, setting))));
  }

  @ParameterizedTest(name = "{0} {1} {2}")
  @MethodSource("matrix")
  void reportsExactlyTheVariablesWhoseValueDoesNotArrive(String model, Key key, String setting) {
    var single = single(model, setting);
    var twofold = twofold(model, setting);
    for (var env : List.of(Map.of(single, "11"), Map.of(twofold, "22"), both(single, twofold))) {
      var config = config(key.stub(model), env);
      var arrived = read(config, model, setting);

      var warnings = warnings(config, env, model);

      env.forEach(
          (name, value) ->
              assertEquals(
                  !Optional.of(value).equals(arrived),
                  reported(warnings, name),
                  name + " of " + env.keySet() + ", mapped " + arrived + ": " + warnings));
    }
  }

  /** The cases with a key: an unquoted one with a dot in the name is not that model's key. */
  static Stream<Arguments> written() {
    return matrix()
        .filter(
            row ->
                row.get()[1] == Key.QUOTED
                    || (row.get()[1] == Key.UNQUOTED && !"gpt-5.5".equals(row.get()[0])));
  }

  /** Follows each warning about a listed model: the variable it names must be one that works. */
  @ParameterizedTest(name = "{0} {1} {2}")
  @MethodSource("written")
  void namesAVariableThatWorks(String model, Key key, String setting) {
    for (var name : List.of(single(model, setting), twofold(model, setting))) {
      var wrong = Map.of(name, "11");
      var warnings = warnings(config(key.stub(model), wrong), wrong, model);
      if (!warnings.isEmpty()) {
        var named = Map.of(namedVariable(warnings.getFirst()), "33");

        assertEquals(1, warnings.size(), warnings.toString());
        assertEquals(
            Optional.of("33"),
            read(config(key.stub(model), named), model, setting),
            warnings::getFirst);
      }
    }
  }

  private static String namedVariable(String warning) {
    var named = NAMED.matcher(warning);
    assertTrue(named.find(), warning);
    return named.group(1);
  }

  /** The variables a start with the shipped file accepts are the ones that work, for each model. */
  @Test
  void agreesWithTheMappingForEveryShippedModel() throws IOException {
    var shipped = shippedModelKeys();
    var models = models(config(shipped, Map.of())).keySet();
    assertTrue(models.containsAll(Set.of("deepseek-v4-pro", "gpt-5.5", "qwen/qwen3-32b")));
    for (var model : models) {
      var name = model.toUpperCase(Locale.ROOT).replaceAll("[-./]", "_");
      var single = Map.of("THRILLHOUSEBOT_AI_MODELS_" + name + "_SEED", "11");
      var twofold = Map.of("THRILLHOUSEBOT_AI_MODELS__" + name + "__SEED", "22");
      for (var env : List.of(single, twofold)) {
        var config = config(shipped, env);
        assertEquals(
            read(config, model, SEED).isPresent(), warnings(config, env).isEmpty(), env::toString);
      }
    }
  }

  private static Map<String, String> shippedModelKeys() throws IOException {
    var shipped = new Properties();
    try (var file = Files.newBufferedReader(Path.of("src/main/resources/application.properties"))) {
      shipped.load(file);
    }
    return shipped.stringPropertyNames().stream()
        .filter(name -> name.startsWith(MODELS))
        .collect(Collectors.toMap(name -> name, shipped::getProperty));
  }

  /** A colon ends a key in a properties file, so the stub for such a name needs a backslash. */
  @ParameterizedTest
  @CsvSource({"qwen3\\:32b, true", "qwen3:32b, false"})
  void bindsAModelWithAColonOnlyWhenItsFileEscapesIt(String key, boolean binds) throws IOException {
    var file = new Properties();
    file.load(new StringReader(MODELS + "\"" + key + "\".max-input-tokens="));
    var written =
        file.stringPropertyNames().stream()
            .collect(Collectors.toMap(name -> name, file::getProperty));
    var env = Map.of("THRILLHOUSEBOT_AI_MODELS__QWEN3_32B__MAX_INPUT_TOKENS", "64000");
    var config = config(written, env);

    var arrived = read(config, "qwen3:32b", MAX_INPUT).isPresent();
    var warnings = warnings(config, env, "qwen3:32b");

    assertEquals(binds, arrived);
    assertEquals(binds, warnings.isEmpty(), warnings.toString());
    assertTrue(binds || warnings.getFirst().contains("\\:"), warnings.toString());
  }

  /** SmallRye reads a .env file as it reads the environment, with keys written as they are. */
  @ParameterizedTest
  @CsvSource(
      quoteCharacter = '\'',
      value = {
        "\"glm-5.3-flash\".max-input-tokens, THRILLHOUSEBOT_AI_MODELS__GLM_5_3_FLASH__SEED",
        "\"glm-5.3-flash\".seed, THRILLHOUSEBOT_AI_MODELS__GLM_5_3_FLASH__SEED",
        "glm-flash.max-input-tokens, THRILLHOUSEBOT_AI_MODELS_GLM_FLASH_SEED"
      })
  void acceptsAVariableForAModelWrittenInADotEnvFile(
      String key, String variable, @TempDir Path directory) throws IOException {
    var env = Map.of(variable, "77");
    var config = config(Map.of(), env, dotEnv(directory, MODELS + key + "="));
    var model = key.substring(0, key.lastIndexOf('.')).replace("\"", "");

    assertEquals(Optional.of("77"), read(config, model, SEED));
    assertEquals(List.of(), warnings(config, env, "deepseek-chat"));
  }

  @Test
  void acceptsAVariableForAModelWrittenAsAnEnvironmentName() {
    var env = Map.of(MODELS + "\"glm-5.3-flash\".max-input-tokens", "", GLM_SEED, "77");
    var config = config(Map.of(), env);

    assertEquals(Optional.of("77"), read(config, "glm-5.3-flash", SEED));
    assertEquals(List.of(), warnings(config, env, "deepseek-chat"));
  }

  /** A .env file with only a variable writes no key, so the model it makes up is not a real one. */
  @Test
  void doesNotTakeAVariableInADotEnvFileForAWrittenKey(@TempDir Path directory) throws IOException {
    var env = Map.of(GLM_SEED, "77");
    var file = dotEnv(directory, "THRILLHOUSEBOT_AI_MODELS__GLM_5_3_FLASH__MAX_INPUT_TOKENS=64000");
    var config = config(Map.of(), env, file);

    assertEquals(Optional.empty(), read(config, "glm-5.3-flash", SEED));
    assertTrue(reported(warnings(config, env, "deepseek-chat"), GLM_SEED));
  }

  @ParameterizedTest
  @CsvSource({
    "THRILLHOUSEBOT_AI_MODELS__DEEPSEEK_V4_PRO__SEED, false",
    "THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_V4_PRO_SEED, true"
  })
  void checksAVariableThatOnlyADotEnvFileSets(
      String variable, boolean takesEffect, @TempDir Path directory) throws IOException {
    var model = "deepseek-v4-pro";
    var config =
        config(Key.UNQUOTED.stub(model), Map.of(), dotEnv(directory, variable + "=918273"));

    var warnings = warnings(config, Map.of(), model);

    assertEquals(takesEffect, read(config, model, SEED).isPresent());
    assertEquals(takesEffect, warnings.isEmpty(), warnings.toString());
    if (!takesEffect) {
      assertEquals(single(model, SEED), namedVariable(warnings.getFirst()));
      assertFalse(warnings.toString().contains("918273"), warnings.toString());
    }
  }

  @Test
  void reportsAVariableSetInTheEnvironmentAndADotEnvFileOnce(@TempDir Path directory)
      throws IOException {
    var variable = twofold("deepseek-v4-pro", SEED);
    var env = Map.of(variable, "11");
    var config =
        config(Key.UNQUOTED.stub("deepseek-v4-pro"), env, dotEnv(directory, variable + "=22"));

    assertEquals(1, warnings(config, env, "deepseek-v4-pro").size());
  }

  /** What SmallRye loads from a real .env file with that line. */
  private static ConfigSource[] dotEnv(Path directory, String line) throws IOException {
    var file = Files.writeString(directory.resolve(".env"), line + System.lineSeparator());
    return new DotEnvConfigSourceProvider(file.toUri().toString())
        .getConfigSources(ModelEnvCheckTest.class.getClassLoader())
        .toArray(ConfigSource[]::new);
  }

  /** SmallRye finds a variable whatever the case of its name. */
  @ParameterizedTest
  @CsvSource({
    "deepseek-chat, THRILLHOUSEBOT_AI_MODELS_deepseek_chat_SEED",
    "deepseek-chat, THRILLHOUSEBOT_AI_MODELS_DEEPSEEK_CHAT_seed",
    "gpt-5.5, THRILLHOUSEBOT_AI_MODELS__gpt_5_5__SEED"
  })
  void acceptsAVariableInAnyCase(String model, String variable) throws IOException {
    var env = Map.of(variable, "77");
    var config = config(shippedModelKeys(), env);

    assertEquals(Optional.of("77"), read(config, model, SEED));
    assertEquals(List.of(), warnings(config, env, "deepseek-chat"));
  }

  @Test
  void acceptsOneVariableThatSetsTwoWrittenModels() {
    var written = new HashMap<>(Key.QUOTED.stub("a/b"));
    written.putAll(Key.QUOTED.stub("a.b"));
    var env = Map.of(twofold("a/b", SEED), "22");
    var config = config(written, env);

    assertEquals(Optional.of("22"), read(config, "a/b", SEED));
    assertEquals(Optional.of("22"), read(config, "a.b", SEED));
    assertEquals(List.of(), warnings(config, env));
  }

  @Test
  void readsAKeyWrittenForTheActiveProfile() {
    var written = Map.of("%prod." + MODELS + "\"foo-bar\".max-input-tokens", "");
    var env = Map.of(twofold(FOO_BAR, SEED), "22");
    var config = config(written, env);

    assertEquals(Optional.of("22"), read(config, FOO_BAR, SEED));
    assertEquals(List.of(), warnings(config, env));
  }

  @Test
  void reportsAVariableForAnotherSpellingOfTheModelInUse() {
    // The mapping makes a model "mymodel" of the variable, and the bot calls "MyModel".
    var env = Map.of(single("mymodel", SEED), "11");
    var config = config(Map.of(), env);

    assertEquals(Optional.empty(), read(config, "MyModel", SEED));
    assertTrue(reported(warnings(config, env, "MyModel"), single("mymodel", SEED)));
    assertEquals(List.of(), warnings(config, env, FOO_BAR));
  }

  @Test
  void reportsAVariableOfAnUnlistedModelThatStartsLikeAListedOne() {
    var env = Map.of("THRILLHOUSEBOT_AI_MODELS_FOO_BAR_MINI_SEED", "11");
    var config = config(Key.UNQUOTED.stub(FOO_BAR), env);

    var warnings = warnings(config, env, FOO_BAR);

    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.getFirst().contains("does not map to any configured model"));
    assertTrue(warnings.getFirst().contains("empty stub"));
  }

  @Test
  void reportsASettingThatDoesNotExistAndListsTheOnesThatDo() {
    var env = Map.of("THRILLHOUSEBOT_AI_MODELS_FOO_BAR_CONTEXT_SIZE", "11");
    var config = config(Key.UNQUOTED.stub(FOO_BAR), env);

    var warnings = warnings(config, env, FOO_BAR);

    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.getFirst().contains("CONTEXT_TOKENS"), warnings::getFirst);
  }

  @Test
  void listsOnlyRealModelsAsKnownAndNeverAValue() {
    var env =
        Map.of(twofold(FOO_BAR, SEED), "918273", "THRILLHOUSEBOT_AI_MODELS_LLAMA_9_SEED", "918274");
    var config = config(Key.UNQUOTED.stub(FOO_BAR), env);

    var warnings = warnings(config, env, FOO_BAR);

    assertEquals(Set.of(FOO_BAR, "foo.bar"), models(config).keySet());
    assertEquals(2, warnings.size(), warnings.toString());
    assertTrue(warnings.getFirst().contains("Known models: [foo-bar]."), warnings::getFirst);
    assertFalse(warnings.toString().contains("91827"), warnings.toString());
  }

  @Test
  void leavesOtherVariablesAlone() {
    var env = Map.of("PATH", "/usr/bin", "REVIEW_MAX_INPUT_TOKENS", "900000");

    assertEquals(List.of(), warnings(config(Key.UNQUOTED.stub(FOO_BAR), env), env, FOO_BAR));
  }

  @Test
  void knowsEverySettingOfAModel() {
    var settings =
        Stream.of(ModelSettings.class.getDeclaredMethods())
            .filter(method -> Modifier.isAbstract(method.getModifiers()))
            .map(Method::getName)
            .map(name -> name.replaceAll("([A-Z])", "_$1").toUpperCase(Locale.ROOT))
            .collect(Collectors.toSet());

    assertEquals(settings, Set.copyOf(ModelEnvCheck.SETTINGS));
  }

  private static Map<String, String> both(String single, String twofold) {
    return Map.of(single, "11", twofold, "22");
  }

  private static boolean reported(List<String> warnings, String name) {
    return warnings.stream().anyMatch(warning -> warning.startsWith(name + " "));
  }

  private static String single(String model, String setting) {
    return "THRILLHOUSEBOT_AI_MODELS_" + upper(model) + "_" + setting;
  }

  private static String twofold(String model, String setting) {
    return "THRILLHOUSEBOT_AI_MODELS__" + upper(model) + "__" + setting;
  }

  /** The names the matrix needs, spelled out so the test does not repeat the rule it checks. */
  private static String upper(String model) {
    return switch (model) {
      case "qwen3:32b" -> "QWEN3_32B";
      case FOO_BAR -> "FOO_BAR";
      case "a/b" -> "A_B";
      case "gpt-5.5" -> "GPT_5_5";
      case "mymodel" -> "MYMODEL";
      case "deepseek-v4-pro" -> "DEEPSEEK_V4_PRO";
      default -> throw new IllegalArgumentException(model);
    };
  }

  /** The value the mapping holds for the model, as text. */
  private static Optional<String> read(SmallRyeConfig config, String model, String setting) {
    return Optional.ofNullable(models(config).get(model))
        .flatMap(entry -> setting.equals(SEED) ? entry.seed() : entry.maxInputTokens())
        .map(String::valueOf);
  }

  private static Map<String, ModelSettings> models(SmallRyeConfig config) {
    return config.getConfigMapping(Models.class).models();
  }

  private static List<String> warnings(
      SmallRyeConfig config, Map<String, String> env, String... modelsInUse) {
    return ModelEnvCheck.warnings(config, models(config).keySet(), Set.of(modelsInUse), env);
  }

  private static SmallRyeConfig config(
      Map<String, String> properties, Map<String, String> env, ConfigSource... more) {
    return new SmallRyeConfigBuilder()
        .withProfile("prod")
        .withValidateUnknown(false)
        .withMapping(Models.class)
        .withSources(new PropertiesConfigSource(new HashMap<>(properties), "file", 250))
        .withSources(new EnvConfigSource(new HashMap<>(env), 300))
        .withSources(more)
        .build();
  }
}
