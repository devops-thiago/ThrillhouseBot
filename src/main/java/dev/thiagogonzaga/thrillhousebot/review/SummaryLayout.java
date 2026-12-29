package dev.thiagogonzaga.thrillhousebot.review;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Operator-tunable layout preferences for {@link PrSummaryGenerator}: whether progressive
 * disclosure ({@code <details>}) is active, which sections start expanded ({@code <details open>}),
 * and the optional file-count cap above which the Changed Files walkthrough table is omitted.
 */
record SummaryLayout(
    boolean collapseSections,
    Set<Section> openSections,
    int walkthroughMaxFiles,
    boolean nestedFindingDetails) {

  static final SummaryLayout DEFAULT = new SummaryLayout(true, Set.of(), 0);

  enum Section {
    CHANGES_OVERVIEW("changes-overview"),
    CHANGED_FILES("changed-files"),
    RISK_ASSESSMENT("risk-assessment"),
    PREVIOUS_FINDINGS("previous-findings"),
    DOUBLE_CHECK("double-check"),
    WHAT_CHECKED("what-checked");

    private static final Map<String, Section> BY_KEY =
        Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(Section::key, Function.identity()));

    private final String key;

    Section(String key) {
      this.key = key;
    }

    String key() {
      return key;
    }

    static Optional<Section> fromKey(String raw) {
      if (raw == null || raw.isBlank()) {
        return Optional.empty();
      }
      return Optional.ofNullable(BY_KEY.get(raw.trim().toLowerCase(Locale.ROOT)));
    }
  }

  SummaryLayout {
    openSections = openSections == null ? Set.of() : Set.copyOf(openSections);
    walkthroughMaxFiles = Math.max(0, walkthroughMaxFiles);
  }

  /** Visible for tests: a layout whose finding lists are flat bullets. */
  SummaryLayout(boolean collapseSections, Set<Section> openSections, int walkthroughMaxFiles) {
    this(collapseSections, openSections, walkthroughMaxFiles, false);
  }

  static SummaryLayout from(ThrillhouseConfig.SummaryCollapseConfig config) {
    return new SummaryLayout(
        config.enabled(),
        parseOpenSections(config.openSections().orElse(List.of())),
        config.walkthroughMaxFiles(),
        config.nestedFindingDetailsEnabled());
  }

  static Set<Section> parseOpenSections(List<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return Set.of();
    }
    var sections = EnumSet.noneOf(Section.class);
    for (String entry : raw) {
      Section.fromKey(entry).ifPresent(sections::add);
    }
    return sections.isEmpty() ? Set.of() : Set.copyOf(sections);
  }

  boolean isOpen(Section section) {
    return openSections.contains(section);
  }

  boolean exceedsWalkthroughMaxFiles(int changedFileCount) {
    return walkthroughMaxFiles > 0 && changedFileCount > walkthroughMaxFiles;
  }
}
