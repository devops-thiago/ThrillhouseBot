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
package dev.thiagogonzaga.thrillhousebot.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.WithDefault;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Covers {@link GitHubWritePacer} — the spacing #579 asked for, so a burst of content-creating
 * calls is never produced rather than being produced and refused.
 *
 * <p>The clock is driven by hand and the waiting is recorded instead of served, so what is pinned
 * here is the arithmetic of the shared cursor: who waits, for how long, and who does not.
 */
class GitHubWritePacerTest {

  private static final Duration ONE_SECOND = Duration.ofSeconds(1);
  private static final Duration ONE_MINUTE = Duration.ofSeconds(60);

  /** Outside the mapped {@code thrillhousebot} namespace, so it is nobody's unknown key. */
  private static final String PROBE_KEY = "github-write-pacer-test.interval";

  private final List<Duration> waited = new ArrayList<>();
  private final AtomicLong nanos = new AtomicLong();

  private GitHubWritePacer pacer(Duration interval, Duration ceiling) {
    return new GitHubWritePacer(interval, ceiling, waited::add, nanos::get);
  }

  @Test
  void aLoneWriteOnAQuietRepoIsNotDelayedAtAll() {
    pacer(ONE_SECOND, ONE_MINUTE).acquire("a comment on o/r #7");

    assertEquals(List.of(), waited);
  }

  @Test
  void aBurstIsHandedOutOneIntervalApartInsteadOfAllAtOnce() {
    var pacer = pacer(ONE_SECOND, ONE_MINUTE);

    pacer.acquire("a comment on o/r #7");
    pacer.acquire("a comment on o/r #8");
    pacer.acquire("a review on o/r #9");

    // The first goes straight out; the rest queue behind it rather than racing it to GitHub.
    assertEquals(List.of(ONE_SECOND, Duration.ofSeconds(2)), waited);
  }

  @Test
  void aWriteThatArrivesAfterTheQueueDrainedIsNotDelayed() {
    var pacer = pacer(ONE_SECOND, ONE_MINUTE);

    pacer.acquire("a comment on o/r #7");
    nanos.addAndGet(Duration.ofSeconds(30).toNanos());
    pacer.acquire("a comment on o/r #7");

    // Pacing is a floor on spacing, not a queue that keeps charging a quiet repo.
    assertEquals(List.of(), waited);
  }

  @Test
  void aQueueLongerThanTheCeilingStopsWaitingAtTheCeiling() {
    var pacer = pacer(ONE_SECOND, Duration.ofMillis(1500));

    pacer.acquire("a comment on o/r #7");
    pacer.acquire("a comment on o/r #8");
    pacer.acquire("a comment on o/r #9");
    pacer.acquire("a comment on o/r #10");

    // 1s, then 2s and 3s clamped: past the ceiling the call goes out and the backoff covers it,
    // so a long queue can never park a finished command for minutes.
    assertEquals(List.of(ONE_SECOND, Duration.ofMillis(1500), Duration.ofMillis(1500)), waited);
  }

  @Test
  void aHoldPushesTheNextSlotToTheEndOfGitHubsWait() {
    var pacer = pacer(ONE_SECOND, ONE_MINUTE);

    pacer.acquire("a comment on o/r #7");
    pacer.holdFor("a comment on o/r #7", Duration.ofSeconds(5));
    pacer.acquire("a comment on o/r #8");
    pacer.acquire("a comment on o/r #9");

    // #919: whichever review writes next waits the throttle out, and the rest keep their spacing.
    assertEquals(List.of(Duration.ofSeconds(5), Duration.ofSeconds(6)), waited);
  }

  @Test
  void aHoldShorterThanTheQueueChangesNothing() {
    var pacer = pacer(ONE_SECOND, ONE_MINUTE);

    pacer.acquire("a comment on o/r #7");
    pacer.acquire("a comment on o/r #8");
    pacer.acquire("a comment on o/r #9");
    pacer.holdFor("a comment on o/r #7", Duration.ofMillis(500));
    pacer.acquire("a comment on o/r #10");

    // Two throttles at once never shorten each other's wait: the cursor only moves later.
    assertEquals(List.of(ONE_SECOND, Duration.ofSeconds(2), Duration.ofSeconds(3)), waited);
  }

  @Test
  void aHoldIsANoOpWhilePacingIsOffOrTheWaitIsZero() {
    var off = pacer(Duration.ZERO, ONE_MINUTE);
    off.holdFor("a comment on o/r #7", Duration.ofSeconds(5));
    off.acquire("a comment on o/r #7");

    var on = pacer(ONE_SECOND, ONE_MINUTE);
    on.holdFor("a comment on o/r #7", Duration.ZERO);
    on.acquire("a comment on o/r #7");

    assertEquals(List.of(), waited);
  }

  @Test
  void aZeroIntervalTurnsPacingOffEntirely() {
    var pacer = pacer(Duration.ZERO, ONE_MINUTE);

    pacer.acquire("a comment on o/r #7");
    pacer.acquire("a comment on o/r #8");
    pacer.acquire("a comment on o/r #9");

    assertEquals(List.of(), waited);
  }

  @Test
  void anInterruptedWaitSendsTheCallAnywayAndKeepsTheInterrupt() {
    var interrupting =
        new GitHubWritePacer(
            ONE_SECOND,
            ONE_MINUTE,
            delay -> {
              throw new InterruptedException("shutting down");
            },
            nanos::get);

    interrupting.acquire("a comment on o/r #7");
    // The second one is the one that has to wait, and the wait is what gets interrupted.
    interrupting.acquire("a comment on o/r #7");

    // The limiter never costs the payload: the write goes out unpaced rather than failing.
    assertTrue(Thread.interrupted(), "interrupt status restored");
    assertFalse(Thread.currentThread().isInterrupted());
  }

  @Test
  void theEnvelopeIsAKnobAndFallsBackToTheGuidanceWhenItIsUnset() {
    System.setProperty(PROBE_KEY, "250ms");

    assertEquals(Duration.ofMillis(250), GitHubWritePacer.configured(PROBE_KEY, ONE_SECOND));
    assertEquals(
        ONE_SECOND, GitHubWritePacer.configured("github-write-pacer-test.unset", ONE_SECOND));
  }

  @Test
  void theDocumentedBareZeroSurvivesTheConfigConverterAndReallyDisablesPacing() {
    System.setProperty(PROBE_KEY, "0");

    // application.properties tells operators GITHUB_WRITE_MIN_INTERVAL=0 disables pacing, and that
    // promise runs through the config converter rather than through a Duration.ZERO handed to the
    // constructor. Worth pinning: an unconvertible value in the mapped namespace is a validation
    // error, so a converter that rejected a bare "0" would fail startup rather than disable
    // anything.
    var configured = GitHubWritePacer.configured(PROBE_KEY, ONE_SECOND);
    assertEquals(Duration.ZERO, configured);

    var pacer = new GitHubWritePacer(configured, ONE_MINUTE, waited::add, nanos::get);
    pacer.acquire("a comment on o/r #7");
    pacer.acquire("a comment on o/r #8");

    assertEquals(List.of(), waited);
  }

  /**
   * The two ceilings are documented as the same number and held separately, because reading one
   * from the other makes the static initializers circular — {@link GitHubWriteRetry} holds this
   * class's {@code DEFAULT}, so the dependency only runs one way. This is what keeps the literal
   * honest: widening the backoff budget without widening this one fails here rather than leaving a
   * caller waiting longer for a pacing slot than being refused and repeated would have taken.
   */
  @Test
  void theDefaultCeilingMatchesTheBackoffBudgetItIsDocumentedAgainst() {
    assertEquals(GitHubWriteRetry.TOTAL_BUDGET, GitHubWritePacer.DEFAULT_MAX_WAIT);
  }

  /**
   * The literal above is the fallback for a build with no {@code application.properties}; the
   * packaged bot reads the ceiling from the shipped property, so the pin only means something if
   * the property's own default carries the same number. It shipped as 60 seconds after #723 had
   * widened the backoff budget to 90, and the pin guarded a value production never used (#830).
   */
  @Test
  void theShippedPropertyDefaultCarriesTheSameCeiling() throws Exception {
    var shipped =
        new SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withConverter(Duration.class, 100, new DurationConverter())
            .withValidateUnknown(false)
            .withSources(
                new PropertiesConfigSource(
                    Paths.get("src/main/resources/application.properties").toUri().toURL()))
            .build();

    assertEquals(
        GitHubWritePacer.DEFAULT_MAX_WAIT,
        shipped.getValue(GitHubWritePacer.MAX_WAIT_KEY, Duration.class));
  }

  /**
   * The third copy of the same number: {@code ThrillhouseConfig} declares the key too, and its
   * {@code @WithDefault} is what a build without {@code application.properties} would bind. It had
   * stayed at 60 seconds with the shipped property (#830 review), so it is pinned the same way.
   */
  @Test
  void theConfigInterfaceDefaultCarriesTheSameCeiling() throws Exception {
    var declared =
        ThrillhouseConfig.GitHubConfig.class
            .getMethod("writeMaxWait")
            .getAnnotation(WithDefault.class)
            .value();

    assertEquals(GitHubWritePacer.DEFAULT_MAX_WAIT, new DurationConverter().convert(declared));
  }

  @AfterEach
  void clearProbe() {
    System.clearProperty(PROBE_KEY);
  }
}
