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

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.RsaPrivateKeyParser;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.GitHubPullRequestClient;
import dev.thiagogonzaga.thrillhousebot.review.ai.FindingVerificationService;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The deterministic security scan (#60): reads the lines a pull request adds for leaked credentials
 * ({@link SecretScanner}) and risky infrastructure-as-code settings ({@link IacScanner}), and
 * merges what it finds into the review's finding set. No model call is made.
 *
 * <p><b>Why the findings skip the verifier.</b> They are merged after the second-pass verification
 * and after {@link SeverityCalibrator}, so neither sees them. The verifier judges a finding against
 * the diff, which is exactly what the pattern already read; a model that can see no more than the
 * pattern did demoting or dropping a leaked credential would reintroduce the unreliability a
 * deterministic pass exists to remove. It also keeps them out of the verifier's fail-open marking
 * (#885): only the candidates handed to {@code FindingVerificationService.verify} can be marked
 * unverified or counted in {@link VerificationCoverage}, so a scan finding never posts as
 * "unverified" and never inflates the round's unverified count. Each carries its own grade ({@link
 * SecurityRule}) and says in its text that it came from a pattern match.
 *
 * <p><b>Never echo the secret.</b> A secret finding's title and description show only the value's
 * first characters and its length ({@link SecretScanner#redact}); it carries no {@code
 * suggestion_old}, because the content anchor is persisted with the session and shown on the
 * dashboard; and every other finding and status note in the response has the matched values
 * scrubbed out, so a model finding that quoted the line cannot post it either. With the secret half
 * on, the scrub also redacts a secret-looking quoted literal that a line of that text assigns to a
 * credential-named key, whether or not the scan matched it, so an assignment in a form the scan
 * does not know cannot become an echo (#916). Nothing here logs a value. The summary call that
 * follows is code-blind and only reads the findings, so its text is built from the scrubbed set.
 *
 * <p><b>Across rounds.</b> A detection whose finding the effective previous round already raised
 * (same file, title and anchor) is not raised again, so a push that leaves the secret in place does
 * not post a second comment. That prior finding's status is set from the scan rather than from the
 * model: {@code unresolved} while the pattern is still on an added line (a maintainer's {@code
 * justified} is kept), {@code resolved} once a file the scan read no longer carries it — removed,
 * or exempted with the allow marker. Without an anchor, a secret finding from an older round that
 * the backstop still holds is judged present while its file is in the diff; that is the holding
 * direction, cleared by a reply or {@code @thrillhousebot resolved} like any finding with no
 * anchor.
 *
 * <p><b>A standing decline.</b> A detection that repeats a scan finding a later round recorded
 * {@code justified} — a maintainer's decline the bot accepted ({@link
 * FollowUpAnalyzer#justifiedPriorFindings}) — is not raised again while the rule still matches the
 * same content (#982): same file, title and anchor, and for a secret the same {@linkplain
 * #contentFingerprint fingerprint} of the flagged line, so a new value on that line is raised
 * whatever prefix and length it shares with the old one (a decline recorded before secret findings
 * carried the fingerprint covers its line only until the head moves, and one recorded under the
 * unkeyed fingerprint of 0.7.0 lapses once: {@link #sameContent}). Without this the scan, which is
 * not model output and reads no learning, raised a declined finding again on the next round and
 * blocked the pull request on every push. A decline matches one detection, the nearest by line, so
 * a second identical line added later is raised. A finding the effective previous round raised
 * again before the decline was remembered is reported {@code justified} under the same rule, so its
 * thread closes with the decline it repeats.
 *
 * <p><b>Files whose content is withheld.</b> A file on the withheld list ({@link WithheldFiles}) is
 * read here as GitHub gave it, and nowhere else: the model is sent none of it (#1959). Whatever the
 * two switches say, it is held to the rules of {@link SecurityRule.Category#WITHHELD_FILE}: a key
 * file the pull request adds, and an added line that writes out a credential. Such a file gets one
 * finding at most, and none beside a finding of the secret rules on it. The finding shows no value
 * and no redacted form, and is raised, tracked across rounds, declined and closed as any other scan
 * finding is.
 *
 * <p><b>Duplicates.</b> A model finding within {@link FindingDeduplicator#LINE_TOLERANCE} lines of
 * a detection in the same file is dropped when it is the same defect by {@link
 * FindingDeduplicator#sameDefect} or its title uses at least two of the rule's own words ({@link
 * SecurityRule#topic}), so the reviewer does not post the same secret twice; the scan's finding is
 * the one kept, because it is the redacted one. On the very line a secret was matched, one rule
 * word in the model's title is enough (#932): a model's own "API token committed in source" finding
 * is the same leak in other words, and keeping it posted a second thread at a second severity. A
 * generic secret assigned to a distinctive name ({@code apiToken}, {@code SCHEDULER_API_TOKEN}) is
 * matched by that name at any distance (#1072): a model secret finding in the same file that names
 * it, typically on the line that uses the hard-coded fallback, collapses into the scan's, and so
 * does a finding in a documentation or configuration file that names it with a credential word.
 * Near an IaC detection, one of the rule's {@linkplain SecurityRule#defectWords defect words} is
 * enough (#921, #952): "Container reverts to root just before the entrypoint", anchored on the
 * {@code ENTRYPOINT} line below a final-stage {@code USER root}, is the scan's finding in other
 * words.
 */
@ApplicationScoped
public class SecurityScan {

  /** Exempts a line (or the line below it) from the secret rules. */
  static final String ALLOW_SECRET_MARKER = "thrillhousebot:allow-secret";

  /** Exempts a line (or the line below it) from the IaC rules. */
  static final String ALLOW_IAC_MARKER = "thrillhousebot:allow-iac";

  /** The blob Git gives a file with no content, under any name. */
  static final String EMPTY_BLOB = "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391";

  /**
   * Rule words a model title needs, besides the deduplicator's own title match, to count as the
   * same defect. One is not enough: the topic sets are ordinary words ("network", "token", "open"),
   * so a single shared word would drop an unrelated finding that happens to sit nearby. A same
   * defect worded with only one of them survives as a duplicate, but its text is scrubbed like any
   * other, so it cannot repeat a secret.
   */
  static final int MIN_TOPIC_WORDS = 2;

  /**
   * Title words that name an infrastructure defect no IaC rule raises, but that shares a rule's
   * defect word: a root filesystem left writable, a root-owned path the image's user cannot write,
   * a public subnet. A model title using one is its own finding, not a restatement of the scan's
   * (#921). Hyphenated words are read joined ({@code read-only} as {@code readonly}).
   */
  static final Set<String> OTHER_IAC_DEFECT_WORDS =
      Set.of(
          "filesystem",
          "readonly",
          "writable",
          "unwritable",
          "owned",
          "ownership",
          "chown",
          "subnet",
          "subnets");

  /**
   * Rule words a quoted declaration brings into a finding's text whatever the finding is about
   * ({@code private const string CatalogApiToken}), so they are no secret claim in a description.
   */
  private static final Set<String> DECLARATION_WORDS = Set.of("private");

  private static final Pattern SNAKE_CASE = Pattern.compile("[A-Za-z0-9]_[A-Za-z]");

  private static final Pattern CAMEL_CASE = Pattern.compile("[a-z0-9][A-Z]");

  /** An environment key's shape: upper snake case, at least two words. */
  private static final Pattern ENV_KEY =
      Pattern.compile("(?<!\\w)([A-Z][A-Z0-9]*+(?:_[A-Z0-9]++)++)(?!\\w)");

  /** An environment key in quotes, as a use site reads it from the environment. */
  private static final Pattern QUOTED_ENV_KEY =
      Pattern.compile("[\"'`]([A-Z][A-Z0-9]*+(?:_[A-Z0-9]++)++)[\"'`]");

  /** What separates identifiers in a text: anything but a letter, digit or underscore. */
  private static final Pattern NON_IDENTIFIER = Pattern.compile("\\W+");

  /**
   * The highest bar the stand-in screen reads a written-out value with: the default of the scan's
   * entropy threshold. The screen runs whether or not the scan is on, so a threshold raised to
   * quiet the opt-in scan does not let it drop a finding whose lines write out a value (#1631).
   */
  static final double STAND_IN_ENTROPY_BAR = 3.5;

  /**
   * Title words that say a value is exposed, each with its inflections ({@link #saysExposed}), and
   * the adjective and noun forms that say the same of the value: "persistent", "persistently" and
   * "persistence", "exposure", "leakage" (#1806). A hyphenated word is read joined, as {@link
   * #words} reads it: "hard-coded" is "hardcoded". A value injected into an environment is exported
   * to it, so the verb "inject" is one; the noun "injection" names an attack, not an exposed value,
   * and is not.
   */
  static final Set<String> EXPOSURE_WORDS =
      Set.of(
          "bake",
          "bakes",
          "baked",
          "baking",
          "persist",
          "persists",
          "persisted",
          "persisting",
          "persistent",
          "persistently",
          "persistence",
          "export",
          "exports",
          "exported",
          "exporting",
          "expose",
          "exposes",
          "exposed",
          "exposing",
          "exposure",
          "exposures",
          "leak",
          "leaks",
          "leaked",
          "leaking",
          "leakage",
          "hardcode",
          "hardcodes",
          "hardcoded",
          "hardcoding",
          "commit",
          "commits",
          "committed",
          "committing",
          "embed",
          "embeds",
          "embedded",
          "embedding",
          "inject",
          "injects",
          "injected",
          "injecting");

  /** Longest credential key name a title repeats. */
  private static final int MAX_KEY_NAME = 40;

  /** Base64 runs a private key's body is made of, scrubbed out of other findings' text. */
  private static final Pattern PEM_MATERIAL = Pattern.compile("[A-Za-z0-9+/=]{40,}");

  static final String PEM_MATERIAL_REDACTION = "[redacted private key material]";

  static final String PROVENANCE =
      "_Raised by the deterministic security scan: a pattern match on the added lines, not model"
          + " output, so it is not put to the second-pass verifier._";

  /**
   * Whether a finding was raised by this scan: a rule's title shape ({@link
   * SecurityRule#fromTitle}) and the scan's own provenance line in its description. A model finding
   * whose title merely starts like a scan title carries no such line, so it is not taken for one.
   */
  static boolean raisedByScan(String title, String description) {
    return SecurityRule.fromTitle(title) != null
        && description != null
        && (description.contains(PROVENANCE) || description.contains(WITHHELD_FILE_PROVENANCE));
  }

  /**
   * {@link #PROVENANCE} for a finding one of the rules on withheld files raised (#1959). Those run
   * whatever the scan's switches say, so the line does not name the scan.
   */
  static final String WITHHELD_FILE_PROVENANCE =
      "_Raised by a fixed rule on a file whose content is withheld from the model by"
          + " configuration: a match on the file's name and added lines, not model output, so it"
          + " is not put to the second-pass verifier._";

  private static final String STILL_DETECTED_NOTE =
      "Still detected by the deterministic security scan on an added line.";

  static final String NO_LONGER_DETECTED_NOTE =
      "No longer detected by the deterministic security scan: the line was removed or changed, or"
          + " carries the allow marker.";

  static final String DECLINE_STANDS_NOTE =
      "A maintainer's decline of this scan finding on an earlier round stands: the rule still"
          + " matches the same content.";

  /**
   * Note on the {@code resolved} status of a finding carried from an earlier round that the
   * stand-in rule closes ({@link #reportsCarriedStandInSecret}, #1631).
   */
  static final String STAND_IN_NOTE =
      "The lines it reports on assign only an interpolation or a placeholder, not a written-out"
          + " secret.";

  /**
   * Hidden line a secret finding's description ends with: a fingerprint of the content it flagged,
   * which is what tells a later round whether a declined finding's line still carries the same
   * value. The title shows only the value's first characters and length, which a known format
   * shares across every value. The fingerprint follows the scheme it was made under ({@link
   * #FINGERPRINT_SCHEME}); a marker with no scheme is one 0.9.3 or an earlier version posted.
   * Whatever the marker holds is read here, so that one this version cannot compare ({@link
   * #MARKER_VALUE}) is told from a finding stored with no marker.
   */
  private static final Pattern CONTENT_MARKER =
      Pattern.compile("<!-- thrillhousebot:scan-content=([^>]*) -->");

  /**
   * What a marker this version can compare holds: a fingerprint, after this version's scheme or
   * after none. Any other scheme, and anything that is not a fingerprint, is a marker that covers
   * nothing ({@link #sameContent}).
   */
  private static final Pattern MARKER_VALUE = Pattern.compile("(v2:)?([0-9a-f]+)");

  /**
   * The marker where the scan writes it: alone, at the very end of a finding's description. A
   * marker of a scheme another version posted is kept as the comment it is too.
   */
  private static final Pattern TRAILING_CONTENT_MARKER =
      Pattern.compile("\\n\\n<!-- thrillhousebot:scan-content=(?:[a-z0-9]+:)?[0-9a-f]+ -->$");

  /**
   * A finding's description as it is posted: prose ({@link MarkdownSafe#prose}), with the hidden
   * content marker a scan finding ends with kept as the comment it is. Only that marker, in that
   * place, on a finding the scan raised ({@link #raisedByScan}): any other comment in the text, a
   * marker of another kind included, is escaped with the rest.
   */
  static String postedDescription(String title, String description) {
    if (raisedByScan(title, description)) {
      var marker = TRAILING_CONTENT_MARKER.matcher(description);
      if (marker.find()) {
        return MarkdownSafe.prose(description.substring(0, marker.start())) + marker.group();
      }
    }
    return MarkdownSafe.prose(description);
  }

  /**
   * {@code description} with {@code block} as a paragraph under it. The hidden content marker a
   * scan finding ends with stays the last line, which is where {@link #postedDescription} looks for
   * it: text placed after it would have it posted as visible text.
   */
  static String withBlockAppended(String description, String block) {
    var text = Objects.toString(description, "");
    var marker = TRAILING_CONTENT_MARKER.matcher(text);
    if (marker.find()) {
      return text.substring(0, marker.start()) + "\n\n" + block + marker.group();
    }
    return text + "\n\n" + block;
  }

  /** Hex digits of the content fingerprint kept: enough to tell two values apart, no more. */
  private static final int FINGERPRINT_HEX = 8;

  private static final String FINGERPRINT_ALGORITHM = "SHA-256";

  private static final String MAC_ALGORITHM = "HmacSHA256";

  /** Domain label the fingerprint key is derived under, so it is no other use's key. */
  private static final String FINGERPRINT_KEY_LABEL = "thrillhousebot:scan-content-key:v2";

  /**
   * What a posted marker puts before its fingerprint: the scheme the fingerprint was made under,
   * keyed from the App private key. A stored marker is compared only under the scheme it names, so
   * a value made under an earlier scheme never stands for one made under this.
   */
  private static final String FINGERPRINT_SCHEME = "v2";

  /** Domain label of the key markers were made under while it came from the webhook secret. */
  private static final String WEBHOOK_KEY_LABEL = "thrillhousebot:scan-content-key";

  private static final String STATUS_UNRESOLVED = "unresolved";
  private static final String STATUS_RESOLVED = "resolved";
  private static final String STATUS_JUSTIFIED = "justified";

  /**
   * Candidates the identity lookups and the duplicate check have weighed, for tests that pin how
   * the matching scales (#1031). Counted, never read, in production.
   */
  static final AtomicLong IDENTITY_COMPARISONS = new AtomicLong();

  private final boolean secretsEnabled;
  private final boolean iacEnabled;
  private final double entropyThreshold;
  private final ReviewDiffFormatter.IgnoreGlobs skippedFiles;

  /** What the posted content fingerprint is keyed from ({@link #fingerprintKey(byte[])}). */
  private final byte[] keyMaterial;

  /** What markers were keyed from before, compared and never posted ({@link #webhookKey}). */
  private final String webhookSecret;

  /** What {@link #scanOnce} has read, held weakly by the file list it was read from. */
  private final Map<List<GitHubPullRequestClient.FileDiff>, Result> scans =
      Collections.synchronizedMap(new WeakHashMap<>());

  @Inject
  public SecurityScan(ThrillhouseConfig config) {
    this(
        config.review().securityScan().secretsEnabled(),
        config.review().securityScan().iacEnabled(),
        config.review().securityScan().entropyThreshold(),
        config.review().securityScan().skippedFiles(),
        appKeyMaterial(config.github().privateKey()),
        config.github().webhookSecret());
  }

  /** A scan keyed with blank key material, for tests that do not care about the key. */
  SecurityScan(
      boolean secretsEnabled,
      boolean iacEnabled,
      double entropyThreshold,
      List<String> skippedFiles) {
    this(secretsEnabled, iacEnabled, entropyThreshold, skippedFiles, "");
  }

  /** A scan keyed from the text {@code keyMaterial} and a blank webhook secret, for tests. */
  SecurityScan(
      boolean secretsEnabled,
      boolean iacEnabled,
      double entropyThreshold,
      List<String> skippedFiles,
      String keyMaterial) {
    this(
        secretsEnabled,
        iacEnabled,
        entropyThreshold,
        skippedFiles,
        (keyMaterial == null ? "" : keyMaterial).getBytes(StandardCharsets.UTF_8),
        "");
  }

  /**
   * As the injected constructor.
   *
   * @param keyMaterial the secret the posted fingerprint is keyed from: the App private key in
   *     production ({@link #appKeyMaterial})
   * @param webhookSecret the secret markers were keyed from before, read only to keep matching a
   *     decline recorded under one of them
   */
  SecurityScan(
      boolean secretsEnabled,
      boolean iacEnabled,
      double entropyThreshold,
      List<String> skippedFiles,
      byte[] keyMaterial,
      String webhookSecret) {
    this.secretsEnabled = secretsEnabled;
    this.iacEnabled = iacEnabled;
    this.entropyThreshold = entropyThreshold;
    this.skippedFiles = ReviewDiffFormatter.IgnoreGlobs.compile(skippedFiles);
    this.keyMaterial = keyMaterial.clone();
    this.webhookSecret = webhookSecret;
  }

  /** A scan with both halves off, for callers that construct the pipeline without configuration. */
  public static SecurityScan disabled() {
    return new SecurityScan(false, false, Double.MAX_VALUE, List.of());
  }

  boolean enabled() {
    return secretsEnabled || iacEnabled;
  }

  boolean secretsEnabled() {
    return secretsEnabled;
  }

  boolean iacEnabled() {
    return iacEnabled;
  }

  /**
   * One scan finding and the rule that raised it.
   *
   * @param earlierFingerprint for a secret finding, what a marker posted by 0.7.1 to 0.9.3 would
   *     carry for the same content: the fingerprint keyed from the webhook secret ({@link
   *     #webhookKey}). Kept in memory only to match a decline recorded under such a marker; {@code
   *     null} for an IaC finding
   * @param identifier for a generic secret, the name its literal is assigned to when that name is
   *     distinctive enough to stand for the secret in a model's text ({@link #identifierOf}), so a
   *     model finding about it away from its line collapses into this one (#1072); otherwise {@code
   *     null}
   * @param earlierTitle the title the finding had while the redacted form in it counted UTF-16
   *     units ({@link SecretScanner#redactInUnits}), which a finding posted then still carries; the
   *     same as the finding's title for any value without a character of two units
   * @param aliases with an identifier, it and the environment key the patch ties to the secret
   *     ({@link #withAliases}), named on its use-site line or in the comment above it; empty
   *     without one
   */
  record Detection(
      SecurityRule rule,
      ReviewResponse.Finding finding,
      String earlierFingerprint,
      String identifier,
      Set<String> aliases,
      String earlierTitle) {
    Detection {
      aliases = Set.copyOf(aliases);
    }

    Detection(SecurityRule rule, ReviewResponse.Finding finding) {
      this(rule, finding, null, null, Set.of(), finding.title());
    }
  }

  /** A matched value and the only form of it any surface may show. */
  record Redaction(String literal, String replacement) {}

  /**
   * What one pass over the diff produced.
   *
   * @param detections the scan's findings, in file then line order
   * @param redactions the matched secret values to scrub out of every other text, longest first
   * @param scannedFiles the files the scan read, so a finding it no longer sees there can be closed
   * @param waivers the lines an allow marker kept out of the findings, each once however many rules
   *     matched it
   */
  record Result(
      List<Detection> detections,
      List<Redaction> redactions,
      List<String> scannedFiles,
      List<Waiver> waivers) {
    Result {
      detections = List.copyOf(detections);
      redactions = List.copyOf(redactions);
      scannedFiles = List.copyOf(scannedFiles);
      waivers = waivers.stream().distinct().toList();
    }

    /** A pass in which no allow marker kept a match out. */
    Result(List<Detection> detections, List<Redaction> redactions, List<String> scannedFiles) {
      this(detections, redactions, scannedFiles, List.of());
    }
  }

  /**
   * A line a rule matched and an allow marker kept out of the findings. It holds where the match
   * was and which marker covered it, never the line's text: for a secret, that text is the secret.
   */
  record Waiver(String file, int line, String marker) {}

  /** Waived lines the scope note names before rolling the rest up as a count. */
  static final int WAIVERS_NAMED_CAP = 30;

  /**
   * The summary's scope note for the lines an allow marker exempted (empty when there are none).
   * The marker is a comment anyone who can push to the pull request can write, so a match it
   * silences is listed where a maintainer reads the review, in place of leaving no trace. The
   * line's content is never shown.
   */
  String formatWaivers(List<GitHubPullRequestClient.FileDiff> files) {
    if (files == null || files.isEmpty()) {
      return "";
    }
    // With the scan off only a rule on a withheld file can have waived a line (#1959).
    var waivers = scanOnce(files).waivers();
    if (waivers.isEmpty()) {
      return "";
    }
    var named = waivers.subList(0, Math.min(WAIVERS_NAMED_CAP, waivers.size()));
    var sb = new StringBuilder();
    sb.append(waivers.size())
        .append(waivers.size() == 1 ? " line" : " lines")
        .append(" the security scan matched ")
        .append(waivers.size() == 1 ? "was" : "were")
        .append(" not reported because of an allow marker; check that each is a deliberate")
        .append(" exemption (");
    for (int i = 0; i < named.size(); i++) {
      var waiver = named.get(i);
      sb.append(i == 0 ? "" : ", ")
          .append(ClosedFindingNames.locator(waiver.file(), waiver.line()))
          .append(" by `")
          .append(waiver.marker())
          .append('`');
    }
    int more = waivers.size() - named.size();
    if (more > 0) {
      sb.append(", and ").append(more).append(" more");
    }
    return sb.append(")\n").toString();
  }

  /**
   * Merges the scan's findings into a refined review response: drops model findings that report the
   * same defect, scrubs every matched secret out of what remains, sets the status of prior scan
   * findings from the scan, and appends the findings neither the effective previous round nor an
   * earlier round still open on its own thread (located by {@code botIdentity}'s comments) already
   * raised. With both halves off it only scrubs: what the bot writes never repeats a credential,
   * whether or not it looks for one to report (#1958).
   */
  public ReviewResponse merge(
      ReviewResponse response, ReviewContextLoader.ReviewContext ctx, BotIdentity botIdentity) {
    // The rules on withheld files are always on (#1959), so a pull request that changes such a
    // file is merged in full: its finding is raised, tracked and closed as a scan finding is.
    if (!enabled() && ctx.withheld().originals().isEmpty()) {
      return scrub(response, scanOnce(ctx.scanFiles()));
    }
    return merge(
        response,
        scanOnce(ctx.scanFiles()),
        ctx.previousFindingsList(),
        FollowUpAnalyzer.settledPreviousIds(ctx.priorAiResponses()),
        FollowUpAnalyzer.openEarlierRoundFindings(
            ctx,
            response.previousFindingsStatus(),
            VerdictBuilder.renameTargets(ctx.files()),
            botIdentity,
            (finding, round) -> reportsCarriedStandInSecret(finding, round, ctx.lineResolver())),
        new Declines(
            FollowUpAnalyzer.justifiedPriorFindings(ctx.priorAiResponses()),
            FollowUpAnalyzer.justifiedByLatestRound(ctx.priorAiResponses()),
            ctx.previousRoundHeadUnchanged()));
  }

  ReviewResponse merge(
      ReviewResponse response,
      Result result,
      List<ReviewResponse.Finding> previous,
      Set<Integer> settledIds) {
    return merge(response, result, previous, settledIds, List.of());
  }

  /**
   * As {@link #merge(ReviewResponse, ReviewContextLoader.ReviewContext, BotIdentity)}, with {@code
   * earlierOpen} the findings rounds older than the effective previous one left open on their own
   * threads ({@link FollowUpAnalyzer#openEarlierRoundFindings}). A detection that repeats one of
   * them is not raised again (#939): it was posted in that round, its thread is still open, and the
   * verdict backstop holds it while its code is present. It has no id in the effective previous
   * round, so it is neither tracked nor closed here.
   */
  ReviewResponse merge(
      ReviewResponse response,
      Result result,
      List<ReviewResponse.Finding> previous,
      Set<Integer> settledIds,
      List<ReviewResponse.Finding> earlierOpen) {
    return merge(response, result, previous, settledIds, earlierOpen, Declines.NONE);
  }

  /**
   * The findings later rounds recorded justified ({@link FollowUpAnalyzer#justifiedPriorFindings}),
   * those the newest round recorded ({@link FollowUpAnalyzer#justifiedByLatestRound}), and whether
   * this review's head is the one that round reviewed — the only case in which a decline recorded
   * before secret findings carried a fingerprint may still cover one.
   */
  record Declines(
      List<ReviewResponse.Finding> justified,
      List<ReviewResponse.Finding> latestRound,
      boolean headUnchanged) {
    static final Declines NONE = new Declines(List.of(), List.of(), false);

    Declines {
      justified = List.copyOf(justified);
      latestRound = List.copyOf(latestRound);
    }

    /** Declines all recorded by the newest round, as when there is only one round to report on. */
    Declines(List<ReviewResponse.Finding> justified, boolean headUnchanged) {
      this(justified, justified, headUnchanged);
    }
  }

  /**
   * As {@link #merge(ReviewResponse, Result, List, Set, List)}, with the maintainer declines later
   * rounds recorded. A detection that repeats a declined scan finding on the same content is not
   * raised again (#982), and a previous-round finding it is tracked as is reported justified.
   */
  ReviewResponse merge(
      ReviewResponse response,
      Result result,
      List<ReviewResponse.Finding> previous,
      Set<Integer> settledIds,
      List<ReviewResponse.Finding> earlierOpen,
      Declines declined) {
    var scanPriors = openScanPriors(previous, settledIds);
    var declines =
        scanFindings(declined.justified(), declined.latestRound(), declined.headUnchanged());
    var scrubber = scrubberFor(result);
    var tracked = new LinkedHashMap<Integer, Detection>();
    var standing = new HashSet<Integer>();
    var raised = new ArrayList<ReviewResponse.Finding>();
    int earlier = 0;
    int settled = 0;
    var claimed = claimDeclines(result.detections(), declines);
    var priorsByIdentity =
        PathIndex.of(
            scanPriors.entrySet(),
            entry -> entry.getValue().file(),
            entry -> identityKey(entry.getValue()));
    var earlierByIdentity = byIdentity(earlierOpen);
    for (var detection : result.detections()) {
      int priorId = priorIdOf(detection, priorsByIdentity, tracked.keySet());
      boolean repeatsDecline = claimed.contains(detection.finding());
      if (priorId > 0) {
        tracked.put(priorId, detection);
        if (repeatsDecline) {
          standing.add(priorId);
        }
      } else if (repeatsDecline) {
        settled++;
      } else if (repeatsEarlierRound(detection, earlierByIdentity)) {
        earlier++;
      } else {
        raised.add(detection.finding());
      }
    }
    var cleared = clearedPriorIds(scanPriors, tracked.keySet(), result.scannedFiles());

    var kept = new ArrayList<ReviewResponse.Finding>();
    int duplicates = 0;
    var detectionsByLine =
        PathIndex.of(
            result.detections(),
            d -> d.finding().file(),
            d -> Integer.toString(d.finding().line()));
    var detectionsByIdentifier =
        PathIndex.of(
            result.detections().stream().filter(d -> d.identifier() != null).toList(),
            d -> d.finding().file(),
            Detection::identifier);
    var byAlias = byAlias(result.detections());
    var onWithheldFiles =
        PathIndex.of(
            result.detections().stream()
                .filter(d -> d.rule().category() == SecurityRule.Category.WITHHELD_FILE)
                .toList(),
            d -> d.finding().file(),
            d -> "");
    for (var finding : response.findings()) {
      if (duplicatesDetection(finding, detectionsByLine, detectionsByIdentifier, byAlias)
          || reportsWithheldFile(finding, onWithheldFiles)) {
        duplicates++;
      } else {
        kept.add(scrub(finding, scrubber));
      }
    }
    kept.addAll(raised);
    var statuses =
        statuses(
            response.previousFindingsStatus(),
            new ScanVerdicts(tracked.keySet(), standing, cleared),
            scrubber);
    // A duplicate needs a detection, so these two cover every merge that changed anything.
    if (!result.detections().isEmpty() || !cleared.isEmpty()) {
      Log.infof(
          "Security scan: raised %d finding(s), kept %d from the previous round open, left %d"
              + " open from an earlier round, left %d declined by a maintainer, closed %d no longer"
              + " detected, dropped %d model duplicate(s)",
          raised.size(),
          tracked.size() - standing.size(),
          earlier,
          settled + standing.size(),
          cleared.size(),
          duplicates);
    }
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(statuses)
        .summary(scrub(FindingVerificationService.recount(response.summary(), kept), scrubber))
        .build();
  }

  /**
   * Whether a model finding reports a credential in a file one of the rules on withheld files
   * already raised a finding on (#1959). The model was given that file's name and nothing of its
   * content, so it has no line to be near: a title with one of the rule's words is the same report,
   * wherever in the file it is put.
   */
  private static boolean reportsWithheldFile(
      ReviewResponse.Finding finding, PathIndex<Detection> onWithheldFiles) {
    if (finding.file() == null) {
      return false;
    }
    var titleWords = words(finding.title());
    return onWithheldFiles.candidates(finding.file(), "").stream()
        .anyMatch(detection -> topicWords(titleWords, detection.rule()) >= 1);
  }

  /** The identified detections by each of their {@linkplain Detection#aliases aliases}. */
  private static Map<String, List<Detection>> byAlias(List<Detection> detections) {
    var byAlias = new HashMap<String, List<Detection>>();
    for (var detection : detections) {
      for (var alias : detection.aliases()) {
        byAlias.computeIfAbsent(alias, a -> new ArrayList<>()).add(detection);
      }
    }
    return byAlias;
  }

  /**
   * Drops each model finding of {@code response} that {@linkplain #reportsStandInSecret reports a
   * secret on lines that assign only stand-ins}. Runs whether or not the scan is on: the scan is
   * opt-in because it adds findings, and this only removes a model claim the lines themselves
   * contradict.
   */
  public ReviewResponse withoutStandInSecrets(
      ReviewResponse response, DiffLineResolver lineResolver) {
    var kept =
        response.findings().stream()
            .filter(finding -> !reportsStandInSecret(finding, lineResolver))
            .toList();
    if (kept.size() == response.findings().size()) {
      return response;
    }
    Log.infof(
        "Security scan: dropped %d model secret finding(s) on a line that assigns only an"
            + " interpolation or a placeholder",
        response.findings().size() - kept.size());
    return ReviewResponse.builder()
        .findings(kept)
        .previousFindingsStatus(response.previousFindingsStatus())
        .summary(FindingVerificationService.recount(response.summary(), kept))
        .build();
  }

  /**
   * Whether {@code finding} reports a hardcoded secret on lines whose credential-named keys are all
   * assigned an interpolation or a placeholder (#926), such as {@code ENV API_TOKEN=${API_TOKEN}}
   * or {@code FLEET_API_TOKEN=changeme}. The lines are those the finding stands on in the new side
   * of the diff ({@link StandInLines}): its own line, the lines its quote holds, the whole
   * Dockerfile instructions they belong to and the instructions of the stage that name a build
   * argument it declares with no value, and the entries of a YAML {@code env:} block or the value
   * of a {@code run:} key it sits on. A finding whose line is not in the diff is not one, and
   * neither is one whose reading runs into lines neither the diff nor the head file shows, one
   * among whose lines a value is written out or a command uses a key they assign or a variable they
   * copy ({@code RUN ./publish.sh --token "$API_TOKEN"}), or one whose copied variable a line of
   * the file assigns a written-out value.
   *
   * <p>The finding reports a secret when its title uses one of {@link
   * SecurityRule#GENERIC_SECRET}'s topic words, or when its description uses two of them and its
   * title names a key its own line assigns ("BOOKING_API_TOKEN is baked into the image via
   * ARG/ENV", #952). A title that names a key only another line read assigns, or a variable a
   * credential-named stand-in copies, reports a secret only when it also {@linkplain #saysExposed
   * says the value is exposed} ("API_TOKEN is baked into the image" on {@code ENV
   * VET_BOARD_API_TOKEN=${API_TOKEN}}, #1631), and so does a title with a topic word when the
   * finding's own line assigns no credential-named key, so the drop rests on other lines: on a bare
   * {@code ARG API_TOKEN} or an {@code env:} key, "API token build argument is declared in the
   * final stage only" reports no secret.
   *
   * <p>Package-private, and with no log of its own, so a carried finding can be held to the same
   * rule.
   */
  boolean reportsStandInSecret(ReviewResponse.Finding finding, DiffLineResolver lineResolver) {
    // #1959: the lines of a withheld file are not there to be read, so nothing is shown about it.
    return !lineResolver.isTextWithheld(finding.file())
        && mayReportASecret(finding)
        && reportsStandInSecret(finding, StandInLines.of(finding, lineResolver));
  }

  /**
   * Whether {@code finding}'s own words can report a secret: a topic word of {@link
   * SecurityRule#GENERIC_SECRET} in its title, or two in its description. Asked before any line is
   * read, so a finding about something else costs no reading.
   */
  private static boolean mayReportASecret(ReviewResponse.Finding finding) {
    return titled(finding)
        || topicWords(words(finding.description()), SecurityRule.GENERIC_SECRET) >= 2;
  }

  private static boolean titled(ReviewResponse.Finding finding) {
    return topicWords(words(finding.title()), SecurityRule.GENERIC_SECRET) > 0;
  }

  /**
   * {@link #reportsStandInSecret(ReviewResponse.Finding, DiffLineResolver)} over {@code lines}, the
   * lines the finding stands on, read once by the caller.
   */
  private boolean reportsStandInSecret(ReviewResponse.Finding finding, StandInLines lines) {
    boolean exposed = saysExposed(finding.title());
    boolean claims =
        (titled(finding) && (lines.ownLineAssigns() || exposed))
            || lines.namedByOwnLine(finding.title())
            || (lines.namedBy(finding.title()) && exposed);
    return claims && lines.assignOnlyStandIns(Math.min(entropyThreshold, STAND_IN_ENTROPY_BAR));
  }

  /**
   * Whether {@code title} says a value is exposed, by one of {@link #EXPOSURE_WORDS}: what makes a
   * title naming a variable the lines copy, or a key a line other than the finding's own assigns, a
   * secret claim (#1631), and a title with a topic word one when the finding's own line assigns no
   * credential-named key. Without one, such a title can report anything about the variable, as
   * "GITHUB_TOKEN is granted write access the job never needs" does.
   */
  static boolean saysExposed(String title) {
    return words(title).stream().anyMatch(EXPOSURE_WORDS::contains);
  }

  /**
   * Whether {@code finding}, carried open from the prior round at {@code round} (newest first, the
   * order {@link DiffLineResolver#fileChangeSince} reads), reports a secret on lines that assign
   * only stand-ins ({@link #reportsStandInSecret}), held to three more rails than a new finding
   * (#1631), since a wrong close of an open thread is worse than a missed one:
   *
   * <ul>
   *   <li>no line it reads, its own included, gives a credential-named key a value from a source
   *       the screen does not follow, a command or an expression such as {@code ${{ inputs.X }}}
   *       ({@link StandInLines#readsUnfollowedSource});
   *   <li>its line is read only where it was raised ({@link StandInLines#citedAsRaised}): not at
   *       all when it was raised on the lines the pull request removes, else when its file is
   *       unchanged since that round, or its quote stands exactly once in the file, read whole, on
   *       a run of lines holding it;
   *   <li>in any file, every variable the lines read copy is declared above the line that copies
   *       it, with every line from the first to the copy read as the copy check reads the file,
   *       and, in any file but a Dockerfile, where a value written below the copy can still be the
   *       one used, the whole file read once the lines copy any variable, a secret's name included
   *       ({@link StandInLines#copiedVariablesDeclaredInView}). A value read from a secret or a
   *       configuration variable ({@code ${{ secrets.X }}}, {@code ${{ vars.X }}}), which no file
   *       declares, needs no declaration, and one read from {@code ${{ env.X }}} copies {@code X}.
   * </ul>
   *
   * <p>A new finding is not held to the second: its line is the one the review read, and a stand-in
   * copied from a variable the diff does not declare is still no written-out secret there (#926).
   * The rule is read first, so a finding that reports no secret costs no more than it does there.
   */
  boolean reportsCarriedStandInSecret(
      ReviewResponse.Finding finding, int round, DiffLineResolver lineResolver) {
    if (lineResolver.isTextWithheld(finding.file()) || !mayReportASecret(finding)) {
      return false;
    }
    var lines = StandInLines.of(finding, lineResolver);
    return reportsStandInSecret(finding, lines)
        && !lines.readsUnfollowedSource()
        && lines.citedAsRaised(finding, round, lineResolver)
        && lines.copiedVariablesDeclaredInView();
  }

  /**
   * The scrubber for {@code result}'s redactions, also masking every value in a known token format
   * and, while the secret rules are on, assigned literals past the entropy bar. Without the rules
   * that last pass stays off: it also reads code the model wrote itself, and would cost ordinary
   * suggestions their commit button.
   */
  private Scrubber scrubberFor(Result result) {
    return Scrubber.of(result.redactions(), secretsEnabled ? scrubThreshold() : Double.NaN);
  }

  /**
   * The entropy bar of the scrub: the scan's own, never above its default. Raising the setting asks
   * for fewer findings, not for more of a credential in a comment.
   */
  private double scrubThreshold() {
    return Math.min(entropyThreshold, STAND_IN_ENTROPY_BAR);
  }

  /** {@code response} with every credential of the diff scrubbed, and nothing else changed. */
  private ReviewResponse scrub(ReviewResponse response, Result result) {
    var scrubber = scrubberFor(result);
    var findings = response.findings().stream().map(finding -> scrub(finding, scrubber)).toList();
    var statuses =
        statuses(
            response.previousFindingsStatus(),
            new ScanVerdicts(Set.of(), Set.of(), Set.of()),
            scrubber);
    var scrubbed =
        ReviewResponse.builder()
            .findings(findings)
            .previousFindingsStatus(statuses)
            .summary(scrub(response.summary(), scrubber))
            .build();
    return scrubbed.equals(response) ? response : scrubbed;
  }

  /** The evidence a call gave for its criterion verdicts, scrubbed as {@link #merge} scrubs. */
  List<ReviewResponse.CriterionVerdict> scrubbed(
      List<ReviewResponse.CriterionVerdict> verdicts,
      List<GitHubPullRequestClient.FileDiff> files) {
    if (verdicts.isEmpty()) {
      return verdicts;
    }
    var scrubber = scrubberFor(scanOnce(files));
    return verdicts.stream()
        .map(
            verdict ->
                new ReviewResponse.CriterionVerdict(
                    verdict.criterion(),
                    verdict.status(),
                    scrubber.scrub(verdict.note()),
                    verdict.issueKey(),
                    verdict.verdictHead()))
        .toList();
  }

  /**
   * {@code response} with its summary scrubbed as {@link #merge} scrubs the findings, for the
   * summary the summary call writes after them; the same instance when that changes nothing. The
   * call is not given the diff, but it is given the pull request's text and an earlier round's.
   */
  ReviewResponse withScrubbedSummary(
      ReviewResponse response, List<GitHubPullRequestClient.FileDiff> files) {
    var scrubbed = scrub(response.summary(), scrubberFor(scanOnce(files)));
    return Objects.equals(scrubbed, response.summary()) ? response : response.withSummary(scrubbed);
  }

  /**
   * {@link #scan} of {@code files}, read once per review: the merge and the summary's scope note
   * both need it, and both are handed the same list. The result is kept for as long as that list
   * is, and a list with the same files gives the same result.
   */
  Result scanOnce(List<GitHubPullRequestClient.FileDiff> files) {
    var known = scans.get(files);
    if (known != null) {
      return known;
    }
    // Read outside the map's lock, so one review's scan never waits on another's.
    var result = scan(files);
    scans.put(files, result);
    return result;
  }

  /**
   * Reads every file the review covers, minus the skipped globs and files with no patch text. A
   * file whose content is withheld from the model is also held to the rules of {@link
   * SecurityRule.Category#WITHHELD_FILE}, whatever the scan's switches say and with or without
   * patch text (#1959).
   */
  Result scan(List<GitHubPullRequestClient.FileDiff> files) {
    var detections = new ArrayList<Detection>();
    var redactions = new ArrayList<Redaction>();
    var scanned = new ArrayList<String>();
    var waivers = new ArrayList<Waiver>();
    for (var file : files) {
      boolean hasPatch = file.patch() != null && !file.patch().isBlank();
      if (!hasPatch && !file.withheld()) {
        continue;
      }
      var parsed = PatchIndex.parse(file.patch());
      CredentialRedactions.collect(file.filename(), parsed, scrubThreshold(), redactions);
      if (!skippedFiles.matches(file.filename()) && (enabled() || file.withheld())) {
        scanned.add(file.filename());
        scanFile(file, parsed, detections, redactions, waivers);
      }
    }
    redactions.sort(Comparator.comparingInt((Redaction r) -> r.literal().length()).reversed());
    return new Result(detections, redactions.stream().distinct().toList(), scanned, waivers);
  }

  private void scanFile(
      GitHubPullRequestClient.FileDiff file,
      PatchIndex parsed,
      List<Detection> detections,
      List<Redaction> redactions,
      List<Waiver> waivers) {
    int first = detections.size();
    var patch = PatchLines.of(parsed);
    if (secretsEnabled) {
      scanSecrets(file, patch, detections, redactions, waivers);
    }
    if (iacEnabled) {
      scanIac(file, patch, detections, waivers);
    }
    if (file.withheld()) {
      var reported = List.copyOf(detections.subList(first, detections.size()));
      var added = CredentialRedactions.added(file.filename(), parsed, scrubThreshold());
      scanWithheldFile(file, parsed, reported, added).ifPresent(detections::add);
      added
          .waivedLines()
          .forEach(line -> waivers.add(new Waiver(file.filename(), line, ALLOW_SECRET_MARKER)));
    }
  }

  /**
   * The rules on a file whose content is withheld (#1959), at most one finding for the file beside
   * those {@code reported} by the secret rules on it: a key file the pull request adds, by its
   * name, unless the private key rule reported the key; or the first added line that writes out a
   * credential, read as the scrub reads it ({@code added}, from {@link
   * CredentialRedactions#added}), that no secret rule reported. The rules are quiet only about what
   * a secret rule says: a credential on a line none of them covers is raised, and its finding stays
   * open while such a line is there. A removed file raises nothing.
   */
  private Optional<Detection> scanWithheldFile(
      GitHubPullRequestClient.FileDiff file,
      PatchIndex parsed,
      List<Detection> reported,
      CredentialRedactions.Added added) {
    if ("removed".equals(file.status())) {
      return Optional.empty();
    }
    boolean keyReported =
        reported.stream().anyMatch(detection -> detection.rule() == SecurityRule.PRIVATE_KEY);
    if (addsKeyFile(file)) {
      if (keyReported) {
        return Optional.empty();
      }
      int line =
          parsed.lines().stream()
              .filter(PatchIndex.Line::added)
              .mapToInt(PatchIndex.Line::rightLine)
              .findFirst()
              .orElse(1);
      // The blob names the key: another key under the same name is another finding.
      return Optional.of(
          withheldFileDetection(
              SecurityRule.KEY_FILE_ADDED, file, line, Objects.toString(file.sha(), "")));
    }
    var reportedLines =
        reported.stream()
            .filter(detection -> detection.rule().category() == SecurityRule.Category.SECRET)
            .map(detection -> detection.finding().line())
            .collect(Collectors.toSet());
    var unreported =
        added.lines().stream()
            .filter(line -> !reportedLines.contains(line.number()))
            .filter(line -> !(line.key() && keyReported))
            .toList();
    if (unreported.isEmpty()) {
      return Optional.empty();
    }
    var content =
        unreported.stream()
            .map(CredentialRedactions.Added.Line::text)
            .collect(Collectors.joining("\n"));
    return Optional.of(
        withheldFileDetection(
            SecurityRule.CREDENTIAL_FILE, file, unreported.get(0).number(), content));
  }

  /**
   * How the bot's own checks stand for the files whose content is withheld from the model.
   *
   * @param checked the files the fixed rules read, or reported by name, or had nothing to read of
   * @param unread the files with a change that GitHub gave no diff content for and no rule
   *     reported: nothing read them, so they hold the approval as any such file does
   * @param skipped the files {@code REVIEW_SECURITY_SCAN_SKIPPED_FILES} keeps the rules off
   */
  record WithheldCoverage(List<String> checked, List<String> unread, List<String> skipped) {
    WithheldCoverage {
      checked = List.copyOf(checked);
      unread = List.copyOf(unread);
      skipped = List.copyOf(skipped);
    }
  }

  /** {@link WithheldCoverage} of the withheld files among {@code reviewable}, in its order. */
  WithheldCoverage withheldCoverage(List<GitHubPullRequestClient.FileDiff> reviewable) {
    var checked = new ArrayList<String>();
    var unread = new ArrayList<String>();
    var skipped = new ArrayList<String>();
    for (var file : reviewable) {
      if (file.withheld()) {
        coverageClass(file, checked, unread, skipped).add(file.filename());
      }
    }
    return new WithheldCoverage(checked, unread, skipped);
  }

  /**
   * The class of {@code file}, a withheld one. A file on the skip list is the operator's choice and
   * no gap. Of the others, one GitHub gave no patch for was not read: that is a gap unless the file
   * is removed, which leaves nothing to read, or the key file rule reported it by its name, or it
   * is empty. GitHub gives a binary file, and a change of mode alone, the shape of an empty file,
   * no patch and no line added or removed, under any name, so only the {@link #EMPTY_BLOB} tells an
   * empty file apart; a file without a blob name counts as not read. A pure rename is not among the
   * reviewable files, so it is not asked about.
   */
  private List<String> coverageClass(
      GitHubPullRequestClient.FileDiff file,
      List<String> checked,
      List<String> unread,
      List<String> skipped) {
    if (skippedFiles.matches(file.filename())) {
      return skipped;
    }
    boolean noPatch = file.patch() == null || file.patch().isBlank();
    boolean empty = file.additions() + file.deletions() == 0 && EMPTY_BLOB.equals(file.sha());
    return noPatch && !empty && !"removed".equals(file.status()) && !addsKeyFile(file)
        ? unread
        : checked;
  }

  /**
   * Whether the pull request puts a key file where none was: one it adds, or one it renames or
   * copies onto a key file's name from a name that is not one. A key file that only moves was there
   * before.
   */
  static boolean addsKeyFile(GitHubPullRequestClient.FileDiff file) {
    if (!WithheldFiles.isKeyFile(file.filename())) {
      return false;
    }
    var status = file.status();
    return "added".equals(status)
        || (("renamed".equals(status) || "copied".equals(status))
            && !WithheldFiles.isKeyFile(file.previousFilename()));
  }

  private Detection withheldFileDetection(
      SecurityRule rule, GitHubPullRequestClient.FileDiff file, int line, String content) {
    return new Detection(rule, withheldFileFinding(rule, file.filename(), line, content));
  }

  /**
   * A finding of a rule on a withheld file. It shows nothing of the file: no value, no redacted
   * form and no anchor. Its hidden marker holds the keyed fingerprint of {@code content}, so a
   * maintainer's decline covers that content and no other.
   */
  private ReviewResponse.Finding withheldFileFinding(
      SecurityRule rule, String filename, int line, String content) {
    var waiver =
        rule == SecurityRule.CREDENTIAL_FILE
            ? " If it is a deliberate test value, add a `"
                + ALLOW_SECRET_MARKER
                + "` comment on the same line or the line above it."
            : "";
    var description =
        rule.explanation()
            + waiver
            + "\n\n"
            + WITHHELD_FILE_PROVENANCE
            + "\n\n<!-- thrillhousebot:scan-content="
            + FINGERPRINT_SCHEME
            + ":"
            + contentFingerprint(rule, content)
            + " -->";
    return ReviewResponse.Finding.builder()
        .risk(rule.risk())
        .confidence(rule.confidence())
        .file(filename)
        .line(line)
        .title(rule.withheldFileTitle())
        .description(description)
        .build();
  }

  private void scanSecrets(
      GitHubPullRequestClient.FileDiff file,
      PatchLines patch,
      List<Detection> detections,
      List<Redaction> redactions,
      List<Waiver> waivers) {
    var lines = patch.lines();
    var filename = file.filename();
    int first = detections.size();
    for (int i = 0; i < lines.size(); i++) {
      var hits = lines.get(i).added() ? secretHits(lines, i) : List.<SecretScanner.Hit>of();
      if (hits.isEmpty()) {
        continue;
      }
      if (allowed(lines, i, ALLOW_SECRET_MARKER)) {
        // Recorded only when a rule matched: a marker on a line that holds no secret waives
        // nothing.
        waivers.add(new Waiver(filename, lines.get(i).number(), ALLOW_SECRET_MARKER));
      } else {
        for (var hit : hits) {
          detect(file, lines, i, hit, detections, redactions);
        }
      }
    }
    withAliases(lines, detections.subList(first, detections.size()));
  }

  /** What the secret rules match on the added line at {@code index}. */
  private List<SecretScanner.Hit> secretHits(List<PatchLines.Line> lines, int index) {
    var line = lines.get(index);
    // The body must follow in the same hunk: the next patch line of another hunk is not what
    // follows the header in the file.
    var next =
        index + 1 < lines.size() && lines.get(index + 1).hunk() == line.hunk()
            ? lines.get(index + 1).text()
            : null;
    return SecretScanner.scan(line.text(), next, entropyThreshold);
  }

  /** Records one match as a detection, and what of it must never be repeated. */
  private void detect(
      GitHubPullRequestClient.FileDiff file,
      List<PatchLines.Line> lines,
      int index,
      SecretScanner.Hit hit,
      List<Detection> detections,
      List<Redaction> redactions) {
    var flagged = flaggedContent(lines, index, hit.rule());
    int line = lines.get(index).number();
    var fingerprint = contentFingerprint(hit.rule(), flagged);
    // #1959: nothing of a withheld file's value is shown, so its finding has one title only.
    var finding =
        file.withheld()
            ? secretFindingOnWithheldFile(file.filename(), line, hit.rule(), fingerprint)
            : secretFinding(file.filename(), line, hit, fingerprint);
    detections.add(
        new Detection(
            hit.rule(),
            finding,
            contentFingerprint(MAC_ALGORITHM, webhookKey(webhookSecret), hit.rule(), flagged),
            identifierOf(hit),
            Set.of(),
            // Held in memory to know a stored finding again, never posted: on a withheld file,
            // the title such a finding had before it lost its redacted form.
            secretTitle(
                hit,
                file.withheld() ? SecretScanner.redact(hit) : SecretScanner.redactInUnits(hit))));
    if (hit.rule() == SecurityRule.PRIVATE_KEY) {
      pemBlock(lines, index).forEach(keyLine -> addPemMaterial(keyLine.text(), redactions));
    } else {
      redactions.add(CredentialRedactions.redaction(hit.rule(), hit.literal()));
    }
  }

  /**
   * What a secret finding on line {@code index} flagged, for its fingerprint: the line, stripped,
   * or for a private key its whole block, since the header line is the same for every key.
   */
  private static String flaggedContent(List<PatchLines.Line> lines, int index, SecurityRule rule) {
    var flagged =
        rule == SecurityRule.PRIVATE_KEY ? pemBlock(lines, index) : List.of(lines.get(index));
    return flagged.stream().map(line -> line.text().strip()).collect(Collectors.joining("\n"));
  }

  /**
   * Records the base64 runs on one line of a private key, its header line included, so a model
   * finding quoting the key body is scrubbed as well as one quoting the header.
   */
  static void addPemMaterial(String line, List<Redaction> redactions) {
    var material = PEM_MATERIAL.matcher(line);
    while (material.find()) {
      redactions.add(new Redaction(material.group(), PEM_MATERIAL_REDACTION));
    }
  }

  /** A private key's header line and the added body lines that follow it in the same hunk. */
  private static List<PatchLines.Line> pemBlock(List<PatchLines.Line> lines, int headerIndex) {
    var block = new ArrayList<PatchLines.Line>();
    int hunk = lines.get(headerIndex).hunk();
    for (int i = headerIndex; i < lines.size(); i++) {
      var line = lines.get(i);
      if (i > headerIndex
          && (line.hunk() != hunk || !line.added() || !SecretScanner.isPemBodyLine(line.text()))) {
        break;
      }
      block.add(line);
    }
    return block;
  }

  private static void scanIac(
      GitHubPullRequestClient.FileDiff file,
      PatchLines patch,
      List<Detection> detections,
      List<Waiver> waivers) {
    var lines = patch.lines();
    for (var hit : IacScanner.scan(file.filename(), patch, "added".equals(file.status()))) {
      if (allowed(lines, hit.index(), ALLOW_IAC_MARKER)) {
        waivers.add(new Waiver(file.filename(), lines.get(hit.index()).number(), ALLOW_IAC_MARKER));
      } else {
        detections.add(new Detection(hit.rule(), iacFinding(file.filename(), hit)));
      }
    }
  }

  /**
   * Whether the allow marker is on the line or on the line directly above it — above, for the
   * formats that cannot put a comment after a value (a Dockerfile instruction, a YAML block
   * scalar).
   */
  private static boolean allowed(List<PatchLines.Line> lines, int index, String marker) {
    var line = lines.get(index);
    if (line.text().contains(marker)) {
      return true;
    }
    if (index == 0) {
      return false;
    }
    var above = lines.get(index - 1);
    return above.hunk() == line.hunk() && above.text().contains(marker);
  }

  /** A secret finding's title: what was found, under which key, and its redacted form. */
  private static String secretTitle(SecretScanner.Hit hit, String redacted) {
    var rule = hit.rule();
    var key = rule == SecurityRule.GENERIC_SECRET ? keyName(hit.keyName()) : null;
    return rule.secretTitleHead() + (key == null ? "" : " in " + key) + " (" + redacted + ")";
  }

  private static ReviewResponse.Finding secretFinding(
      String filename, int line, SecretScanner.Hit hit, String fingerprint) {
    var rule = hit.rule();
    var redacted = SecretScanner.redact(hit);
    var key = rule == SecurityRule.GENERIC_SECRET ? keyName(hit.keyName()) : null;
    var title = secretTitle(hit, redacted);
    var what =
        switch (rule) {
          case GENERIC_SECRET ->
              "This added line assigns a high-entropy literal to `"
                  + key
                  + "`, a name that marks a credential.";
          case PRIVATE_KEY ->
              "This added line starts a PEM private key, and the key body follows it.";
          default -> "This added line carries a value in the " + rule.label() + " format.";
        };
    var description =
        what
            + " The bot never repeats a matched secret: it is shown here only as its first"
            + " characters and its length ("
            + redacted
            + "). Treat it as leaked. Revoke and rotate it where it was issued, since removing it"
            + " from the branch does not remove it from the git history, and load it from a"
            + " secret store or an environment variable instead. If it is a deliberate test value,"
            + " add a `"
            + ALLOW_SECRET_MARKER
            + "` comment on the same line or the line above it.\n\n"
            + PROVENANCE
            + "\n\n<!-- thrillhousebot:scan-content="
            + FINGERPRINT_SCHEME
            + ":"
            + fingerprint
            + " -->";
    return ReviewResponse.Finding.builder()
        .risk(rule.risk())
        .confidence(rule.confidence())
        .file(filename)
        .line(line)
        .title(title)
        .description(description)
        .build();
  }

  /**
   * A secret rule's finding on a file whose content is withheld from the model (#1959). It names
   * the rule and nothing of the value: no first characters, no length and no key name, in the title
   * or the description, since both go to the summary call and to later rounds. Two values of one
   * rule on one file share the title and are told apart by their line and their fingerprint, as two
   * values of one prefix and length are on any file.
   */
  private static ReviewResponse.Finding secretFindingOnWithheldFile(
      String filename, int line, SecurityRule rule, String fingerprint) {
    var description =
        "An added line of this file matches the secret rule \""
            + rule.label()
            + "\". The file's content was not sent to the model and nothing of the value is shown"
            + " here. Treat it as leaked. Revoke and rotate it where it was issued, since removing"
            + " it from the branch does not remove it from the git history, and load it from a"
            + " secret store or an environment variable instead. If it is a deliberate test value,"
            + " add a `"
            + ALLOW_SECRET_MARKER
            + "` comment on the same line or the line above it.\n\n"
            + PROVENANCE
            + "\n\n<!-- thrillhousebot:scan-content="
            + FINGERPRINT_SCHEME
            + ":"
            + fingerprint
            + " -->";
    return ReviewResponse.Finding.builder()
        .risk(rule.risk())
        .confidence(rule.confidence())
        .file(filename)
        .line(line)
        .title(rule.secretTitleHead())
        .description(description)
        .build();
  }

  private static ReviewResponse.Finding iacFinding(String filename, IacScanner.Hit hit) {
    var rule = hit.rule();
    var description =
        rule.explanation()
            + " If this is intended, add a `"
            + ALLOW_IAC_MARKER
            + "` comment on the line or the line above it.\n\n"
            + PROVENANCE;
    // The anchor is the line itself: infrastructure configuration, not a secret, and what lets a
    // later round judge whether the finding is still present.
    return ReviewResponse.Finding.builder()
        .risk(rule.risk())
        .confidence(rule.confidence())
        .file(filename)
        .line(hit.line())
        .title(rule.iacTitle())
        .description(description)
        .suggestionOld(hit.text().strip())
        .build();
  }

  private static String keyName(String raw) {
    return raw.length() <= MAX_KEY_NAME ? raw : raw.substring(0, MAX_KEY_NAME) + "…";
  }

  /**
   * The effective previous round's findings the scan raised and no newer round settled, by 1-based
   * id. Selected once per merge, so matching a detection or closing a prior walks only the scan's
   * own findings rather than the whole previous round. A settled id is left out: a finding a newer
   * round closed is not the one to keep open, and a value re-added after it was resolved is a new
   * leak.
   */
  private static Map<Integer, ReviewResponse.Finding> openScanPriors(
      List<ReviewResponse.Finding> previous, Set<Integer> settledIds) {
    var priors = new LinkedHashMap<Integer, ReviewResponse.Finding>();
    for (int i = 0; i < previous.size(); i++) {
      var prior = previous.get(i);
      if (!settledIds.contains(i + 1)
          && prior.file() != null
          && SecurityRule.fromTitle(prior.title()) != null) {
        priors.put(i + 1, prior);
      }
    }
    return priors;
  }

  /**
   * The id of the open scan prior this detection repeats, or 0: same file, title and anchor, not
   * already claimed by an earlier detection of this scan, and the nearest by line among those. A
   * secret finding carries no anchor and its title names only the value's prefix and length, so two
   * values of one format in one file share every other key; letting both detections claim the same
   * prior would leave the second prior unclaimed and close it as resolved while its value is still
   * there. Only the priors with the detection's file, title and anchor are read, from an index
   * (#1031), in id order, so the nearest wins and a tie goes to the lowest id as before.
   */
  private static int priorIdOf(
      Detection detection,
      PathIndex<Map.Entry<Integer, ReviewResponse.Finding>> priorsByIdentity,
      Set<Integer> claimed) {
    var finding = detection.finding();
    int best = 0;
    int bestDistance = Integer.MAX_VALUE;
    for (var key : identityKeys(detection)) {
      for (var entry : priorsByIdentity.candidates(finding.file(), key)) {
        IDENTITY_COMPARISONS.incrementAndGet();
        int distance = Math.abs(entry.getValue().line() - finding.line());
        if (!claimed.contains(entry.getKey()) && distance < bestDistance) {
          best = entry.getKey();
          bestDistance = distance;
        }
      }
    }
    return best;
  }

  /**
   * The keys a detection is known again by: its own ({@link #identityKey}), and, when the title it
   * would have had under the earlier redacted form differs ({@link Detection#earlierTitle}), that
   * one too, so a finding posted before the form changed is the same finding and not a resolved one
   * beside a new one.
   */
  private static List<String> identityKeys(Detection detection) {
    var finding = detection.finding();
    var own = identityKey(finding);
    return finding.title().equals(detection.earlierTitle())
        ? List.of(own)
        : List.of(
            own, keyPart(detection.earlierTitle()) + keyPart(stripped(finding.suggestionOld())));
  }

  /**
   * Whether a detection repeats a scan finding an earlier round raised and left open: same file,
   * title and anchor, the key {@link #priorIdOf} matches a previous-round finding by, read from an
   * index.
   */
  private static boolean repeatsEarlierRound(
      Detection detection, PathIndex<ReviewResponse.Finding> earlierByIdentity) {
    IDENTITY_COMPARISONS.incrementAndGet();
    return identityKeys(detection).stream()
        .anyMatch(key -> !earlierByIdentity.candidates(detection.finding().file(), key).isEmpty());
  }

  /**
   * The findings indexed by file ({@link FilePaths#same}) and {@link #identityKey}, so a lookup
   * reads only the ones that can be the same identity.
   */
  private static PathIndex<ReviewResponse.Finding> byIdentity(
      List<ReviewResponse.Finding> findings) {
    return PathIndex.of(findings, ReviewResponse.Finding::file, SecurityScan::identityKey);
  }

  /**
   * What two findings in the same file ({@link FilePaths#same}, which {@link PathIndex} applies)
   * must share to be the same scan identity: the title and the stripped anchor, each
   * length-prefixed so no two different pairs give one key. A lookup by it therefore returns only
   * true matches.
   */
  private static String identityKey(ReviewResponse.Finding finding) {
    return keyPart(finding.title()) + keyPart(stripped(finding.suggestionOld()));
  }

  private static String keyPart(String text) {
    return text == null ? "-" : text.length() + ":" + text;
  }

  /**
   * The scan's own declined findings a detection can claim, in a list it claims them from. A secret
   * finding persisted before it carried a fingerprint has nothing that tells its value from another
   * of the same prefix and length, so its decline counts only when the newest round recorded it and
   * this review's head is the one that round reviewed: nothing on the line can have changed since
   * the decline was weighed. Once a later round has run, or after a push, it lapses, and the
   * finding raised again carries a fingerprint the next decline keeps. An IaC finding's anchor is
   * its line, so its decline needs no fingerprint.
   */
  private static List<ReviewResponse.Finding> scanFindings(
      List<ReviewResponse.Finding> findings,
      List<ReviewResponse.Finding> latestRound,
      boolean headUnchanged) {
    var scan = new ArrayList<ReviewResponse.Finding>();
    for (var finding : findings) {
      var rule = finding.file() == null ? null : SecurityRule.fromTitle(finding.title());
      if (rule != null
          && (rule.category() == SecurityRule.Category.IAC
              || fingerprintOf(finding.description()) != null
              || (headUnchanged && latestRound.contains(finding)))) {
        scan.add(finding);
      }
    }
    return scan;
  }

  /**
   * The detections that repeat a declined scan finding: same file, title and anchor, and the same
   * content fingerprint when the declined finding carries one (an IaC finding, or a secret finding
   * {@link #scanFindings} admitted on an unchanged head, is matched by the other keys). Each
   * decline covers one detection, and pairs are made nearest by line first across all detections,
   * so a copy of a declined line added elsewhere does not take the decline from the line it was
   * written on. A detection is paired only with the declines in its identity group (#1031), visited
   * in the same order as before, so the stable sort pairs them identically.
   */
  private static Set<ReviewResponse.Finding> claimDeclines(
      List<Detection> detections, List<ReviewResponse.Finding> declines) {
    record Pair(int detection, int decline, int distance) {}
    var declinesByIdentity =
        PathIndex.of(
            IntStream.range(0, declines.size()).boxed().toList(),
            k -> declines.get(k).file(),
            k -> identityKey(declines.get(k)));
    var pairs = new ArrayList<Pair>();
    for (int d = 0; d < detections.size(); d++) {
      var detection = detections.get(d);
      var scanned = detection.finding();
      for (var key : identityKeys(detection)) {
        for (int k : declinesByIdentity.candidates(scanned.file(), key)) {
          var declined = declines.get(k);
          if (sameContent(declined, detection)) {
            pairs.add(new Pair(d, k, Math.abs(declined.line() - scanned.line())));
          }
        }
      }
    }
    pairs.sort(Comparator.comparingInt(Pair::distance));
    Set<ReviewResponse.Finding> claimed = Collections.newSetFromMap(new IdentityHashMap<>());
    var usedDeclines = new HashSet<Integer>();
    for (var pair : pairs) {
      var detection = detections.get(pair.detection()).finding();
      if (!claimed.contains(detection) && usedDeclines.add(pair.decline())) {
        claimed.add(detection);
      }
    }
    return claimed;
  }

  /**
   * Whether a declined finding the identity index paired with a detection (same file, title and
   * anchor) covers its content. A fingerprint on the declined finding is compared under the scheme
   * its marker names and no other: one that names this version's scheme must equal the detection's
   * posted fingerprint, and one with no scheme, which 0.7.1 to 0.9.3 posted, the detection's {@link
   * Detection#earlierFingerprint}, so a decline recorded before the upgrade keeps matching rather
   * than lapsing.
   *
   * <p>Both are keyed, so a pull request's author cannot work out a line that gives a stored
   * marker's value. The unkeyed fingerprint 0.7.0 posted is not compared for that reason: anyone
   * can compute it, and eight hex digits are few enough to search for a different line that gives
   * the value of a declined finding's marker. A decline recorded under it lapses once.
   *
   * <p>Only a finding with no marker at all is covered without a comparison: one stored before
   * 0.7.0, which {@link #scanFindings} admits on an unchanged head alone. A marker that names a
   * scheme this version does not know, or holds no fingerprint, covers nothing, so the finding is
   * raised again rather than held by a decline nothing was compared for.
   */
  private static boolean sameContent(ReviewResponse.Finding prior, Detection detection) {
    IDENTITY_COMPARISONS.incrementAndGet();
    var marker = CONTENT_MARKER.matcher(Objects.toString(prior.description(), ""));
    if (!marker.find()) {
      return true;
    }
    var value = MARKER_VALUE.matcher(marker.group(1));
    if (!value.matches()) {
      return false;
    }
    var expected =
        value.group(1) == null
            ? detection.earlierFingerprint()
            : fingerprintOf(detection.finding().description());
    return value.group(2).equals(expected);
  }

  /**
   * The content fingerprint a scan finding's description carries, or {@code null} when it has no
   * marker or one this version cannot compare.
   */
  static String fingerprintOf(String description) {
    if (description == null) {
      return null;
    }
    var marker = CONTENT_MARKER.matcher(description);
    if (!marker.find()) {
      return null;
    }
    var value = MARKER_VALUE.matcher(marker.group(1));
    return value.matches() ? value.group(2) : null;
  }

  /**
   * A short fingerprint of the content a secret finding flagged, the rule's name included: the
   * first {@value #FINGERPRINT_HEX} hex digits of its HMAC-SHA-256 under this server's {@linkplain
   * #fingerprintKey(byte[]) key} (#985). It tells one value from another without holding either,
   * and because the marker is posted on the pull request, the key is what stops a reader from
   * testing a guessed value against it offline: the redacted title already gives the value's first
   * characters and length, which leave a short password few candidates.
   */
  String contentFingerprint(SecurityRule rule, String content) {
    return contentFingerprint(MAC_ALGORITHM, fingerprintKey(keyMaterial), rule, content);
  }

  /**
   * As {@link #contentFingerprint(SecurityRule, String)} with the key and the MAC algorithm given;
   * the algorithm is a parameter for tests.
   */
  static String contentFingerprint(
      String algorithm, byte[] key, SecurityRule rule, String content) {
    var mac = mac(algorithm, key);
    mac.update(rule.name().getBytes(StandardCharsets.UTF_8));
    mac.update((byte) 0);
    var hash = mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(hash).substring(0, FINGERPRINT_HEX);
  }

  /** A MAC of {@code algorithm} ready to read its message under {@code key}. */
  private static Mac mac(String algorithm, byte[] key) {
    try {
      var mac = Mac.getInstance(algorithm);
      mac.init(new SecretKeySpec(key, algorithm));
      return mac;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }

  /**
   * The key of the posted fingerprint: an HMAC-SHA-256 of the key material under a fixed label, so
   * the material is never used as a key for a second purpose as is, and blank material (a scan
   * built without configuration) still gives a valid key. The same material gives the same key on
   * every start, which keeps markers stable across rounds and restarts.
   *
   * <p>The marker is public and its input can be chosen by a pull request's author, so anyone can
   * test guesses of the key material against it offline. That is why the material is the App
   * private key, which cannot be guessed, and not the webhook secret, which an operator chooses.
   */
  static byte[] fingerprintKey(byte[] keyMaterial) {
    return mac(MAC_ALGORITHM, FINGERPRINT_KEY_LABEL.getBytes(StandardCharsets.UTF_8))
        .doFinal(keyMaterial);
  }

  /**
   * The key material of an App private key: its modulus and private exponent, which are the same
   * however the PEM is spelled (real line breaks, or {@code \n} escapes on one line). Empty for a
   * key that does not parse, which {@code StartupConfigValidator} refuses to start with.
   */
  static byte[] appKeyMaterial(String privateKey) {
    try {
      var key = RsaPrivateKeyParser.parse(privateKey);
      var modulus = key.getModulus().toByteArray();
      var exponent = key.getPrivateExponent().toByteArray();
      var material = Arrays.copyOf(modulus, modulus.length + exponent.length);
      System.arraycopy(exponent, 0, material, modulus.length, exponent.length);
      return material;
    } catch (IllegalArgumentException _) {
      return new byte[0];
    }
  }

  /**
   * The key markers were posted under while it came from the webhook secret: a SHA-256 of a fixed
   * label and the secret. Used only to compare with a decline recorded under such a marker, so the
   * decline keeps covering its line after the upgrade; nothing made with it is posted.
   */
  static byte[] webhookKey(String webhookSecret) {
    return webhookKey(FINGERPRINT_ALGORITHM, webhookSecret);
  }

  /** As {@link #webhookKey(String)}; the algorithm is a parameter for tests. */
  static byte[] webhookKey(String algorithm, String webhookSecret) {
    return digest(algorithm, WEBHOOK_KEY_LABEL, webhookSecret == null ? "" : webhookSecret);
  }

  /** The digest of {@code head}, a zero byte, then {@code content}. */
  private static byte[] digest(String algorithm, String head, String content) {
    try {
      var digest = MessageDigest.getInstance(algorithm);
      digest.update(head.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      return digest.digest(content.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }

  /**
   * The open scan priors this scan provably no longer sees: raised by a rule whose half is on, in a
   * file the scan read, and not repeated by any detection.
   */
  private Set<Integer> clearedPriorIds(
      Map<Integer, ReviewResponse.Finding> scanPriors,
      Set<Integer> trackedIds,
      List<String> scannedFiles) {
    var cleared = new HashSet<Integer>();
    var scanned = PathIndex.of(scannedFiles, file -> file, file -> "");
    for (var entry : scanPriors.entrySet()) {
      var prior = entry.getValue();
      if (halfEnabled(SecurityRule.fromTitle(prior.title()))
          && !trackedIds.contains(entry.getKey())
          && !scanned.candidates(prior.file(), "").isEmpty()) {
        cleared.add(entry.getKey());
      }
    }
    return cleared;
  }

  private boolean halfEnabled(SecurityRule rule) {
    return switch (rule.category()) {
      case SECRET -> secretsEnabled;
      case IAC -> iacEnabled;
      case WITHHELD_FILE -> true;
    };
  }

  /**
   * What the scan decided about the effective previous round's own findings, by id: still detected,
   * still detected on content a maintainer's decline covers (a subset of {@code stillDetected}),
   * and no longer detected.
   */
  private record ScanVerdicts(
      Set<Integer> stillDetected, Set<Integer> declineStands, Set<Integer> noLongerDetected) {}

  /**
   * The previous-round statuses with the scan's verdicts applied: a still-detected finding is
   * {@code unresolved} unless the model reported a maintainer's {@code justified}, or {@code
   * justified} when it repeats a decline that stands; a finding no longer detected is {@code
   * resolved}. Ids the model did not report are appended in id order.
   */
  private static List<ReviewResponse.PreviousFindingStatus> statuses(
      List<ReviewResponse.PreviousFindingStatus> reported,
      ScanVerdicts verdicts,
      Scrubber scrubber) {
    var result = new ArrayList<ReviewResponse.PreviousFindingStatus>(reported.size());
    var seen = new HashSet<Integer>();
    for (var status : reported) {
      seen.add(status.id());
      result.add(applyScan(status, verdicts, scrubber));
    }
    Stream.concat(verdicts.stillDetected().stream(), verdicts.noLongerDetected().stream())
        .filter(id -> !seen.contains(id))
        .sorted()
        .map(id -> scanStatus(id, verdicts))
        .forEach(result::add);
    return result;
  }

  private static ReviewResponse.PreviousFindingStatus scanStatus(int id, ScanVerdicts verdicts) {
    if (verdicts.declineStands().contains(id)) {
      return new ReviewResponse.PreviousFindingStatus(id, STATUS_JUSTIFIED, DECLINE_STANDS_NOTE);
    }
    return verdicts.stillDetected().contains(id)
        ? new ReviewResponse.PreviousFindingStatus(id, STATUS_UNRESOLVED, STILL_DETECTED_NOTE)
        : new ReviewResponse.PreviousFindingStatus(id, STATUS_RESOLVED, NO_LONGER_DETECTED_NOTE);
  }

  private static ReviewResponse.PreviousFindingStatus applyScan(
      ReviewResponse.PreviousFindingStatus status, ScanVerdicts verdicts, Scrubber scrubber) {
    var note = scrubber.scrub(status.note());
    if (verdicts.stillDetected().contains(status.id())
        && !STATUS_JUSTIFIED.equalsIgnoreCase(status.status())) {
      return scanStatus(status.id(), verdicts);
    }
    if (verdicts.noLongerDetected().contains(status.id())) {
      return scanStatus(status.id(), verdicts);
    }
    return Objects.equals(note, status.note())
        ? status
        : new ReviewResponse.PreviousFindingStatus(status.id(), status.status(), note);
  }

  /**
   * Whether a model finding reports a defect the scan already raised: same file, and either within
   * the deduplicator's line tolerance with the same defect by its title match or a title using at
   * least {@link #MIN_TOPIC_WORDS} of the rule's own words, or — for a secret — on the detection's
   * very line with a title using one of them (#932). A model's own secret finding names the defect
   * in its own words ("API token committed in source"), which rarely shares two rule words, and
   * letting it through posted a second thread on the same line at a different severity; on the line
   * the scan matched, one topic word is enough, because the line holds nothing else a credential
   * word could be about. The finding is then collapsed into the scan's, the redacted one. A title
   * that only names the key ({@code PAYMENT_API_KEY is never read}) is not a topic word, so a
   * different defect on that line is kept ({@link #words}). Only the detections in the finding's
   * file ({@link FilePaths#same}) and line window are read, from an index (#1031); a distant use
   * site reads only detections named by its words, and then a doc or config finding is matched
   * against the identified secrets of other files ({@link #documentsIdentifiedSecret}).
   */
  private static boolean duplicatesDetection(
      ReviewResponse.Finding finding,
      PathIndex<Detection> detectionsByLine,
      PathIndex<Detection> detectionsByIdentifier,
      Map<String, List<Detection>> byAlias) {
    if (finding.file() == null) {
      return false;
    }
    var titleWords = words(finding.title());
    long from = (long) finding.line() - FindingDeduplicator.LINE_TOLERANCE;
    long to = (long) finding.line() + FindingDeduplicator.LINE_TOLERANCE;
    for (long line = Math.max(Integer.MIN_VALUE, from);
        line <= Math.min(Integer.MAX_VALUE, to);
        line++) {
      for (var detection : detectionsByLine.candidates(finding.file(), Long.toString(line))) {
        var scanned = detection.finding();
        IDENTITY_COMPARISONS.incrementAndGet();
        if (nearbySameDefect(finding, scanned, titleWords, detection.rule())
            || sameLineSecret(finding, scanned, titleWords, detection.rule())
            || namesSameSecret(finding, detection, titleWords)
            || nearbyIacDefect(finding, scanned, titleWords, detection.rule())) {
          return true;
        }
      }
    }
    if (namesIdentifiedSecretInItsFile(finding, titleWords, detectionsByIdentifier)) {
      return true;
    }
    return documentsIdentifiedSecret(finding, byAlias);
  }

  /** Identified secrets are looked up by name when their use site is outside the line window. */
  private static boolean namesIdentifiedSecretInItsFile(
      ReviewResponse.Finding finding,
      Set<String> titleWords,
      PathIndex<Detection> detectionsByIdentifier) {
    if (topicWords(titleWords, SecurityRule.GENERIC_SECRET) == 0) {
      return false;
    }
    for (var token : Set.copyOf(Arrays.asList(NON_IDENTIFIER.split(findingText(finding))))) {
      for (var detection : detectionsByIdentifier.candidates(finding.file(), token)) {
        IDENTITY_COMPARISONS.incrementAndGet();
        if (namesSameSecret(finding, detection, titleWords)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean nearbySameDefect(
      ReviewResponse.Finding finding,
      ReviewResponse.Finding scanned,
      Set<String> titleWords,
      SecurityRule rule) {
    return Math.abs(finding.line() - scanned.line()) <= FindingDeduplicator.LINE_TOLERANCE
        && (FindingDeduplicator.sameDefect(finding, scanned)
            || topicWords(titleWords, rule) >= MIN_TOPIC_WORDS);
  }

  private static boolean sameLineSecret(
      ReviewResponse.Finding finding,
      ReviewResponse.Finding scanned,
      Set<String> titleWords,
      SecurityRule rule) {
    return rule.category() == SecurityRule.Category.SECRET
        && finding.line() == scanned.line()
        && topicWords(titleWords, rule) >= 1;
  }

  /**
   * Whether a model finding in the detection's file reports the same leaked secret by the name it
   * is assigned to, at any distance (#1072): the model raises the hard-coded fallback on the line
   * that uses it ({@code env.getOrDefault("SCHEDULER_API_TOKEN", SCHEDULER_API_TOKEN)}), well
   * beyond the line tolerance, and the same credential was counted twice. The finding must make a
   * secret claim in its title (one of the rule's words, as on the matched line), name the
   * detection's {@linkplain Detection#identifier identifier} in its title, description or quoted
   * line, and have a title that names no credential key outside the detection's {@linkplain
   * Detection#aliases aliases}, so a finding about another key (even one that names both), or about
   * something else on the use-site line ("No timeout on the catalog request"), is kept.
   */
  private static boolean namesSameSecret(
      ReviewResponse.Finding finding, Detection detection, Set<String> titleWords) {
    var identifier = detection.identifier();
    return identifier != null
        && topicWords(titleWords, detection.rule()) >= 1
        && names(findingText(finding), identifier)
        && !namesOtherCredentialKey(finding.title(), detection.aliases());
  }

  /**
   * Whether a model finding in a documentation or configuration file of the pull request ({@link
   * ReviewDimensionRouter#kindOf}) reports a secret the scan raised in another file (#1072): its
   * text names the detection's {@linkplain Detection#identifier identifier}, the constant that
   * holds the literal, and uses one of the rule's words other than {@link #DECLARATION_WORDS}, or
   * names only its environment key (another of its {@linkplain Detection#aliases aliases}) with one
   * of the rule's words in its own title; and its title names no credential key outside the
   * aliases. A doc row is where the environment key is documented, so a finding there that names
   * only the key is about the hard-coded value only when its title says so. A doc row that
   * contradicts the hard-coded fallback ("Documented default of 'none' for HOLDS_CATALOG_TOKEN
   * contradicts the code", naming {@code CatalogApiToken}, with {@code HOLDS_CATALOG_TOKEN} in the
   * comment above the constant) is the same leak seen from the docs, and is fixed by removing the
   * literal; a row about {@code DB_PASSWORD} that mentions the constant in passing is not. The
   * claim is read from the description too, because a doc file has no use-site line on which
   * another defect could sit. The finding's text is split into words once and each looked up among
   * the aliases, so the cost is the text's length, not its length times the number of secrets.
   */
  private static boolean documentsIdentifiedSecret(
      ReviewResponse.Finding finding, Map<String, List<Detection>> byAlias) {
    if (byAlias.isEmpty()) {
      return false;
    }
    var kind = ReviewDimensionRouter.kindOf(finding.file());
    if (kind != ReviewDimensionRouter.FileKind.DOCUMENTATION
        && kind != ReviewDimensionRouter.FileKind.CONFIGURATION) {
      return false;
    }
    var text = findingText(finding);
    var claim = words(text);
    claim.removeAll(DECLARATION_WORDS);
    if (topicWords(claim, SecurityRule.GENERIC_SECRET) == 0) {
      return false;
    }
    boolean titleClaim = topicWords(words(finding.title()), SecurityRule.GENERIC_SECRET) >= 1;
    for (var token : Set.copyOf(Arrays.asList(NON_IDENTIFIER.split(text)))) {
      for (var detection : byAlias.getOrDefault(token, List.of())) {
        IDENTITY_COMPARISONS.incrementAndGet();
        if ((titleClaim || token.equals(detection.identifier()))
            && !FilePaths.same(finding.file(), detection.finding().file())
            && !namesOtherCredentialKey(finding.title(), detection.aliases())) {
          return true;
        }
      }
    }
    return false;
  }

  /** A finding's title, description and quoted line, the text that can name an identifier. */
  private static String findingText(ReviewResponse.Finding finding) {
    return Stream.of(finding.title(), finding.description(), finding.suggestionOld())
        .filter(Objects::nonNull)
        .collect(Collectors.joining("\n"));
  }

  /**
   * Whether {@code text} names {@code identifier} as a whole identifier, case and all: {@code
   * apiToken} is not named by {@code paymentApiToken} or {@code apiTokens}.
   */
  static boolean names(String text, String identifier) {
    if (text == null) {
      return false;
    }
    for (int at = text.indexOf(identifier); at >= 0; at = text.indexOf(identifier, at + 1)) {
      int end = at + identifier.length();
      if ((at == 0 || !isIdentifierChar(text.charAt(at - 1)))
          && (end == text.length() || !isIdentifierChar(text.charAt(end)))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isIdentifierChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }

  /**
   * Whether a title names a distinctive credential-named key ({@link #credentialKeys}) that is not
   * one of {@code aliases}: such a finding is about that key, not the scanned secret.
   */
  private static boolean namesOtherCredentialKey(String title, Set<String> aliases) {
    return credentialKeys(title).anyMatch(key -> !aliases.contains(key));
  }

  /**
   * The {@linkplain #distinctive distinctive} identifiers in {@code text} that name a credential
   * ({@link SecretScanner#namesCredential}): {@code PAYMENT_API_TOKEN}, {@code dbPassword}.
   */
  private static Stream<String> credentialKeys(String text) {
    return Arrays.stream(NON_IDENTIFIER.split(text))
        .filter(token -> distinctive(token) && SecretScanner.namesCredential(token));
  }

  /**
   * Gives each of one file's detections that carries an identifier its {@linkplain
   * Detection#aliases aliases}: the identifier and the environment key the patch ties to it. That
   * key is read from a comment above the secret in the same hunk ({@code // Used when
   * HOLDS_CATALOG_TOKEN is not set}), and from every line of the file that names the identifier,
   * its use sites, where the key is a quoted string ({@code env["PAYMENT_API_TOKEN"] ?: apiToken},
   * {@code env.getOrDefault("SCHEDULER_API_TOKEN", SCHEDULER_API_TOKEN)}). A use site contributes a
   * key only to the simple identifier (possibly qualified or parenthesized) its default expression
   * reads, and only when the line names exactly one key ({@link #envKeyOf}); another call argument,
   * a transformed value or an unknown expression ties nothing to the secret (#1101). A model naming
   * the environment key the constant stands in for is naming this secret, not another one. One pass
   * over the file serves every detection in it: each line's words are looked up among the
   * identifiers. Kept in memory only, like the identifier; nothing here is posted.
   */
  static void withAliases(List<PatchLines.Line> lines, List<Detection> fileDetections) {
    var keysByIdentifier = new HashMap<String, Set<String>>();
    fileDetections.stream()
        .map(Detection::identifier)
        .filter(Objects::nonNull)
        .forEach(identifier -> keysByIdentifier.put(identifier, new HashSet<>()));
    if (keysByIdentifier.isEmpty()) {
      return;
    }
    var indexByNumber = new HashMap<Integer, Integer>();
    for (int i = 0; i < lines.size(); i++) {
      indexByNumber.put(lines.get(i).number(), i);
      addUseSiteKey(lines.get(i).text(), keysByIdentifier);
    }
    fileDetections.replaceAll(
        detection ->
            detection.identifier() == null
                ? detection
                : new Detection(
                    detection.rule(),
                    detection.finding(),
                    detection.earlierFingerprint(),
                    detection.identifier(),
                    aliases(
                        detection,
                        keysByIdentifier,
                        lines,
                        indexByNumber.get(detection.finding().line())),
                    detection.earlierTitle()));
  }

  /**
   * Adds a key only to the identifier its fallback expression actually reads. A credential in a
   * different call argument is not that fallback, even when it shares the use-site line.
   */
  private static void addUseSiteKey(String text, Map<String, Set<String>> keysByIdentifier) {
    var key = envKeyOf(text, QUOTED_ENV_KEY);
    if (key == null) {
      return;
    }
    var matcher = QUOTED_ENV_KEY.matcher(text);
    while (matcher.find()) {
      if (!key.equals(matcher.group(1))) {
        continue;
      }
      var identifier = fallbackIdentifier(text, matcher.start(), matcher.end());
      var keys = keysByIdentifier.get(identifier);
      if (keys != null) {
        keys.add(key);
      }
    }
  }

  /**
   * The first identifier of a conditional/coalescing fallback, or get/getOrDefault's default
   * argument. Reading only that expression prevents a sibling credential argument becoming an
   * alias. Unknown shapes are left unmatched: a missed duplicate is safer than losing a finding.
   */
  private static String fallbackIdentifier(String text, int keyStart, int keyEnd) {
    int at = fallbackStart(text, keyStart, keyEnd);
    if (at < 0) {
      return null;
    }
    int parentheses = 0;
    while (at < text.length() && text.charAt(at) == '(') {
      parentheses++;
      at = skipSpace(text, at + 1);
    }
    var reference = simpleReference(text, at);
    if (reference == null) {
      return null;
    }
    at = reference.end();
    while (parentheses > 0) {
      if (at >= text.length() || text.charAt(at) != ')') {
        return null;
      }
      parentheses--;
      at = skipSpace(text, at + 1);
    }
    // A method call or another operation changes the value; it is not the literal's alias.
    return at == text.length() || "),;]}".indexOf(text.charAt(at)) >= 0
        ? reference.identifier()
        : null;
  }

  /** The default expression after a keyed lookup, rather than after a standalone key string. */
  private static int fallbackStart(String text, int keyStart, int keyEnd) {
    int at = skipSpace(text, keyEnd);
    if (at == text.length()) {
      return -1;
    }
    if (text.charAt(at) == ']' || text.charAt(at) == ')') {
      at = skipSpace(text, at + 1);
      if (text.startsWith("?:", at)
          || text.startsWith("??", at)
          || text.startsWith("||", at)
          || text.startsWith("or ", at)) {
        return skipSpace(text, at + 2);
      }
      return -1;
    }
    return text.charAt(at) == ',' && isDefaultArgument(text, keyStart)
        ? skipSpace(text, at + 1)
        : -1;
  }

  private record Reference(String identifier, int end) {}

  /** A plain or qualified identifier, stopping before any operation on its value. */
  private static Reference simpleReference(String text, int at) {
    while (true) {
      int end = at;
      while (end < text.length() && isIdentifierChar(text.charAt(end))) {
        end++;
      }
      if (end == at) {
        return null;
      }
      var identifier = text.substring(at, end);
      at = skipSpace(text, end);
      if (at >= text.length() || text.charAt(at) != '.') {
        return new Reference(identifier, at);
      }
      at = skipSpace(text, at + 1);
    }
  }

  private static boolean isDefaultArgument(String text, int keyStart) {
    int opening = skipSpaceBack(text, keyStart);
    if (opening == 0 || text.charAt(opening - 1) != '(') {
      return false;
    }
    int end = skipSpaceBack(text, opening - 1);
    int start = end;
    while (start > 0 && isIdentifierChar(text.charAt(start - 1))) {
      start--;
    }
    var method = text.substring(start, end);
    return method.equals("getOrDefault") || method.equals("get");
  }

  private static int skipSpace(String text, int at) {
    while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
      at++;
    }
    return at;
  }

  private static int skipSpaceBack(String text, int at) {
    while (at > 0 && Character.isWhitespace(text.charAt(at - 1))) {
      at--;
    }
    return at;
  }

  /**
   * An identified detection's aliases: its identifier, the keys its use sites hold, and the key the
   * comment above it in the same hunk names, the secret being on line {@code index} of {@code
   * lines}.
   */
  private static Set<String> aliases(
      Detection detection,
      Map<String, Set<String>> keysByIdentifier,
      List<PatchLines.Line> lines,
      int index) {
    var aliases = new HashSet<>(keysByIdentifier.get(detection.identifier()));
    aliases.add(detection.identifier());
    if (index > 0 && lines.get(index - 1).hunk() == lines.get(index).hunk()) {
      var text = lines.get(index - 1).text().stripLeading();
      var above = isAliasComment(text, detection.finding().file()) ? envKeyOf(text, ENV_KEY) : null;
      if (above != null) {
        aliases.add(above);
      }
    }
    return aliases;
  }

  /** Comment styles whose meaning depends on the file type must not borrow a key from code. */
  private static boolean isAliasComment(String text, String filename) {
    if (text.startsWith("//")
        || text.startsWith("#")
        || text.startsWith("/*")
        || text.startsWith("*")) {
      return true;
    }
    var path = filename.toLowerCase(Locale.ROOT);
    if (text.startsWith("--")) {
      return path.endsWith(".sql") || path.endsWith(".lua");
    }
    if (text.startsWith("<!--")) {
      return path.endsWith(".xml")
          || path.endsWith(".html")
          || path.endsWith(".htm")
          || path.endsWith(".xhtml")
          || path.endsWith(".svg");
    }
    if (text.startsWith(";")) {
      return iniAliasCommentFile(path);
    }
    if (text.startsWith("!")) {
      return path.endsWith(".properties");
    }
    return (path.endsWith(".py") || path.endsWith(".pyi") || path.endsWith(".pyw"))
        && closedPythonDocstring(text);
  }

  private static final Set<String> SYSTEMD_UNIT_TYPES =
      Set.of(
          "service",
          "socket",
          "device",
          "mount",
          "automount",
          "swap",
          "target",
          "path",
          "timer",
          "slice",
          "scope");

  /** A .conf suffix alone does not establish INI syntax; known unit drop-in directories do. */
  private static boolean iniAliasCommentFile(String path) {
    if (path.endsWith(".ini") || systemdUnitFile(path)) {
      return true;
    }
    if (!path.endsWith(".conf")) {
      return false;
    }
    int parentEnd = path.lastIndexOf('/');
    if (parentEnd < 0) {
      return false;
    }
    int parentStart = path.lastIndexOf('/', parentEnd - 1) + 1;
    var parent = path.substring(parentStart, parentEnd);
    if (!parent.endsWith(".d")) {
      return false;
    }
    var unit = parent.substring(0, parent.length() - 2);
    return SYSTEMD_UNIT_TYPES.contains(unit) || systemdUnitFile(unit);
  }

  private static boolean systemdUnitFile(String path) {
    int dot = path.lastIndexOf('.');
    return dot >= 0 && SYSTEMD_UNIT_TYPES.contains(path.substring(dot + 1));
  }

  /** A complete standalone string expression, never an assignment, concatenation or open body. */
  private static boolean closedPythonDocstring(String text) {
    if (text.length() < 6) {
      return false;
    }
    int start = "rRuU".indexOf(text.charAt(0)) >= 0 ? 1 : 0;
    if (!text.startsWith("\"\"\"", start) && !text.startsWith("'''", start)) {
      return false;
    }
    var delimiter = text.substring(start, start + 3);
    int at = start + 3;
    while (at < text.length()) {
      if (text.startsWith(delimiter, at)) {
        int tail = skipSpace(text, at + 3);
        return tail == text.length() || text.charAt(tail) == '#';
      }
      at += text.charAt(at) == '\\' ? 2 : 1;
    }
    return false;
  }

  /**
   * The one credential-named environment key ({@code UPPER_SNAKE}, {@link
   * SecretScanner#namesCredential}) that {@code shape} finds on a line, or {@code null} when it
   * finds none or more than one.
   */
  private static String envKeyOf(String text, Pattern shape) {
    var keys = new HashSet<String>();
    var matcher = shape.matcher(text);
    while (matcher.find()) {
      if (SecretScanner.namesCredential(matcher.group(1))) {
        keys.add(matcher.group(1));
      }
    }
    return keys.size() == 1 ? keys.iterator().next() : null;
  }

  /**
   * The name a generic secret's literal is assigned to, as a model's text would name it: the last
   * segment of a dotted key ({@code config.apiToken} is named {@code apiToken}), and only when it
   * is {@linkplain #distinctive distinctive}. A bare {@code password} or {@code key} is ordinary
   * prose, so naming it says nothing about which secret a finding means; the line tolerance still
   * applies to those. {@code null} for every other rule: a known format has no name of its own.
   */
  static String identifierOf(SecretScanner.Hit hit) {
    if (hit.rule() != SecurityRule.GENERIC_SECRET || hit.keyName() == null) {
      return null;
    }
    var name = hit.keyName().substring(hit.keyName().lastIndexOf('.') + 1);
    return distinctive(name) ? name : null;
  }

  /**
   * Whether a name reads as a program identifier rather than a word: snake case with a letter on
   * each side of an underscore ({@code SCHEDULER_API_TOKEN}, {@code api_key}), or camel case
   * ({@code apiToken}, {@code CatalogApiToken}).
   */
  static boolean distinctive(String name) {
    return SNAKE_CASE.matcher(name).find() || CAMEL_CASE.matcher(name).find();
  }

  /**
   * Whether a model finding near an IaC detection names the rule's defect by one of its {@link
   * SecurityRule#defectWords}, and no word of {@link #OTHER_IAC_DEFECT_WORDS}. A defect word alone
   * can name a neighbouring defect too: "Root filesystem is writable" beside a final-stage {@code
   * USER root}, or "Public subnet assigns public IPs" beside a public bucket ACL, are different
   * findings, and their own words say so.
   *
   * <p>A finding whose suggestion is the scan's fix is the same defect whatever its title says
   * (#952): it replaces the detected line and its new lines no longer hold it. On c
   * ThrillhouseBot-test#277, "Comment claims serial-board access that no daemon source performs"
   * suggested {@code USER locker} over the {@code USER root} the scan reported a line away.
   */
  private static boolean nearbyIacDefect(
      ReviewResponse.Finding finding,
      ReviewResponse.Finding scanned,
      Set<String> titleWords,
      SecurityRule rule) {
    return Math.abs(finding.line() - scanned.line()) <= FindingDeduplicator.LINE_TOLERANCE
        && titleWords.stream().noneMatch(OTHER_IAC_DEFECT_WORDS::contains)
        && (titleWords.stream().anyMatch(rule.defectWords()::contains)
            || removesDetectedLine(finding, scanned));
  }

  /**
   * Whether {@code finding}'s suggestion replaces the line the IaC detection {@code scanned} quotes
   * in its {@code suggestion_old}, whole after stripping, and writes no line equal to it.
   */
  static boolean removesDetectedLine(
      ReviewResponse.Finding finding, ReviewResponse.Finding scanned) {
    var detected = scanned.suggestionOld();
    if (detected == null
        || detected.isBlank()
        || finding.suggestionOld() == null
        || finding.suggestionNew() == null) {
      return false;
    }
    var line = detected.strip();
    return finding.suggestionOld().lines().anyMatch(old -> old.strip().equals(line))
        && finding.suggestionNew().lines().noneMatch(fixed -> fixed.strip().equals(line));
  }

  private static long topicWords(Set<String> titleWords, SecurityRule rule) {
    return titleWords.stream().filter(rule.topic()::contains).count();
  }

  /**
   * The words of a title, lower-cased. A hyphenated word counts both whole and joined, so
   * "hard-coded" reads as "hardcoded" too. A token with an underscore is an identifier the title
   * names ({@code PAYMENT_API_KEY}), not words describing the defect, so it contributes no word.
   */
  static Set<String> words(String title) {
    if (title == null) {
      return Set.of();
    }
    var words = new HashSet<String>();
    for (var token : title.toLowerCase(Locale.ROOT).split("[^a-z0-9_-]+")) {
      if (token.indexOf('_') >= 0) {
        continue;
      }
      Arrays.stream(token.split("-")).filter(word -> !word.isEmpty()).forEach(words::add);
      var joined = token.replace("-", "");
      if (!joined.isEmpty()) {
        words.add(joined);
      }
    }
    return words;
  }

  private static ReviewResponse.Finding scrub(ReviewResponse.Finding finding, Scrubber scrubber) {
    var scrubbed =
        finding.with(
            finding.risk(),
            finding.confidence(),
            finding.file(),
            finding.line(),
            scrubber.scrub(finding.title()),
            scrubber.scrub(finding.description()),
            scrubber.scrub(finding.suggestionOld()),
            scrubber.scrub(finding.suggestionNew()));
    return scrubbed.equals(finding) ? finding : scrubbed;
  }

  /**
   * The summary with every matched value scrubbed from its text: the summary call's, or the one a
   * salvaged or legacy response brings to the merge.
   */
  private static ReviewResponse.Summary scrub(ReviewResponse.Summary summary, Scrubber scrubber) {
    if (summary == null) {
      return null;
    }
    return summary.toBuilder()
        .overallAssessment(scrubber.scrub(summary.overallAssessment()))
        .prPurpose(scrubber.scrub(summary.prPurpose()))
        .descriptionGaps(summary.descriptionGaps().stream().map(scrubber::scrub).toList())
        .fileSummaries(
            summary.fileSummaries().stream()
                .map(f -> new ReviewResponse.FileSummary(f.path(), scrubber.scrub(f.summary())))
                .toList())
        .walkthroughDiagram(scrubber.scrub(summary.walkthroughDiagram()))
        .addressedGaps(List.of())
        .build();
  }

  /**
   * Replaces every matched value in a text with its redacted form in one pass, longest first so a
   * value that contains another is replaced whole. The values are looked up by how they start, so a
   * text is read once however many a diff holds. It then redacts any quoted literal a line of the
   * text assigns to a credential-named key ({@link SecretScanner#redactAssignedLiterals}, unless
   * its threshold is NaN) and any value in a known token format ({@link
   * SecretScanner#redactTokens}), so a value the scan did not match is not echoed either (#916,
   * #1958).
   */
  static final class Scrubber {

    /** The redactions by their first {@link #start} characters, longest first in each list. */
    private final Map<String, List<Redaction>> byStart;

    /** How many characters every value has at least; zero when there is none. */
    private final int start;

    private final double assignedLiteralThreshold;

    private Scrubber(List<Redaction> redactions, double assignedLiteralThreshold) {
      this.start = redactions.stream().mapToInt(r -> r.literal().length()).min().orElse(0);
      this.byStart =
          redactions.stream().collect(Collectors.groupingBy(r -> r.literal().substring(0, start)));
      this.assignedLiteralThreshold = assignedLiteralThreshold;
    }

    /**
     * Built from redactions already ordered longest first ({@link Result#redactions()}), with the
     * assigned-literal pass at the given entropy threshold.
     */
    static Scrubber of(List<Redaction> redactions, double assignedLiteralThreshold) {
      return new Scrubber(redactions, assignedLiteralThreshold);
    }

    String scrub(String text) {
      if (text == null) {
        return null;
      }
      var scrubbed = withoutValues(text);
      return SecretScanner.redactTokens(
          Double.isNaN(assignedLiteralThreshold)
              ? scrubbed
              : SecretScanner.redactAssignedLiterals(scrubbed, assignedLiteralThreshold));
    }

    private String withoutValues(String text) {
      if (byStart.isEmpty()) {
        return text;
      }
      var scrubbed = new StringBuilder(text.length());
      int at = 0;
      while (at < text.length()) {
        var found = valueAt(text, at);
        if (found == null) {
          scrubbed.append(text.charAt(at));
          at++;
        } else {
          scrubbed.append(found.replacement());
          at += found.literal().length();
        }
      }
      return scrubbed.toString();
    }

    /** Whether the run neither starts nor ends inside a word: a short value may be part of one. */
    private static boolean standsAlone(String text, int from, int to) {
      return !insideWord(text, from) && !insideWord(text, to);
    }

    private static boolean insideWord(String text, int at) {
      return at > 0
          && at < text.length()
          && Character.isLetterOrDigit(text.charAt(at - 1))
          && Character.isLetterOrDigit(text.charAt(at));
    }

    private Redaction valueAt(String text, int at) {
      if (at + start > text.length()) {
        return null;
      }
      for (var candidate : byStart.getOrDefault(text.substring(at, at + start), List.of())) {
        if (text.startsWith(candidate.literal(), at)
            && (candidate.literal().length() >= SecretScanner.MIN_GENERIC_LENGTH
                || standsAlone(text, at, at + candidate.literal().length()))) {
          return candidate;
        }
      }
      return null;
    }
  }

  private static String stripped(String text) {
    return text == null ? null : text.strip();
  }
}
