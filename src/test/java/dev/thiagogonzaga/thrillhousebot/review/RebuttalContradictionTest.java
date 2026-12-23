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

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import dev.thiagogonzaga.thrillhousebot.config.BotIdentity;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class RebuttalContradictionTest {

  /** The dogfood finding: PrPauseService.pause() check-then-insert under concurrent webhooks. */
  private static final ReviewResponse.Finding RACE_FINDING =
      ReviewResponse.Finding.builder()
          .risk("medium")
          .confidence("low")
          .file("src/main/java/dev/thiagogonzaga/thrillhousebot/webhook/PrPauseService.java")
          .line(60)
          .title(
              "Race condition in pause() can cause a UniqueConstraint violation under concurrent"
                  + " webhooks")
          .description(
              "pause() checks for an existing PausedPr and then inserts one. Two deliveries can both"
                  + " pass the check before either inserts — low confidence, verify before acting.")
          .build();

  /** The command path from the same PR: each command is handed to the shared review executor. */
  private static final String DISPATCHING_CODE =
      """
      diff --git a/src/main/java/dev/thiagogonzaga/thrillhousebot/webhook/CommentCommandService.java
      @@ -130,7 +130,9 @@ public class CommentCommandService {
      +  private void dispatch(CommandContext ctx) {
      +    executor.execute(() -> execute(ctx));
      +  }
      """;

  private static final String SERIAL_CODE =
      """
      diff --git a/src/main/java/dev/thiagogonzaga/thrillhousebot/webhook/CommentCommandService.java
      @@ -130,7 +130,9 @@ public class CommentCommandService {
      +  private void dispatch(CommandContext ctx) {
      +    execute(ctx);
      +  }
      """;

  @Test
  void shouldContradictAsyncAfterAckRebuttalWhenTheCodeDispatchesConcurrently() {
    var rebuttal =
        "Not changed — pause() is only ever called from the /pause command path, which runs"
            + " asynchronously on the review executor after the webhook has returned 200.";

    var contradiction = RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE);

    assertTrue(
        contradiction.isPresent(),
        "the async-after-ack rebuttal is refuted by executor.execute(...) in the reviewed code");
    assertTrue(
        contradiction.get().claim().contains("only ever called from"),
        "the note must quote the maintainer's claim, was: " + contradiction.get().claim());
    assertEquals("executor.execute(() -> execute(ctx));", contradiction.get().evidence());
    assertTrue(contradiction.get().note().contains("executor.execute(() -> execute(ctx));"));
  }

  /**
   * The note of a decline the re-check overturns ends by saying how to keep the decline: a second
   * reply ends this push-back ({@code FollowUpAnalyzer.recheckDeclines}). A finding the review
   * keeps open over a reply is told no such thing (#1701).
   */
  @Test
  void aContradictionsNoteSaysAReplyAgainKeepsTheDecline() {
    var note =
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", DISPATCHING_CODE)
            .orElseThrow()
            .note();

    assertTrue(note.startsWith(RebuttalContradiction.NOTE_LEAD_IN + " "), note);
    assertTrue(note.endsWith(" Reply again to keep the decline."), note);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Intentional — this is the house style for command handlers and we're keeping it.",
        "We accept this risk; the window is tiny and a retry fixes it.",
        "Not worth it right now, deferring to the v0.7 cleanup.",
        "Won't fix — that's what the product wants here.",
      })
  void shouldRespectRebuttalsThatAreNotRefutableFromCode(String rebuttal) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "style / intent / accepted-risk rebuttals must keep the decline");
  }

  /** One phrasing per "concurrency is impossible" argument the matcher recognises. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "The handler is single-threaded.",
        "There is a single thread doing this.",
        "They run serially.",
        "The commands are executed serially.",
        "Access is serialized by the caller.",
        "These are processed sequentially.",
        "They happen one at a time.",
        "It cannot run concurrently.",
        "Two of them can't be concurrent.",
        "This never executes concurrently.",
        "There is no concurrency on this path.",
        "The path is not concurrent.",
        "There is no race here.",
        "That isn't a race.",
        "That is not a race, really.",
        "pause() is only ever called from the command path.",
        "It is only invoked from the webhook path.",
        "The command path is the only caller.",
      })
  void shouldRecogniseEverySerializationArgument(String rebuttal) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isPresent(),
        "this is a 'concurrency is impossible' claim and the code refutes it: " + rebuttal);
  }

  /** One snippet per concurrent-dispatch construct the matcher accepts as refuting evidence. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    var pool = Executors.newVirtualThreadPerTaskExecutor();",
        "+    var pool = Executors.newCachedThreadPool();",
        "+    var pool = Executors.newScheduledThreadPool(2);",
        "+    var pool = Executors.newWorkStealingPool();",
        "+    var pool = Executors.newFixedThreadPool(8);",
        "+    executor.submit(() -> run(ctx));",
        "+    executor.execute(() -> run(ctx));",
        "+    CompletableFuture.runAsync(() -> run(ctx));",
        "+    CompletableFuture.supplyAsync(() -> load(ctx));",
        "+    new Thread(() -> run(ctx)).start();",
        "+  @Async",
        "+    items.parallelStream().forEach(this::handle);",
      })
  void shouldRecogniseEveryConcurrentDispatchConstruct(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "this construct dispatches concurrently: " + codeLine);
  }

  /**
   * A one-thread pool genuinely serializes, so it refutes nothing — and this is the direction that
   * matters most, since a match here overrules a maintainer whose decline was correct. The thread
   * count is what decides it, not how the call is spelled around it.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    var pool = Executors.newFixedThreadPool(1);",
        // The two-argument overload is the standard way to name a single worker.
        "+    var pool = Executors.newFixedThreadPool(1, new WorkerThreadFactory());",
        // Spacing inside the call must not let the count slip past the guard.
        "+    var pool = Executors.newFixedThreadPool( 1 );",
        "+    var pool = Executors.newFixedThreadPool( 1 , factory);",
        "+    var pool = Executors.newFixedThreadPool(\t1\t);",
        // A block comment naming the count is the natural place to explain a pool of one.
        "+    var pool = Executors.newFixedThreadPool(1 /* one worker */);",
        "+    var pool = Executors.newFixedThreadPool(/* only one */ 1);",
        "+    var pool = Executors.newFixedThreadPool(1 /* worker */, factory);",
        // The evidence text is rejoined lines, so an explanation long enough to wrap is one the
        // scan really sees across the break.
        "+    var pool = Executors.newFixedThreadPool(1 /* one worker: the downstream\n"
            + "+        store is not safe for parallel writes */);",
        "+    var pool = Executors.newFixedThreadPool(1 /* exactly one worker, because the queue"
            + " must stay ordered for the replay to be deterministic */);",
        // A justification that cites its source: one URL is enough to run a comment past 256
        // characters, which is where the previous bound sat.
        "+    var pool = Executors.newFixedThreadPool(1 /* one worker per"
            + " https://github.com/org/repo/issues/12345#issuecomment-1234567890 and the four"
            + " incidents linked from it, all of which came from parallel writes to the same"
            + " ledger row while the nightly replay was running; the ordering guarantee the"
            + " downstream reconciler depends on is only worth having if exactly one thread"
            + " appends here, so please do not widen this pool without reading that thread"
            + " first */);",
        // The count wrapped onto a following added line: its leading '+' is a diff marker, not
        // code, and must not hide the count from the exclusion (#761).
        "+    var pool = Executors.newFixedThreadPool(\n+        1);",
        "+    var pool = Executors.newFixedThreadPool(\n+        1, factory);",
        // The same wrap on context lines was already excluded and must stay so.
        "     var pool = Executors.newFixedThreadPool(\n         1);",
      })
  void shouldNotTreatASingleThreadedFixedPoolAsConcurrentDispatch(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine + "\n").isEmpty(),
        "a one-thread pool genuinely serializes, so it does not refute the decline: " + codeLine);
  }

  /** The counterpart: any count above one does dispatch concurrently, however it is spelled. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    var pool = Executors.newFixedThreadPool(10);",
        // 11 starts with the same digit as 1 and must not be excluded with it.
        "+    var pool = Executors.newFixedThreadPool(11);",
        "+    var pool = Executors.newFixedThreadPool( 10 );",
        "+    var pool = Executors.newFixedThreadPool(8, factory);",
        "+    var pool = Executors.newFixedThreadPool(workers);",
        // A comment does not make a count knowable, and the class cannot evaluate an expression.
        "+    var pool = Executors.newFixedThreadPool(2 /* two */);",
        "+    var pool = Executors.newFixedThreadPool(1 + 0);",
        "+    var pool = Executors.newFixedThreadPool(2 /* two\n+        threads */);",
        // A genuinely concurrent count wrapped onto a following added line still registers.
        "+    var pool = Executors.newFixedThreadPool(\n+        8);",
      })
  void shouldTreatAMultiThreadedFixedPoolAsConcurrentDispatch(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine + "\n").isPresent(),
        "a pool of more than one thread dispatches concurrently: " + codeLine);
  }

  /**
   * A {@code //} inside a string literal is not a comment start. Cutting the line there threw away
   * the dispatch that followed it, so the decline stood over code that does dispatch concurrently.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // A protocol-relative URL in a Java/JS string literal.
        "+    var base = \"//cdn.example.com\"; executor.submit(() -> run(ctx));",
        // A Go raw string literal.
        "+    raw := `a//b`; executor.submit(func() { run(ctx) })",
        // A C++ raw string literal, whose R\"( opener the scan must not read as a comment either.
        "+    auto path = R\"(prefix//rest)\"; executor.submit([]{ run(ctx); });",
        // A single-quoted literal.
        "+    var sep = '//'; executor.submit(() -> run(ctx));",
        // An escaped backslash closes its literal, so the escape still applies where it exists.
        "+    var dir = \"C:\\\\\"; executor.submit(() -> run(ctx));",
        // An unclosed opener is rescanned as text, so the later closed literal is still stepped
        // over whole rather than the line being cut at its quoted slashes.
        "+    let f = &'a ctx; var s = \"//cdn.example.com\"; executor.submit(() -> run(ctx));",
      })
  void shouldKeepDispatchEvidenceThatFollowsAQuotedDoubleSlash(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "the // sits inside a string literal, so the dispatch after it is live code: " + codeLine);
  }

  /**
   * Dispatch text quoted inside a string literal is prose, not live code. Matching it overruled a
   * maintainer whose "it runs serially" decline was correct — the over-fire direction, which is the
   * more expensive one because it argues with a maintainer who is right.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // A log or documentation string naming the construct.
        "+    var m = \"hand work to .submit( here\";",
        "+    log.info(\"call executor.execute( to enqueue\");",
        // A single-quoted and a backtick (Go raw) literal.
        "+    msg := 'use pool.submit( for async work'",
        "+    doc := `each event calls handler.execute(ctx)`",
        // Every other construct the matcher knows, quoted rather than run.
        "+    var s = \"Executors.newCachedThreadPool() would be wrong here\";",
        "+    var s = \"Executors.newFixedThreadPool(8) was removed\";",
        "+    var s = \"CompletableFuture.runAsync is not used\";",
        "+    var s = \"do not add new Thread( calls\";",
        "+    var s = \"items.parallelStream() is banned in this module\";",
        // An escaped quote does not close the literal early and expose the dispatch text.
        "+    var s = \"a\\\".submit(\";",
        // Two single-quoted strings on one line: the first's closer sits more than a char
        // literal's width from the next opener, so both stay literals and both are blanked.
        "+    var s = 'quote .submit( here' + 'more prose text here'",
        // The same shape with the openers far enough apart that even an escape-length span
        // cannot be mistaken for a char literal.
        "+    var s = 'quote .submit( here' and afterwards 'more prose text here'",
      })
  void shouldNotTreatDispatchTextInsideAStringLiteralAsEvidence(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine + "\n").isEmpty(),
        "the dispatch text sits inside a string literal, so it is not live code: " + codeLine);
  }

  /** The other direction: a real dispatch next to an unrelated literal still registers. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    log.info(\"enqueue\"); executor.submit(() -> run(ctx));",
        "+    executor.submit(() -> run(ctx)); log.info(\"enqueued one task\");",
        // The literal itself quotes dispatch text, and the real dispatch follows it.
        "+    log.info(\"about to .submit( work\"); executor.submit(() -> run(ctx));",
        // An unclosed opener is ordinary text, so the dispatch after it stays visible.
        "+    let f = &'a ctx; executor.submit(() -> run(ctx));",
        // A lifetime's apostrophe pairing with a later char literal's opener must not blank the
        // live code between them: the ; inside the would-be span marks it as code, not a literal.
        "+    let f = &'a ctx; executor.submit(() -> run(ctx)); let nl = '\\n';",
        "+    let f = &'a ctx; executor.submit(() -> run(ctx)); let sep = ',';",
        // A turbofish lifetime pairing with a later char literal: no ; sits inside the misread
        // span, so the lifetime position (after <) and the char-literal-shaped closer are the
        // tells that keep the dispatch between the apostrophes live.
        "+    foo::<'a>(executor.submit(|| ()), '\\n');",
        // Two lifetimes with the dispatch between them and no char literal at all.
        "+    fn go<'a>(e: &'a Exec) { e.submit(run); }",
        // A span holding a ; is code shape even with the apostrophe in column zero, where there
        // is no prefix character to consult.
        "+'a; b' executor.submit(() -> run(ctx))",
        // A stray apostrophe in an identifier pairing with a char literal's opener: neither a
        // lifetime prefix nor a ; exists, so the char-literal-shaped closer is the tell.
        "+    log(don't panic, executor.submit(() -> run(ctx)), '\\n')",
        // A trait-bound lifetime (not after & or <) pairing with a long char-literal escape: the
        // escape-shaped closer is the tell that keeps the dispatch live.
        "+    fn f<T: 'a>(e: &mut Exec) { e.submit(run) } let c = '\\u{1F600}';",
        "+    fn f<T: 'a>(e: &mut Exec) { e.submit(run) } let c = '\\u0041';",
      })
  void shouldKeepRealDispatchNextToAStringLiteral(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine + "\n").isPresent(),
        "the dispatch sits outside the literal, so it is live code: " + codeLine);
  }

  /** A one-line patch of {@code path} adding {@code codeLine}. */
  private static String namedPatch(String path, String codeLine) {
    return "diff --git a/" + path + " b/" + path + "\n@@ -1,1 +1,2 @@\n+" + codeLine + "\n";
  }

  /**
   * #762, reopened: in a language whose apostrophe always opens a string, a single-quoted span is a
   * literal even when it holds a semicolon, which in a fragment naming no file marks a Rust
   * lifetime pair. Its dispatch text is prose and must not overrule a correct serial decline.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "script.py",
        "ui.ts",
        "app/ui.tsx",
        "lib/index.js",
        "worker.rb",
        "deploy.sh",
        "src/worker.php"
      })
  void shouldNotTreatQuotedDispatchWithASemicolonAsEvidenceInASingleQuoteStringFile(String path) {
    var code = namedPatch(path, "msg = 'queue a pool.submit(; then wait'");
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isEmpty(),
        "the quoted dispatch text is a string literal in " + path);
  }

  /** The other direction in the same files: real dispatch beside such a literal still registers. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "script.py|msg = 'queue a pool.submit(; then wait'; pool.submit(task)",
        "ui.ts|pool.submit(task); log('queued; .execute( later')",
        "ui.ts|log('a; b'); executor.execute(task); log('c; d')",
      })
  void shouldKeepRealDispatchBesideASemicolonLiteralInASingleQuoteStringFile(String pathAndLine) {
    var parts = pathAndLine.split("\\|", 2);
    var code = namedPatch(parts[0], parts[1]);
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isPresent(),
        "the dispatch sits outside the literal: " + pathAndLine);
  }

  /**
   * Where the apostrophe can be a lifetime or a char literal, the tells still decide: a named Rust
   * file and a Java file read the lifetime shapes exactly as a fragment naming no file does.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "    let f = &'a ctx; executor.submit(() -> run(ctx)); let nl = '\\n';",
        "    foo::<'a>(executor.submit(|| ()), '\\n');",
        "    fn go<'a>(e: &'a Exec) { e.submit(run); }",
        "    fn f<T: 'a>(e: &mut Exec) { e.submit(run) } let c = '\\u{1F600}';",
      })
  void shouldKeepTheLifetimeTellsInARustFile(String codeLine) {
    for (var path : List.of("src/lib.rs", "Worker.java")) {
      assertTrue(
          RebuttalContradiction.find(RACE_FINDING, "It runs serially.", namedPatch(path, codeLine))
              .isPresent(),
          "the lifetime pair is not a literal in " + path + ": " + codeLine);
    }
  }

  /**
   * The mirror of the case above: a real trailing comment must stay stripped. Honouring a backslash
   * escape inside a Go raw string — where a backslash is literal — stepped over the closing
   * backtick, left the quote state open, and let the comment's own text pose as live code.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // A Windows path in a Go raw string, then a real comment naming a dispatch.
        "+    path := `C:\\`; // executor.submit(() -> run(ctx));",
        // The same shape with no literal involved at all.
        "+    var n = count; // executor.submit(() -> run(ctx));",
        // An opener with no closer is not a literal: a Rust lifetime, and an apostrophe in prose.
        "+    let f = handler(&'a ctx); // executor.submit(() -> run(ctx));",
        "+    var n = count; // don't let this executor.submit(task) come back",
        // A closed literal earlier on the line must not consume the resumed scan.
        "+    var a = \"//x\"; let f = &'a ctx; // executor.submit(() -> run(ctx));",
        // A closed literal after the unclosed opener is stepped over, and the real comment
        // beyond it is still stripped.
        "+    let f = &'a ctx; var s = \"//x\"; // executor.submit(() -> run(ctx));",
        // A file URL keeps its three slashes rather than reading as a comment.
        "+    var u = \"file:///etc/hosts\"; // executor.submit(() -> run(ctx));",
        // The scheme carve-out still applies after the unclosed opener, so the resumed scan lands
        // on the real comment rather than on the URL's slashes.
        "+    let u = &'a; see http://example.com // executor.submit(() -> run(ctx));",
        // A second // after the same unclosed opener must not move the cut past the first.
        "+    let f = &'a ctx; // note // executor.submit(() -> run(ctx));",
      })
  void shouldNotReadACommentAsDispatchEvidenceAfterABackslash(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isEmpty(),
        "a dispatch named only in a comment is not live code, so the decline stands: " + codeLine);
  }

  /** The resumed scan after an unclosed opener must cut at the comment, not before the code. */
  @Test
  void shouldKeepDispatchBeforeACommentOnALineWithAnUnclosedQuote() {
    var codeLine = "+    let f = &'a ctx; executor.submit(() -> run(ctx)); // one per request\n";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "the dispatch is live code before the comment, so it still refutes the decline");

    var loneSlash = "+    let f = &'a ctx; executor.submit(() -> run(ctx)); /\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", loneSlash).isPresent(),
        "a single trailing slash opens no comment, so there is nothing to strip");
  }

  static Stream<Arguments> commentScanEdgeCases() {
    return Stream.of(
        arguments(
            "an escaped quote does not close the literal, so the // after it is still quoted",
            "+    var s = \"a\\\"//b\"; executor.submit(() -> run(ctx));",
            true),
        arguments(
            "a URL scheme's :// is not a comment start",
            "+    var u = http://example.com; executor.submit(() -> run(ctx));",
            true),
        arguments(
            "a line opening with // is comment from its very first character",
            "// executor.submit(() -> run(ctx));",
            false),
        arguments(
            "a lone / is division, and a trailing / ends the line without opening a comment",
            "+    var half = total / 2; executor.submit(() -> run(ctx)); /",
            true));
  }

  /** Edge shapes of the comment scan, each turning on one decision the scan makes alone. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("commentScanEdgeCases")
  void shouldFindTheCommentStartOutsideStringLiterals(String name, String code, boolean refuted) {
    assertEquals(
        refuted,
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isPresent(),
        name);
  }

  @Test
  void shouldStillStripARealTrailingLineCommentAfterAStringLiteral() {
    var commented = "+    var base = \"//cdn.example.com\"; // executor.submit(() -> run(ctx));\n";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", commented).isEmpty(),
        "a dispatch that only appears in a line comment is not live code");
  }

  @Test
  void shouldSkipARebuttalTooLargeToAnalyze() {
    var huge = "It is single-threaded. ".repeat(2000);

    assertTrue(huge.length() > 20_000, "the fixture must exceed the analysis cap");
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, huge, DISPATCHING_CODE).isEmpty(),
        "an unread reply keeps its decline — skipping is the conservative outcome");
  }

  @Test
  void shouldQuoteTheEarliestClaimWhicheverArgumentItBelongsTo() {
    // Two claims in two different sentences. "only ever called from" is declared LAST but appears
    // FIRST; "no race" is declared earlier but appears later. The quote must follow position in the
    // reply, not the order the patterns happen to be declared in — otherwise splitting the original
    // single alternation would have silently changed which sentence gets quoted back at the
    // maintainer.
    var rebuttal = "It is only ever called from the command path. Anyway there is no race.";

    var contradiction = RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE);

    assertTrue(contradiction.isPresent());
    assertEquals(
        "It is only ever called from the command path.",
        contradiction.get().claim(),
        "the earliest claim in the reply wins, regardless of which pattern matched it");

    // The mirror image: now the FIRST-declared argument is also the one appearing first, so the
    // later match must be rejected rather than overwrite it. Both directions together pin the
    // quote to position alone.
    var mirrored =
        RebuttalContradiction.find(
            RACE_FINDING, "It is single-threaded. Anyway there is no race.", DISPATCHING_CODE);

    assertTrue(mirrored.isPresent());
    assertEquals("It is single-threaded.", mirrored.get().claim());
  }

  @Test
  void shouldRespectDeclineWhenTheCodeShowsNoConcurrentDispatch() {
    var rebuttal = "pause() is only ever called from the /pause command path — single-threaded.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, SERIAL_CODE).isEmpty(),
        "without concurrent-dispatch evidence in the reviewed code the maintainer is trusted");
  }

  @Test
  void shouldRespectDeclineWhenTheFindingIsNotAboutConcurrency() {
    var styleFinding =
        ReviewResponse.Finding.builder()
            .risk("low")
            .confidence("high")
            .file("src/A.java")
            .line(3)
            .title("Method name is misleading")
            .description("rename it")
            .build();

    assertTrue(
        RebuttalContradiction.find(
                styleFinding, "It only ever runs single-threaded anyway.", DISPATCHING_CODE)
            .isEmpty(),
        "the concurrency family must not fire on a finding that is not about concurrency");
  }

  @Test
  void shouldIgnoreClaimsThatAppearOnlyInQuotedMarkdown() {
    var rebuttal =
        """
        > Race condition — two deliveries can both pass the check. It is not single-threaded.

        ```java
        // only ever called from the command path
        ```

        Yes, agreed in principle, but we are not changing it in this PR.
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a blockquote or fenced block is quoted material, not the maintainer's own assertion");
  }

  @Test
  void shouldIgnoreClaimsThatAppearOnlyInsideASingleBacktickSpan() {
    var rebuttal =
        "Declining — the bot's own text says `it never runs concurrently`, but that quote is not"
            + " our position and the finding is accepted risk for this release.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a claim quoted inside a single-backtick span is not the maintainer's own assertion");
  }

  @Test
  void shouldIgnoreClaimsThatAppearOnlyInsideADoubleBacktickSpan() {
    var rebuttal =
        "Declining — the constant is named ``RUNS_SERIALLY`` for historical reasons only, and the"
            + " finding is accepted risk for this release.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a claim quoted inside a double-backtick span is not the maintainer's own assertion");
  }

  @Test
  void shouldIgnoreClaimsThatAppearOnlyInsideATripleBacktickSpanOnOneLine() {
    var rebuttal =
        "Declining — the docstring literally reads ```runs serially per key``` and we are keeping"
            + " that wording; no code change in this PR.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "an inline triple-backtick pair is consumed as a fenced block, never as an assertion");
  }

  @Test
  void shouldNotLetASpanInsideABlockquoteLineSplitItsTailIntoAnAssertion() {
    var rebuttal =
        """
        > The bot's finding names the pool `serial`; the executor runs the single-threaded pool
        Accepted risk, we are not changing this in the current release.
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a blockquoted line must be dropped whole even when it contains a code span");
  }

  @Test
  void shouldStripADoubleBacktickSpanThatQuotesALoneBacktick() {
    var rebuttal =
        "Declining — the config literally reads ``x`single-threaded pool`` and we accept the risk"
            + " for this release.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a double-backtick span quoting a lone backtick must be stripped whole, not half-stripped"
            + " at the first inner backtick pair");
  }

  @Test
  void shouldStripASingleBacktickSpanWhoseBodyCarriesALongerBacktickRun() {
    var rebuttal =
        "Declining — the config literally reads `the pool is a``single-threaded pool` and we"
            + " accept the risk for this release.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a single-backtick span closes at the next run of exactly one backtick, so a longer"
            + " interior run is body text and the span must be stripped whole");
  }

  @Test
  void shouldStripASpanContainingOneLineEnding() {
    var rebuttal =
        "Declining — the doc quotes `the handler is\nsingle-threaded by design` but that is the"
            + " bot's wording, and the finding is accepted risk for this release.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a span crossing one line ending is a valid CommonMark span and must be stripped whole");
  }

  @Test
  void shouldTreatABacktickRunSpanningTwoLineEndingsAsLiteralText() {
    var rebuttal =
        """
        See the note` about pooling.

        Separately, the handler is single-threaded so there is no race here, per the runbook`.""";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isPresent(),
        "a backtick pair spanning more than one line ending is not stripped, so the assertion"
            + " after the paragraph break must still be re-checked");
  }

  @Test
  void shouldTreatAnUnclosedBacktickRunAsLiteralText() {
    var rebuttal =
        "Declining — see the `runbook section on pooling; the handler is single-threaded and"
            + " there is no race here.";

    var contradiction = RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE);

    assertTrue(
        contradiction.isPresent(),
        "an unclosed backtick run is literal text and must not swallow the assertion after it");
    assertTrue(
        contradiction.get().claim().contains("single-threaded"),
        "the note must quote the assertion, was: " + contradiction.get().claim());
  }

  @Test
  void shouldTreatABacktickRunAtTheEndOfTheReplyAsLiteralText() {
    var rebuttal = "The handler is single-threaded, so there is no race here — see `";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isPresent(),
        "a backtick run that ends the reply never closes and must stay literal");
  }

  @Test
  void shouldStripASpanWhoseBodyIsExactlyTheLengthBound() {
    // 984 filler characters plus " single-threaded" make the body exactly 1000 characters, the
    // same maximum the regex passes this scanner replaced would strip.
    var rebuttal =
        "Declining — the doc quotes `"
            + "x".repeat(984)
            + " single-threaded` and the finding is accepted risk for this release.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "a span whose body sits exactly at the length bound must still be stripped whole");
  }

  @Test
  void shouldNotLetADistantCloserBeyondTheBoundSwallowTheReply() {
    var rebuttal =
        "Opening quote `starts here. "
            + "x".repeat(1200)
            + " The handler is single-threaded, there is no race.` end of quote.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isPresent(),
        "a closer beyond the length bound must not let one backtick swallow the reply; the"
            + " assertion inside the unswallowed text must still be re-checked");
  }

  @Test
  void shouldNotBridgeAClaimPhraseAcrossAStrippedSpan() {
    var rebuttal =
        "Accepted risk — per the runbook the deliveries drain one at a`beat`time only in the"
            + " diagram, and we are not changing the code in this PR.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isEmpty(),
        "stripping a span must not join its neighbours into a claim phrase the reply never made");
  }

  @Test
  void shouldMatchTheSameSentenceWhenTheClaimPhraseIsRealRatherThanBridged() {
    var rebuttal =
        "Accepted risk — per the runbook the deliveries drain one at a time only in the"
            + " diagram, and we are not changing the code in this PR.";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE).isPresent(),
        "the bridging probe is only meaningful if the unspanned phrase in the same sentence"
            + " does match");
  }

  @Test
  void shouldStillContradictWhenTheAssertionSitsOutsideTheBacktickedQuotation() {
    var rebuttal =
        "Declining, `executor.submit` here is on the single-threaded pool, so there is no race.";

    var contradiction = RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE);

    assertTrue(
        contradiction.isPresent(),
        "the single-threaded assertion outside the code span must still be re-checked");
    assertTrue(
        contradiction.get().claim().contains("single-threaded pool"),
        "the note must quote the assertion, was: " + contradiction.get().claim());
  }

  @Test
  void shouldRespectDeclineWhenThereIsNoCodeToCheckAgainst() {
    var rebuttal = "It is single-threaded, so there is no race.";

    assertTrue(RebuttalContradiction.find(RACE_FINDING, rebuttal, "").isEmpty());
    assertTrue(RebuttalContradiction.find(RACE_FINDING, rebuttal, null).isEmpty());
    assertTrue(RebuttalContradiction.find(RACE_FINDING, null, DISPATCHING_CODE).isEmpty());
    assertTrue(RebuttalContradiction.find(null, rebuttal, DISPATCHING_CODE).isEmpty());
  }

  @Test
  void shouldReadTheConcurrencySignalFromTheDescriptionWhenTheFindingHasNoTitle() {
    var untitled =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.java")
            .line(7)
            .description(
                "Two deliveries can interleave between the check and the insert — a data race.")
            .build();

    assertTrue(
        RebuttalContradiction.find(untitled, "It runs serially.", DISPATCHING_CODE).isPresent(),
        "a null title must not hide the concurrency signal carried by the description");
  }

  @Test
  void shouldReadTheConcurrencySignalFromTheTitleWhenTheFindingHasNoDescription() {
    var undescribed =
        ReviewResponse.Finding.builder()
            .risk("medium")
            .confidence("low")
            .file("src/A.java")
            .line(7)
            .title("Race condition on the paused-PR insert")
            .build();

    assertTrue(
        RebuttalContradiction.find(undescribed, "It runs serially.", DISPATCHING_CODE).isPresent(),
        "a null description must not hide the concurrency signal carried by the title");
  }

  @Test
  void shouldQuoteOnlyTheClaimSentenceOfALongerReply() {
    var rebuttal =
        "Thanks for the flag, I dug into this one. The command path is single-threaded."
            + " Closing it out.";

    var contradiction = RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE);

    assertTrue(contradiction.isPresent());
    assertEquals(
        "The command path is single-threaded.",
        contradiction.get().claim(),
        "the quote must start after the preceding sentence, not at the top of the reply");
  }

  @Test
  void shouldQuoteAWholeUnterminatedReplyAsTheClaim() {
    // The claim opens the reply and the reply never ends a sentence, so the quote runs from the
    // first character to the last with no terminator on either side.
    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "single-threaded here", DISPATCHING_CODE);

    assertTrue(contradiction.isPresent());
    assertEquals("single-threaded here", contradiction.get().claim());
  }

  @ParameterizedTest
  @ValueSource(strings = {"!", "?", ";", ".", "\n"})
  void shouldStopTheQuotedClaimAtEverySentenceTerminator(String terminator) {
    var rebuttal = "Nope, it is single-threaded" + terminator + " Moving on to the next thing";

    var contradiction = RebuttalContradiction.find(RACE_FINDING, rebuttal, DISPATCHING_CODE);

    assertTrue(contradiction.isPresent());
    assertFalse(
        contradiction.get().claim().contains("Moving on"),
        "the quote must stop at the terminator, was: " + contradiction.get().claim());
  }

  @Test
  void shouldQuoteEvidenceOnTheLastLineWhenTheCodeHasNoTrailingNewline() {
    var codeEndingOnTheDispatch =
        "diff --git a/Worker.java\n@@ -1,2 +1,3 @@\n+    pool.submit(task);";

    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeEndingOnTheDispatch);

    assertTrue(contradiction.isPresent());
    assertEquals("pool.submit(task);", contradiction.get().evidence());
  }

  @Test
  void shouldNotQuoteAConcurrentDispatchThatOnlyAppearsOnARemovedLine() {
    // The maintainer deleted the dispatch in this revision, so the finding's premise is no longer
    // refuted by live code. A removed (-) line must not be quoted as evidence, and clip() would
    // otherwise strip the leading '-' and present the deleted line as if it still ran (F3).
    var removedDispatch =
        "diff --git a/Worker.java\n@@ -1,3 +1,2 @@\n-    pool.submit(task);\n+    run(task);\n";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", removedDispatch).isEmpty(),
        "a dispatch that survives only on a removed line is not live code and keeps the decline");
  }

  @Test
  void shouldNotQuoteAConcurrentDispatchThatOnlyAppearsInALineComment() {
    // The dispatch is mentioned only in a // comment on an added line — commented-out or
    // explanatory text, not live code — so it must not refute the decline (F3).
    var commentedDispatch =
        """
        diff --git a/Worker.java
        @@ -1,2 +1,3 @@
        +    // executor.submit(() -> run(ctx)); removed, now synchronous
        +    run(ctx);
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", commentedDispatch).isEmpty(),
        "a dispatch mentioned only in a line comment is not live code and keeps the decline");
  }

  @Test
  void shouldNotTreatAUrlSchemeSlashesAsALineComment() {
    // A "://" URL scheme must not be mistaken for a // line-comment start when stripping comments
    // from right-side code, so a dispatch on a later line is still seen as live evidence (F3).
    var codeWithUrl =
        """
        diff --git a/Worker.java
        @@ -1,2 +1,3 @@
        +    var docs = "http://example.com/submit";
        +    executor.submit(() -> run(ctx));
        """;

    var contradiction = RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeWithUrl);

    assertTrue(
        contradiction.isPresent(),
        "the URL's // is a scheme, not a comment, so the dispatch below it stays live evidence");
    assertEquals("executor.submit(() -> run(ctx));", contradiction.get().evidence());
  }

  @Test
  void shouldStripALeadingListDashFromTheQuotedClaim() {
    // A maintainer's reply written as a markdown bullet ("- ...") is still their assertion; the
    // leading "- " must be trimmed from the quoted claim.
    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "- It is single-threaded.", DISPATCHING_CODE);

    assertTrue(contradiction.isPresent());
    assertEquals(
        "It is single-threaded.",
        contradiction.get().claim(),
        "the leading list dash must be stripped from the quote");
  }

  @Test
  void shouldQuoteAConcurrentDispatchThatSurvivesOnAContextLine() {
    // The dispatch is on an unchanged context line (space-prefixed): still live code, so it refutes
    // the decline and the marker is stripped from the quote.
    var contextDispatch =
        "diff --git a/Worker.java\n@@ -1,3 +1,3 @@\n     pool.submit(task);\n+    log(task);\n";

    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", contextDispatch);

    assertTrue(contradiction.isPresent());
    assertEquals("pool.submit(task);", contradiction.get().evidence());
  }

  /**
   * A multi-character delimiter whose content legally holds an interior quote. The single-character
   * quote toggle the scanner used to run closed on that quote, so a {@code //} still inside the
   * literal truncated the line and the dispatch after it never reached the matcher — the
   * false-negative direction, which lets a decline that was wrong stand (#651).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // A Java text block quoting HTML: idiomatic in a Java 25 codebase, not exotic.
        "+    var html = \"\"\"<a href=\"//cdn.example.com\">x</a>\"\"\";"
            + " executor.submit(() -> run(ctx));",
        // A Python triple-quoted string holding an apostrophe.
        "+    s = '''a'b//c'''; executor.submit(lambda: run(ctx))",
        // C++ raw strings: bare, with a named delimiter, and with an encoding prefix.
        "+    auto path = R\"(a\"b//c)\"; executor.submit([]{ run(ctx); });",
        "+    auto q = R\"sql(a\"b//c)sql\"; executor.submit([]{ run(ctx); });",
        "+    auto p = u8R\"(a\"b//c)\"; executor.submit([]{ run(ctx); });",
        // An escape inside a text block does not close it early either.
        "+    var t = \"\"\"a\\\"b//c\"\"\"; executor.submit(() -> run(ctx));",
        // A raw string in the first column: the prefix scan must stop at the start of the line.
        "+R\"(a\"b//c)\"; executor.submit(() -> run(ctx));",
      })
  void shouldKeepDispatchAfterALiteralWhoseInteriorQuoteDoesNotCloseIt(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "the interior quote does not close the literal, so the dispatch after it is live code: "
            + codeLine);
  }

  /** A literal that stays open at the end of a line resumes on the next line of the same hunk. */
  @Test
  void shouldKeepDispatchAfterATextBlockWhoseEscapeEndsTheLine() {
    var code = "+    var t = \"\"\"a\\\n+        b\"\"\"; executor.submit(() -> run(ctx));\n";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isPresent(),
        "the text block closes on the second line, so the dispatch after it is live code");
  }

  /**
   * Dispatch text inside a block comment is not live code. The scan stripped line comments and
   * nothing else, so a construct sitting in a block comment was quoted back as evidence and
   * overruled a maintainer whose decline was right — the over-fire direction (#651).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    var n = count; /* executor.submit(() -> run(ctx)); */\n+    run(ctx);\n",
        """
        +    /* one dispatch we removed:
        +     * executor.submit(() -> run(ctx));
        +     */
        +    run(ctx);
        """,
      })
  void shouldNotTreatDispatchTextInsideABlockCommentAsEvidence(String code) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isEmpty(),
        "a dispatch named only in a block comment is not live code and keeps the decline: " + code);
  }

  /** The mirror: a closed block comment must not swallow the live code that follows it. */
  @Test
  void shouldKeepDispatchAfterAClosedBlockComment() {
    var codeLine = "+    /* deferred */ executor.submit(() -> run(ctx));\n";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "the dispatch sits after the block comment, so it is live code");
  }

  /**
   * A literal that spans lines — a text block, a Go raw string, a C++ raw string — carries its
   * state to the next line of the same hunk, so the dispatch text quoted inside it is blanked
   * rather than matched as live code (#651).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        """
        +    var doc = \"""
        +        hand work to executor.submit(task) here
        +        \""";
        """,
        "+    doc := `\n+      each event calls handler.submit(ctx)\n+    `\n",
        "+    auto sql = R\"sql(\n+      hand work to executor.submit(task)\n+    )sql\";\n",
      })
  void shouldNotTreatDispatchTextInsideALiteralThatSpansLinesAsEvidence(String code) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isEmpty(),
        "the dispatch text is quoted inside a multi-line literal, so it is not live code: " + code);
  }

  /**
   * A JavaScript template literal's {@code ${…}} interpolation is live code, not quoted text.
   * Blanking the backtick literal whole erased a real dispatch sitting inside one — the
   * false-negative direction, opposite to the quoted-text over-fire the blanking exists to close.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    const m = `job ${executor.submit(task)} queued`;",
        // A template nested inside an interpolation of another template.
        "+    const m = `a ${ `b ${executor.submit(t)}` } c`;",
        // Braces inside the interpolation must not close it early.
        "+    const m = `${ fn({k: v}) } ${executor.submit(t)}`;",
      })
  void shouldKeepDispatchInsideATemplateLiteralInterpolation(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "an interpolation is live code, so the dispatch inside it refutes the decline: "
            + codeLine);
  }

  /** The mirror: a string literal inside an interpolation is still quoted text. */
  @Test
  void shouldNotTreatQuotedTextInsideATemplateInterpolationAsEvidence() {
    var codeLine = "+    const m = `${map[\"hand work to .submit( here\"]}`;\n";

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isEmpty(),
        "the dispatch text sits in a string inside the interpolation, so it is not live code");
  }

  /**
   * A statement label ends in a colon too, so testing only the character before the slashes read
   * {@code case 1://} as a URL scheme and kept the real comment after it as live code — the
   * over-fire direction, where a dispatch named only in a comment overrules a correct decline.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    case 1:// executor.submit(() -> run(ctx));",
        "+    default:// note: executor.submit(() -> run(ctx));",
        "+  retry:// executor.submit(() -> run(ctx));",
      })
  void shouldNotTreatALabelColonAsAUrlScheme(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isEmpty(),
        "the colon belongs to a label, so what follows is a comment: " + codeLine);
  }

  /**
   * The scheme carve-out used to skip exactly one slash pair, so a URL whose own path holds a
   * doubled slash was cut at the second pair and the dispatch after it was lost. A recognised
   * scheme now consumes the whole URL token.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    var url = http://example.com//v1; executor.submit(() -> run(ctx));",
        "+    var url = https://example.com//v1//v2; executor.submit(() -> run(ctx));",
        "+    var f = file:///etc//hosts; executor.submit(() -> run(ctx));",
        // A URL in the first column: the scheme scan must stop at the start of the line.
        "+http://example.com//v1; executor.submit(() -> run(ctx));",
        // A URL that runs to the end of the line, with the dispatch before it.
        "+    executor.submit(() -> run(ctx)); var u = http://example.com//v1",
      })
  void shouldKeepDispatchAfterAUrlWhosePathHoldsADoubledSlash(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "the doubled slash belongs to the URL, so the dispatch after it is live code: " + codeLine);
  }

  /**
   * {@code R"} only opens a raw string when a well-formed delimiter and its {@code (} follow, and
   * when it is not the tail of an identifier. Everything else falls back to a plain string literal,
   * which is what the scan did before raw strings were modelled.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // No ( at all: an ordinary string with an R in front of it (a Python raw string).
        "+    var s = R\"nodelim\"; executor.submit(() -> run(ctx));",
        // Whitespace cannot appear in a C++ raw-string delimiter.
        "+    var s = R\"a b(c)\"; executor.submit(() -> run(ctx));",
        // A delimiter longer than any real one.
        "+    var s = R\"abcdefghijklmnopqr(x)\"; executor.submit(() -> run(ctx));",
        // The R is the last character of an identifier, not a raw-string prefix.
        "+    var s = fooR\"(a)\"; executor.submit(() -> run(ctx));",
        // A capital R that opens no literal at all.
        "+    Runnable r = () -> run(ctx); executor.submit(r);",
      })
  void shouldFallBackToAPlainStringWhenARawStringOpenerIsNotWellFormed(String codeLine) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", codeLine).isPresent(),
        "the literal closes at its quote, so the dispatch after it is live code: " + codeLine);
  }

  /**
   * Carried state is bounded to one hunk. An unclosed block comment blanks the rest of the hunk it
   * opens in — the safe direction, since blanking only ever keeps a decline — and the next hunk
   * header starts from live code again, so one stray delimiter cannot silence a whole patch.
   */
  @Test
  void shouldBoundCarriedLexicalStateToTheHunkThatOpensIt() {
    var withinHunk =
        """
        diff --git a/Worker.java
        @@ -1,2 +1,4 @@
        +    var n = count; /* deferred:
        +    executor.submit(() -> run(ctx));
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", withinHunk).isEmpty(),
        "an unclosed block comment blanks the rest of its hunk, which keeps the decline");

    var nextHunk =
        """
        diff --git a/Worker.java
        @@ -1,2 +1,3 @@
        +    var n = count; /* deferred:
        @@ -20,2 +20,3 @@
        +    executor.submit(() -> run(ctx));
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", nextHunk).isPresent(),
        "the hunk header ends the carried state, so the next hunk's dispatch is live code");
  }

  /**
   * A patch whose hunk starts inside a Java text block shows the closing delimiter without its
   * opener — the shape a diff of this repository's own history produces constantly, since a text
   * block constant sits just above the code most hunks touch. Reading that closer as an opener
   * inverts every literal below it and blanks the live code in between, which is the false-negative
   * this scan exists to avoid; a delimiter with a statement terminator after it ends a literal, it
   * does not start one (JLS 3.10.6).
   */
  @Test
  void shouldNotReadATextBlockCloserAtTheTopOfAHunkAsAnOpener() {
    var midLiteral =
        """
        diff --git a/ReviewResult.java
        @@ -340,6 +385,10 @@ public record ReviewResult(
        \s
               \""";
        \s
        +    executor.submit(() -> run(ctx));
        """;

    var contradiction = RebuttalContradiction.find(RACE_FINDING, "It runs serially.", midLiteral);

    assertTrue(
        contradiction.isPresent(),
        "the hunk opens inside a text block, so its first delimiter closes one and the dispatch"
            + " below it is live code");
    assertEquals("executor.submit(() -> run(ctx));", contradiction.get().evidence());

    // The other spelling of the same closer: a text block concatenated with what follows it, where
    // the terminator sits a space away from the delimiter.
    var concatenated =
        """
        diff --git a/ReviewResult.java
        @@ -340,6 +385,10 @@ public record ReviewResult(
        \s
               \""" + SUFFIX;
        +    executor.submit(() -> run(ctx));
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", concatenated).isPresent(),
        "a closer whose terminator is a space away still ends a literal rather than starting one");
  }

  /**
   * A text block that ends an array initialiser or a subscript is followed by a brace or a bracket,
   * neither of which was a statement terminator to the closer rule — so the delimiter that ends it
   * read as an <em>opener</em> and blanked the live code below it, which is the very case the rule
   * was written to prevent for {@code """;} (#651).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // The last element of an array initialiser: the closer, a brace, a semicolon.
        "};",
        // A text block used as a subscript, or the last element of a list literal.
        "];",
      })
  void shouldReadATextBlockCloserFollowedByABraceOrABracketAsACloser(String terminator) {
    var code =
        """
        diff --git a/Fixtures.java
        @@ -340,6 +385,10 @@ final class Fixtures {
        \s
               \"""%s
        +    executor.submit(() -> run(ctx));
        """
            .formatted(terminator);

    var contradiction = RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code);

    assertTrue(
        contradiction.isPresent(),
        "the delimiter closes the initialiser's text block, so the dispatch below it is live code: "
            + terminator);
    assertEquals("executor.submit(() -> run(ctx));", contradiction.get().evidence());
  }

  /**
   * The closer rule holds only where a language forbids a body after the opener (JLS 3.10.6). A Go
   * raw string and a JavaScript template literal start their body immediately, so a body that opens
   * with a statement terminator made the scan read the literal's own <em>closing</em> backtick as
   * an opener, push a region, and blank the real dispatch on the next line — the false-negative
   * class this scan exists to close (#651).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        // Go: a raw string holding a separator, dispatch on the next body line.
        "+    sep := `;abc`\n+    executor.submit(() -> run(ctx));\n",
        // Kotlin and Python do let a triple-quoted body follow the opener, so a literal that closes
        // on its own line opened one however its body starts — the closer rule may not claim it.
        "+    val sep = \"\"\", \"\"\"\n+    executor.submit(task);\n",
        "+    tail = '''); END'''\n+    executor.submit(task)\n",
      })
  void shouldNotReadALiteralsOwnCloserAsAnOpenerWhenItsBodyStartsWithATerminator(String code) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isPresent(),
        "the literal closes on its own line, so the dispatch after it is live code: " + code);
  }

  /**
   * The mirror of the same misreading: scanned as a closer, the whole line stayed live and the
   * dispatch words quoted inside the literal were matched as evidence, overruling a decline that
   * was right — the expensive direction (#651).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "+    const m = `, hand work to .submit( here`;\n",
        "+    s = '''; hand work to .submit( here'''\n",
        // The same shape spanning lines, where nothing on the opener's line can close it:
        // Python is the only language in the corpus that spells a literal with ''', and it
        // lets the body follow the opener, so the rule has no premise to stand on there.
        "+    s = '''; hand work to executor.submit(task)\n+    and more'''\n",
      })
  void shouldNotTreatQuotedTextAsLiveBecauseItsBodyStartsWithATerminator(String code) {
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isEmpty(),
        "the dispatch text sits inside the literal, so it is not live code: " + code);
  }

  /**
   * What restricting the rule costs, kept explicit: a hunk that starts inside a Go raw string shows
   * only its closing backtick, which now reads as an opener and blanks the rest of the hunk. That
   * is the under-fire direction — a decline that stands is this class's default outcome — and it is
   * the side every ambiguity here is resolved toward, unlike the reading it replaces, which made a
   * template literal's own quoted body live code.
   */
  @Test
  void shouldBlankTheHunkWhenOnlyAGoRawStringsClosingBacktickIsVisible() {
    var code =
        """
        diff --git a/worker.go
        @@ -10,4 +10,6 @@ func run(ctx context.Context) {
             hand work to executor.submit here
           `)
        +  executor.submit(func() { handle(ctx) })
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", code).isEmpty(),
        "a lone backtick has no reading that is safe both ways, so it blanks and keeps the decline");
  }

  /**
   * The reviewed code arrives as {@code ReviewDiffFormatter} builds it: file sections whose patch
   * sits inside a ```` ```diff ```` fence. A fence line is not a diff body line, so its backticks
   * must not open a template literal that blanks the hunk under it.
   */
  @Test
  void shouldNotLetAMarkdownFenceInTheFormattedDiffBlankTheHunk() {
    var formatted =
        """
        ### src/main/java/Worker.java (modified, +1 -0)
        ```diff
        @@ -1,2 +1,3 @@
        +    executor.submit(() -> run(ctx));
        ```
        """;

    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "It runs serially.", formatted).isPresent(),
        "the ```diff fence is a section delimiter, not a literal opener");
  }

  /** A legal C++ raw-string delimiter runs to sixteen characters; the window has to see the '('. */
  @Test
  void readsARawStringWithTheMaximalDelimiter() {
    var diff =
        """
        diff --git a/src/a.cc b/src/a.cc
        @@ -1,2 +1,3 @@
        +    auto s = R"0123456789abcdef(a"b//c)0123456789abcdef"; executor.submit(run);
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff)
            .isPresent(),
        "the dispatch after a maximal-delimiter raw string is live code and must be seen");
  }

  /**
   * A trailing backslash carries a single-line literal onto the next line; its body stays quoted.
   */
  @Test
  void keepsABackslashContinuedStringQuotedOnTheNextLine() {
    var diff =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,4 @@
        +    const char* s = "log: hand work to \\
        +        executor.execute( here"; return 0;
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff).isEmpty(),
        "the continued literal's remainder is quoted text, not a dispatch");
  }

  /** Trailing whitespace after the continuation backslash is still a continuation. */
  @Test
  void keepsAContinuedStringQuotedWhenSpacesFollowTheBackslash() {
    var diff =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,4 @@
        +    const char* s = "log: hand work to \\  \s
        +        executor.execute( here"; return 0;
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff).isEmpty(),
        "spaces after the backslash do not turn the literal back into live code");
  }

  /** An escaped backslash at the line end is a character, not a continuation. */
  @Test
  void readsAnEscapedBackslashAtLineEndAsNoContinuation() {
    var diff =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,4 @@
        +    const char* s = "path\\\\";\s
        +    executor.execute(run);
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff)
            .isPresent(),
        "the literal closed on its own line, so the dispatch below it is live");
  }

  /** A line that is nothing but backslashes is read to its start without running past it. */
  @Test
  void readsALineOfOnlyBackslashesAsAContinuation() {
    var diff =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,5 @@
        +    const char* s = "hand work to \\
        +\\
        +        executor.execute( here"; return 0;
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff).isEmpty(),
        "the literal is still open across the backslash-only line");
  }

  @Test
  void readsAQuoteFollowedOnlyBySpacesAsProse() {
    var diff =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,5 @@
        +    puts("  \s
        +    executor.execute(work);
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff)
            .isPresent(),
        "a lone quote with nothing after it opens no literal, so the next line is live code");
  }

  @Test
  void readsABodyOfOnlyBackslashesByParity() {
    var continued =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,5 @@
        +    const char* s = "\\\\\\
        +        executor.execute( here"; return 0;
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", continued)
            .isEmpty(),
        "three backslashes are an escaped one plus a continuation");
    var escaped =
        """
        diff --git a/src/a.c b/src/a.c
        @@ -1,3 +1,5 @@
        +    const char* s = "\\\\
        +    executor.execute(work);
        """;
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", escaped)
            .isPresent(),
        "two backslashes are one escaped backslash and no continuation");
  }

  /**
   * #651 review. The backtick is Go's raw string and JavaScript's template literal, and the two
   * disagree on a backslash. In a JavaScript file {@code \`} is an escaped backtick; reading it as
   * the closer scanned the rest of the literal as live code and overruled a maintainer who was
   * right. The diff header names the file, and its extension decides.
   */
  @ParameterizedTest
  @ValueSource(strings = {"js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts", "vue", "svelte"})
  void keepsAnEscapedBacktickInsideATemplateLiteral(String extension) {
    var diff =
        "diff --git a/src/a."
            + extension
            + " b/src/a."
            + extension
            + "\n@@ -1,3 +1,5 @@\n"
            + "+    const m = `prefix \\` hand work to executor.submit(task) here`;\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff).isEmpty(),
        "the escaped backtick does not close the template literal in a ." + extension + " file");
  }

  /**
   * The Go reading stays where the file is not JavaScript, or names no extension at all: the
   * backslash is literal, the backtick after it closes the raw string, and the code after it is
   * live.
   */
  @ParameterizedTest
  @ValueSource(strings = {"src/a.go", "src/Makefile", "src/v1.2/README"})
  void readsABackslashAsLiteralInsideABacktickOutsideJavaScript(String path) {
    var diff =
        "diff --git a/"
            + path
            + " b/"
            + path
            + "\n@@ -1,3 +1,5 @@\n"
            + "+    s := `C:\\`; executor.submit(task)\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff)
            .isPresent(),
        "a backslash before the closing backtick is literal in " + path);
  }

  /**
   * #814. A Kotlin raw string has no escapes, so a backslash right before its closer is literal and
   * the closer closes it. Read with the escape a Java text block has, {@code \"} stepped over the
   * first quote of the closer, the literal stayed open for the rest of the hunk, and the dispatch
   * on the next line was blanked — the under-fire that lets a wrong decline stand. The diff header
   * names the file, and a Kotlin extension turns the escape off for the {@code """} row.
   */
  @ParameterizedTest
  @ValueSource(strings = {"kt", "kts"})
  void readsABackslashAsLiteralInsideAKotlinRawString(String extension) {
    var diff =
        "diff --git a/src/a."
            + extension
            + " b/src/a."
            + extension
            + "\n@@ -1,3 +1,5 @@\n"
            + "+    val dir = \"\"\"C:\\Users\\\"\"\"\n"
            + "+    executor.submit(task)\n";

    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff);

    assertTrue(
        contradiction.isPresent(),
        "the raw string closes on its own line, so the dispatch below it is live in a ."
            + extension
            + " file");
    assertEquals("executor.submit(task)", contradiction.get().evidence());
  }

  /**
   * Everything that is not Kotlin keeps the escape on the {@code """} row, and so does a fragment
   * that names no file: a Java text block that quotes {@code \"""} stays quoted past it, which is
   * the reading the escape exists for, and the Kotlin shape blanks its hunk as it always has —
   * under-fire, the direction every unnamed ambiguity resolves toward.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "diff --git a/src/a.java b/src/a.java\n",
        "diff --git a/src/a.py b/src/a.py\n",
        "diff --git a/src/Makefile b/src/Makefile\n",
        ""
      })
  void keepsTheTextBlockEscapeOutsideKotlin(String header) {
    var textBlock =
        header
            + "@@ -1,3 +1,5 @@\n"
            + "+    var s = \"\"\"a \\\"\"\" hand work to .submit( here\"\"\"; var n = 1;\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", textBlock)
            .isEmpty(),
        "the escaped quote does not close the text block, so its body is not live code under: "
            + header);

    var rawString =
        header
            + "@@ -1,3 +1,5 @@\n"
            + "+    val dir = \"\"\"C:\\Users\\\"\"\"\n"
            + "+    executor.submit(task)\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", rawString)
            .isEmpty(),
        "without a Kotlin extension the escape stays on and the literal stays open under: "
            + header);
  }

  /**
   * #814. The closer rule holds only where the opener must end its line (JLS 3.10.6). Kotlin and
   * Python let a triple-quoted body follow the opener, so a body that starts with a terminator and
   * runs past its line was read as a closer and scanned as live code, and the dispatch words quoted
   * inside it overruled a decline that was right — the expensive direction. The diff header names
   * the file, and a Kotlin or Python extension turns the rule off for the {@code """} row.
   */
  @ParameterizedTest
  @ValueSource(strings = {"kt", "kts", "py"})
  void doesNotReadATerminatorLedTripleQuoteAsACloserInKotlinOrPython(String extension) {
    var diff =
        "diff --git a/src/a."
            + extension
            + " b/src/a."
            + extension
            + "\n@@ -1,3 +1,5 @@\n"
            + "+    s = \"\"\"; hand work to executor.submit(task)\n"
            + "+    and more\"\"\"\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff).isEmpty(),
        "the dispatch text sits inside the literal, so it is not live code in a ."
            + extension
            + " file");
  }

  /**
   * The rule the Java measurement keeps (57 blanked statement lines without it) does not move: a
   * hunk that starts inside a Java text block shows its closer with a terminator after it, and that
   * closer still ends a literal rather than opening one — in a Java file, in a file with no
   * extension, and in a fragment that names no file.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "diff --git a/src/a.java b/src/a.java\n",
        "diff --git a/src/Makefile b/src/Makefile\n",
        ""
      })
  void keepsTheTextBlockCloserRuleOutsideKotlinAndPython(String header) {
    var diff =
        header
            + "@@ -340,6 +385,10 @@ public record ReviewResult(\n"
            + "       \"\"\";\n"
            + "+    executor.submit(() -> run(ctx));\n";

    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff);

    assertTrue(
        contradiction.isPresent(),
        "the hunk opens inside a text block, so its first delimiter closes one under: " + header);
    assertEquals("executor.submit(() -> run(ctx));", contradiction.get().evidence());
  }

  /**
   * What turning the rule off costs, kept explicit: a Kotlin or Python hunk that starts inside a
   * triple-quoted literal shows only its closer, which now reads as an opener and blanks the rest
   * of the hunk. That is the under-fire direction — a decline that stands is this class's default
   * outcome — and the same side the Go raw string resolves toward.
   */
  @ParameterizedTest
  @ValueSource(strings = {"kt", "py"})
  void blanksTheHunkWhenOnlyAKotlinOrPythonTripleQuoteCloserIsVisible(String extension) {
    var diff =
        "diff --git a/src/a."
            + extension
            + " b/src/a."
            + extension
            + "\n@@ -10,4 +10,6 @@\n"
            + "     hand work to executor.submit here\n"
            + "   \"\"\";\n"
            + "+    executor.submit(task)\n";
    assertTrue(
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", diff).isEmpty(),
        "a lone triple quote has no safe reading both ways in a ."
            + extension
            + " file, so it blanks and keeps the decline");
  }

  /**
   * The reviewed code the bot actually re-checks is {@code ReviewDiffFormatter}'s output, where a
   * file is named by its {@code ### path (status, +N -M)} section heading and the GitHub patch
   * under it starts at {@code @@} — there is no {@code diff --git} line in it at all. The heading
   * has to name the file to the scanner, or the profile never applies outside a bare patch.
   */
  @ParameterizedTest
  @ValueSource(strings = {"### src/a.kt (modified, +2 -0)", "### src/a.kt"})
  void readsTheFileFromTheFormattedSectionHeading(String heading) {
    var formatted =
        heading
            + "\n```diff\n"
            + "@@ -1,3 +1,5 @@\n"
            + "+    val dir = \"\"\"C:\\Users\\\"\"\"\n"
            + "+    executor.submit(task)\n"
            + "```\n";

    var contradiction =
        RebuttalContradiction.find(RACE_FINDING, "Declining: this runs serially.", formatted);

    assertTrue(
        contradiction.isPresent(),
        "the section heading names a Kotlin file, so its raw string closes and the dispatch below"
            + " it is live: "
            + heading);
    assertEquals("executor.submit(task)", contradiction.get().evidence());
  }

  // #947: legs 1 and 2 alone, for a decline no model call weighed.

  @Test
  void unconfirmedPremiseNamesTheClaimSentenceWithoutAnyCode() {
    var claim =
        RebuttalContradiction.unconfirmedPremise(
            RACE_FINDING, "Declining. This cannot run concurrently; there is one caller.");

    assertEquals(Optional.of("This cannot run concurrently;"), claim);
    var note = RebuttalContradiction.unconfirmedPremiseNote(claim.orElseThrow());
    assertTrue(note.startsWith(RebuttalContradiction.NOTE_LEAD_IN), note);
    assertTrue(note.contains("\"This cannot run concurrently;\""), note);
    assertTrue(note.endsWith("Reply again to keep the decline."), note);
  }

  @Test
  void unconfirmedPremiseIsEmptyWhenAnyLegIsMissing() {
    var notConcurrency =
        ReviewResponse.Finding.builder()
            .risk("low")
            .file("src/A.java")
            .line(1)
            .title("Typo in log line")
            .description("typo")
            .build();

    assertTrue(RebuttalContradiction.unconfirmedPremise(null, "it runs serially").isEmpty());
    assertTrue(RebuttalContradiction.unconfirmedPremise(RACE_FINDING, null).isEmpty());
    assertTrue(
        RebuttalContradiction.unconfirmedPremise(notConcurrency, "it runs serially").isEmpty());
    assertTrue(
        RebuttalContradiction.unconfirmedPremise(RACE_FINDING, "We accept the risk.").isEmpty());
    assertTrue(
        RebuttalContradiction.unconfirmedPremise(
                RACE_FINDING, "it runs serially " + "x".repeat(20_001))
            .isEmpty());
    // A quoted claim is not the maintainer asserting it.
    assertTrue(
        RebuttalContradiction.unconfirmedPremise(RACE_FINDING, "> it cannot run concurrently")
            .isEmpty());
  }

  static Stream<Arguments> commentMarkers() {
    return Stream.of(
        arguments("// shared by every goroutine", 2),
        arguments("   /// doc", 6),
        arguments("\t// tab", 3),
        arguments("\u00a0# no-break space", 2),
        arguments("/* block", 2),
        arguments("/** doc", 3),
        arguments(";; lisp", 2),
        arguments("# python", 1),
        arguments("## heading", 2),
        arguments("#", 1),
        arguments(" * continued", 2),
        arguments("*/", 2),
        arguments("**/ closed", 3),
        arguments("-- sql", 2),
        arguments("--", 2),
        arguments(" ".repeat(40) + "// x", 42),
        arguments(" ".repeat(41) + "// x", -1),
        arguments("#include <x>", -1),
        arguments("*p = q;", -1),
        arguments("*/x", -1),
        arguments("--- rule", -1),
        arguments("/x", -1),
        arguments("-x", -1),
        arguments("code();", -1),
        arguments("", -1));
  }

  /**
   * The whole-line comment marker is read by a scan (Sonar's regex-complexity rule): the marker and
   * the rest of its run for {@code //}, {@code /*} and {@code ;}; a space or the line's end after
   * {@code #}, {@code *}, a block close or {@code --}; at most forty characters of indent.
   */
  @ParameterizedTest
  @MethodSource("commentMarkers")
  void aWholeLineCommentMarkerEndsAfterItsRun(String line, int end) {
    assertEquals(end, RebuttalContradiction.commentMarkerEnd(line));
  }

  // The note names the finding's path, which the pull request chose, as a name.
  @Test
  void theUnconfirmedDeclineNoteNamesThePathAsAName() {
    for (var name : PostedNames.HOSTILE_OR_INVISIBLE) {
      var finding =
          ReviewResponse.Finding.builder()
              .risk("high")
              .file(name)
              .line(4)
              .title("Race")
              .description("d")
              .build();

      PostedNames.assertInert(
          RebuttalContradiction.unconfirmedDeclineNote(
              finding, BotIdentity.of("thrillhousebot[bot]")));
    }
  }

  // #1701: the note of a finding kept open over a reply ends its reason and names what settles it.

  private static final BotIdentity BOT = BotIdentity.of("thrillhousebot[bot]");

  /** The part of the note after its reason, for a finding about code. */
  private static final String CODE_EXITS =
      " To settle it, change the code, reply `@thrillhousebot resolved` on its thread, or decline"
          + " it on the PR conversation with `@thrillhousebot declined <path>:<line> — <title>` and"
          + " the reason on the next line.";

  /**
   * One full stop ends the reason before the exits: none is added after one that ends a sentence,
   * closing quotes, brackets and emphasis markers aside, and the reason is put in as it reads,
   * blanks around it cut.
   */
  @ParameterizedTest
  @MethodSource("endedReasons")
  void theReplyNoteEndsItsReasonWithOneFullStop(String reason, String ended) {
    assertEquals(
        RebuttalContradiction.REPLY_LEAD_IN + " " + ended + CODE_EXITS,
        RebuttalContradiction.unsettledReplyNote(reason, BOT));
  }

  static Stream<Arguments> endedReasons() {
    return Stream.of(
        arguments("still there", "still there."),
        arguments("  still there \n", "still there."),
        arguments("The fix is not pushed yet.", "The fix is not pushed yet."),
        arguments("Is it fixed?", "Is it fixed?"),
        arguments("Not yet!", "Not yet!"),
        arguments("It stops at…", "It stops at…"),
        arguments("The reply says \"done.\"", "The reply says \"done.\""),
        arguments("The reply says ‘done.’", "The reply says ‘done.’"),
        arguments("The reply says “done.”", "The reply says “done.”"),
        arguments("(See the executor.)", "(See the executor.)"),
        arguments("[See the executor.]", "[See the executor.]"),
        arguments("It still calls 'run'", "It still calls 'run'."),
        arguments("It still calls `run()`", "It still calls `run()`."),
        arguments("See the executor (Main.scala)", "See the executor (Main.scala)."),
        arguments("The reply quotes \"done\"", "The reply quotes \"done\"."),
        arguments(")", ")."),
        arguments(ModelStatusScreen.CONTRADICTED_NOTE, ModelStatusScreen.CONTRADICTED_NOTE),
        // The directives after the reason are code spans: a backtick of the reason that no run of
        // its own closes is escaped, so it cannot pair with theirs, and a reason over two lines
        // is put on the line they are on, where the backticks pair.
        arguments("It still calls `run()", "It still calls \\`run()."),
        arguments("It still calls `run()` and ``x", "It still calls `run()` and \\`\\`x."),
        arguments("still\nthere", "still there."),
        arguments("`run()` on\nthe `next line", "`run()` on the \\`next line."),
        // A sentence that ends inside emphasis: GitHub would show the full stop twice.
        arguments("The fix is **not in the diff.**", "The fix is **not in the diff.**"),
        arguments("See *the executor.*", "See *the executor.*"),
        arguments("See _the executor._", "See _the executor._"),
        arguments("See __the executor.__", "See __the executor.__"),
        arguments("The thread is ~~open.~~", "The thread is ~~open.~~"),
        arguments("It says ***\"done.\"***", "It says ***\"done.\"***"),
        arguments("The fix is **not in the diff**", "The fix is **not in the diff**."),
        arguments("The thread is ~~open~~", "The thread is ~~open~~."),
        arguments("**", "**."),
        // A marker that opens no emphasis before it closes none: the sentence still needs its end.
        arguments("The file still imports java.util.*", "The file still imports java.util.*."),
        arguments("The pattern is .*", "The pattern is .*."),
        arguments("It reads the files under src/**", "It reads the files under src/**."),
        arguments("It still calls __init__", "It still calls __init__."),
        arguments("It reads ~", "It reads ~."),
        // A marker before it that could open emphasis is not enough: what the run closes must end
        // a sentence after a word, which a pattern standing alone or after a blank does not.
        arguments("Use *.java, not .*", "Use *.java, not .*."),
        arguments("Matches src/*.java and .*", "Matches src/*.java and .*."),
        arguments("It imports java.util.* and java.io.*", "It imports java.util.* and java.io.*."),
        arguments("Matches *.java or src/.*", "Matches *.java or src/.*."),
        arguments(".*", ".*."),
        arguments("It splits on ** and then on a.*", "It splits on ** and then on a.*."),
        // Emphasis that closes a sentence ended after a word, through brackets, a number or
        // emphasis of another marker.
        arguments("**See (the executor).**", "**See (the executor).**"),
        arguments("**Released in 0.10.**", "**Released in 0.10.**"),
        arguments("**Bold _and italic._**", "**Bold _and italic._**"),
        arguments("**Done!**", "**Done!**"));
  }

  /**
   * The known limit of reading a trailing marker as closing emphasis: after a word's full stop,
   * with a marker before it that GitHub can open emphasis with, a pattern reads as emphasis (and
   * GitHub shows it so), so the reason gets no full stop of its own.
   */
  @Test
  void aPatternAfterAWordWithAnOpeningMarkerBeforeItReadsAsEmphasis() {
    assertEquals(
        RebuttalContradiction.REPLY_LEAD_IN + " Match *.java or foo.*" + CODE_EXITS,
        RebuttalContradiction.unsettledReplyNote("Match *.java or foo.*", BOT));
  }

  /**
   * The closers a reason ends with are read once, from the end, and each kind of marker among them
   * is looked up once: a model's reason that ends in a long run of them takes time in proportion to
   * its length.
   */
  @Test
  void aLongRunOfClosersIsReadInOnePass() {
    var reason = "It is open." + "*_\"".repeat(100_000);

    var note =
        assertTimeoutPreemptively(
            Duration.ofSeconds(2), () -> RebuttalContradiction.unsettledReplyNote(reason, BOT));

    assertTrue(note.endsWith("*_\"." + CODE_EXITS), note.substring(note.length() - 300));
  }

  /**
   * No reply note says that replying again keeps a decline: a further reply on the thread is
   * weighed like the first, and only the decline re-check's push-back ends on a second one.
   */
  @Test
  void theReplyNoteNeverAsksForASecondReply() {
    for (var reason :
        List.of(
            "The executor still runs it.",
            ModelStatusScreen.CONTRADICTED_NOTE,
            ModelStatusScreen.DESCRIPTION_HELD_NOTE)) {
      var note = RebuttalContradiction.unsettledReplyNote(reason, BOT);
      assertFalse(note.toLowerCase(Locale.ROOT).contains("reply again"), note);
      assertTrue(note.startsWith(RebuttalContradiction.REPLY_LEAD_IN + " "), note);
      assertTrue(RebuttalContradiction.explainsKeptFinding(note), note);
    }
  }

  /** The exits name the installation's own mention, never the shipped one. */
  @Test
  void theReplyNoteNamesTheDirectivesUnderTheInstallationsMention() {
    var note =
        RebuttalContradiction.unsettledReplyNote(
            ModelStatusScreen.DESCRIPTION_HELD_NOTE, BotIdentity.of("acme-reviewer[bot]"));

    assertTrue(
        note.endsWith(
            " To settle it, edit the description, change the code, reply `@acme-reviewer"
                + " resolved` on its thread, or decline it on the PR conversation with"
                + " `@acme-reviewer declined <path>:<line> — <title>` and the reason on the next"
                + " line."),
        note);
    assertFalse(note.contains("thrillhousebot"), note);
  }

  // A finding with no file is named by its line alone, as the other lists name it, not as "null".
  @Test
  void theUnconfirmedDeclineNoteNamesAFindingWithNoFileByItsLine() {
    var finding =
        ReviewResponse.Finding.builder()
            .risk("high")
            .line(4)
            .title("Race")
            .description("d")
            .build();

    var note =
        RebuttalContradiction.unconfirmedDeclineNote(
            finding, BotIdentity.of("thrillhousebot[bot]"));

    assertTrue(note.contains("no reply on the thread of `:4` comes from"), note);
    assertFalse(note.contains("null"), note);
  }
}
