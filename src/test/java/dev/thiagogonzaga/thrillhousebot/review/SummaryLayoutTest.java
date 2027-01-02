package dev.thiagogonzaga.thrillhousebot.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SummaryLayoutTest {

  @Test
  void defaultLayoutMatchesOriginalBehavior() {
    assertTrue(SummaryLayout.DEFAULT.collapseSections());
    assertTrue(SummaryLayout.DEFAULT.openSections().isEmpty());
    assertEquals(0, SummaryLayout.DEFAULT.walkthroughMaxFiles());
    assertFalse(SummaryLayout.DEFAULT.exceedsWalkthroughMaxFiles(100));
  }

  @Test
  void compactConstructorNormalizesNullSetAndNegativeMaxFiles() {
    var layout = new SummaryLayout(true, null, -5);
    assertTrue(layout.openSections().isEmpty());
    assertEquals(0, layout.walkthroughMaxFiles());
    assertFalse(layout.exceedsWalkthroughMaxFiles(10));
  }

  @Test
  void parseOpenSectionsHandlesCaseWhitespaceUnknownBlankAndNull() {
    assertEquals(Set.of(), SummaryLayout.parseOpenSections(null));
    assertEquals(Set.of(), SummaryLayout.parseOpenSections(List.of()));

    var parsed =
        SummaryLayout.parseOpenSections(
            Arrays.asList(
                null,
                "",
                "   ",
                "unknown-section",
                "  CHANGES-OVERVIEW  ",
                "Changed-Files",
                "risk-assessment",
                "PREVIOUS-FINDINGS",
                "double-check",
                "what-checked"));

    assertEquals(
        Set.of(
            SummaryLayout.Section.CHANGES_OVERVIEW,
            SummaryLayout.Section.CHANGED_FILES,
            SummaryLayout.Section.RISK_ASSESSMENT,
            SummaryLayout.Section.PREVIOUS_FINDINGS,
            SummaryLayout.Section.DOUBLE_CHECK,
            SummaryLayout.Section.WHAT_CHECKED),
        parsed);
  }

  @Test
  void parseOpenSectionsReturnsEmptySetWhenAllEntriesAreInvalid() {
    assertEquals(Set.of(), SummaryLayout.parseOpenSections(List.of("  ", "nope")));
  }

  @Test
  void fromConfigWiresAllPreferences() {
    var config = mock(ThrillhouseConfig.SummaryCollapseConfig.class);
    when(config.enabled()).thenReturn(true);
    when(config.openSections())
        .thenReturn(Optional.of(List.of("changes-overview", "what-checked")));
    when(config.walkthroughMaxFiles()).thenReturn(25);
    when(config.nestedFindingDetailsEnabled()).thenReturn(true);

    var layout = SummaryLayout.from(config);

    assertTrue(layout.collapseSections());
    assertTrue(layout.isOpen(SummaryLayout.Section.CHANGES_OVERVIEW));
    assertTrue(layout.isOpen(SummaryLayout.Section.WHAT_CHECKED));
    assertFalse(layout.isOpen(SummaryLayout.Section.CHANGED_FILES));
    assertEquals(25, layout.walkthroughMaxFiles());
    assertTrue(layout.nestedFindingDetails());
  }

  @Test
  void exceedsWalkthroughMaxFilesRespectsBoundary() {
    var layout = new SummaryLayout(true, Set.of(), 3);
    assertFalse(layout.exceedsWalkthroughMaxFiles(2));
    assertFalse(layout.exceedsWalkthroughMaxFiles(3));
    assertTrue(layout.exceedsWalkthroughMaxFiles(4));
  }
}
