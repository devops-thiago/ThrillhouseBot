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

import dev.thiagogonzaga.thrillhousebot.LogSafe;
import dev.thiagogonzaga.thrillhousebot.dashboard.SessionCipher;
import dev.thiagogonzaga.thrillhousebot.notification.NotificationSettings;
import dev.thiagogonzaga.thrillhousebot.review.BlockingStrictness;
import dev.thiagogonzaga.thrillhousebot.review.CheckFailOn;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Validates the hard-required configuration at startup and fails fast when anything is missing or
 * malformed, so a misconfigured self-hosted deployment is rejected at boot with a clear, actionable
 * message rather than surfacing as a confusing failure on the first webhook or review.
 *
 * <p>The GitHub App credentials ({@code GITHUB_APP_ID}, {@code GITHUB_PRIVATE_KEY}, {@code
 * GITHUB_WEBHOOK_SECRET}) and the AI API key ({@code AI_API_KEY}) are hard-required. Dashboard
 * OAuth ({@code GITHUB_CLIENT_ID} / {@code GITHUB_CLIENT_SECRET}) is optional: when absent the
 * dashboard login is simply disabled, which is logged rather than treated as an error.
 *
 * <p>Every configured GitHub address must be {@code https} ({@link GitHubAddressCheck}). Only in
 * Quarkus's test launch mode is {@code http} accepted, and only on a loopback host, where the test
 * stubs listen. Every {@code GITHUB_BOT_LOGINS} entry must be shaped like a GitHub login ({@link
 * BotLoginCheck}).
 *
 * <p>Whether the input budget holds the review prompt is a warning of its own, given after this
 * check passed: {@code review/PromptBudgetCheck}.
 */
@ApplicationScoped
public class StartupConfigValidator {

  private static final Logger log = LoggerFactory.getLogger(StartupConfigValidator.class);

  private static final String PRIVATE_KEY_PROPERTY = "thrillhousebot.github.private-key";
  private static final String APP_ID_PROPERTY = "thrillhousebot.github.app-id";

  /**
   * The opening of every refusal about the reserved output buffer. Three separate rules quote the
   * effective buffer back to the operator — the safety-margin floor, the shared-window ceiling and
   * the concise-lane ceiling — and they are meant to read as one family, so the wording lives in
   * one place rather than being kept in step by hand.
   */
  private static final String EFFECTIVE_OUTPUT_BUFFER = "the effective output buffer (";

  /** Joins the two bounds of a range in a refusal. */
  private static final String AND = " and ";

  /** Below this many characters the webhook secret draws a boot warning. */
  static final int WEBHOOK_SECRET_MIN_LENGTH = 16;

  /**
   * The remedy carried by every {@code GITHUB_PRIVATE_KEY} problem. A fresh clone fails here with
   * placeholder text copied straight out of {@code .env.example} (#593), and the refusal is where
   * the reader actually is — so it states the accepted format, the single-line spelling {@code
   * .env} needs, and a command that produces a usable key, rather than only naming the property.
   */
  private static final String PRIVATE_KEY_REMEDY =
      "Use the PKCS#1 PEM GitHub downloads when you generate an App private key, on one line with"
          + " \\n escapes and no surrounding quotes; for a throwaway local key run: openssl genrsa"
          + " -traditional 2048";

  private final ThrillhouseConfig config;
  private final String aiApiKey;
  private final ActiveModelSettings activeModel;
  private final Optional<Integer> conciseMaxOutputTokens;
  private final Function<String, Optional<String>> property;
  private final boolean loopbackHttpAllowed;

  @Inject
  public StartupConfigValidator(
      ThrillhouseConfig config,
      @ConfigProperty(name = "quarkus.langchain4j.openai.api-key") Optional<String> aiApiKey,
      ActiveModelSettings activeModel,
      @ConfigProperty(name = "quarkus.langchain4j.openai.concise.chat-model.max-tokens")
          Optional<Integer> conciseMaxOutputTokens) {
    this(
        config,
        aiApiKey.orElse(""),
        activeModel,
        conciseMaxOutputTokens,
        name -> ConfigProvider.getConfig().getOptionalValue(name, String.class),
        LaunchMode.TEST.equals(LaunchMode.current()));
  }

  /** Visible for tests: exercises validation outcomes without booting the CDI container. */
  StartupConfigValidator(
      ThrillhouseConfig config,
      String aiApiKey,
      ActiveModelSettings activeModel,
      Optional<Integer> conciseMaxOutputTokens,
      Function<String, Optional<String>> property,
      boolean loopbackHttpAllowed) {
    this.config = config;
    this.aiApiKey = aiApiKey;
    this.activeModel = activeModel;
    this.conciseMaxOutputTokens = conciseMaxOutputTokens;
    this.property = property;
    this.loopbackHttpAllowed = loopbackHttpAllowed;
  }

  /**
   * Runs ahead of the observers left at the default priority, so nothing they send at start-up (the
   * session scope backfill calls GitHub as the App) leaves before the addresses were checked.
   */
  void onStart(@Observes @Priority(Interceptor.Priority.APPLICATION) StartupEvent event) {
    validate();
  }

  /**
   * Checks every hard-required setting and throws {@link ConfigValidationException} listing all
   * problems at once (so a self-hoster fixes them in one pass instead of one boot per missing
   * value). Returns normally when configuration is valid, after logging the dashboard OAuth status.
   */
  void validate() {
    var problems = new ArrayList<String>();

    var github = config.github();
    validateAppId(problems, github.appId());
    validatePrivateKey(problems, github.privateKey());
    requirePresent(
        problems,
        github.webhookSecret(),
        "GITHUB_WEBHOOK_SECRET",
        "thrillhousebot.github.webhook-secret");
    problems.addAll(GitHubAddressCheck.problems(property, loopbackHttpAllowed));
    problems.addAll(BotLoginCheck.problems(github.botLogins()));
    requirePresent(problems, aiApiKey, "AI_API_KEY", "quarkus.langchain4j.openai.api-key");
    validateReviewBudget(problems, config.review());
    validateFixSettings(problems, config.review().fix());
    validateAutoReviewLimits(problems, config.review());
    validateShutdownDrain(problems, config.review());
    validateCiGating(problems, config.review());
    validateCiContext(problems, config.review().ciContext());
    validateStaticAnalysis(problems, config.review().staticAnalysis());
    validateTicketContext(problems, config.review().ticketContext());
    validateLearnings(problems, config.review());
    validateBlockingStrictness(problems, config.review());
    validateCheckFailOn(problems, config.review());
    validateSecurityScan(problems, config.review().securityScan());
    validateModelSettings(problems, config.ai().models());
    validateEffectiveBudget(problems);
    validateActiveModelWindow(problems);
    validateReasoningEffort(problems, config.ai().reasoning());
    validateConciseResponseCap(problems);
    validateModelCallCeiling(problems, config.ai());
    validateModelRouting(problems);
    validateDashboardSessionKey(problems);
    problems.addAll(NotificationSettings.problems(config.notifications().webhook()));
    problems.addAll(ListenerSettings.problems(property));
    problems.addAll(OutboundTimeouts.problems(config, property));

    if (!problems.isEmpty()) {
      throw new ConfigValidationException(formatMessage(problems));
    }

    logListenerStatus();
    logDashboardStatus();
    logGitHubAddresses();
    spendCeilingWarning(config.review()).ifPresent(log::warn);
    shortWebhookSecretWarning(config.github().webhookSecret()).ifPresent(log::warn);
    logReasoningStatus();
    logCiGatingStatus();
    logNotificationStatus();
    logActiveModelStatus();
    logConciseModelStatus();
    logModelRoutingStatus();
    warnUnmappedModelEnvVars(System.getenv());
    log.info(
        "Configuration validated: GitHub App id, private key, webhook secret, and AI API key are"
            + " present.");
  }

  /**
   * Rejects a negative {@code AI_MAX_CONCURRENT_CALLS} at boot (#838). {@code 0} is the documented
   * way to leave model calls unbounded, so a negative value is a typo rather than a request, and it
   * is refused instead of being read silently as no ceiling at all.
   */
  private static void validateModelCallCeiling(
      List<String> problems, ThrillhouseConfig.AiPricingConfig ai) {
    if (ai.maxConcurrentCalls() < 0) {
      problems.add(
          "AI_MAX_CONCURRENT_CALLS must be >= 0, where 0 leaves model calls unbounded"
              + " (thrillhousebot.ai.max-concurrent-calls): "
              + ai.maxConcurrentCalls());
    }
  }

  /**
   * Rejects an entropy threshold the secret scan's generic assignment rule could not use (#60): a
   * value at or below zero would report every quoted literal assigned to a credential-named key,
   * and one above eight bits per character — the most a byte alphabet carries — would report none
   * while the operator believes the rule is on.
   */
  private static void validateSecurityScan(
      List<String> problems, ThrillhouseConfig.SecurityScanConfig scan) {
    var threshold = scan.entropyThreshold();
    if (!Double.isFinite(threshold) || threshold <= 0 || threshold > 8.0) {
      problems.add(
          "REVIEW_SECRET_SCAN_ENTROPY_THRESHOLD must be in (0, 8] and finite"
              + " (thrillhousebot.review.security-scan.entropy-threshold): "
              + threshold);
    }
  }

  /**
   * Rejects an unrecognized {@code REVIEW_BLOCKING_STRICTNESS} at boot — the same fail-fast pattern
   * as {@link #validateReasoningEffort} — so a typo never silently falls back to balanced.
   */
  private static void validateBlockingStrictness(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    var raw = review.blockingStrictness();
    if (BlockingStrictness.fromString(raw).isEmpty()) {
      problems.add(
          "REVIEW_BLOCKING_STRICTNESS must be one of "
              + String.join(", ", BlockingStrictness.ALLOWED)
              + " (thrillhousebot.review.blocking-strictness): "
              + raw);
    }
  }

  /**
   * Rejects an unrecognized {@code REVIEW_CHECK_FAIL_ON} at boot — the same fail-fast pattern as
   * {@link #validateBlockingStrictness} — so a typo never silently falls back to blocking.
   */
  private static void validateCheckFailOn(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    var raw = review.checkFailOn();
    if (CheckFailOn.fromString(raw).isEmpty()) {
      problems.add(
          "REVIEW_CHECK_FAIL_ON must be one of "
              + String.join(", ", CheckFailOn.ALLOWED)
              + " (thrillhousebot.review.check-fail-on): "
              + LogSafe.oneLine(String.valueOf(raw)));
    }
  }

  /**
   * Validates the token-budget settings so a misconfiguration is rejected at boot rather than
   * silently producing a degenerate budget (e.g. a negative input budget disables batching when the
   * operator meant to set a limit). Token budgeting is off when {@code max-input-tokens} is 0.
   */
  private static void validateReviewBudget(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    if (review.maxInputTokens() < 0) {
      problems.add(
          "REVIEW_MAX_INPUT_TOKENS must be >= 0, where 0 disables token budgeting"
              + " (thrillhousebot.review.max-input-tokens): "
              + review.maxInputTokens());
    }
    if (review.outputBufferTokens() < 0) {
      problems.add(
          "REVIEW_OUTPUT_BUFFER_TOKENS must be >= 0"
              + " (thrillhousebot.review.output-buffer-tokens): "
              + review.outputBufferTokens());
    }
    if (review.maxAiCalls() < 1) {
      problems.add(
          "REVIEW_MAX_AI_CALLS must be >= 1 (thrillhousebot.review.max-ai-calls): "
              + review.maxAiCalls());
    }
    var margin = review.tokenSafetyMargin();
    if (!Double.isFinite(margin) || margin <= 0 || margin > 1.0) {
      problems.add(
          "REVIEW_TOKEN_SAFETY_MARGIN must be in (0, 1] and finite"
              + " (thrillhousebot.review.token-safety-margin): "
              + margin);
    }
    if (review.maxTokensPerReview() < 0) {
      problems.add(
          "REVIEW_MAX_TOKENS_PER_REVIEW must be >= 0, where 0 disables the per-review token spend"
              + " ceiling (thrillhousebot.review.max-tokens-per-review): "
              + review.maxTokensPerReview());
    }
  }

  /**
   * Validates the {@code /fix} file cap even while the feature is disabled, so an operator who
   * mistyped the value discovers it at boot rather than on the first {@code /fix} after enabling.
   */
  private static void validateFixSettings(List<String> problems, ThrillhouseConfig.FixConfig fix) {
    if (fix.maxEditedFiles() < 1) {
      problems.add(
          "REVIEW_FIX_MAX_EDITED_FILES must be >= 1 (thrillhousebot.review.fix.max-edited-files): "
              + fix.maxEditedFiles());
    }
  }

  /**
   * Rejects a zero or negative shutdown drain timeout at boot: it would interrupt the running
   * reviews at once instead of letting them finish.
   */
  private static void validateShutdownDrain(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    var drain = review.shutdownDrainTimeout();
    if (drain.isZero() || drain.isNegative()) {
      problems.add(
          "REVIEW_SHUTDOWN_DRAIN_TIMEOUT must be a positive duration: a zero or negative wait"
              + " interrupts the running reviews at once"
              + " (thrillhousebot.review.shutdown-drain-timeout): "
              + drain);
    }
  }

  /**
   * Rejects a negative per-repository automatic review limit at boot. {@code 0} is the documented
   * way to turn either limit off, so a negative value is a typo rather than a request.
   */
  private static void validateAutoReviewLimits(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    if (review.autoReviewMaxConcurrentPerRepo() < 0) {
      problems.add(
          "AUTO_REVIEW_MAX_CONCURRENT_PER_REPO must be >= 0, where 0 leaves the automatic reviews"
              + " of a repository unbounded"
              + " (thrillhousebot.review.auto-review-max-concurrent-per-repo): "
              + review.autoReviewMaxConcurrentPerRepo());
    }
    if (review.autoReviewMaxQueuedPerRepo() < 0) {
      problems.add(
          "AUTO_REVIEW_MAX_QUEUED_PER_REPO must be >= 0, where 0 lets any number of automatic"
              + " reviews wait (thrillhousebot.review.auto-review-max-queued-per-repo): "
              + review.autoReviewMaxQueuedPerRepo());
    }
  }

  /**
   * The boot warning for a webhook secret shorter than {@value #WEBHOOK_SECRET_MIN_LENGTH}
   * characters. Whoever learns the secret can sign deliveries the bot accepts, and a short one can
   * be found by trying candidates against any signed delivery or, on a server that ran a version
   * before 0.10.0 with the secret scan on, against the markers its findings carry. A warning and
   * not a refusal, so a running deployment keeps starting. Length is all that is read, and the
   * secret is never repeated.
   */
  static Optional<String> shortWebhookSecretWarning(String webhookSecret) {
    if (webhookSecret.strip().length() >= WEBHOOK_SECRET_MIN_LENGTH) {
      return Optional.empty();
    }
    return Optional.of(
        "GITHUB_WEBHOOK_SECRET is shorter than "
            + WEBHOOK_SECRET_MIN_LENGTH
            + " characters. Anyone who finds it out can send webhook deliveries the bot accepts"
            + " as GitHub's. Generate a random one (for example: openssl rand -hex 32), set it in"
            + " the GitHub App's settings and here, then restart.");
  }

  /**
   * The boot warning for a spend ceiling below what the planned calls alone can send: an operator
   * who raised {@code REVIEW_MAX_INPUT_TOKENS} or {@code REVIEW_MAX_AI_CALLS} and left the ceiling
   * at its default would otherwise find large reviews cut short with nothing at boot saying why.
   * Empty when the ceiling or token budgeting is off, or the ceiling covers the planned input.
   */
  static Optional<String> spendCeilingWarning(ThrillhouseConfig.ReviewConfig review) {
    long ceiling = review.maxTokensPerReview();
    long plannedInput = (long) review.maxInputTokens() * review.maxAiCalls();
    if (ceiling <= 0 || review.maxInputTokens() <= 0 || plannedInput <= ceiling) {
      return Optional.empty();
    }
    return Optional.of(
        "REVIEW_MAX_TOKENS_PER_REVIEW ("
            + ceiling
            + ") is below the input one review may plan (REVIEW_MAX_INPUT_TOKENS "
            + review.maxInputTokens()
            + " x REVIEW_MAX_AI_CALLS "
            + review.maxAiCalls()
            + " = "
            + plannedInput
            + "), so a large review stops at the ceiling and lists the files it did not reach."
            + " Raise REVIEW_MAX_TOKENS_PER_REVIEW, or set it to 0 to turn the ceiling off.");
  }

  /**
   * Validates every per-model settings entry — not just the active model's — because an operator
   * who wrote an invalid value has expressed clear intent, and rejecting the typo at boot beats
   * discovering it when {@code AI_MODEL} is later switched to that model.
   */
  private static void validateModelSettings(
      List<String> problems, Map<String, ThrillhouseConfig.AiPricingConfig.ModelSettings> models) {
    models.forEach(
        (name, settings) -> {
          var prefix = "thrillhousebot.ai.models.\"" + name + "\".";
          settings
              .maxInputTokens()
              .filter(v -> v < 1)
              .ifPresent(v -> problems.add(prefix + "max-input-tokens must be >= 1: " + v));
          settings
              .outputBufferTokens()
              .filter(v -> v < 0)
              .ifPresent(v -> problems.add(prefix + "output-buffer-tokens must be >= 0: " + v));
          settings
              .tokenSafetyMargin()
              .filter(v -> !Double.isFinite(v) || v <= 0 || v > 1.0)
              .ifPresent(
                  v ->
                      problems.add(
                          prefix + "token-safety-margin must be in (0, 1] and finite: " + v));
          settings
              .temperature()
              .filter(v -> !Double.isFinite(v) || v < 0 || v > 2.0)
              .ifPresent(
                  v -> problems.add(prefix + "temperature must be in [0, 2] and finite: " + v));
          settings
              .topP()
              .filter(v -> !Double.isFinite(v) || v <= 0 || v > 1.0)
              .ifPresent(v -> problems.add(prefix + "top-p must be in (0, 1] and finite: " + v));
          settings
              .maxOutputTokens()
              .filter(v -> v < 1)
              .ifPresent(v -> problems.add(prefix + "max-output-tokens must be >= 1: " + v));
          settings
              .contextTokens()
              .filter(v -> v < 1)
              .ifPresent(v -> problems.add(prefix + "context-tokens must be >= 1: " + v));
          validateWindowFits(problems, name, settings);
          settings
              .frequencyPenalty()
              .filter(v -> !Double.isFinite(v) || v < -2.0 || v > 2.0)
              .ifPresent(
                  v ->
                      problems.add(
                          prefix + "frequency-penalty must be in [-2, 2] and finite: " + v));
          settings
              .presencePenalty()
              .filter(v -> !Double.isFinite(v) || v < -2.0 || v > 2.0)
              .ifPresent(
                  v ->
                      problems.add(
                          prefix + "presence-penalty must be in [-2, 2] and finite: " + v));
        });
  }

  /**
   * Rejects a model entry whose declared caps cannot both fit its declared context window (#562).
   * On a shared window the provider charges the prompt and the completion to one context, so a
   * {@code max-input-tokens} + {@code max-output-tokens} pair larger than {@code context-tokens}
   * describes a request no prompt budget can rescue — the provider rejects it for length before any
   * review work happens, and (as shipped for deepseek-v4-flash) retries it at full price.
   *
   * <p>Checked for every configured entry rather than only the active model, for the #502 reason:
   * an unbootable pair in the shipped table is invisible until a deployment names that model. Not
   * applied to a {@code separate-output-budget} model, whose completion is not drawn from the
   * window at all, and skipped entirely when the model declares no window.
   */
  private static void validateWindowFits(
      List<String> problems,
      String name,
      ThrillhouseConfig.AiPricingConfig.ModelSettings settings) {
    if (settings.separateOutputBudget().orElse(false)) {
      return;
    }
    var window = settings.contextTokens().filter(v -> v >= 1);
    if (window.isEmpty()) {
      return;
    }
    long input = settings.maxInputTokens().orElse(0);
    long output = settings.maxOutputTokens().orElse(0);
    if (input + output <= window.get()) {
      return;
    }
    problems.add(
        "model '"
            + name
            + "' cannot fit its own caps: max-input-tokens ("
            + input
            + ") + max-output-tokens ("
            + output
            + ") = "
            + (input + output)
            + " exceeds context-tokens ("
            + window.get()
            + ") (thrillhousebot.ai.models.\""
            + name
            + "\".*). On a shared window the provider counts the completion against the same"
            + " context as the prompt, so a call using this budget is rejected for length however"
            + " the prompt was packed. Lower the caps to fit the window, or set"
            + " thrillhousebot.ai.models.\""
            + name
            + "\".separate-output-budget=true if this model's response allowance really is"
            + " independent of its input window.");
  }

  /**
   * Rejects a configuration whose <em>effective</em> per-call budget for the active model is
   * degenerate or reserves fewer output tokens than the provider may generate. Checked on the
   * active model's resolved values because that is the combination the budgeter actually uses.
   */
  private void validateEffectiveBudget(List<String> problems) {
    var maxInputTokens = activeModel.maxInputTokens();
    var margin = activeModel.tokenSafetyMargin();
    // What the budgeter will actually hold back — zero when the response has a budget of its own.
    // Reading the same value the planner reads keeps the two from disagreeing about the arithmetic.
    var outputBuffer = activeModel.reservedOutputTokens();
    if (maxInputTokens > 0
        && Double.isFinite(margin)
        && margin > 0
        && margin <= 1.0
        && (int) (maxInputTokens * margin) - outputBuffer <= 0) {
      problems.add(
          EFFECTIVE_OUTPUT_BUFFER
              + outputBuffer
              + ") must be less than the effective max input tokens x safety margin ("
              + (int) (maxInputTokens * margin)
              + ") for model '"
              + activeModel.modelName()
              + "' so there is budget left for the diff (thrillhousebot.review.* with"
              + " thrillhousebot.ai.models overrides)");
    }
    // Only meaningful on a shared window, where output tokens are spent out of the same pool the
    // budgeter packed the prompt into: licensing more output than was reserved overruns it. When
    // the response has a budget of its own there is nothing to reserve, and enforcing the ceiling
    // would make the model's real output allowance unconfigurable — so the rule does not apply.
    if (maxInputTokens > 0 && !activeModel.separateOutputBudget()) {
      activeModel
          .maxOutputTokens()
          .filter(maxOutput -> maxOutput > outputBuffer)
          .ifPresent(
              maxOutput ->
                  problems.add(
                      EFFECTIVE_OUTPUT_BUFFER
                          + outputBuffer
                          + ") must be >= max-output-tokens ("
                          + maxOutput
                          + ") for model '"
                          + activeModel.modelName()
                          + "' so the token budget reserves the configured response cap. Set"
                          + " thrillhousebot.ai.models.\""
                          + activeModel.modelName()
                          + "\".separate-output-budget=true if this model's response allowance is"
                          + " independent of its input window."));
    }
  }

  /**
   * The same window arithmetic as {@link #validateWindowFits}, applied to the values the active
   * deployment will actually send: the effective input budget (the smaller of {@code
   * REVIEW_MAX_INPUT_TOKENS} and the model's cap) plus the largest response cap any lane may
   * request on this model — its own {@code max-output-tokens} or the concise lane's {@code
   * REVIEW_CONCISE_MAX_OUTPUT_TOKENS}, whichever is bigger, since both are charged to the same
   * window as the prompt.
   *
   * <p>This is the rule an environment can trip without touching the shipped table: {@code
   * REVIEW_MAX_INPUT_TOKENS=1000000} against a 1048576-token window leaves less room for the
   * response than the caps ask for, and the provider then refuses every call (#562). Skipped when
   * token budgeting is off (no per-call input budget to bound), when the model's response draws on
   * a budget of its own, and when the model declares no window.
   */
  private void validateActiveModelWindow(List<String> problems) {
    if (activeModel.maxInputTokens() <= 0 || activeModel.separateOutputBudget()) {
      return;
    }
    var window =
        Optional.ofNullable(config.ai().models().get(activeModel.modelName()))
            .flatMap(ThrillhouseConfig.AiPricingConfig.ModelSettings::contextTokens)
            .filter(v -> v >= 1);
    long input = activeModel.maxInputTokens();
    long response =
        Math.max(activeModel.maxOutputTokens().orElse(0), conciseMaxOutputTokens.orElse(0));
    if (window.isEmpty() || input + response <= window.get()) {
      return;
    }
    problems.add(
        "the effective per-call budget for model '"
            + activeModel.modelName()
            + "' (max input "
            + input
            + " + response cap "
            + response
            + " = "
            + (input + response)
            + ") exceeds its context window (thrillhousebot.ai.models.\""
            + activeModel.modelName()
            + "\".context-tokens="
            + window.get()
            + "): the provider counts the prompt and the completion against one context, so the"
            + " call is rejected for length before any review work happens. Lower"
            + " REVIEW_MAX_INPUT_TOKENS, lower the response caps (thrillhousebot.ai.models.\""
            + activeModel.modelName()
            + "\".max-output-tokens / REVIEW_CONCISE_MAX_OUTPUT_TOKENS), or raise context-tokens if"
            + " the model's window really is larger.");
  }

  private static void requirePresent(
      List<String> problems, String value, String envVar, String property) {
    if (value == null || value.isBlank()) {
      problems.add(envVar + " is required but is not set (" + property + ")");
    }
  }

  /**
   * The GitHub App id is the JWT issuer; a non-numeric value passes a bare presence check but
   * yields a JWT GitHub rejects on the first call, so reject it at boot — exactly the late failure
   * this validator exists to prevent.
   */
  private static void validateAppId(List<String> problems, String appId) {
    if (appId == null || appId.isBlank()) {
      problems.add("GITHUB_APP_ID is required but is not set (" + APP_ID_PROPERTY + ")");
      return;
    }
    if (!appId.strip().chars().allMatch(Character::isDigit)) {
      problems.add(
          "GITHUB_APP_ID must be the numeric GitHub App id (" + APP_ID_PROPERTY + "): " + appId);
    }
  }

  private static void validatePrivateKey(List<String> problems, String privateKey) {
    if (privateKey == null || privateKey.isBlank()) {
      problems.add(
          "GITHUB_PRIVATE_KEY is required but is not set ("
              + PRIVATE_KEY_PROPERTY
              + "). "
              + PRIVATE_KEY_REMEDY);
      return;
    }
    try {
      RsaPrivateKeyParser.parse(privateKey);
    } catch (IllegalArgumentException e) {
      problems.add(
          "GITHUB_PRIVATE_KEY is set but is not a valid PEM RSA private key ("
              + PRIVATE_KEY_PROPERTY
              + "): "
              + e.getMessage()
              + ". "
              + PRIVATE_KEY_REMEDY);
    }
  }

  /**
   * Validated even while reasoning is disabled: an operator who sets an invalid effort value has
   * expressed clear intent, and rejecting the typo at boot beats discovering it when the flag is
   * later flipped on. The concise lane's own effort ({@code AI_REASONING_EFFORT_CONCISE}, #567) and
   * the repeat's ({@code AI_REASONING_REPEAT_EFFORT}, #1173) are held to the same list, and only
   * when set — unset resolves to a valid value by construction.
   */
  private static void validateReasoningEffort(
      List<String> problems, ThrillhouseConfig.AiPricingConfig.ReasoningConfig reasoning) {
    var allowed = ThrillhouseConfig.AiPricingConfig.ReasoningConfig.ALLOWED_EFFORTS;
    if (!allowed.contains(
        ThrillhouseConfig.AiPricingConfig.ReasoningConfig.normalize(reasoning.effort()))) {
      problems.add(
          "AI_REASONING_EFFORT must be one of "
              + String.join(", ", allowed)
              + " (thrillhousebot.ai.reasoning.effort): "
              + reasoning.effort());
    }
    validateOptionalEffort(
        problems,
        reasoning.conciseEffort(),
        "AI_REASONING_EFFORT_CONCISE",
        "thrillhousebot.ai.reasoning.concise-effort");
    validateOptionalEffort(
        problems,
        reasoning.repeatEffort(),
        "AI_REASONING_REPEAT_EFFORT",
        "thrillhousebot.ai.reasoning.repeat-effort");
  }

  private static void validateOptionalEffort(
      List<String> problems, Optional<String> effort, String variable, String property) {
    var allowed = ThrillhouseConfig.AiPricingConfig.ReasoningConfig.ALLOWED_EFFORTS;
    effort
        .filter(
            value ->
                !allowed.contains(
                    ThrillhouseConfig.AiPricingConfig.ReasoningConfig.normalize(value)))
        .ifPresent(
            value ->
                problems.add(
                    variable
                        + " must be one of "
                        + String.join(", ", allowed)
                        + " ("
                        + property
                        + "): "
                        + value));
  }

  /**
   * Holds the routed models (#43) to what the review plan assumes. A negative size threshold is a
   * typo. A routed model that is {@code AI_MODEL} itself routes nothing. A routed model is sent the
   * prompt the plan sized for the active model, so one whose declared {@code max-input-tokens} is
   * below the effective per-call budget would be refused for length on a call that fits.
   */
  private void validateModelRouting(List<String> problems) {
    var routing = config.ai().routing();
    if (routing.lowRiskMaxChangedLines() < 0) {
      problems.add(
          "AI_ROUTING_LOW_RISK_MAX_CHANGED_LINES must be >= 0, where 0 routes by paths alone"
              + " (thrillhousebot.ai.routing.low-risk-max-changed-lines): "
              + routing.lowRiskMaxChangedLines());
    }
    validateRoutedModel(problems, "AI_ROUTING_LOW_RISK_MODEL", routing.lowRiskModel());
    validateRoutedModel(problems, "AI_FALLBACK_MODEL", routing.fallbackModel());
  }

  private void validateRoutedModel(List<String> problems, String envVar, Optional<String> model) {
    var name = model.filter(m -> !m.isBlank());
    if (name.isEmpty()) {
      return;
    }
    if (name.get().equals(activeModel.modelName())) {
      problems.add(
          envVar
              + " names the active model '"
              + name.get()
              + "' (AI_MODEL); leave it unset or name another model");
      return;
    }
    var budget = activeModel.maxInputTokens();
    Optional.ofNullable(config.ai().models().get(name.get()))
        .flatMap(ThrillhouseConfig.AiPricingConfig.ModelSettings::maxInputTokens)
        .filter(cap -> budget > 0 && cap < budget)
        .ifPresent(
            cap ->
                problems.add(
                    envVar
                        + " model '"
                        + name.get()
                        + "' declares max-input-tokens="
                        + cap
                        + ", below the review's effective per-call budget of "
                        + budget
                        + " tokens sized for the active model '"
                        + activeModel.modelName()
                        + "': its calls would be refused for length. Lower"
                        + " REVIEW_MAX_INPUT_TOKENS or route to a model with a larger window."));
  }

  /**
   * Rejects a degenerate response cap for the {@code concise} named model (the summary, verifier,
   * and reply calls — #498) at boot, the same fail-fast contract as the other budget keys. Empty is
   * allowed: an operator who clears {@code REVIEW_CONCISE_MAX_OUTPUT_TOKENS} drops the cap and the
   * provider default applies.
   *
   * <p>On a shared-window active model the concise cap is also held to the same reservation rule as
   * the active model's own response cap ({@link #validateEffectiveBudget}): the concise calls spend
   * their {@code max_tokens} out of the same window the budgeter packed the prompt into with only
   * {@code reservedOutputTokens} held back, so licensing more output than was reserved overruns the
   * window just as surely from this knob (#517). Not applied when token budgeting is off (no packed
   * prompt to overrun) or when the active model declares {@code separate-output-budget} (nothing is
   * reserved, and the response never draws on the window).
   *
   * <p>The buffer remedy names the knob that actually sources the effective buffer: when the active
   * model carries an {@code output-buffer-tokens} override, {@link
   * ActiveModelSettings#outputBufferTokens} never reads the global value, so advising {@code
   * REVIEW_OUTPUT_BUFFER_TOKENS} there would send the operator to an inert knob and re-boot into
   * the identical refusal (#528).
   */
  private void validateConciseResponseCap(List<String> problems) {
    conciseMaxOutputTokens
        .filter(v -> v < 1)
        .ifPresent(
            v ->
                problems.add(
                    "REVIEW_CONCISE_MAX_OUTPUT_TOKENS must be >= 1"
                        + " (quarkus.langchain4j.openai.concise.chat-model.max-tokens): "
                        + v));
    if (activeModel.maxInputTokens() > 0 && !activeModel.separateOutputBudget()) {
      var outputBuffer = activeModel.reservedOutputTokens();
      // A per-model output-buffer-tokens override shadows the global env var entirely, so the
      // remedy must name whichever knob the effective buffer actually came from (#528).
      var bufferKnob =
          Optional.ofNullable(config.ai().models().get(activeModel.modelName()))
                  .flatMap(ThrillhouseConfig.AiPricingConfig.ModelSettings::outputBufferTokens)
                  .isPresent()
              ? "thrillhousebot.ai.models.\"" + activeModel.modelName() + "\".output-buffer-tokens"
              : "REVIEW_OUTPUT_BUFFER_TOKENS";
      conciseMaxOutputTokens
          .filter(v -> v > outputBuffer)
          .ifPresent(
              v ->
                  problems.add(
                      EFFECTIVE_OUTPUT_BUFFER
                          + outputBuffer
                          + ") must be >= REVIEW_CONCISE_MAX_OUTPUT_TOKENS ("
                          + v
                          + ", quarkus.langchain4j.openai.concise.chat-model.max-tokens) for model"
                          + " '"
                          + activeModel.modelName()
                          + "' so the token budget reserves the response cap the"
                          + " summary/verifier/reply calls send. Lower"
                          + " REVIEW_CONCISE_MAX_OUTPUT_TOKENS, raise "
                          + bufferKnob
                          + " to cover it, or set"
                          + " thrillhousebot.ai.models.\""
                          + activeModel.modelName()
                          + "\".separate-output-budget=true if this model's response allowance is"
                          + " independent of its input window."));
    }
  }

  /**
   * Rejects an unrecognized {@code REVIEW_CI_GATING} value at boot so a typo never silently falls
   * through to the fail-closed default.
   */
  private static void validateCiGating(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    var allowed = ThrillhouseConfig.ReviewConfig.ALLOWED_CI_GATING;
    if (!allowed.contains(ThrillhouseConfig.ReviewConfig.normalizeCiGating(review.ciGating()))) {
      problems.add(
          "REVIEW_CI_GATING must be one of "
              + String.join(", ", allowed)
              + " (thrillhousebot.review.ci-gating): "
              + review.ciGating());
    }
  }

  /**
   * Rejects a {@code REVIEW_CI_CONTEXT_MAX_CHARS} outside its bounds at boot (#59) — only when the
   * feature is on, since a disabled section is never built — so a typo cannot silently turn the CI
   * section into one that crowds out the diff or into one too small to hold a single check.
   */
  private static void validateCiContext(
      List<String> problems, ThrillhouseConfig.CiContextConfig ciContext) {
    if (!ciContext.enabled()) {
      return;
    }
    var maxChars = ciContext.maxChars();
    if (maxChars < ThrillhouseConfig.CiContextConfig.MIN_MAX_CHARS
        || maxChars > ThrillhouseConfig.CiContextConfig.MAX_MAX_CHARS) {
      problems.add(
          "REVIEW_CI_CONTEXT_MAX_CHARS must be between "
              + ThrillhouseConfig.CiContextConfig.MIN_MAX_CHARS
              + AND
              + ThrillhouseConfig.CiContextConfig.MAX_MAX_CHARS
              + " (thrillhousebot.review.ci-context.max-chars): "
              + maxChars);
    }
  }

  /**
   * Rejects an out-of-bounds {@code REVIEW_STATIC_ANALYSIS_MAX_CHARS} at boot (#34) — only when the
   * feature is on, since a disabled section is never built — so a typo cannot let tool output crowd
   * out the diff or leave the section too small to hold a single check.
   */
  private static void validateStaticAnalysis(
      List<String> problems, ThrillhouseConfig.StaticAnalysisConfig staticAnalysis) {
    if (!staticAnalysis.enabled()) {
      return;
    }
    var maxChars = staticAnalysis.maxChars();
    if (maxChars < ThrillhouseConfig.StaticAnalysisConfig.MIN_MAX_CHARS
        || maxChars > ThrillhouseConfig.StaticAnalysisConfig.MAX_MAX_CHARS) {
      problems.add(
          "REVIEW_STATIC_ANALYSIS_MAX_CHARS must be between "
              + ThrillhouseConfig.StaticAnalysisConfig.MIN_MAX_CHARS
              + AND
              + ThrillhouseConfig.StaticAnalysisConfig.MAX_MAX_CHARS
              + " (thrillhousebot.review.static-analysis.max-chars): "
              + maxChars);
    }
  }

  /**
   * Rejects an unknown {@code REVIEW_TICKET_CONTEXT_PROVIDER} and an out-of-bounds issue count or
   * character cap at boot (#58) — only when the feature is on, since a disabled section is never
   * built — so a typo cannot silently leave the review without the ticket it was configured to
   * read, or let issue text crowd out the diff.
   */
  private static void validateTicketContext(
      List<String> problems, ThrillhouseConfig.TicketContextConfig ticketContext) {
    if (!ticketContext.enabled()) {
      return;
    }
    var provider = ticketContext.provider();
    if (provider == null
        || !ThrillhouseConfig.TicketContextConfig.ALLOWED_PROVIDERS.contains(
            provider.strip().toLowerCase(Locale.ROOT))) {
      problems.add(
          "REVIEW_TICKET_CONTEXT_PROVIDER must be one of "
              + ThrillhouseConfig.TicketContextConfig.ALLOWED_PROVIDERS
              + " (thrillhousebot.review.ticket-context.provider): "
              + provider);
    }
    requireWithin(
        problems,
        ticketContext.maxIssues(),
        ThrillhouseConfig.TicketContextConfig.MIN_MAX_ISSUES,
        ThrillhouseConfig.TicketContextConfig.MAX_MAX_ISSUES,
        "REVIEW_TICKET_CONTEXT_MAX_ISSUES",
        "thrillhousebot.review.ticket-context.max-issues");
    requireWithin(
        problems,
        ticketContext.maxChars(),
        ThrillhouseConfig.TicketContextConfig.MIN_MAX_CHARS,
        ThrillhouseConfig.TicketContextConfig.MAX_MAX_CHARS,
        "REVIEW_TICKET_CONTEXT_MAX_CHARS",
        "thrillhousebot.review.ticket-context.max-chars");
  }

  /** Adds a problem naming {@code env} and {@code key} when {@code value} is outside min..max. */
  private static void requireWithin(
      List<String> problems, int value, int min, int max, String env, String key) {
    if (value < min || value > max) {
      problems.add(env + " must be between " + min + AND + max + " (" + key + "): " + value);
    }
  }

  /**
   * Validates the opt-in learnings store (#38), only while it is on. A learning is safe to keep
   * only because it survived the decline re-check (#169) — with the re-check off, a decline the
   * code contradicts (PR #160's race) would be remembered and suppress a valid finding on every
   * later review — so the store refuses to start without it. The three caps are bounded so a typo
   * cannot turn the section into one that crowds out the diff or one too small to hold a learning.
   */
  private static void validateLearnings(
      List<String> problems, ThrillhouseConfig.ReviewConfig review) {
    var learnings = review.learnings();
    if (!learnings.enabled()) {
      return;
    }
    if (!review.declineRecheckEnabled()) {
      problems.add(
          "REVIEW_LEARNINGS_ENABLED=true requires REVIEW_DECLINE_RECHECK_ENABLED=true: only a"
              + " decline that survives the re-check may become a learning"
              + " (thrillhousebot.review.learnings.enabled)");
    }
    requireWithin(
        problems,
        learnings.maxPerRepo(),
        ThrillhouseConfig.LearningsConfig.MIN_MAX_PER_REPO,
        ThrillhouseConfig.LearningsConfig.MAX_MAX_PER_REPO,
        "REVIEW_LEARNINGS_MAX_PER_REPO",
        "thrillhousebot.review.learnings.max-per-repo");
    requireWithin(
        problems,
        learnings.promptMaxItems(),
        ThrillhouseConfig.LearningsConfig.MIN_PROMPT_MAX_ITEMS,
        ThrillhouseConfig.LearningsConfig.MAX_PROMPT_MAX_ITEMS,
        "REVIEW_LEARNINGS_PROMPT_MAX_ITEMS",
        "thrillhousebot.review.learnings.prompt-max-items");
    requireWithin(
        problems,
        learnings.promptMaxChars(),
        ThrillhouseConfig.LearningsConfig.MIN_PROMPT_MAX_CHARS,
        ThrillhouseConfig.LearningsConfig.MAX_PROMPT_MAX_CHARS,
        "REVIEW_LEARNINGS_PROMPT_MAX_CHARS",
        "thrillhousebot.review.learnings.prompt-max-chars");
  }

  /**
   * States at boot whether review-outcome notifications leave the process and, when they do, what
   * goes where (#73) — naming the receiver by scheme, host and port only, since a Slack or Discord
   * webhook URL is itself a credential, and never the signing secret.
   */
  private void logNotificationStatus() {
    NotificationSettings.resolve(config.notifications().webhook())
        .ifPresent(
            settings ->
                log.info(
                    "Outgoing review notifications enabled: {} to {}, events={}, signed={},"
                        + " include-content={}",
                    settings.format(),
                    settings.redactedUrl(),
                    settings.events(),
                    settings.signed(),
                    settings.includeContent()));
  }

  private void logCiGatingStatus() {
    var normalized = ThrillhouseConfig.ReviewConfig.normalizeCiGating(config.review().ciGating());
    if ("strict".equals(normalized)) {
      return;
    }
    log.info(
        "CI gating mode={} — APPROVE will {}.",
        normalized,
        "warn".equals(normalized)
            ? "be allowed while CI is noted as uncertain in the summary/check"
            : "ignore CI status (findings-only gate)");
  }

  /**
   * Surfaces the per-model resolution at boot: warns when the model's input cap silently lowers the
   * configured global budget (the operator raised {@code REVIEW_MAX_INPUT_TOKENS} past the model's
   * window — or past the 128k default for a model with no entry — and should raise the cap
   * deliberately), and logs the active generation parameters so a tuning entry that targets the
   * wrong model name is visible immediately.
   */
  private void logActiveModelStatus() {
    if (config.review().maxInputTokens() > 0 && activeModel.budgetClampedByModelCap()) {
      log.warn(
          "REVIEW_MAX_INPUT_TOKENS ({}) exceeds the input cap of model '{}' ({}); using {}. Raise"
              + " thrillhousebot.ai.models.\"{}\".max-input-tokens if the model's context window"
              + " allows it.",
          config.review().maxInputTokens(),
          activeModel.modelName(),
          activeModel.modelInputCap(),
          activeModel.maxInputTokens(),
          activeModel.modelName());
    }
    if (config.ai().models().containsKey(activeModel.modelName())) {
      var temperature = orProviderDefault(activeModel.temperature());
      var topP = orProviderDefault(activeModel.topP());
      var maxOutputTokens = orProviderDefault(activeModel.maxOutputTokens());
      var frequencyPenalty = orProviderDefault(activeModel.frequencyPenalty());
      var presencePenalty = orProviderDefault(activeModel.presencePenalty());
      var seed = activeModel.seed().map(String::valueOf).orElse("none");
      log.info(
          "Per-model AI settings active for '{}': max-input-tokens={}, output-buffer-tokens={}"
              + " (reserved={}), separate-output-budget={}, token-safety-margin={}, temperature={},"
              + " top-p={}, max-output-tokens={}, frequency-penalty={}, presence-penalty={},"
              + " seed={}",
          activeModel.modelName(),
          activeModel.maxInputTokens(),
          activeModel.outputBufferTokens(),
          activeModel.reservedOutputTokens(),
          activeModel.separateOutputBudget(),
          activeModel.tokenSafetyMargin(),
          temperature,
          topP,
          maxOutputTokens,
          frequencyPenalty,
          presencePenalty,
          seed);
    }
  }

  /**
   * Mirrors {@link #logActiveModelStatus}'s per-model line for the {@code concise} named model, so
   * the boot log states which response cap and reasoning effort the summary/verifier/reply calls
   * run under — including the shipped defaults, which apply without any operator action. The effort
   * is on this line because it is the one generation parameter that no longer follows the active
   * model (#567), so an operator reading the banner would otherwise draw the wrong conclusion about
   * where the verifier's output allowance goes.
   *
   * <p>Behind a level check because both banner arguments are built by a call, and a parameter
   * placeholder only defers the {@code toString} — not the work that produces the argument. The
   * line itself is unchanged; it simply stops formatting a banner nobody will read when {@code
   * INFO} is off.
   */
  private void logConciseModelStatus() {
    if (log.isInfoEnabled()) {
      log.info(
          "Concise model active for summary/verifier/reply calls: max-output-tokens={}"
              + " (REVIEW_CONCISE_MAX_OUTPUT_TOKENS), reasoning_effort={}; other generation"
              + " parameters follow the active model '{}'.",
          orProviderDefault(conciseMaxOutputTokens),
          conciseReasoningEffortBanner(),
          activeModel.modelName());
    }
  }

  private void logModelRoutingStatus() {
    var routing = config.ai().routing();
    routing
        .lowRiskModel()
        .filter(m -> !m.isBlank())
        .ifPresent(
            m ->
                log.info(
                    "Risk-based model routing on: low-risk pull requests are reviewed by '{}'"
                        + " (AI_ROUTING_LOW_RISK_MODEL), the rest by '{}'.",
                    m,
                    activeModel.modelName()));
    routing
        .fallbackModel()
        .filter(m -> !m.isBlank())
        .ifPresent(
            m ->
                log.info(
                    "Fallback model on: after a provider error or rate limit, a review or summary"
                        + " call's remaining retries go to '{}' (AI_FALLBACK_MODEL).",
                    m));
    unknownRoutedModelWarnings().forEach(log::warn);
  }

  /**
   * Warnings for a routed model (#43) that names neither a per-model entry nor a pricing entry. The
   * provider is the only authority on model names, so such a model still boots, but a typo would
   * otherwise surface only at review time, as every routed attempt failing on an unknown model, and
   * its cost would go unrecorded. Package-private so the rule is testable without a log appender.
   */
  List<String> unknownRoutedModelWarnings() {
    var routing = config.ai().routing();
    var warnings = new ArrayList<String>();
    unknownRoutedModelWarning("AI_ROUTING_LOW_RISK_MODEL", routing.lowRiskModel())
        .ifPresent(warnings::add);
    unknownRoutedModelWarning("AI_FALLBACK_MODEL", routing.fallbackModel())
        .ifPresent(warnings::add);
    return List.copyOf(warnings);
  }

  private Optional<String> unknownRoutedModelWarning(String envVar, Optional<String> model) {
    return model
        .filter(m -> !m.isBlank())
        .filter(m -> !config.ai().models().containsKey(m) && !config.ai().pricing().containsKey(m))
        .map(
            m ->
                envVar
                    + " model '"
                    + m
                    + "' has no per-model or pricing entry. Check the name: the provider rejects an"
                    + " unknown model only at review time, and its cost is not recorded without a"
                    + " pricing entry (thrillhousebot.ai.pricing.\""
                    + m
                    + "\".input-per-1k=...).");
  }

  /**
   * The concise lane's {@code reasoning_effort} as the banner states it: the resolved wire value
   * and the knob that sets it while reasoning is on, and otherwise a note that nothing is sent —
   * the same "no parameter, so the provider default applies" contract {@code
   * AI_REASONING_ENABLED=false} carries everywhere else. Package-private so the operator-facing
   * wording is asserted without a log appender.
   */
  String conciseReasoningEffortBanner() {
    var reasoning = config.ai().reasoning();
    return reasoning.enabled()
        ? ThrillhouseConfig.AiPricingConfig.ReasoningConfig.resolveConciseEffort(reasoning)
            + " (AI_REASONING_EFFORT_CONCISE)"
        : "not sent (AI_REASONING_ENABLED=false)";
  }

  /** Env-var prefix every per-model setting shares. */
  private static final String MODEL_ENV_PREFIX = "THRILLHOUSEBOT_AI_MODELS_";

  /** The per-model setting names, in env-var form. */
  private static final List<String> MODEL_SETTING_SUFFIXES =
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

  /**
   * The env-var prefix SmallRye actually reads for a model key. A key that needs quoting in the
   * properties file because it contains a dot or a slash ({@code "gpt-5.5"}, {@code
   * "qwen/qwen3-32b"}) maps with a doubled underscore either side of the key; a hyphen-only key
   * ({@code deepseek-v4-pro}) maps with single ones.
   */
  public static String modelEnvPrefix(String model) {
    var upper = model.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
    return model.indexOf('.') >= 0 || model.indexOf('/') >= 0
        ? MODEL_ENV_PREFIX + "_" + upper + "__"
        : MODEL_ENV_PREFIX + upper + "_";
  }

  /** Separator-insensitive form, so both underscore spellings of one key compare equal. */
  private static String separatorInsensitive(String value) {
    return value.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
  }

  /**
   * Warns about {@code THRILLHOUSEBOT_AI_MODELS_*} variables that map to no configured model.
   * Choosing the wrong underscore spelling resolves to nothing and the tuning silently never
   * applies — the model keeps its default cap, and the only downstream signal is a budget that
   * looks inexplicably small. Package-private so tests can drive an environment map.
   */
  void warnUnmappedModelEnvVars(Map<String, String> environment) {
    unmappedModelEnvWarnings(config.ai().models().keySet(), environment).forEach(log::warn);
  }

  /**
   * The warnings {@link #warnUnmappedModelEnvVars} emits, as plain strings so the rule is testable
   * without a log appender. Sorted so the output is stable across environment iteration order.
   */
  static List<String> unmappedModelEnvWarnings(
      Set<String> configuredModels, Map<String, String> environment) {
    var warnings = new ArrayList<String>();
    for (var name : environment.keySet()) {
      if (!name.startsWith(MODEL_ENV_PREFIX)
          || configuredModels.stream().anyMatch(model -> name.startsWith(modelEnvPrefix(model)))) {
        continue;
      }
      var intended =
          configuredModels.stream()
              .filter(
                  model ->
                      separatorInsensitive(name)
                          .startsWith(separatorInsensitive(modelEnvPrefix(model))))
              .findFirst();
      var setting = MODEL_SETTING_SUFFIXES.stream().filter(name::endsWith).findFirst();
      if (intended.isPresent() && setting.isPresent()) {
        warnings.add(
            name
                + " does not map to any model setting and is being ignored — model '"
                + intended.get()
                + "' is read as "
                + modelEnvPrefix(intended.get())
                + setting.get()
                + ". Fix the underscores or the setting will silently never apply.");
      } else {
        warnings.add(
            name
                + " does not map to any configured model and is being ignored. Known models: "
                + configuredModels
                + ". An unlisted model needs an empty stub"
                + " (thrillhousebot.ai.models.\"<model>\".max-input-tokens=) so its key exists.");
      }
    }
    warnings.sort(String::compareTo);
    return List.copyOf(warnings);
  }

  private static String orProviderDefault(Optional<? extends Number> value) {
    return value.map(String::valueOf).orElse("provider default");
  }

  private void logReasoningStatus() {
    var reasoning = config.ai().reasoning();
    if (reasoning.enabled()) {
      var effort = ThrillhouseConfig.AiPricingConfig.ReasoningConfig.normalize(reasoning.effort());
      log.info(
          "AI reasoning enabled (reasoning_effort={}) — reasoning tokens are billed as output"
              + " tokens, so expect higher cost and latency on reasoning-capable models.",
          effort);
    }
  }

  private static String formatMessage(List<String> problems) {
    var sb =
        new StringBuilder(
            "ThrillhouseBot cannot start — required configuration is missing or invalid:");
    for (var problem : problems) {
      sb.append(System.lineSeparator()).append("  - ").append(problem);
    }
    sb.append(System.lineSeparator())
        .append(
            "Copy .env.example to .env in the project root (both dev mode and docker compose read"
                + " it), set the values above, and restart. Dashboard OAuth (GITHUB_CLIENT_ID /"
                + " GITHUB_CLIENT_SECRET) is optional.");
    return sb.toString();
  }

  /** Says what the listener serves: HTTPS, plain HTTP behind a proxy, or both. */
  private void logListenerStatus() {
    var status = ListenerSettings.status(property);
    log.info(status);
  }

  /** Says where GitHub is reached, since two of the addresses can be derived from a third. */
  private void logGitHubAddresses() {
    property
        .apply("thrillhousebot.github.web-url")
        .ifPresent(
            web ->
                log.info(
                    "GitHub addresses: web {}, REST {}, GraphQL {}",
                    withoutUserInfo(web),
                    withoutUserInfo(property.apply("thrillhousebot.github.api-url").orElse("")),
                    withoutUserInfo(
                        property.apply("thrillhousebot.github.graphql-url").orElse(""))));
  }

  static String withoutUserInfo(String url) {
    return url.replaceFirst("://[^/?#]*@", "://");
  }

  private void logDashboardStatus() {
    var hasClientId = config.dashboard().clientId().filter(s -> !s.isBlank()).isPresent();
    var hasClientSecret = config.dashboard().clientSecret().filter(s -> !s.isBlank()).isPresent();
    var status = dashboardOauthStatus(hasClientId, hasClientSecret);
    if (status.warn) {
      log.warn(status.message);
    } else {
      log.info(status.message);
    }
  }

  /** Dashboard OAuth login state derived from whether each credential is present and non-blank. */
  enum DashboardOauthStatus {
    ENABLED(
        false,
        "Dashboard OAuth login enabled (GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET are set)."),
    DISABLED(
        false,
        "Dashboard OAuth login disabled — set GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET to enable it."),
    PARTIAL(
        true,
        "Dashboard OAuth login disabled — only one of GITHUB_CLIENT_ID / GITHUB_CLIENT_SECRET is set;"
            + " set both (or neither) to fix this.");

    private final boolean warn;
    private final String message;

    DashboardOauthStatus(boolean warn, String message) {
      this.warn = warn;
      this.message = message;
    }
  }

  /** Pure classification of the OAuth pair, kept separate so every branch is unit-testable. */
  static DashboardOauthStatus dashboardOauthStatus(boolean hasClientId, boolean hasClientSecret) {
    if (hasClientId && hasClientSecret) {
      return DashboardOauthStatus.ENABLED;
    }
    if (!hasClientId && !hasClientSecret) {
      return DashboardOauthStatus.DISABLED;
    }
    return DashboardOauthStatus.PARTIAL;
  }

  /**
   * The GitHub token each dashboard login holds and the session id inside a WebSocket ticket are
   * stored AES-encrypted (#23), so the sessions table is useless without its key: while dashboard
   * OAuth login is enabled, a missing, non-base64 or wrong-length key refuses to start, because
   * every login would silently fail at its first request. With OAuth off or half-configured, the
   * key is not required.
   */
  private void validateDashboardSessionKey(List<String> problems) {
    var hasClientId = config.dashboard().clientId().filter(s -> !s.isBlank()).isPresent();
    var hasClientSecret = config.dashboard().clientSecret().filter(s -> !s.isBlank()).isPresent();
    if (dashboardOauthStatus(hasClientId, hasClientSecret) != DashboardOauthStatus.ENABLED) {
      return;
    }
    dashboardSessionKeyProblem(config.dashboard().sessionKey().orElse(null))
        .ifPresent(problems::add);
  }

  /**
   * Pure check of the dashboard session key, kept separate so every branch is unit-testable. The
   * value itself is never named in a problem: it is a key.
   */
  static Optional<String> dashboardSessionKeyProblem(String value) {
    if (value == null || value.isBlank()) {
      return Optional.of(
          "DASHBOARD_SESSION_KEY is required while dashboard OAuth login is enabled (both"
              + " GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET are set): it encrypts the GitHub token"
              + " each login holds, as base64 of exactly 32 bytes"
              + " (thrillhousebot.dashboard.session-key); generate one with `openssl rand -base64"
              + " 32`.");
    }
    byte[] decoded;
    try {
      decoded = Base64.getDecoder().decode(value.trim());
    } catch (IllegalArgumentException _) {
      return Optional.of(
          "DASHBOARD_SESSION_KEY must be base64 of exactly 32 bytes"
              + " (thrillhousebot.dashboard.session-key); generate one with `openssl rand -base64"
              + " 32`. The value is not shown.");
    }
    if (decoded.length != SessionCipher.KEY_LENGTH) {
      return Optional.of(
          "DASHBOARD_SESSION_KEY must be base64 of exactly 32 bytes, but it decodes to "
              + decoded.length
              + " (thrillhousebot.dashboard.session-key). The value is not shown.");
    }
    return Optional.empty();
  }
}
