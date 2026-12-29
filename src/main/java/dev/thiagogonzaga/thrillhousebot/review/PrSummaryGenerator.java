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

import dev.thiagogonzaga.thrillhousebot.CombiningMarks;
import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import dev.thiagogonzaga.thrillhousebot.github.ReviewLanguage;
import dev.thiagogonzaga.thrillhousebot.review.ai.PrReviewPrompts;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewDimension;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Generates the PR summary comment posted on the first review. */
@ApplicationScoped
public class PrSummaryGenerator {

  // Walkthrough-diagram master switch; also gates rendering when the model volunteers an
  // unrequested walkthrough_diagram.
  private final boolean diagramEnabled;

  // Opt-in "large PR, nothing inline" note; carries its own thresholds and off switch.
  private final LargePrNudge largePrNudge;

  private final SummaryLayout layout;

  private final SummaryRibbon ribbon;

  // Named in the instruction for clearing a double-check item, which has no thread.
  private final BotIdentity botIdentity;

  private final BrandChrome brand;

  private final MergeRiskSection mergeRisk;

  private final boolean deepLinksEnabled;

  private final boolean contextSourcesEnabled;

  /**
   * The parts of the summary that each have their own switch: the walkthrough diagram, the large-PR
   * note, the merge-risk section and the context-sources footer.
   */
  private record OptionalSections(
      boolean diagramEnabled,
      LargePrNudge largePrNudge,
      MergeRiskSection mergeRisk,
      boolean contextSourcesEnabled) {}

  @Inject
  public PrSummaryGenerator(ThrillhouseConfig config) {
    this(
        new OptionalSections(
            config.review().diagram().enabled(),
            LargePrNudge.from(config.review().largePrNudge()),
            MergeRiskSection.from(config.review().mergeRisk()),
            config.review().summaryContextSources() != null
                && config.review().summaryContextSources().enabled()),
        SummaryLayout.from(config.review().summaryCollapse()),
        new SummaryRibbon(
            config.review().summaryRibbon().enabled(),
            config.review().summaryRibbon().impactLine(),
            config.review().reviewConfidence().enabled(),
            BlockingStrictness.fromString(config.review().blockingStrictness())
                .orElse(BlockingStrictness.BALANCED),
            config.review().summaryRibbon().reviewTimeEnabled()),
        BotIdentity.from(config.github().botLogins()),
        BrandChrome.from(config),
        config.review().summaryDeepLinks() != null && config.review().summaryDeepLinks().enabled());
  }

  /** Visible for tests; the large-PR nudge stays off, matching its shipped default. */
  PrSummaryGenerator(boolean diagramEnabled) {
    this(diagramEnabled, LargePrNudge.DISABLED);
  }

  /**
   * Visible for tests: also pins the merge-risk section, off by default in the other constructors.
   */
  PrSummaryGenerator(boolean diagramEnabled, MergeRiskSection mergeRisk) {
    this(
        new OptionalSections(diagramEnabled, LargePrNudge.DISABLED, mergeRisk, false),
        new SummaryLayout(true, Set.of(), 0),
        new SummaryRibbon(true, false),
        BotIdentity.from(null),
        BrandChrome.PLAIN,
        false);
  }

  /** Visible for tests: pins the diagram switch and the large-PR nudge policy together. */
  PrSummaryGenerator(boolean diagramEnabled, LargePrNudge largePrNudge) {
    this(diagramEnabled, largePrNudge, true);
  }

  /** Visible for tests: also pins whether the long sections are folded, as they are by default. */
  PrSummaryGenerator(boolean diagramEnabled, LargePrNudge largePrNudge, boolean collapseSections) {
    this(
        diagramEnabled,
        largePrNudge,
        new SummaryLayout(collapseSections, Set.of(), 0),
        new SummaryRibbon(true, false),
        BrandChrome.PLAIN);
  }

  /** Visible for tests: pins custom {@link SummaryLayout} preferences. */
  PrSummaryGenerator(boolean diagramEnabled, LargePrNudge largePrNudge, SummaryLayout layout) {
    this(diagramEnabled, largePrNudge, layout, new SummaryRibbon(true, false), BrandChrome.PLAIN);
  }

  /** Visible for tests: also pins the ribbon, on without the impact line by default. */
  PrSummaryGenerator(boolean diagramEnabled, LargePrNudge largePrNudge, SummaryRibbon ribbon) {
    this(diagramEnabled, largePrNudge, SummaryLayout.DEFAULT, ribbon, BrandChrome.PLAIN);
  }

  /** Visible for tests: also pins the branding, plain by default in the other test constructors. */
  PrSummaryGenerator(
      boolean diagramEnabled, LargePrNudge largePrNudge, SummaryRibbon ribbon, BrandChrome brand) {
    this(diagramEnabled, largePrNudge, SummaryLayout.DEFAULT, ribbon, brand);
  }

  /** The bot's built-in logins stand in where a test pins everything else. */
  private PrSummaryGenerator(
      boolean diagramEnabled,
      LargePrNudge largePrNudge,
      SummaryLayout layout,
      SummaryRibbon ribbon,
      BrandChrome brand) {
    this(diagramEnabled, largePrNudge, layout, ribbon, brand, false);
  }

  /**
   * Visible for tests: also pins whether dashboard deep links and the reviewed commit SHA are
   * rendered in the summary footer (#1452).
   */
  PrSummaryGenerator(
      boolean diagramEnabled,
      LargePrNudge largePrNudge,
      boolean collapseSections,
      SummaryRibbon ribbon,
      boolean deepLinksEnabled) {
    this(
        diagramEnabled,
        largePrNudge,
        new SummaryLayout(collapseSections, Set.of(), 0),
        ribbon,
        BrandChrome.PLAIN,
        deepLinksEnabled);
  }

  private PrSummaryGenerator(
      boolean diagramEnabled,
      LargePrNudge largePrNudge,
      SummaryLayout layout,
      SummaryRibbon ribbon,
      BrandChrome brand,
      boolean deepLinksEnabled) {
    this(
        new OptionalSections(diagramEnabled, largePrNudge, MergeRiskSection.DISABLED, false),
        layout,
        ribbon,
        BotIdentity.from(null),
        brand,
        deepLinksEnabled);
  }

  private PrSummaryGenerator(
      OptionalSections sections,
      SummaryLayout layout,
      SummaryRibbon ribbon,
      BotIdentity botIdentity,
      BrandChrome brand,
      boolean deepLinksEnabled) {
    this.diagramEnabled = sections.diagramEnabled();
    this.largePrNudge = sections.largePrNudge();
    this.layout = layout;
    this.ribbon = ribbon;
    this.botIdentity = botIdentity;
    this.brand = brand;
    this.mergeRisk = sections.mergeRisk();
    this.contextSourcesEnabled = sections.contextSourcesEnabled();
    this.deepLinksEnabled = deepLinksEnabled;
  }

  boolean deepLinksEnabled() {
    return deepLinksEnabled;
  }

  private static final int TEASER_FILES = 3;

  /** The clean-review celebration; rendered inside the summary, never as a separate comment. */
  public static final String ZERO_ISSUES_MESSAGE =
      "Everything's coming up Thrillhouse! 🎉\n\nNo issues found in this PR.";

  /**
   * The first line of every generated summary. Doubles as the marker used to recognize a summary
   * comment the bot already posted on a PR, so a re-review never duplicates it.
   */
  public static final String SUMMARY_HEADING = "## 🤖 ThrillhouseBot PR Summary";

  /**
   * The summary heading as it is posted with the mascot icon (#1583). {@link #SUMMARY_HEADING} is
   * the same heading with the icon switched off, and what summaries posted before the icon carry.
   */
  static final String ICON_SUMMARY_HEADING = BrandChrome.DEFAULT.summaryHeading((String) null);

  /** Every form of the heading a posted summary may carry. */
  static final List<String> SUMMARY_HEADINGS = List.of(SUMMARY_HEADING, ICON_SUMMARY_HEADING);

  /**
   * Where the heading of {@code summaryMarkdown} and the blank line after it end, or {@code -1}
   * when it has no heading. The heading is not always the first line: banners may sit above it. It
   * is a whole line in either form, outside every fenced block ({@link PostedFences}): a heading a
   * block quotes is code.
   */
  static int headingEnd(String summaryMarkdown) {
    var lines = Arrays.asList(summaryMarkdown.split("\n", -1));
    var code = PostedFences.inCode(lines);
    var at = 0;
    for (int i = 0; i + 2 < lines.size(); i++) {
      var line = lines.get(i);
      if (!code.get(i) && SUMMARY_HEADINGS.contains(line) && lines.get(i + 1).isEmpty()) {
        return at + line.length() + 2;
      }
      at += line.length() + 1;
    }
    return -1;
  }

  /**
   * Invisible first line of the summary comment as posted, in the same {@code <!--
   * thrillhousebot:... -->} shape as the finding marker, so a later round can find the comment and
   * edit it in place (#868). It is written at the top because GitHub's size cap cuts the tail of an
   * over-long body, and the marker must survive that cut. The heading stays a recognizer too: a
   * summary posted before this marker existed carries only the heading.
   */
  public static final String SUMMARY_MARKER = "<!-- thrillhousebot:summary -->";

  /**
   * Upper bound on rows in the changed-files walkthrough. Keeps the comment within GitHub's size
   * budget on large PRs; any files beyond this are rolled up into a trailing "… and N more" note.
   *
   * <p>Read from {@link PrReviewPrompts#MAX_FILE_SUMMARIES} so the number of rows rendered and the
   * number of per-file summaries the prompt asks the model for cannot drift apart: a smaller prompt
   * cap would guarantee rows no response could ever fill (#536).
   */
  static final int MAX_FILE_ROWS = PrReviewPrompts.MAX_FILE_SUMMARIES;

  /**
   * Summary cell for a pure-rename row. A pure rename is excluded from AI review by design (its
   * content is unchanged, so there is nothing to review), which means the model never returns a
   * summary for it — rendering the bare "-" made that correct behavior read as a failed summary
   * (#536), so the row states the reason instead.
   */
  static final String PURE_RENAME_SUMMARY = "Pure rename — content unchanged";

  /**
   * Summary cell for a reviewed row the model returned no per-file note for. The bare "-" it
   * replaces was indistinguishable from a rendering bug: it stated nothing about why the cell was
   * empty, on exactly the rows a large PR leaves unsummarized (#547). Says so instead, for the same
   * reason {@link #PURE_RENAME_SUMMARY} does — the two cover the whole unsummarized set, one row
   * per cause. It used to go on "— no model summary for this file", which named a part of the bot a
   * reader of the summary never sees. The row is written anew each time the summary is rendered, so
   * no posted copy is carried.
   */
  static final String NO_MODEL_SUMMARY = "Not summarized";

  /** Heading of the Description vs. Implementation section when a mismatch exists. */
  static final String GAPS_HEADING = "### ⚠️ Description vs. Implementation";

  /** The heading of the criteria the description shows met by existing code (#1148). */
  static final String MET_HEADING = "### ✅ Met by existing code";

  /** The line under {@link #MET_HEADING}. */
  static final String MET_INTRO =
      "The description cites code already on the base branch for these linked-issue criteria:\n";

  /**
   * Opening of a Description vs. Implementation bullet that names a finding instead of restating it
   * (#964). The section used to say only that every mismatch "is reported as a finding below" once
   * #588 had collapsed each gap onto a finding: it named none, it was said over findings that did
   * not concern the description at all, and a description finding the summary call gave no gap for
   * was missing from the section, sometimes from Key Findings too. The section now names each such
   * finding by title and location. The carry-over skips these bullets: the finding is carried on
   * its own, and keeps the bullet listed for as long as it is open.
   */
  static final String GAP_FINDING_PREFIX = "Reported as a finding: ";

  /** A linked issue named in a finding, for the section's intro line. */
  private static final Pattern LINKED_ISSUE_MENTION = Pattern.compile("(?i)\\blinked\\s++issue\\b");

  /** Verbs after "description" that say what it asserts: "the description claims/states/says…". */
  private static final String CLAIMING_VERBS = "claim(?:s|ed)?|state[sd]?|says|said";

  /** …what it promises or implies. */
  private static final String PROMISING_VERBS = "promise[sd]?|asserts|implies|advertises";

  /** …what it describes or covers. */
  private static final String DESCRIBING_VERBS = "mentions?|describes?|lists|documents|covers";

  /** …what it leaves out: "the description omits/does not/never/leaves…". */
  private static final String DENYING_VERBS = "omit(?:s|ted)?|does\\s++not|doesn['’]t|never|leaves";

  /**
   * What marks a finding as a mismatch between the change and what the PR description or its linked
   * issue says (#964): "Description claims…", "the PR description states…", "contrary to the PR's
   * stated behavior", "the PR title says…", "the author claims…", "the linked issue asks…". One
   * pattern per shape, and the verb vocabulary in named parts, so each stays well under the regex
   * complexity bound. A finding's title and description are each matched on their own, so a shape
   * cannot be pieced together across them.
   */
  private static final List<Pattern> DESCRIPTION_CLAIMS =
      List.of(
          Pattern.compile("(?i)\\b(?:pr|pull request)(?:['’]s)?\\s++(?:description|body|title)\\b"),
          Pattern.compile(
              "(?i)\\b(?:pr|pull request|author)(?:['’]s)?\\s++"
                  + "(?:(?:state|claim|promise)s?|says|said)\\b"),
          Pattern.compile(
              "(?i)\\bdescription\\s++(?:\\w+\\s+)?(?:"
                  + CLAIMING_VERBS
                  + "|"
                  + PROMISING_VERBS
                  + "|"
                  + DESCRIBING_VERBS
                  + "|"
                  + DENYING_VERBS
                  + ")\\b"),
          Pattern.compile("(?i)\\bstated\\s++(?:behaviou?r|intent|purpose)\\b"),
          Pattern.compile(
              "(?i)\\b(?:contrary to|contradicts|inconsistent with|unlike)\\s++the\\s++"
                  + "(?:pr|pull request|description|stated)\\b"),
          LINKED_ISSUE_MENTION);

  /**
   * One changed file in the walkthrough: its path, the diff's authoritative change type, and
   * whether it is a pure rename — renamed with no content change, hence never sent to the model and
   * never carrying a model summary.
   */
  public record ChangedFile(String path, String changeType, boolean pureRename) {

    /** A row whose pure-rename status is not distinguished; treated as ordinary content change. */
    public ChangedFile(String path, String changeType) {
      this(path, changeType, false);
    }
  }

  /**
   * Deterministic summary of what a clean review inspected (#1586), built from pipeline state with
   * zero extra model calls. Every flag and count covers only checks and context sources that ran
   * and succeeded — disabled, skipped-at-ceiling, or fail-open items stay false or zero.
   */
  record CheckedScope(
      int filesReviewed,
      int pureRenames,
      int ignoredFiles,
      List<String> dimensions,
      boolean dimensionRouted,
      boolean verifierRan,
      int verifierCandidates,
      boolean secretScanRan,
      boolean iacScanRan,
      String ciGatingStatus,
      boolean staticAnalysisUsed,
      boolean ciFailureContextUsed,
      int linkedIssuesCount,
      boolean patchCoverageUsed,
      int learningsCount,
      int pathRulesCount,
      String instructionsSource,
      boolean configKeyContextUsed) {

    static final CheckedScope NONE =
        new CheckedScope(
            0, 0, 0, List.of(), false, false, 0, false, false, "", false, false, 0, false, 0, 0, "",
            false);

    CheckedScope {
      dimensions = dimensions == null ? List.of() : List.copyOf(dimensions);
      ciGatingStatus = Objects.requireNonNullElse(ciGatingStatus, "");
      instructionsSource = Objects.requireNonNullElse(instructionsSource, "");
    }

    boolean isEmpty() {
      return filesReviewed <= 0
          && pureRenames <= 0
          && ignoredFiles <= 0
          && dimensions.isEmpty()
          && !verifierRan
          && !secretScanRan
          && !iacScanRan
          && ciGatingStatus.isBlank()
          && !staticAnalysisUsed
          && !ciFailureContextUsed
          && linkedIssuesCount <= 0
          && !patchCoverageUsed
          && learningsCount <= 0
          && pathRulesCount <= 0
          && instructionsSource.isBlank()
          && !configKeyContextUsed;
    }
  }

  /**
   * What the Description vs. Implementation section is held to (#1074).
   *
   * @param claimText the PR title and description and the linked-issue section, unfenced; a finding
   *     is named under the section only when it quotes or paraphrases this text. Blank when not
   *     known, which names every description finding as before
   * @param previouslyNamed the findings the previous round's summary named under the section, as
   *     {@link #findingReference} renders them, when this round reviews the head that round
   *     reviewed; empty otherwise. A finding still open that one of them names is named again, so a
   *     re-review of the same commit does not drop it
   * @param linkedIssues the unfenced linked-issue section alone, {@code ""} when none; with one
   *     issue linked, each criterion the round states unmet gets its own line ({@link
   *     LinkedIssueCriteria}, #1093)
   * @param baseCode the code the PR description cites as already meeting a criterion; a criterion
   *     it shows met on the base branch is listed as met by existing code instead ({@link
   *     BaseCodeCitations}, #1148)
   * @param criterionVerdicts the review calls' verdicts on the linked issue's criteria; one they
   *     judge unmet gets its line ({@link LinkedIssueCriteria}, #1200)
   * @param previousFindings the findings the previous round raised, which the round's statuses
   *     number; a gap restating one the round resolved leaves the section (#1387)
   * @param addedCode the pull request's added lines, {@code ""} when not known; a gap that only
   *     says nothing shows code these lines add by name leaves the section (#1387)
   * @param records the criteria of the one linked issue that stand unmet by the verdicts given on
   *     the head under review, this round's or a stored round's ({@link
   *     LinkedIssueRecords#standing}); each gets its line while the section lists it
   * @param checked deterministic scope and checks that actually ran on this round (#1586)
   */
  record DescriptionSources(
      String claimText,
      Set<String> previouslyNamed,
      String linkedIssues,
      BaseCodeCitations baseCode,
      List<ReviewResponse.CriterionVerdict> criterionVerdicts,
      List<ReviewResponse.Finding> previousFindings,
      String addedCode,
      List<ReviewResponse.CriterionVerdict> records,
      CheckedScope checked) {

    static final DescriptionSources NONE = builder().build();

    DescriptionSources {
      claimText = claimText == null ? "" : claimText;
      previouslyNamed = Set.copyOf(previouslyNamed);
      linkedIssues = Objects.requireNonNullElse(linkedIssues, "");
      baseCode = Objects.requireNonNullElse(baseCode, BaseCodeCitations.NONE);
      criterionVerdicts = List.copyOf(Objects.requireNonNullElse(criterionVerdicts, List.of()));
      previousFindings = List.copyOf(Objects.requireNonNullElse(previousFindings, List.of()));
      addedCode = Objects.requireNonNullElse(addedCode, "");
      records = List.copyOf(Objects.requireNonNullElse(records, List.of()));
      checked = Objects.requireNonNullElse(checked, CheckedScope.NONE);
    }

    /**
     * Starts sources with nothing known: no claim text, no finding named by the previous round, no
     * linked issue, no citation, verdict, previous finding, added code or record, and no checked
     * scope. Every component has that empty value and {@link #NONE} is built from it, so none is an
     * argument here; the two verdict lists share a type and are set by name.
     */
    static Builder builder() {
      return new Builder();
    }

    /**
     * A builder holding every component of these sources, for a copy that changes some of them. A
     * component added to the record must be added here too, or a copy carries its default.
     */
    Builder toBuilder() {
      return new Builder()
          .claimText(claimText)
          .previouslyNamed(previouslyNamed)
          .linkedIssues(linkedIssues)
          .baseCode(baseCode)
          .criterionVerdicts(criterionVerdicts)
          .previousFindings(previousFindings)
          .addedCode(addedCode)
          .records(records)
          .checked(checked);
    }

    /**
     * Builds {@link DescriptionSources} by component name; see {@link DescriptionSources#builder}.
     */
    static final class Builder {
      private String claimText = "";
      private Set<String> previouslyNamed = Set.of();
      private String linkedIssues = "";
      private BaseCodeCitations baseCode = BaseCodeCitations.NONE;
      private List<ReviewResponse.CriterionVerdict> criterionVerdicts = List.of();
      private List<ReviewResponse.Finding> previousFindings = List.of();
      private String addedCode = "";
      private List<ReviewResponse.CriterionVerdict> records = List.of();
      private CheckedScope checked = CheckedScope.NONE;

      private Builder() {}

      /** A null text is read as none, as the record reads it. */
      Builder claimText(String claimText) {
        this.claimText = claimText;
        return this;
      }

      Builder previouslyNamed(Set<String> previouslyNamed) {
        this.previouslyNamed = Set.copyOf(previouslyNamed);
        return this;
      }

      Builder linkedIssues(String linkedIssues) {
        this.linkedIssues = linkedIssues;
        return this;
      }

      Builder baseCode(BaseCodeCitations baseCode) {
        this.baseCode = baseCode;
        return this;
      }

      /** A null list is read as no verdict, as the record reads it. */
      Builder criterionVerdicts(List<ReviewResponse.CriterionVerdict> criterionVerdicts) {
        this.criterionVerdicts =
            criterionVerdicts == null ? List.of() : List.copyOf(criterionVerdicts);
        return this;
      }

      /** A null list is read as no previous finding, as the record reads it. */
      Builder previousFindings(List<ReviewResponse.Finding> previousFindings) {
        this.previousFindings =
            previousFindings == null ? List.of() : List.copyOf(previousFindings);
        return this;
      }

      Builder addedCode(String addedCode) {
        this.addedCode = addedCode;
        return this;
      }

      /** A null list is read as no record, as the record reads it. */
      Builder records(List<ReviewResponse.CriterionVerdict> records) {
        this.records = records == null ? List.of() : List.copyOf(records);
        return this;
      }

      Builder checked(CheckedScope checked) {
        this.checked = checked;
        return this;
      }

      DescriptionSources build() {
        return new DescriptionSources(
            claimText,
            previouslyNamed,
            linkedIssues,
            baseCode,
            criterionVerdicts,
            previousFindings,
            addedCode,
            records,
            checked);
      }
    }

    /** These sources with {@code unmet} as the criteria the stored verdicts leave unmet. */
    DescriptionSources withRecords(List<ReviewResponse.CriterionVerdict> unmet) {
      return toBuilder().records(unmet).build();
    }

    /** These sources with the round's previous findings and the pull request's added lines. */
    DescriptionSources withRound(List<ReviewResponse.Finding> previous, String added) {
      return toBuilder().previousFindings(previous).addedCode(added).build();
    }

    /** These sources with the round's deterministic checked scope (#1586). */
    DescriptionSources withChecked(CheckedScope checkedScope) {
      return toBuilder().checked(checkedScope).build();
    }

    /** Whether {@code finding} quotes or paraphrases the claim text; always with none known. */
    boolean echoedBy(Finding finding) {
      return claimText.isBlank()
          || findingTexts(finding).anyMatch(text -> DescriptionGapScreen.echoes(text, claimText));
    }
  }

  /**
   * Upper bound on the rendered Mermaid source. A diagram larger than this is dropped rather than
   * posted: it is likely runaway or truncated output, and GitHub silently fails to render oversized
   * Mermaid blocks anyway. Comfortably fits the ~12-node diagrams the prompt asks for.
   */
  static final int MAX_DIAGRAM_CHARS = 4000;

  /**
   * Mermaid diagram-type keywords the first source line may start with. The model is asked for a
   * flowchart or sequence diagram; the wider set is accepted so a valid diagram is never dropped on
   * a technicality, while arbitrary prose (which would render as a broken block) still is.
   */
  private static final List<String> MERMAID_PREFIXES =
      List.of(
          "graph",
          "flowchart",
          "sequencediagram",
          "classdiagram",
          "statediagram",
          "erdiagram",
          "journey",
          "gantt");

  /**
   * Renders the summary comment. {@code filesChanged}/{@code additions}/{@code deletions} are
   * GitHub's authoritative PR-level totals (or the diff-derived fallback), so the "Changes
   * Overview" reflects the whole PR even when files are dropped by the ignore-glob. {@code
   * changedFiles} is the reviewable (non-ignored) file list rendered as the walkthrough table; its
   * rollup "…and N more" note is derived from {@code filesChanged} so it, too, matches the
   * authoritative total.
   */
  public String generate(
      int filesChanged,
      int additions,
      int deletions,
      List<ChangedFile> changedFiles,
      ReviewResponse.Summary aiSummary,
      ReviewResult round) {
    return generate(
        filesChanged,
        additions,
        deletions,
        changedFiles,
        new CiFailureOverview.Overview(aiSummary, ""),
        round,
        DescriptionSources.NONE);
  }

  /**
   * Core summary inputs for {@link #generate(SummaryRequest, SummaryInputs)}, keeping the method
   * within the 7-parameter limit.
   */
  public record SummaryRequest(
      int filesChanged,
      int additions,
      int deletions,
      List<ChangedFile> changedFiles,
      ReviewResponse.Summary aiSummary,
      ReviewResult round) {

    public SummaryRequest {
      changedFiles = changedFiles == null ? List.of() : List.copyOf(changedFiles);
    }
  }

  /**
   * Optional provenance, navigation and language inputs for the summary (#1452), paired with the
   * description sources so {@link #generate(SummaryRequest, SummaryInputs)} stays within the
   * 7-parameter limit.
   *
   * @param descriptionSources what the Description vs. Implementation section is held to
   * @param sessionUrl public dashboard URL for the review session, or {@code null} / blank when
   *     unavailable
   * @param commitSha reviewed head commit SHA, or {@code null} / blank when unavailable
   * @param reviewLanguage configured language for the review and summary prose
   * @param purposePaths all changed paths, including files omitted from the rendered rows
   * @param contextSources what the context-sources footer lists (#1451), or {@code null} for none
   */
  public record SummaryInputs(
      DescriptionSources descriptionSources,
      String sessionUrl,
      String commitSha,
      String ciSentences,
      String reviewLanguage,
      List<String> purposePaths,
      ContextSourcesFooter.ContextSources contextSources) {

    public static final SummaryInputs NONE =
        new SummaryInputs(
            DescriptionSources.NONE, null, null, "", ReviewLanguage.ENGLISH, List.of());

    public SummaryInputs {
      descriptionSources = Objects.requireNonNullElse(descriptionSources, DescriptionSources.NONE);
      ciSentences = Objects.requireNonNullElse(ciSentences, "");
      reviewLanguage = Objects.requireNonNullElse(reviewLanguage, ReviewLanguage.ENGLISH);
      purposePaths = purposePaths == null ? List.of() : List.copyOf(purposePaths);
    }

    /** Inputs with nothing for the context-sources footer to list. */
    public SummaryInputs(
        DescriptionSources descriptionSources,
        String sessionUrl,
        String commitSha,
        String ciSentences,
        String reviewLanguage,
        List<String> purposePaths) {
      this(
          descriptionSources,
          sessionUrl,
          commitSha,
          ciSentences,
          reviewLanguage,
          purposePaths,
          null);
    }

    /** Inputs with a configured prose language but no separate changed-path listing. */
    public SummaryInputs(
        DescriptionSources descriptionSources,
        String sessionUrl,
        String commitSha,
        String ciSentences,
        String reviewLanguage) {
      this(descriptionSources, sessionUrl, commitSha, ciSentences, reviewLanguage, List.of());
    }

    /** Inputs without an explicit review language keep the default English behavior. */
    public SummaryInputs(
        DescriptionSources descriptionSources,
        String sessionUrl,
        String commitSha,
        String ciSentences) {
      this(descriptionSources, sessionUrl, commitSha, ciSentences, ReviewLanguage.ENGLISH);
    }

    /** Inputs carrying only footer deep links, with no description sources. */
    public SummaryInputs(String sessionUrl, String commitSha) {
      this(DescriptionSources.NONE, sessionUrl, commitSha, "", ReviewLanguage.ENGLISH);
    }
  }

  /**
   * {@link #generate(int, int, int, List, ReviewResponse.Summary, ReviewResult)}, with the
   * Description vs. Implementation section held to {@code sources} (#1074) and the summary taken
   * from {@code overview}: its sentences on the failing CI checks are written after the purpose
   * paragraph as they are: they are the bot's own text, with every name in them already a posted
   * name, and are empty when there are none.
   */
  public String generate(
      int filesChanged,
      int additions,
      int deletions,
      List<ChangedFile> changedFiles,
      CiFailureOverview.Overview overview,
      ReviewResult round,
      DescriptionSources sources) {
    return generate(
        new SummaryRequest(
            filesChanged, additions, deletions, changedFiles, overview.summary(), round),
        new SummaryInputs(sources, null, null, overview.ciSentences()));
  }

  /**
   * {@link #generate(int, int, int, List, ReviewResponse.Summary, ReviewResult)}, with description
   * sources and optional dashboard deep-link / commit metadata (#1452).
   */
  public String generate(SummaryRequest request, SummaryInputs inputs) {
    var filesChanged = request.filesChanged();
    var additions = request.additions();
    var deletions = request.deletions();
    var changedFiles = request.changedFiles();
    var aiSummary = request.aiSummary();
    var round = request.round();
    var effectiveInputs = inputs == null ? SummaryInputs.NONE : inputs;
    var sources = effectiveInputs.descriptionSources();
    var ciSentences = effectiveInputs.ciSentences();
    // The nudge keys off this round (see LargePrNudge) and stays off while an earlier finding is
    // open (#933); every other section describes the pull request as it stands, earlier rounds'
    // open findings included (#917).
    var state = currentState(round, ribbon.strictness());
    var result = state.result();
    var carried = state.carried();
    var sb = new StringBuilder();
    sb.append(brand.summaryHeading((String) null)).append("\n\n");
    var underHeading = sb.length();

    // One observation must be published once. The findings are the most specific surface, so a
    // description-gap bullet — or a walkthrough clause appended after the row's file summary —
    // that only restates one of them is collapsed away before anything is rendered (#588). A gap
    // gives way only to a finding the section names in its place (#1205).
    var surfaces =
        SummarySurfaceDeduplicator.collapse(
            descriptionGaps(aiSummary),
            summariesByPath(aiSummary),
            result.findings(),
            sources::echoedBy);

    // #1093: every criterion of the one linked issue the round states unmet gets its own line; a
    // line pointing at a finding takes the place of that finding's bullet.
    // #1200: a criterion the review of the diff judged met leaves the list, carried or not.
    var rendered =
        LinkedIssueCriteria.withoutMet(
            backedByFindings(
                unanswered(surfaces.descriptionGaps(), round, sources), result.findings()),
            sources.linkedIssues(),
            sources.criterionVerdicts());
    var criteria =
        LinkedIssueCriteria.unmet(
            sources.linkedIssues(),
            rendered,
            result.findings(),
            aiSummary == null ? null : aiSummary.prPurpose(),
            summariesByPath(aiSummary),
            sources.criterionVerdicts(),
            sources.records());
    var gaps = new ArrayList<>(rendered);
    // A gap stating a criterion a record stands for gives way to the record's line.
    gaps.removeAll(criteria.replaced());
    gaps.addAll(criteria.lines());
    // #1148: a criterion the description shows met by code already on the base branch.
    var split = sources.baseCode().split(gaps);
    var gapFindings =
        descriptionFindings(surfaces.gapFindings(), result.findings(), sources).stream()
            .filter(f -> !criteria.pointed().contains(f))
            .toList();
    var purposePaths =
        effectiveInputs.purposePaths().isEmpty()
            ? changedPaths(changedFiles)
            : effectiveInputs.purposePaths();
    var screened =
        PurposeConformity.screen(
            aiSummary,
            !split.unmet().isEmpty() || !gapFindings.isEmpty(),
            purposePaths,
            effectiveInputs.reviewLanguage());
    appendPrPurpose(sb, postedPurpose(aiSummary, screened, purposePaths), ciSentences);
    sb.insert(
        underHeading,
        ribbon.render(
            new SummaryRibbon.Facts(
                round,
                state,
                split.unmet().size() + gapFindings.size(),
                changedFiles,
                largePrNudge.overThreshold(filesChanged, additions, deletions),
                screened == null ? null : screened.prPurpose(),
                new SummaryRibbon.DiffSize(
                    filesChanged, Math.max(0, additions) + Math.max(0, deletions)))));
    appendDescriptionGaps(sb, split.unmet(), gapFindings, criteria.records());
    appendMetByExistingCode(sb, split.met());
    appendWalkthroughDiagram(sb, aiSummary);

    sb.append("### Changes Overview\n");
    openFold(
        sb,
        layout.collapseSections(),
        SummaryLayout.Section.CHANGES_OVERVIEW,
        fileCount(filesChanged)
            + ", "
            + signed('+', additions)
            + " / "
            + signed('-', deletions)
            + " lines");
    sb.append("- **Files changed:** ").append(filesChanged).append("\n");
    sb.append("- **Lines added:** ").append(signed('+', additions)).append("\n");
    sb.append("- **Lines removed:** ").append(signed('-', deletions)).append("\n");
    closeFold(sb, layout.collapseSections());
    sb.append("\n");

    appendChangedFiles(sb, filesChanged, changedFiles, surfaces.fileSummaries());

    var foldRisk = layout.collapseSections() && result.criticalCount() + result.highCount() == 0;
    sb.append("### Risk Assessment\n");
    openFold(
        sb,
        foldRisk,
        SummaryLayout.Section.RISK_ASSESSMENT,
        "%d critical, %d high, %d medium, %d low"
            .formatted(
                result.criticalCount(),
                result.highCount(),
                result.mediumCount(),
                result.lowCount()));
    sb.append("| Risk | Count |\n");
    sb.append("|------|-------|\n");
    sb.append("| 🔴 Critical | ").append(result.criticalCount()).append(" |\n");
    sb.append("| 🟠 High | ").append(result.highCount()).append(" |\n");
    sb.append("| 🟡 Medium | ").append(result.mediumCount()).append(" |\n");
    sb.append("| 🔵 Low | ").append(result.lowCount()).append(" |\n");
    closeFold(sb, foldRisk);
    sb.append("\n");
    if (!carried.isEmpty()) {
      sb.append(carriedCountNote(carried.size()));
    }
    mergeRisk.render(additions, deletions, changedFiles, result).ifPresent(sb::append);

    appendPreviousFindings(sb, result);
    if (ClosedThisRound.any(round, sources.previousFindings())) {
      sb.append(ClosedThisRound.ANCHOR);
    }
    appendFindingsOrCelebration(sb, result, carried, changedFiles, sources);
    appendDoubleCheckFindings(sb, result, carried, botIdentity);
    // After the findings sections so the note can refer back to them, and so a reader meets the
    // celebration (or the double-check list) before the caveat about how much to trust it.
    largePrNudge.render(filesChanged, additions, deletions, round).ifPresent(sb::append);
    appendMarkedWhenHeld(sb, result, CiSummarySections.CHECKS, ciChecksText(result));

    sb.append(ReadBackMarkers.FOOTER).append('\n');
    appendFooter(sb, effectiveInputs);
    if (contextSourcesEnabled) {
      ContextSourcesFooter.render(effectiveInputs.contextSources(), round)
          .ifPresent(footer -> sb.append('\n').append(footer));
    }

    return sb.toString();
  }

  private void appendFooter(StringBuilder sb, SummaryInputs inputs) {
    var segments = new ArrayList<String>();
    segments.add("Reply with `/review` to re-run");
    if (deepLinksEnabled) {
      if (inputs.sessionUrl() != null && !inputs.sessionUrl().isBlank()) {
        segments.add("[View session](" + inputs.sessionUrl().strip() + ")");
      }
      var shortSha = shortSha(inputs.commitSha());
      if (shortSha != null) {
        segments.add("Last reviewed commit: `" + shortSha + "`");
      }
    }
    sb.append("---\n");
    sb.append(brand.summaryFooter(botIdentity, segments)).append('\n');
  }

  private static String shortSha(String commitSha) {
    if (commitSha == null) {
      return null;
    }
    var trimmed = commitSha.strip();
    if (trimmed.isEmpty()) {
      return null;
    }
    return trimmed.length() > 7 ? trimmed.substring(0, 7) : trimmed;
  }

  /**
   * What the summary renders: {@code result}, whose findings and risk counts cover the pull request
   * as it stands, and {@code carried}, the entries among them that are open since an earlier review
   * (by identity, so a carried finding is told apart from an equal new one). {@code carried} has
   * exactly one entry per earlier finding still open, so the "including N" line always equals the
   * still-open set the "Still present" count is taken over.
   */
  record CurrentState(ReviewResult result, Set<Finding> carried) {

    /**
     * The entries this round raised that are not open since an earlier review: the round's new
     * findings, as the delta section and the check run count them (#1199).
     */
    List<Finding> newFindings() {
      return result.findings().stream().filter(f -> !carried.contains(f)).toList();
    }
  }

  /**
   * The result the summary renders: this round's findings followed by the earlier rounds' findings
   * still open, with the risk counts taken over both. The summary comment is edited in place every
   * round (#868) and nothing from the earlier render survives the edit, so a render of this round
   * alone read "Critical 0" over a pull request with a critical finding still open, while the same
   * comment's status table counted it as still present (#917). The counts and lists are merged
   * here, deterministically, rather than asked of the summary call, so its input stays this round's
   * findings. {@code round} is returned as-is when nothing earlier is open.
   *
   * <p>Every still-open finding is listed; none is dropped for resembling another (#934). The only
   * fold is the same finding raised again by this round — the same file, line and title ({@link
   * #reRaises}) — which is listed once, as the round's entry, marked as open since an earlier
   * review, and at the grade of one of its two copies. Each round finding absorbs at most one
   * earlier one, so the carried count cannot fall below the still-open set. The fold itself is
   * {@link WeighedFindings#fold}, which the verdict is computed over too, and the grade a folded
   * entry is listed at follows {@code strictness}, the mode the verdict was computed under.
   */
  static CurrentState currentState(ReviewResult round, BlockingStrictness strictness) {
    var open = round.openPreviousFindings();
    if (open.isEmpty()) {
      return new CurrentState(round, Set.of());
    }
    var folded = WeighedFindings.fold(round.findings(), open, strictness);
    var findings = folded.findings();
    var carried = folded.carried();
    var counts = new EnumMap<RiskLevel, Integer>(RiskLevel.class);
    for (Finding f : findings) {
      counts.merge(f.risk(), 1, Integer::sum);
    }
    var highest = findings.stream().map(Finding::risk).min(Comparator.naturalOrder()).orElse(null);
    var result =
        round.toBuilder()
            .findings(findings)
            .criticalCount(counts.getOrDefault(RiskLevel.CRITICAL, 0))
            .highCount(counts.getOrDefault(RiskLevel.HIGH, 0))
            .mediumCount(counts.getOrDefault(RiskLevel.MEDIUM, 0))
            .lowCount(counts.getOrDefault(RiskLevel.LOW, 0))
            .highestRisk(highest)
            .openPreviousFindings(open)
            .build();
    return new CurrentState(result, carried);
  }

  /**
   * The findings {@code round} raised that are not open since an earlier review, as {@link
   * CurrentState#newFindings()} gives them. Which findings those are does not depend on the
   * blocking mode, only the grade a folded entry is listed at does, so this takes none.
   */
  static List<Finding> newFindings(ReviewResult round) {
    return currentState(round, BlockingStrictness.BALANCED).newFindings();
  }

  /**
   * Whether a round's finding is an earlier finding raised again, by identity: the same file, the
   * same line and the same title (ignoring case and surrounding space). Deliberately not the
   * tolerant {@link FollowUpAnalyzer#isSameFinding}: two distinct findings a line apart, or a
   * critical whose text overlaps a low, read as alike to it, and folding them dropped an open
   * finding from the summary (#934). A reworded or drifted re-raise is listed as its own entry,
   * which is what it is on the pull request: a second open thread. A finding with no title has
   * nothing to match on and is never folded.
   */
  static boolean reRaises(Finding raised, Finding earlier) {
    return raised.line() == earlier.line()
        && FilePaths.same(raised.file(), earlier.file())
        && raised.title() != null
        && earlier.title() != null
        && !raised.title().isBlank()
        && raised.title().strip().equalsIgnoreCase(earlier.title().strip());
  }

  /**
   * The line closing Key Findings when the cap left findings out (#964), so the list does not read
   * as every finding there is.
   */
  static String keyFindingsMoreLine(int leftOut) {
    return "- _…and "
        + leftOut
        + " more finding"
        + (leftOut == 1 ? "" : "s")
        + ", each on its own review thread._\n";
  }

  /** Suffix on a Key Findings or double-check bullet for a finding raised by an earlier review. */
  static final String CARRIED_NOTE = "_(open since an earlier review)_";

  /** The line under the Risk Assessment table saying how many of its findings are carried. */
  static String carriedCountNote(int carried) {
    return "_Counts every finding still open on this pull request, including "
        + carried
        + (carried == 1 ? " finding" : " findings")
        + " raised by an earlier review._\n\n";
  }

  private void appendPreviousFindings(StringBuilder sb, ReviewResult result) {
    // #1319: the counts the delta section and the check run read, each defect once.
    var resolved = result.resolvedPreviousCount();
    var unresolved = result.unresolvedPreviousCount();
    var justified = result.justifiedPreviousCount();
    var superseded = result.supersededPreviousCount();
    // Every row counts what this round did, so declines of earlier rounds alone leave nothing.
    if (resolved + unresolved + justified + superseded == 0) {
      return;
    }
    sb.append("### Previous Findings Status\n");
    var counts = new StringBuilder("Earlier rounds: ");
    counts.append(resolved).append(" resolved · ").append(unresolved).append(" open");
    if (justified > 0) {
      counts.append(" · ").append(justified).append(" justified");
    }
    if (superseded > 0) {
      counts.append(" · ").append(superseded).append(" superseded");
    }
    openFold(
        sb, layout.collapseSections(), SummaryLayout.Section.PREVIOUS_FINDINGS, counts.toString());
    sb.append("| Status | Count |\n");
    sb.append("|--------|-------|\n");
    sb.append("| ✅ Resolved | ").append(resolved).append(" |\n");
    sb.append("| ⚠️ Still present | ").append(unresolved).append(" |\n");
    sb.append("| 💬 Justified | ").append(justified).append(" |\n");
    if (superseded > 0) {
      sb.append("| 🗂️ Superseded (targeted code left the diff) | ")
          .append(superseded)
          .append(" |\n");
    }
    closeFold(sb, layout.collapseSections());
    sb.append("\n");
  }

  /**
   * Folds what follows behind {@code label}, up to {@link #closeFold}. The blank line lets GitHub
   * render the markdown inside the block.
   */
  private void openFold(
      StringBuilder sb, boolean fold, SummaryLayout.Section section, String label) {
    if (fold) {
      sb.append(layout.isOpen(section) ? "<details open>\n<summary>" : "<details>\n<summary>")
          .append(label)
          .append("</summary>\n\n");
    }
  }

  private static void closeFold(StringBuilder sb, boolean fold) {
    if (fold) {
      sb.append("\n</details>\n");
    }
  }

  private void appendFindingsOrCelebration(
      StringBuilder sb,
      ReviewResult result,
      Set<Finding> carried,
      List<ChangedFile> changedFiles,
      DescriptionSources sources) {
    if (result.hasIssues()) {
      appendKeyFindings(
          sb, result, new WeighedFindings(result.findings(), carried, ribbon.strictness()));
    } else if (hasNoUnresolvedPrevious(result)) {
      if (result.ciHoldsApproval()) {
        appendMarkedWhenHeld(sb, result, CiSummarySections.HOLD, ciHoldText(result));
      } else if (result.truncated()) {
        sb.append(
            "No new issues found in the reviewed portion of this PR — but the diff was too large to review in full, so this is a partial review.\n\n");
      } else if (result.priorRoundsUnreadable()) {
        sb.append("No new issues found in this round.\n\n");
      } else {
        sb.append(ZERO_ISSUES_MESSAGE).append("\n\n");
        appendWhatWasChecked(sb, result, changedFiles, sources.checked());
      }
    }
  }

  /**
   * Collapsed deterministic audit list on a clean pass (#1586): omitted whenever any file gap,
   * summary degradation, fail-open verification, or failing CI check occurred.
   */
  private void appendWhatWasChecked(
      StringBuilder sb,
      ReviewResult result,
      List<ChangedFile> changedFiles,
      CheckedScope explicit) {
    if (result.truncation().hasFileGaps()
        || result.truncation().summaryDegradation() != SummaryDegradation.NONE
        || result.truncation().verification().disclosed()
        || hasFailingCi(result)) {
      return;
    }
    var checked = resolveCheckedScope(changedFiles, explicit);
    if (checked.isEmpty()) {
      return;
    }
    if (layout.collapseSections()) {
      openFold(sb, true, SummaryLayout.Section.WHAT_CHECKED, "What was checked");
    } else {
      sb.append("### What was checked\n");
    }
    appendCheckedFilesLine(sb, checked);
    appendCheckedDimensionsLine(sb, checked);
    appendCheckedPassesLine(sb, checked);
    appendCheckedContextLine(sb, checked);
    if (layout.collapseSections()) {
      sb.append("\n</details>\n\n");
    } else {
      sb.append('\n');
    }
  }

  private static boolean hasFailingCi(ReviewResult result) {
    return result.offendingCiChecks().stream().anyMatch(ReviewResult.CiCheck::isFailing);
  }

  static CheckedScope resolveCheckedScope(List<ChangedFile> changedFiles, CheckedScope explicit) {
    if (explicit != null && !explicit.isEmpty()) {
      return explicit;
    }
    if (changedFiles == null || changedFiles.isEmpty()) {
      return CheckedScope.NONE;
    }
    int pureRenames = (int) changedFiles.stream().filter(ChangedFile::pureRename).count();
    int reviewed = changedFiles.size() - pureRenames;
    return new CheckedScope(
        reviewed,
        pureRenames,
        0,
        List.of(),
        false,
        false,
        0,
        false,
        false,
        "",
        false,
        false,
        0,
        false,
        0,
        0,
        "",
        false);
  }

  private static void appendCheckedFilesLine(StringBuilder sb, CheckedScope checked) {
    if (checked.filesReviewed() <= 0 && checked.pureRenames() <= 0 && checked.ignoredFiles() <= 0) {
      return;
    }
    sb.append("- **Files reviewed:** ").append(fileCount(checked.filesReviewed()));
    var excluded = new ArrayList<String>(2);
    if (checked.pureRenames() > 0) {
      excluded.add(
          checked.pureRenames() + (checked.pureRenames() == 1 ? " pure rename" : " pure renames"));
    }
    if (checked.ignoredFiles() > 0) {
      excluded.add(
          checked.ignoredFiles()
              + (checked.ignoredFiles() == 1 ? " ignored file" : " ignored files"));
    }
    if (!excluded.isEmpty()) {
      sb.append(" (").append(String.join(", ", excluded)).append(')');
    }
    sb.append('\n');
  }

  private static void appendCheckedDimensionsLine(StringBuilder sb, CheckedScope checked) {
    if (checked.dimensions().isEmpty()) {
      return;
    }
    sb.append("- **Review dimensions:** ");
    if (checked.dimensionRouted()) {
      sb.append(checked.dimensions().size())
          .append(" of ")
          .append(ReviewDimension.values().length)
          .append(" routed (")
          .append(
              checked.dimensions().stream()
                  .map(MarkdownSafe::codeSpan)
                  .collect(Collectors.joining(", ")))
          .append(')');
    } else {
      sb.append("standard full suite (").append(checked.dimensions().size()).append(" dimensions)");
    }
    sb.append('\n');
  }

  private static void appendCheckedPassesLine(StringBuilder sb, CheckedScope checked) {
    var checks = new ArrayList<String>();
    if (checked.verifierRan()) {
      checks.add(
          "second-pass finding verifier ("
              + checked.verifierCandidates()
              + (checked.verifierCandidates() == 1 ? " candidate" : " candidates")
              + " screened)");
    }
    if (checked.secretScanRan()) {
      checks.add("secret scan");
    }
    if (checked.iacScanRan()) {
      checks.add("IaC scan");
    }
    if (!checked.ciGatingStatus().isBlank()) {
      checks.add("CI status gate (" + MarkdownSafe.inline(checked.ciGatingStatus()) + ")");
    }
    if (!checks.isEmpty()) {
      sb.append("- **Checks:** ").append(String.join(", ", checks)).append('\n');
    }
  }

  private static void appendCheckedContextLine(StringBuilder sb, CheckedScope checked) {
    var sources = new ArrayList<String>();
    if (checked.linkedIssuesCount() > 0) {
      sources.add(
          checked.linkedIssuesCount()
              + (checked.linkedIssuesCount() == 1 ? " linked issue" : " linked issues"));
    }
    if (checked.patchCoverageUsed()) {
      sources.add("patch coverage");
    }
    if (checked.staticAnalysisUsed()) {
      sources.add("static-analysis annotations");
    }
    if (checked.ciFailureContextUsed()) {
      sources.add("CI failure context");
    }
    if (checked.learningsCount() > 0) {
      sources.add("repository learnings (" + checked.learningsCount() + " recalled)");
    }
    if (checked.pathRulesCount() > 0) {
      sources.add(
          "path-scoped rules ("
              + checked.pathRulesCount()
              + (checked.pathRulesCount() == 1 ? " scope" : " scopes")
              + ")");
    }
    if (!checked.instructionsSource().isBlank()) {
      // A path the bot did not write, posted as a name.
      sources.add(
          "repository instructions (" + MarkdownSafe.codeSpan(checked.instructionsSource()) + ")");
    }
    if (checked.configKeyContextUsed()) {
      sources.add("config-key documentation cross-check");
    }
    if (!sources.isEmpty()) {
      sb.append("- **Context sources:** ").append(String.join(", ", sources)).append('\n');
    }
  }

  /**
   * The Key Findings list: the highest-ranked findings that post inline, then a line counting what
   * the cap left out (#964). Nothing when no finding posts inline. A critical or high finding that
   * does not block says so on its row.
   */
  private static void appendKeyFindings(
      StringBuilder sb, ReviewResult result, WeighedFindings open) {
    var carried = open.carried();
    var keyFindings = result.keyFindings(carried::contains);
    if (keyFindings.isEmpty()) {
      return;
    }
    sb.append("### Key Findings\n");
    for (Finding f : keyFindings) {
      // Model-supplied title/path: flatten and neutralize break-outs (a newline, a "```", or a
      // "</details>" in the title must not escape the bullet or the summary's <details> blocks).
      sb.append("- **")
          .append(f.risk().name())
          .append(":** ")
          .append(MarkdownSafe.inline(f.title()))
          .append(" (")
          .append(ClosedFindingNames.locator(f.file(), f.line()))
          .append(")")
          .append(SummaryRibbon.notBlockingNote(f, open));
      if (carried.contains(f)) {
        sb.append(" ").append(CARRIED_NOTE);
      }
      sb.append("\n");
    }
    var leftOut = result.keyFindingsLeftOut();
    if (leftOut > 0) {
      sb.append(keyFindingsMoreLine(leftOut));
    }
    sb.append("\n");
  }

  /**
   * Collapsed section for low-confidence medium/low findings that were withheld from inline
   * threads. Keeps the signal visible and clearly non-blocking without opening a review thread that
   * maintainers must triage and resolve.
   *
   * <p>A bullet that says what an inline finding already says is cross-referenced to it. This list
   * never passed through the deduplicator — {@code collapse} weighs the gap bullets and walkthrough
   * rows against the findings and stops there — so one defect reported both inline and here read as
   * two independent defects, which is exactly the repetition-reads-as-severity failure the
   * deduplicator exists to prevent (#639). The bullet is annotated instead of dropped because it is
   * the finding's only rendered surface: it is the one place the {@code path:line} a maintainer
   * needs to clear it from the PR conversation is printed (#548). The list ends with the comment
   * that clears one, since none of its items has a thread to reply on.
   */
  private void appendDoubleCheckFindings(
      StringBuilder sb, ReviewResult result, Set<Finding> carried, BotIdentity botIdentity) {
    var findings = result.doubleCheckFindings();
    if (findings.isEmpty()) {
      return;
    }
    var inline = result.findings().stream().filter(Finding::postsInline).toList();
    sb.append("### Things to double-check\n");
    sb.append(
        layout.isOpen(SummaryLayout.Section.DOUBLE_CHECK) ? "<details open>\n" : "<details>\n");
    sb.append("<summary>")
        .append(findings.size())
        .append(" lower-confidence finding")
        .append(findings.size() == 1 ? "" : "s")
        .append("</summary>\n\n");
    for (Finding f : findings) {
      // By construction these findings are confidence LOW, so the disclaimer is always present.
      // Model-supplied title/path is flattened and its break-outs neutralized so an embedded
      // newline, "```", or "</details>" cannot escape this bullet or the enclosing <details>.
      sb.append("- **")
          .append(f.risk().name())
          .append(":** ")
          .append(MarkdownSafe.inline(f.title()))
          .append(" (")
          .append(ClosedFindingNames.locator(f.file(), f.line()))
          .append(") ")
          .append(SuggestionFormatter.confidenceDisclaimer(Confidence.LOW));
      if (carried.contains(f)) {
        sb.append(" ").append(CARRIED_NOTE);
      }
      SummarySurfaceDeduplicator.restatedBy(f, inline)
          .ifPresent(published -> sb.append(" ").append(sameIssueNote(published)));
      sb.append("\n");
    }
    sb.append('\n').append(OpenFindingNames.clearingInstruction(botIdentity)).append('\n');
    sb.append("\n</details>\n\n");
  }

  /** Opening of the cross-reference appended to a double-check bullet that restates a finding. */
  static final String SAME_ISSUE_PREFIX = "_Same issue as the inline finding on ";

  /**
   * The cross-reference naming the inline finding a double-check bullet restates, by the locator
   * that finding's own row and review thread carry, so a reader can see the two are one defect.
   */
  private static String sameIssueNote(Finding published) {
    return SAME_ISSUE_PREFIX
        + ClosedFindingNames.locator(published.file(), published.line())
        + "._";
  }

  /**
   * Renders the celebration-replacement line when CI holds approval (optionally alongside a
   * truncated diff). The two CI holds read differently: an offending check is pending/failing, so
   * it is phrased as CI "not confirmed green" — with neutral "CI"/"required CI" wording per whether
   * the required set was resolved. An unreadable source is NOT a not-green result — it could not be
   * read — so it gets "could not be read" wording, matching {@code
   * VerdictBuilder.checkSummaryForResult} and the "CI Status Unavailable" section rather than
   * misreporting an unread status as failing. Both callers, the summary's own render and {@link
   * CiSummarySections#refresh} for a hold that still stands, pass a result for which {@link
   * ReviewResult#ciHoldsApproval} is true, so no offending check implies the hold is an unreadable
   * source.
   */
  static String ciHoldText(ReviewResult result) {
    var sb = new StringBuilder();
    appendCiHold(sb, result);
    return sb.toString();
  }

  /** Marks the section when the hold can be released later, so that release can rewrite it. */
  private static void appendMarkedWhenHeld(
      StringBuilder sb, ReviewResult result, String section, String text) {
    sb.append(result.heldOnCiOnly() ? CiSummarySections.wrap(section, text) : text);
  }

  private static void appendCiHold(StringBuilder sb, ReviewResult result) {
    boolean offending = !result.offendingCiChecks().isEmpty();
    boolean truncated = result.truncated();
    String ciPhrase = result.requiredContextsKnown() ? "required CI" : "CI";
    if (offending && truncated) {
      sb.append(
              "No new issues found in the reviewed portion of this PR, but it cannot be approved: ")
          .append(ciPhrase)
          .append(
              " is not confirmed green, and the diff was too large to review in full (a partial review).\n\n");
    } else if (offending) {
      sb.append("No new issues found in this PR, but the review cannot be approved until ")
          .append(ciPhrase)
          .append(" is confirmed green.\n\n");
    } else if (truncated) {
      sb.append(
          "No new issues found in the reviewed portion of this PR, but it cannot be approved: the CI status could not be read, and the diff was too large to review in full (a partial review).\n\n");
    } else {
      sb.append(
          "No new issues found in this PR, but the CI status could not be read, so the review cannot be approved until it can be confirmed.\n\n");
    }
  }

  static String ciChecksText(ReviewResult result) {
    var sb = new StringBuilder();
    appendOffendingCiChecks(sb, result);
    appendUnreadableCiStatus(sb, result);
    return sb.toString();
  }

  private static void appendOffendingCiChecks(StringBuilder sb, ReviewResult result) {
    if (result.offendingCiChecks().isEmpty()) {
      return;
    }
    if (result.requiredContextsKnown()) {
      sb.append("### ⚠️ Required CI Checks Status\n");
      sb.append("Some required checks are still pending or have failed:\n\n");
    } else {
      sb.append("### ⚠️ CI Checks Status\n");
      sb.append("Some checks are still pending or have failed:\n\n");
    }
    sb.append("| Check | Type | Status | Detail |\n");
    sb.append("|-------|------|--------|--------|\n");
    for (var check : result.offendingCiChecks()) {
      String statusEmoji = check.isFailing() ? "❌ Failed" : "⏳ Pending";
      String detail = check.conclusion() != null ? check.conclusion() : "-";
      sb.append("| ")
          .append(check.postedName())
          .append(" | ")
          .append(MarkdownSafe.proseCell(check.type()))
          .append(" | ")
          .append(statusEmoji)
          .append(" | ")
          .append(MarkdownSafe.proseCell(detail))
          .append(" |\n");
    }
    sb.append("\n");
  }

  private static void appendUnreadableCiStatus(StringBuilder sb, ReviewResult result) {
    if (!result.ciUnreadable()) {
      return;
    }
    sb.append("### ⚠️ CI Status Unavailable\n");
    if (result.reviewState() == ReviewState.APPROVE) {
      sb.append(
          """
          The CI status could not be read from GitHub. Approval was still posted because CI \
          gating is not strict — verify CI separately if needed.

          """);
    } else {
      sb.append(
          """
          The CI status could not be read from GitHub, so approval is held until it can be \
          confirmed.

          """);
    }
  }

  /** A clean review celebrates only when nothing from earlier rounds is still unresolved. */
  private static boolean hasNoUnresolvedPrevious(ReviewResult result) {
    // The record constructor guarantees a non-null status list
    return result.previousStatuses().stream()
        .noneMatch(s -> "unresolved".equalsIgnoreCase(s.status()));
  }

  /**
   * The purpose the section posts: when {@link PurposeConformity} cut the whole purpose of {@code
   * aiSummary}, a lead computed from {@code paths} ({@link PurposeLead#standingAlone}, #1844), and
   * what {@code screened} holds otherwise. Only the section gets that lead: the ribbon's excerpt
   * reads {@code screened}, which has no purpose left.
   */
  private static String postedPurpose(
      ReviewResponse.Summary aiSummary, ReviewResponse.Summary screened, List<String> paths) {
    if (aiSummary == null) {
      return "";
    }
    var emptied = !isBlank(aiSummary.prPurpose()) && isBlank(screened.prPurpose());
    return emptied ? PurposeLead.standingAlone(paths) : screened.prPurpose();
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }

  /**
   * The purpose paragraph: {@code purpose} ({@link #postedPurpose}), escaped as prose, then {@code
   * ciSentences} as they are. The two are told apart by where they come from, never by their words,
   * since a purpose can hold the sentences' opening words itself. The ribbon's excerpt is never
   * given the CI sentences.
   */
  private static void appendPrPurpose(StringBuilder sb, String purpose, String ciSentences) {
    var paragraph = (MarkdownSafe.proseLine(purpose) + " " + ciSentences).strip();
    if (paragraph.isEmpty()) {
      return;
    }
    sb.append("### What this PR does\n");
    sb.append(paragraph).append("\n\n");
  }

  /** The paths of {@code changedFiles}; none when the caller had no list of them to render. */
  static List<String> changedPaths(List<ChangedFile> changedFiles) {
    return changedFiles == null ? List.of() : changedFiles.stream().map(ChangedFile::path).toList();
  }

  /**
   * {@code gaps} less the ones the code already answers (#1387): a gap restating a finding the
   * round resolved ({@link DescriptionGapCarryover#withoutResolved}), and one that only says
   * nothing shows code the pull request adds by name ({@link
   * DescriptionGapScreen#withoutAnsweredByDiff}). The next round carries only what is rendered, so
   * neither is carried either.
   */
  private static List<String> unanswered(
      List<String> gaps, ReviewResult round, DescriptionSources sources) {
    var resolved =
        ClosedFindingNames.closed(round, sources.previousFindings(), ClosedFindingNames.RESOLVED);
    return DescriptionGapScreen.withoutAnsweredByDiff(
        DescriptionGapCarryover.withoutResolved(gaps, resolved), sources.addedCode());
  }

  /** The model's non-blank description gaps; empty when there is no summary to read them from. */
  private static List<String> descriptionGaps(ReviewResponse.Summary aiSummary) {
    if (aiSummary == null) {
      return List.of();
    }
    // List.copyOf in the Summary constructor guarantees no null elements
    return aiSummary.descriptionGaps().stream().filter(g -> !g.isBlank()).toList();
  }

  /**
   * {@code gaps} less every gap that credits its claim to a review pass or a finding ({@link
   * DescriptionGapScreen#creditsReview}) while none of {@code findings}, the pull request's open
   * set, states it (#1127). On #1124 a bullet said "a review pass flags" a claim no posted finding
   * made, and an approving re-review of the same commit kept it. The next round carries only what
   * is rendered, so a gap dropped here is not carried either.
   */
  static List<String> backedByFindings(List<String> gaps, List<Finding> findings) {
    // The findings' claims are built once, on the first credited gap, for every credited gap.
    List<SummarySurfaceDeduplicator.Claim> claims = null;
    var kept = new ArrayList<String>(gaps.size());
    for (var gap : gaps) {
      if (DescriptionGapScreen.creditsReview(gap)) {
        if (claims == null) {
          claims = SummarySurfaceDeduplicator.claimsOf(findings);
        }
        if (!SummarySurfaceDeduplicator.restatesAny(gap, claims)) {
          continue;
        }
      }
      kept.add(gap);
    }
    return kept.size() == gaps.size() ? gaps : kept;
  }

  /**
   * Renders the Description vs. Implementation section when there is something to list, and omits
   * it when the check ran and found no mismatch (#867).
   *
   * <p>It lists the gaps that survived, then names every finding that reports a mismatch with the
   * description or a linked issue ({@link #descriptionFindings}): the findings #588 collapsed a gap
   * onto, and any other finding saying the change contradicts the description. Before #964 a
   * section whose every gap had collapsed said only that each mismatch "is reported as a finding
   * below", naming none, sometimes over a finding that was not about the description; and a
   * description finding the summary call gave no gap for left the section out entirely, even while
   * that finding was open from an earlier round. Naming the finding keeps the section for as long
   * as the finding is open, because the findings rendered are the pull request's open set (#917).
   *
   * <p>#637 made the clean state explicit because an absent section could mean either "checked,
   * matched" or "never checked". That ambiguity no longer needs a line on every clean review: the
   * check is part of the summary call, so a summary that came back at all means it ran. The only
   * state in which it did not is {@code aiSummary == null}, the counts-only shape: no "What this PR
   * does" paragraph, and every walkthrough row reading "no model summary". That shape is visible on
   * its own, and the degraded paths into it also say why — a summary degradation banner (cut at the
   * length cap, skipped at the token ceiling, failed its retries) or the response-cut coverage note
   * of a salvaged single-call review. So a reader tells the two apart from the rest of the summary
   * rather than from this section: model prose present means the check ran, and no section then
   * means it matched. The README states that rule once instead of every clean review restating it.
   *
   * <p>A PR with an empty body also lands in the omitted state, since the model reports no gaps for
   * a description it never received and the renderer cannot tell the two apart from the response
   * alone. The old clean line was vacuous there; omitting it is the better outcome.
   *
   * <p>The gaps rendered here include the ones an earlier round listed and nothing has resolved
   * since ({@link DescriptionGapCarryover}, #923).
   */
  private static void appendDescriptionGaps(
      StringBuilder sb, List<String> gaps, List<Finding> findings, Set<String> records) {
    if (gaps.isEmpty() && findings.isEmpty()) {
      return;
    }
    sb.append(ReadBackMarkers.GAPS).append("\n").append(GAPS_HEADING).append("\n");
    var fromIssue = findings.stream().anyMatch(PrSummaryGenerator::mentionsLinkedIssue);
    sb.append(fromIssue ? GAPS_INTRO_WITH_ISSUE : gapsIntro(gaps));
    for (String gap : gaps) {
      // One line per gap: a gap's own line break could otherwise end the section early, and the
      // next round reads these bullets back as the gaps it carries (#923).
      sb.append("- ")
          .append(gapLine(gap))
          .append(records.contains(gap) ? ReadBackMarkers.GAP_CRITERION_RECORD : "")
          .append("\n");
    }
    for (Finding f : findings) {
      sb.append("- ").append(findingBullet(f)).append("\n");
    }
    sb.append("\n");
  }

  /** A gap as its bullet renders it; a criterion line pointing at a finding is marked as one. */
  private static String gapLine(String gap) {
    var line = MarkdownSafe.proseLine(gap);
    return LinkedIssueCriteria.pointsAtFinding(gap)
        ? line + ReadBackMarkers.GAP_CRITERION_FINDING
        : line;
  }

  /**
   * The linked-issue criteria the description shows met by code the base branch holds (#1148), each
   * with what it cites. Under its own heading, after Description vs. Implementation: the next round
   * reads that section's bullets back as the gaps it carries, and these are not gaps.
   */
  private static void appendMetByExistingCode(StringBuilder sb, List<BaseCodeCitations.Met> met) {
    if (met.isEmpty()) {
      return;
    }
    sb.append(MET_HEADING).append("\n").append(MET_INTRO);
    for (var criterion : met) {
      var cited =
          criterion.citations().stream()
              .map(c -> "`" + MarkdownSafe.inlineCode(c) + "`")
              .collect(Collectors.joining(", "));
      sb.append("- Linked issue")
          .append(criterion.issues().isEmpty() ? "" : " " + criterion.issues())
          .append(": ")
          .append(MarkdownSafe.proseLine(criterion.criterion()))
          .append(" — cited: ")
          .append(cited)
          .append("\n");
    }
    sb.append("\n");
  }

  /**
   * The bullet naming {@code finding} under Description vs. Implementation, without the list
   * marker.
   */
  static String findingBullet(Finding finding) {
    return GAP_FINDING_PREFIX
        + ReadBackMarkers.GAP_FINDING
        + findingReference(finding)
        + ReadBackMarkers.GAP_FINDING;
  }

  /**
   * The finding as a bullet names it, without the lead-in: what {@link
   * DescriptionSources#previouslyNamed} holds for the previous round, so a lead-in worded
   * differently between rounds still names the same finding (#1260).
   */
  static String findingReference(Finding finding) {
    return MarkdownSafe.inline(finding.title())
        + " (`"
        + MarkdownSafe.inlineCode(finding.file())
        + ":"
        + finding.line()
        + "`)";
  }

  /**
   * The findings the Description vs. Implementation section names, once each: the ones a gap
   * collapsed onto, in the gaps' order, then those the previous round named on the same head
   * ({@link DescriptionSources#previouslyNamed}, #1074), then every other finding whose title or
   * description says it reports a mismatch with the PR description or a linked issue ({@link
   * #DESCRIPTION_CLAIMS}), in the order the summary lists findings. Of those, only the findings
   * that quote or paraphrase the PR text or the linked issue are named (#1074): a finding about an
   * SQL injection or a Dockerfile path is not a description gap however the section came to list
   * it.
   */
  static List<Finding> descriptionFindings(
      List<Finding> collapsedOnto, List<Finding> findings, DescriptionSources sources) {
    var named = new LinkedHashSet<Finding>(collapsedOnto);
    findings.stream()
        // What the previous summary named was read back from it, so a finding's reference is
        // looked for in the form such a text has.
        .filter(f -> sources.previouslyNamed().contains(ReadBack.of(findingReference(f))))
        .forEach(named::add);
    findings.stream().filter(PrSummaryGenerator::reportsDescriptionMismatch).forEach(named::add);
    return named.stream().filter(sources::echoedBy).toList();
  }

  /** Whether the finding's title or its description, on its own, holds a description claim. */
  private static boolean reportsDescriptionMismatch(Finding finding) {
    return findingTexts(finding)
        .anyMatch(text -> DESCRIPTION_CLAIMS.stream().anyMatch(p -> p.matcher(text).find()));
  }

  /** Whether the finding's title or its description names a linked issue. */
  private static boolean mentionsLinkedIssue(Finding finding) {
    return findingTexts(finding).anyMatch(text -> LINKED_ISSUE_MENTION.matcher(text).find());
  }

  /** The finding's title and description, each as its own text; a {@code null} one is left out. */
  private static Stream<String> findingTexts(Finding finding) {
    return Stream.of(finding.title(), finding.description()).filter(Objects::nonNull);
  }

  /** The intro line when a linked issue is among what the section lists. */
  static final String GAPS_INTRO_WITH_ISSUE =
      "The PR description or its linked issue does not fully match the change:\n";

  /** The prefix the summary call gives an unmet acceptance criterion of a linked issue (#58). */
  static final String LINKED_ISSUE_GAP_PREFIX = "linked issue #";

  /**
   * The line introducing the gap list: it names the linked issue as well as the description when
   * any gap is an unmet acceptance criterion (#58), so the section does not blame the PR body for
   * scope the issue asked for.
   */
  static String gapsIntro(List<String> gaps) {
    var fromIssue =
        gaps.stream()
            .anyMatch(g -> g.strip().toLowerCase(Locale.ROOT).startsWith(LINKED_ISSUE_GAP_PREFIX));
    return fromIssue
        ? GAPS_INTRO_WITH_ISSUE
        : "The PR description does not fully match the change:\n";
  }

  /**
   * Renders the file-by-file walkthrough as a table of (file, change type, one-line summary). The
   * change type comes from the diff (authoritative); the summary is the model's per-file note,
   * matched by path. Files without a model summary still appear, so the table always mirrors the
   * reviewable change set. Bounded to {@link #MAX_FILE_ROWS} rows to respect the comment-size
   * budget; which files take those rows is {@link #walkthroughRows}'s call.
   *
   * <p>The trailing "…and N more file(s)" rollup is measured against {@code totalFilesChanged}
   * (GitHub's authoritative total), not the reviewable-row count, so it also accounts for files the
   * ignore-glob dropped from the table — matching the "Changes Overview" total above it. The
   * walkthrough-max-files cap is measured and reported on the same total, so a large PR whose
   * review covered only a few files still has its table omitted.
   */
  private void appendChangedFiles(
      StringBuilder sb,
      int totalFilesChanged,
      List<ChangedFile> changedFiles,
      Map<String, String> summaryByPath) {
    if (changedFiles == null || changedFiles.isEmpty()) {
      return;
    }
    sb.append("### Changed Files\n");
    if (layout.exceedsWalkthroughMaxFiles(totalFilesChanged)) {
      sb.append("Changed Files table omitted (")
          .append(totalFilesChanged)
          .append(" files exceeds limit of ")
          .append(layout.walkthroughMaxFiles())
          .append(").\n\n");
      return;
    }
    var rows = walkthroughRows(changedFiles, summaryByPath);
    if (layout.collapseSections()) {
      sb.append(walkthroughTeaser(rows));
    }
    openFold(
        sb,
        layout.collapseSections(),
        SummaryLayout.Section.CHANGED_FILES,
        fileCount(totalFilesChanged) + ": show walkthrough");
    sb.append("| File | Change | Summary |\n");
    sb.append("|------|--------|---------|\n");
    for (ChangedFile file : rows) {
      String summary = summaryByPath.getOrDefault(file.path(), "");
      sb.append("| ")
          .append(MarkdownSafe.codeSpan(file.path()))
          .append(" | ")
          .append(changeTypeLabel(file.changeType()))
          .append(" | ")
          .append(summaryCell(file, summary))
          .append(" |\n");
    }
    int rowsShown = Math.min(changedFiles.size(), MAX_FILE_ROWS);
    int overflow = totalFilesChanged - rowsShown;
    if (overflow > 0) {
      sb.append("\n_…and ").append(overflow).append(" more file(s)._\n");
    }
    closeFold(sb, layout.collapseSections());
    sb.append("\n");
  }

  private static String fileCount(int files) {
    return files + (files == 1 ? " file" : " files");
  }

  /** The line left in view above the folded table: the first files it lists. */
  private static String walkthroughTeaser(List<ChangedFile> rows) {
    return rows.stream()
        .limit(TEASER_FILES)
        .map(file -> MarkdownSafe.codeSpan(file.path()))
        .collect(Collectors.joining(", ", "Includes ", ".\n\n"));
  }

  /**
   * The changed files that get a row: those the model summarized first, then the rest, each group
   * in the order the diff lists it, cut at {@link #MAX_FILE_ROWS}.
   *
   * <p>The rows used to be the first {@code MAX_FILE_ROWS} files in GitHub's order, which is
   * alphabetical, while the prompt asks the model for the {@code MAX_FILE_SUMMARIES} files it
   * judges most impactful. Making the two caps equal (#536) guarantees every row can carry a
   * summary only while the change set fits in the table; on a larger PR the two selections were
   * made independently and intersected, and the overlap was whatever the alphabet granted — one
   * file out of twenty on the reported 148-file PR, with the summarized files hidden behind the
   * rollup note (#804). Selecting by summary first spends the rows on the files that have something
   * to say, and the remaining rows fill from the change set so a small PR's table still lists every
   * file.
   *
   * <p>Within each group the diff's order is kept rather than the model's. The table's identity is
   * the reviewable change set, in the order GitHub's Files tab shows it and the summary prompt's
   * overview lists it (#547); the model's ordering is a hint about impact that the same prompt has
   * to hedge, and the notes reach this method as a map with no order left in it. Only a changed
   * file can be a row, so a summary naming a path that is not in the diff — a file the PR does not
   * touch, or a directory such as {@code billing/} standing in for the files under it — creates no
   * row and lends no summary to any other.
   */
  private static List<ChangedFile> walkthroughRows(
      List<ChangedFile> changedFiles, Map<String, String> summaryByPath) {
    var summarized = changedFiles.stream().filter(f -> hasModelSummary(f, summaryByPath));
    var rest = changedFiles.stream().filter(f -> !hasModelSummary(f, summaryByPath));
    return Stream.concat(summarized, rest).limit(MAX_FILE_ROWS).toList();
  }

  /** True when the model returned a non-blank note for this file's exact path. */
  private static boolean hasModelSummary(ChangedFile file, Map<String, String> summaryByPath) {
    return !summaryByPath.getOrDefault(file.path(), "").isBlank();
  }

  /**
   * The walkthrough's Summary cell. The model's note wins whenever it supplied one; otherwise the
   * row states why it has none — a pure rename was never sent to the model, and any other row
   * simply got no note back. No cell is ever left as a bare dash, which said nothing about which of
   * the two it was (#547).
   */
  private static String summaryCell(ChangedFile file, String summary) {
    if (!summary.isBlank()) {
      return MarkdownSafe.proseCell(summary.strip());
    }
    return file.pureRename() ? PURE_RENAME_SUMMARY : NO_MODEL_SUMMARY;
  }

  /** Indexes the model's per-file notes by path; a duplicate path keeps the first note. */
  private static Map<String, String> summariesByPath(ReviewResponse.Summary aiSummary) {
    if (aiSummary == null) {
      return Map.of();
    }
    // List.copyOf in the Summary constructor guarantees no null elements.
    return aiSummary.fileSummaries().stream()
        .filter(fs -> fs.path() != null && !fs.path().isBlank() && fs.summary() != null)
        .collect(
            Collectors.toMap(
                fs -> fs.path().strip(),
                ReviewResponse.FileSummary::summary,
                (first, dup) -> first));
  }

  /** Maps a GitHub file status to a display label, falling back to the raw value when unknown. */
  private static String changeTypeLabel(String status) {
    if (status == null || status.isBlank()) {
      return "Changed";
    }
    return switch (status.toLowerCase(Locale.ROOT)) {
      case "added" -> "Added";
      case "removed", "deleted" -> "Removed";
      case "renamed" -> "Renamed";
      case "copied" -> "Copied";
      case "changed", "modified" -> "Modified";
      default -> MarkdownSafe.proseCell(status);
    };
  }

  /**
   * Renders the optional Mermaid control-flow diagram as a collapsible block. The model supplies
   * raw Mermaid source (no fences); this validates it is a real diagram, neutralizes any stray code
   * fences so it cannot break out of the block, and drops anything oversized or unrecognized.
   */
  private void appendWalkthroughDiagram(StringBuilder sb, ReviewResponse.Summary aiSummary) {
    if (!diagramEnabled || aiSummary == null) {
      return;
    }
    String diagram = sanitizeDiagram(aiSummary.walkthroughDiagram());
    if (diagram == null) {
      return;
    }
    sb.append("### Control-Flow Diagram\n");
    sb.append("<details>\n");
    sb.append("<summary>🔀 Show diagram</summary>\n\n");
    sb.append("```mermaid\n");
    sb.append(diagram).append("\n");
    sb.append("```\n\n");
    sb.append("</details>\n\n");
  }

  /**
   * Returns render-ready Mermaid source, or {@code null} when there is nothing safe to render.
   * Strips any backtick fences the model may have wrapped around the source (which would otherwise
   * let it escape the ```mermaid block), then accepts the result only if it opens with a known
   * Mermaid diagram keyword and stays within the size bound.
   */
  private static String sanitizeDiagram(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    // Mermaid source never contains a backtick; dropping them all unwraps an accidental
    // ```mermaid fence and keeps a stray ``` from closing our fence early.
    // Taking them out can join two runs of combining marks that each came in cut.
    String cleaned = CombiningMarks.bounded(raw.replace("`", "")).strip();
    // An unwrapped fence leaves a bare "mermaid" language tag as the first line; drop it.
    if (cleaned.regionMatches(true, 0, "mermaid", 0, "mermaid".length())) {
      int firstBreak = cleaned.indexOf('\n');
      cleaned = firstBreak < 0 ? "" : cleaned.substring(firstBreak + 1).strip();
    }
    if (cleaned.isEmpty() || cleaned.length() > MAX_DIAGRAM_CHARS) {
      return null;
    }
    String firstLine = cleaned.lines().findFirst().orElse("").strip().toLowerCase(Locale.ROOT);
    boolean recognized = MERMAID_PREFIXES.stream().anyMatch(firstLine::startsWith);
    if (!recognized) {
      return null;
    }
    if (firstLine.startsWith("sequencediagram") && hasBracketLabeledParticipant(cleaned)) {
      return null;
    }
    if ((firstLine.startsWith("flowchart") || firstLine.startsWith("graph"))
        && !flowchartParses(cleaned)) {
      return null;
    }
    return cleaned;
  }

  /** A double-quoted label, removed before the syntax checks. */
  private static final Pattern QUOTED_LABEL = Pattern.compile("\"[^\"\\n]*+\"");

  /** A link ending its text: {@code -->}, {@code ==>} or {@code -.->}, then only blanks. */
  private static final Pattern LINK_AT_END = Pattern.compile("(?:--|==|\\.-)>\\s*+$");

  /**
   * What a closed edge label is followed by: one node id, then the end, a link, an {@code &}, a
   * statement end or the node's shape. Two words ({@code y C}) are not a node.
   */
  private static final Pattern NODE_AFTER_LABEL =
      Pattern.compile("^\\s*+\\w++(?:\\s*+$|\\s*+[-=.<&;]|[\\[({>])");

  /**
   * {@code line} with its double-quoted labels and its edge labels between pipes each replaced by
   * {@code L}, for the syntax checks. A pipe whose text up to the next pipe ends in a link ({@code
   * A -->|x B -->|y C}) opens the next label rather than closing this one, so it is left in place
   * and fails the check: two labels left open do not pair across the arrow between them. Label text
   * may still hold a link ({@code |calls a --> b|}, {@code |goes -->|} before a node), {@code --}
   * or {@code ->}.
   */
  private static String withoutLabels(String line) {
    var text = QUOTED_LABEL.matcher(line).replaceAll("L");
    var bare = new StringBuilder();
    var from = 0;
    var open = text.indexOf('|');
    while (open >= 0) {
      var close = text.indexOf('|', open + 1);
      if (close < 0 || opensTheNextLabel(text, open, close)) {
        break;
      }
      bare.append(text, from, open).append('L');
      from = close + 1;
      open = text.indexOf('|', from);
    }
    return bare.append(text, from, text.length()).toString();
  }

  /**
   * Whether the pipe at {@code close} opens the next label instead of closing the one at {@code
   * open}: the text between them ends in a link ({@code A -->|x B -->|y C}) and no single node
   * follows. A closed label may end in a link itself ({@code A -->|goes -->| B}).
   */
  private static boolean opensTheNextLabel(String text, int open, int close) {
    return LINK_AT_END.matcher(text.substring(open + 1, close)).find()
        && !NODE_AFTER_LABEL.matcher(text.substring(close + 1)).find();
  }

  /**
   * An arrowhead that ends no link: {@code ->} not preceded by a dash or by the {@code -.} of a
   * dotted link, which covers the sequence diagram's {@code ->>} and a stray-dot {@code .->} as
   * well; a doubled arrowhead ({@code A-->>B}) is refused beside it. Flowchart arrows are {@code
   * -->}, {@code -.->}, {@code ==>} and the like, so any other {@code ->} is a parse error that
   * drops the whole diagram.
   */
  private static final Pattern ONE_DASH_ARROW = Pattern.compile("(?<!-|-\\.)->");

  /**
   * A flowchart's header: its type, then one of Mermaid's fixed directions or none, then the end of
   * the line or a semicolon before its first statement. A first line that does not open this way
   * ({@code flowchart XY}) does not parse.
   */
  private static final Pattern FLOWCHART_HEADER =
      Pattern.compile("^(?:flowchart|graph)(?:\\s++(?:TB|TD|BT|RL|LR))?+\\s*+(?:;|$)");

  /** Flowchart statements whose syntax allows commas: class lists, styles, link styles, clicks. */
  private static final Pattern COMMA_STATEMENT =
      Pattern.compile("(?i)^(?:class|classdef|style|linkstyle|click)\\b");

  /**
   * Whether a flowchart's body passes the checks GitHub's Mermaid parser has failed on in posted
   * summaries (#952): a one-dash arrow ({@code A -> B}, or {@code ->>} borrowed from a sequence
   * diagram), a stray comma after a node ({@code PE["pending"],}), an odd number of double quotes
   * on a line, an edge label left open ({@code A -->|x B}), or a node shape that does not parse
   * once quoted labels are removed ({@link #shapesParse}). A diagram that would fail to render is
   * omitted rather than posted as a broken block.
   */
  static boolean flowchartParses(String diagram) {
    // The header line's own statements count too: "flowchart TD; A -> B" is one line.
    var lines = new ArrayList<>(diagram.lines().map(String::strip).toList());
    var header = FLOWCHART_HEADER.matcher(lines.getFirst());
    if (!header.find()) {
      return false;
    }
    lines.set(0, lines.getFirst().substring(header.end()));
    for (var line : lines) {
      if (line.isEmpty() || line.startsWith("%%")) {
        continue;
      }
      if (line.chars().filter(c -> c == '"').count() % 2 != 0) {
        return false;
      }
      var bare = withoutLabels(line);
      // Statements joined by semicolons are judged one by one ("A --> B; class A,B hot").
      for (var statement : bare.split(";")) {
        if (!statementParses(statement.strip())) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Whether one flowchart statement, its labels removed, passes the checks of {@link
   * #flowchartParses}.
   */
  private static boolean statementParses(String statement) {
    return !ONE_DASH_ARROW.matcher(statement).find()
        && !statement.contains(">>")
        && (COMMA_STATEMENT.matcher(statement).find() || !hasStrayComma(statement))
        && statement.indexOf('|') < 0
        && shapesParse(statement);
  }

  /**
   * Whether every node shape on {@code line} parses once labels are removed: its brackets close in
   * order, a bracket opens inside another only straight after it (the {@code [(db)]}, {@code
   * ([stadium])} and {@code {{hex}}} shapes), and no unquoted label holds a colon, an ampersand, a
   * semicolon or a slash. GitHub's parser rejects {@code A(f(x))} and {@code A(t: 3)}, which
   * balance. A slash or backslash straight inside a square bracket is the parallelogram and
   * trapezoid shapes' edge ({@code [/in/]}, {@code [/base\]}), not label text. The asymmetric shape
   * {@code A>flag]} opens with a {@code >} straight after the node id and closes with {@code ]}; an
   * arrow's {@code >} follows a dash, an equals sign or a dot instead.
   */
  private static boolean shapesParse(String line) {
    var open = new ArrayDeque<Character>();
    var previous = ' ';
    for (var c : SLANTED_EDGE.matcher(line).replaceAll("$1$2").toCharArray()) {
      if (!acceptsNext(open, previous, c)) {
        return false;
      }
      previous = c;
    }
    return open.isEmpty();
  }

  /**
   * Whether {@code c}, after {@code previous}, keeps the shapes on its line parsing; pushes or pops
   * {@code open} for a bracket.
   */
  private static boolean acceptsNext(ArrayDeque<Character> open, char previous, char c) {
    if (c == '>' && open.isEmpty() && (Character.isLetterOrDigit(previous) || previous == '_')) {
      // The asymmetric shape's opener: it closes like a square bracket.
      open.push('[');
      return true;
    }
    if (OPENING_BRACKETS.indexOf(c) >= 0) {
      var nestedMidLabel = !open.isEmpty() && OPENING_BRACKETS.indexOf(previous) < 0;
      open.push(c);
      return !nestedMidLabel;
    }
    var closing = CLOSING_BRACKETS.indexOf(c);
    if (closing >= 0) {
      return !open.isEmpty() && open.pop() == OPENING_BRACKETS.charAt(closing);
    }
    return open.isEmpty() || LABEL_BREAKERS.indexOf(c) < 0;
  }

  /**
   * Whether {@code line} has a comma outside every node shape: after a node ({@code
   * PE["pending"],}), between two bare node ids ({@code A --> B, C --> D}) or at its end. Only the
   * statements of {@code COMMA_STATEMENT} take one there; a comma inside an unquoted label is the
   * label's.
   */
  private static boolean hasStrayComma(String line) {
    var depth = 0;
    for (var c : line.toCharArray()) {
      if (OPENING_BRACKETS.indexOf(c) >= 0) {
        depth++;
      } else if (CLOSING_BRACKETS.indexOf(c) >= 0) {
        depth--;
      } else if (c == ',' && depth == 0) {
        return true;
      }
    }
    return false;
  }

  /** Characters GitHub's parser rejects inside an unquoted label. */
  private static final String LABEL_BREAKERS = ":&;/";

  /**
   * A slanted shape's edge: a slash or backslash right after an opening square bracket or right
   * before a closing one (the bracket is group 1 or 2), dropped before the label check.
   */
  private static final Pattern SLANTED_EDGE = Pattern.compile("(\\[)[/\\\\]|[/\\\\](])");

  private static final String OPENING_BRACKETS = "([{";

  /** The closing brackets, each at the position of its opening one in {@link #OPENING_BRACKETS}. */
  private static final String CLOSING_BRACKETS = ")]}";

  /**
   * True when any {@code participant}/{@code actor} declaration in the source carries a flowchart
   * bracket label — {@code participant O["Orchestrator"]} rather than the valid {@code participant
   * O as Orchestrator}. The stray {@code [} or &#123; is the flowchart-quoting rule leaking into a
   * sequence diagram, which GitHub cannot render.
   */
  private static boolean hasBracketLabeledParticipant(String diagram) {
    return diagram
        .lines()
        .map(line -> line.strip().toLowerCase(Locale.ROOT))
        .filter(line -> line.startsWith("participant ") || line.startsWith("actor "))
        .anyMatch(PrSummaryGenerator::hasBracketInAliasPosition);
  }

  /**
   * True when the alias of a participant/actor declaration carries a bracket — the leaked flowchart
   * shape {@code participant O["Orchestrator"]}, which never uses the {@code as} form. A valid
   * {@code participant O as Display} may legitimately carry brackets in its display name (e.g.
   * {@code as [User]}), so only the alias — the text before {@code " as "}, or the whole line when
   * there is no {@code " as "} — is inspected, to avoid dropping a renderable diagram.
   */
  private static boolean hasBracketInAliasPosition(String participantLine) {
    int asIndex = participantLine.indexOf(" as ");
    String alias = asIndex >= 0 ? participantLine.substring(0, asIndex) : participantLine;
    return alias.indexOf('[') >= 0 || alias.indexOf('{') >= 0;
  }

  /** Renders a signed line count, avoiding the awkward "+0"/"-0". */
  private static String signed(char sign, int count) {
    return count == 0 ? "0" : sign + Integer.toString(count);
  }
}
