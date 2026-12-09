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
import dev.thiagogonzaga.thrillhousebot.review.ai.CodeSpans;
import dev.thiagogonzaga.thrillhousebot.review.ai.ReviewResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic re-check of a maintainer's decline against the code the review actually saw.
 *
 * <p>A decline is a <em>claim</em>, not ground truth: a correct finding can be closed by an
 * incorrect rebuttal, and the rebuttal often names the very mechanism that makes the bug real. This
 * class answers one narrow question with high precision — does the reviewed code plainly contradict
 * the rebuttal's premise? — and says nothing at all otherwise, so the default stays "trust the
 * maintainer".
 *
 * <p>Exactly one contradiction family is detected, the one that is demonstrable from code text
 * alone: a <b>concurrency</b> finding declined on a <b>"this cannot run concurrently"</b> premise
 * while the reviewed code shows the path being <b>dispatched onto a shared executor / new
 * thread</b>. All three legs must hold:
 *
 * <ol>
 *   <li>the prior finding is about concurrency ({@link #CONCURRENCY_FINDING}) — a race, a
 *       check-then-act, thread-safety, atomicity;
 *   <li>the maintainer's reply asserts that concurrency is impossible ({@link
 *       #NO_CONCURRENCY_CLAIMS}) — "single-threaded", "runs serially", "only ever called from …";
 *   <li>the reviewed code contains a concurrent-dispatch construct ({@link #CONCURRENT_DISPATCHES})
 *       — an unbounded/pooled executor, {@code executor.submit/execute}, {@code CompletableFuture
 *       .runAsync}, {@code new Thread(...)}, {@code @Async}, {@code parallelStream()}.
 * </ol>
 *
 * <p>Leg 2 is deliberately evaluated on the reply with fenced code blocks and blockquotes removed:
 * a reply that merely quotes the bot's own finding, or pastes code, is not the maintainer asserting
 * anything (the same "never act on quoted markdown" rule the comment-command parsers follow).
 *
 * <p>Everything else — house style, intent, accepted risk, priority, "we'll do it later", or any
 * premise that is not refutable from code text — matches nothing here and keeps the decline.
 *
 * <p>{@link #unconfirmedPremise} reads legs 1 and 2 alone, for the one path where no model call
 * weighs a decline against its finding: a finding raised in a round older than the effective
 * previous one (#947).
 *
 * <p><b>Known limitation.</b> The evidence must be inside the material the review call saw (the
 * reviewed diff). When the contradicting mechanism lives in an unchanged file — the executor
 * producer of the dogfood PR, say — this check cannot see it and stays silent; only the
 * prompt-level rule in {@code PrReviewPrompts} can catch that case, and only when the model has
 * that context.
 */
final class RebuttalContradiction {

  /** Max characters of the reply sentence / code line quoted back in the status note. */
  private static final int QUOTE_LIMIT = 120;

  /** The header line that opens a file's section of a unified diff. */
  private static final String DIFF_GIT = "diff --git ";

  /** The prior finding must itself be about concurrency for this family to apply. */
  private static final Pattern CONCURRENCY_FINDING =
      Pattern.compile(
          "race condition|data race|\\brace\\b|concurrent|concurrency|thread[- ]saf"
              + "|time[- ]of[- ]check|toctou|check[- ]then[- ](?:act|insert|update|write)"
              + "|atomicity|not atomic|interleav",
          Pattern.CASE_INSENSITIVE);

  /**
   * The ways a maintainer asserts the flagged path cannot run concurrently, one small pattern per
   * argument rather than a single mega-alternation. Kept separate on purpose: this matcher decides
   * when the bot is allowed to overrule a human, so each argument has to be readable and testable
   * on its own, and every quantifier is bounded because the input is untrusted reply prose.
   *
   * <p>"Only ever called from X" is one of them: a single call site is the usual way a decline
   * argues a race away, and it is exactly the premise an asynchronous dispatch at that call site
   * refutes.
   */
  private static final List<Pattern> NO_CONCURRENCY_CLAIMS =
      List.of(
          // "the handler is single-threaded"
          ci("single[- ]threaded|\\bsingle thread\\b"),
          // "they run serially / one at a time"
          ci("(?:runs?|executed?) serially|serialized|sequentially|one at a time"),
          // "it cannot run concurrently"
          ci("(?:can ?not|can'?t) (?:run|be|happen|occur|execute)s? concurrent(?:ly)?"),
          // "it never runs concurrently"
          ci("never (?:run|be|happen|occur|execute)s? concurrent(?:ly)?"),
          // "there is no race here"
          ci("no concurrency|not concurrent|no race|(?:isn'?t|not) a race"),
          // "it is only ever called from one place"
          ci("only (?:ever )?(?:called|invoked|triggered|reached) from|the only caller"));

  /**
   * Code that dispatches work concurrently, again one small pattern per construct. A single call
   * site that hands the work to any of these does not serialize it: two events each dispatch, and
   * both run.
   */
  private static final List<Pattern> CONCURRENT_DISPATCHES =
      List.of(
          // an unbounded or pooled executor
          Pattern.compile(
              "newVirtualThreadPerTaskExecutor|newCachedThreadPool|newScheduledThreadPool"
                  + "|newWorkStealingPool"),
          // A fixed pool of more than one thread. A literal count of 1 is excluded, along with
          // the whitespace around it, up to the end of the argument — a closing paren, or the
          // comma of the ThreadFactory overload, which is the standard way to name a single
          // worker. Every spelling this misses reports a serial pool as concurrent dispatch and
          // overrules a decline that was right.
          //
          // Only whitespace has to be tolerated between the paren and the count because a block
          // comment explaining the count — /* one worker */, the natural thing to write next to a
          // pool of one — has already been blanked to spaces by LiveCodeScanner, wrapped across
          // lines or not. That is what removed the bounds this pattern used to carry: successive
          // rounds found a justification comment that wrapped, then one past 64 characters, then
          // one carrying a long URL past 256, each time because the bound had been asserted to sit
          // above "any real" annotation. A comment is prose and prose has no bound, so the fix was
          // to stop matching comments at all (#651). A possessive run over whitespace is linear,
          // needs no bound, and cannot backtrack to zero width and re-match past its own
          // lookahead, which is what let newFixedThreadPool( 1 ) escape.
          //
          // A count that is not a literal 1 — a variable, or an expression like 1 + 0 — reads as
          // concurrent. That is deliberate and matches newFixedThreadPool(workers): the class may
          // only overrule a decline on what the code plainly shows, and it cannot evaluate.
          Pattern.compile("newFixedThreadPool\\s*+\\(\\s*+(?!1\\s*+[,)])"),
          // handing the work to an executor
          Pattern.compile("\\.(?:submit|execute)\\s{0,16}\\("),
          // an asynchronous future
          Pattern.compile("CompletableFuture\\s{0,16}\\.\\s{0,16}(?:runAsync|supplyAsync)"),
          // a raw thread, an async annotation, or a parallel stream
          Pattern.compile(
              "new\\s{1,16}Thread\\s{0,16}\\(|@Async\\b|\\.parallelStream\\s{0,16}\\("));

  /**
   * Fenced code blocks in a markdown reply — quoted material, never the maintainer's assertion. The
   * body is bounded: an unbounded lazy match would rescan from every opening fence in a reply that
   * never closes one.
   */
  private static final Pattern FENCED_BLOCK =
      Pattern.compile("```.{0,10000}?```", Pattern.DOTALL | Pattern.MULTILINE);

  /**
   * Upper bound on how far {@link #stripInlineSpans} scans past an opening backtick run for its
   * closer. An opener whose closer sits beyond the bound is treated as unclosed — literal text — so
   * untrusted prose with a stray backtick cannot swallow the rest of the reply into one "span".
   * Text the bound leaves in place behaves exactly as it did before this scanner existed, so the
   * bound can narrow the fix, never widen the exposure; stripping only ever removes matches.
   */
  private static final int SPAN_BODY_BOUND = 1000;

  /**
   * Replies longer than this are not analyzed at all. It keeps the markdown-stripping scan over
   * untrusted prose bounded, and skipping is the conservative outcome: an unread reply keeps its
   * decline.
   */
  private static final int MAX_REBUTTAL_CHARS = 20_000;

  private static Pattern ci(String regex) {
    return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
  }

  private RebuttalContradiction() {}

  /**
   * The contradiction between {@code rebuttal} and {@code reviewedCode} for {@code finding}, or
   * empty when there is none — which is the overwhelmingly common case and means the decline
   * stands.
   */
  static Optional<Contradiction> find(
      ReviewResponse.Finding finding, String rebuttal, String reviewedCode) {
    if (finding == null || rebuttal == null || reviewedCode == null || reviewedCode.isBlank()) {
      return Optional.empty();
    }
    var asserted = concurrencyDeclineText(finding, rebuttal);
    if (asserted == null) {
      return Optional.empty();
    }
    Matcher claim = earliestMatch(NO_CONCURRENCY_CLAIMS, asserted);
    if (claim == null) {
      return Optional.empty();
    }
    // Match evidence only against right-side (added/context) code, with comments and quoted text
    // taken out of it: a dispatch the maintainer deleted this revision, or one that survives only
    // in a comment or a string, is not live code and must not reopen the finding by quoting a line
    // the code no longer runs (F3).
    var rightSide = rightSideCode(reviewedCode);
    Matcher evidence = earliestMatch(CONCURRENT_DISPATCHES, rightSide);
    if (evidence == null) {
      return Optional.empty();
    }
    return Optional.of(
        new Contradiction(
            sentenceAround(asserted, claim.start()), lineAround(rightSide, evidence.start())));
  }

  /**
   * The reply's asserted text when legs 1 and 2 can apply — a readable reply to a concurrency
   * finding — or {@code null}. An overlong reply is not analyzed, so its decline stands.
   */
  private static String concurrencyDeclineText(ReviewResponse.Finding finding, String rebuttal) {
    if (rebuttal.length() > MAX_REBUTTAL_CHARS
        || !CONCURRENCY_FINDING.matcher(findingText(finding)).find()) {
      return null;
    }
    return assertedText(rebuttal);
  }

  /**
   * The sentence in which {@code rebuttal} argues a concurrency finding away with a "this cannot
   * run concurrently" premise — legs 1 and 2 of {@link #find} — whether or not the reviewed code
   * refutes it, or empty (#947).
   *
   * <p>For a decline on a finding the effective previous round raised, the model weighs the reply
   * against the finding each round, and {@link #find} only adds the refutation the code plainly
   * shows. A finding raised in an older round has no such weighing, and the code refutes this
   * premise only when the dispatch is in the diff: a server that handles each request on its own
   * thread or goroutine never is. So on that path the premise is held for one more round rather
   * than taken on faith — the one push-back a lone decline gets — and a second reply keeps it.
   */
  static Optional<String> unconfirmedPremise(ReviewResponse.Finding finding, String rebuttal) {
    if (finding == null || rebuttal == null) {
      return Optional.empty();
    }
    var asserted = concurrencyDeclineText(finding, rebuttal);
    if (asserted == null) {
      return Optional.empty();
    }
    Matcher claim = earliestMatch(NO_CONCURRENCY_CLAIMS, asserted);
    return claim == null ? Optional.empty() : Optional.of(sentenceAround(asserted, claim.start()));
  }

  /**
   * Text in the reviewed code that states the code runs concurrently, comments included: the
   * instance "shared by every net/http goroutine" or "shared across goroutines", a handler "called
   * from multiple threads" or "used by all goroutines", "concurrent requests", "safe for concurrent
   * use". Not proof the way a dispatch construct is, so it never overrules a decline on its own; it
   * is what the note of a held decline cites instead of claiming the diff shows nothing (#963).
   * Every quantifier is bounded.
   */
  private static final List<Pattern> STATED_CONCURRENCY =
      List.of(
          ci(
              "shared (?:by|across|between|among) (?:(?:every|all|each|multiple|many|several"
                  + "|concurrent)\\b.{0,40}?\\b(?:goroutines?|threads?|requests?|handlers?"
                  + "|workers?|callers?)|goroutines|threads|requests|handlers|workers|callers)\\b"),
          ci(
              "\\b(?:called|invoked|accessed|used|runs?) (?:concurrently|in parallel|(?:from|by)"
                  + " (?:multiple|many|several|every|each|all|concurrent)"
                  + " (?:goroutines?|threads?|requests?|handlers?|workers?))"),
          ci(
              "\\bconcurrent"
                  + " (?:requests?|goroutines?|threads?|handlers?|callers?|access|use)\\b"));

  /**
   * The note of a decline held by {@link #unconfirmedPremise} (#963): when the reviewed code of the
   * finding's own file states that the path runs concurrently ({@link #STATED_CONCURRENCY}), the
   * note quotes the sentence that says so, since claiming the diff cannot confirm it would be
   * wrong; otherwise {@link #unconfirmedPremiseNote}. A statement in another file says nothing
   * about this path, and one the text denies ({@link #denies} before it) is not quoted as the
   * opposite of what it says. A comment wrapped across lines is read whole ({@link #statements}).
   */
  static String heldPremiseNote(String claim, String reviewedCode, String file) {
    // The code is read as the diff holds it, so its runs of combining marks are cut on this copy.
    // A decline is weighed only against code the review read, so there is always some here.
    var code =
        CombiningMarks.bounded(Objects.requireNonNull(reviewedCode, "no code to weigh it against"));
    for (var statement : statements(rightSideLines(code, file))) {
      var at = concurrencyStatedAt(statement);
      if (at >= 0) {
        return NOTE_LEAD_IN
            + REPLY_ARGUES
            + claim
            + "\", but the reviewed code says this path runs concurrently — \""
            + sentenceAround(statement, at)
            + "\". Reply again to keep the decline.";
      }
    }
    return unconfirmedPremiseNote(claim);
  }

  /** The start of every held decline's note: the claim the reply makes is quoted after it. */
  private static final String REPLY_ARGUES = " the reply argues \"";

  /**
   * Where {@code text} states concurrency, or {@code -1}: a {@link #STATED_CONCURRENCY} match that
   * a denial word does not govern ({@link #denies}: one in the same clause, at most {@value
   * #DENIAL_WORDS} words before it). Everything before the match is read, so the clause alone
   * decides how far back a denial reaches. A guard word earlier in the sentence ("the lock guards
   * every field, which is shared by every request goroutine") governs something else.
   */
  private static int concurrencyStatedAt(String text) {
    for (var pattern : STATED_CONCURRENCY) {
      var matcher = pattern.matcher(text);
      while (matcher.find()) {
        if (!denies(text.substring(0, matcher.start()))) {
          return matcher.start();
        }
      }
    }
    return -1;
  }

  /**
   * The text {@link #heldPremiseNote} reads for a statement: a run of whole-line comments joined
   * into one, each continuation's comment marker dropped, so a sentence wrapped across comment
   * lines ("shared by every request" / "goroutine in the server") is read whole, a denial on the
   * line before included; every other line on its own.
   */
  private static List<String> statements(List<String> lines) {
    var statements = new ArrayList<String>();
    StringBuilder comment = null;
    for (var line : lines) {
      var markerEnd = commentMarkerEnd(line);
      if (markerEnd < 0) {
        if (comment != null) {
          statements.add(comment.toString());
          comment = null;
        }
        statements.add(line);
      } else if (comment == null) {
        comment = new StringBuilder(line.strip());
      } else {
        comment.append(' ').append(line.substring(markerEnd).strip());
      }
    }
    if (comment != null) {
      statements.add(comment.toString());
    }
    return statements;
  }

  /** The most horizontal space read before a whole-line comment's marker. */
  private static final int MAX_COMMENT_INDENT = 40;

  /**
   * Where the marker that opens a whole-line comment ends in {@code line}, or {@code -1} when the
   * line is not one. The marker sits after at most {@value #MAX_COMMENT_INDENT} characters of
   * horizontal space: {@code //}, a block comment's opening or {@code ;}, each with the rest of its
   * run; or {@code #}, {@code *}, a block comment's close or {@code --} followed by a space or the
   * end of the line, so a code line such as {@code *p = q;}, {@code #include} or a {@code ---} rule
   * is not read as a comment. A scan rather than one expression keeps it linear and readable.
   */
  static int commentMarkerEnd(String line) {
    var at = 0;
    while (at < line.length() && at < MAX_COMMENT_INDENT && isHorizontalSpace(line.charAt(at))) {
      at++;
    }
    if (line.startsWith("//", at) || line.startsWith("/*", at)) {
      return runEnd(line, at + 1, line.charAt(at + 1));
    }
    if (line.startsWith(";", at)) {
      return runEnd(line, at, ';');
    }
    int end;
    if (line.startsWith("#", at)) {
      end = runEnd(line, at, '#');
    } else if (line.startsWith("*", at)) {
      end = runEnd(line, at, '*');
      end = line.startsWith("/", end) ? end + 1 : end;
    } else if (line.startsWith("--", at)) {
      end = at + 2;
    } else {
      return -1;
    }
    return end == line.length() || isHorizontalSpace(line.charAt(end)) ? end : -1;
  }

  /** The end of the run of {@code c} that starts at {@code from}. */
  private static int runEnd(String line, int from, char c) {
    var end = from;
    while (end < line.length() && line.charAt(end) == c) {
      end++;
    }
    return end;
  }

  private static boolean isHorizontalSpace(char c) {
    return c == '\t' || Character.isSpaceChar(c);
  }

  /** How many words a negator may sit before the statement it denies, within one clause. */
  private static final int DENIAL_WORDS = 6;

  /** The widest gap, in characters, read between two words of one clause. */
  private static final int MAX_GAP = 16;

  /** Words that deny what follows them in their clause ({@link #denies}). */
  private static final Set<String> NEGATORS =
      Set.of(
          "not", "never", "no", "nor", "none", "nothing", "nobody", "neither", "without", "cannot",
          "cant", "wont", "isnt");

  /** Verbs that refuse the statement's subject in its own clause ({@link #denies}). */
  private static final Set<String> REFUSALS =
      Set.of(
          "reject",
          "rejects",
          "prevent",
          "prevents",
          "avoid",
          "avoids",
          "forbid",
          "forbids",
          "disallow",
          "disallows",
          "block",
          "blocks",
          "prohibit",
          "prohibits",
          "exclude",
          "excludes",
          "preclude",
          "precludes",
          "refuse",
          "refuses",
          "disable",
          "disables");

  /** Words that open a new clause, so a negator before them governs another statement. */
  private static final Set<String> CLAUSE_OPENERS =
      Set.of(
          "and",
          "but",
          "or",
          "which",
          "that",
          "while",
          "whereas",
          "because",
          "since",
          "so",
          "though",
          "although",
          "yet",
          "unless",
          "except");

  /**
   * Words that open a subordinate clause: a refusing verb before one has an object of its own
   * ("prevents a deadlock when called from multiple threads", "blocks until concurrent requests
   * drain"), so it refuses that object, not the statement after them.
   */
  private static final Set<String> SUBORDINATORS =
      Set.of("when", "whenever", "if", "where", "until", "after", "before", "during", "as", "once");

  /** Words that turn a negator right before them into an affirmation: "not only shared …". */
  private static final Set<String> AFFIRMING = Set.of("only", "just", "merely");

  /**
   * Whether the text before a {@link #STATED_CONCURRENCY} statement turns it into a denial: a
   * negator in the same clause, at most {@value #DENIAL_WORDS} words before it with no clause
   * punctuation (a comma sets off an aside and does not count) or clause opener ("and", "but",
   * "which", "because" …) between ("not shared by every goroutine", "is not ever really called from
   * multiple threads", "nothing in it is shared across goroutines", any n't contraction: "doesn't
   * support concurrent use"), but not "not only" or "not just", which affirm; or a verb that
   * refuses the statement's subject anywhere in the same clause, whatever words sit between
   * ("rejects concurrent requests", "rejects all incoming concurrent requests", "prevents any
   * concurrent access"), unless a subordinating word ({@link #SUBORDINATORS}) opens a clause of its
   * own between them: "prevents a deadlock when called from multiple threads" refuses the deadlock,
   * not the statement. Lean to denying: a statement not quoted leaves the note saying the code does
   * not confirm concurrency, while a denial quoted as concurrency tells the maintainer the opposite
   * of what the code says. A verb that only protects shared state ("the lock guards every field
   * shared by every request goroutine", "serializes concurrent requests") still says the path is
   * reached concurrently, so it denies nothing. A gap is any horizontal space or hyphen, a
   * non-breaking space included, and a word counts as one whatever its length (a long identifier).
   * The words are read back from the statement, so the scan is linear in the clause.
   */
  private static boolean denies(String before) {
    var words = wordsBefore(before);
    var subordinate = false;
    for (var i = 0; i < words.size(); i++) {
      var word = words.get(i);
      if (i <= DENIAL_WORDS && isNegator(word)) {
        return i == 0 || !AFFIRMING.contains(words.get(i - 1));
      }
      if (CLAUSE_OPENERS.contains(word)) {
        return false;
      }
      if (!subordinate && REFUSALS.contains(word)) {
        return true;
      }
      subordinate = subordinate || SUBORDINATORS.contains(word);
    }
    return false;
  }

  /**
   * The words of the statement's clause before it, lowercased, nearest first: read back until a gap
   * wider than {@value #MAX_GAP} characters, or anything that is neither a gap nor a word character
   * (clause punctuation other than a comma, the start of the text), ends the clause. The whole
   * clause is read, so a refusing verb anywhere in it is seen; {@link #denies} bounds the negator's
   * reach itself.
   */
  private static List<String> wordsBefore(String before) {
    var words = new ArrayList<String>();
    var end = before.length();
    while (true) {
      var wordEnd = end;
      while (wordEnd > 0 && isGap(before.charAt(wordEnd - 1))) {
        wordEnd--;
      }
      var start = wordEnd;
      while (start > 0 && isWordChar(before.charAt(start - 1))) {
        start--;
      }
      if (end - wordEnd > MAX_GAP || start == wordEnd) {
        return words;
      }
      words.add(before.substring(start, wordEnd).toLowerCase(Locale.ROOT));
      end = start;
    }
  }

  private static boolean isNegator(String word) {
    return NEGATORS.contains(word)
        || (word.length() <= 11 && (word.endsWith("n't") || word.endsWith("n’t")));
  }

  /**
   * Whether {@code c} separates two words of one clause: horizontal space, a hyphen, or a comma,
   * which sets off an aside ("not, in practice, called from multiple threads") rather than ending
   * the clause, so a negator before it still governs the statement.
   */
  private static boolean isGap(char c) {
    return c == '-' || c == ',' || c == ' ' || c == '\t' || Character.isSpaceChar(c);
  }

  private static boolean isWordChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '\'' || c == '’';
  }

  /**
   * The note of a finding the review still reports open after a maintainer answered it on its
   * thread (#963): why it stays open, under {@link #REPLY_LEAD_IN}, so the review body explains why
   * the reply did not settle it as the deterministic re-check's notes do, then what settles it
   * (#1701). The reason is the model's own, or the content check's when it held a {@code resolved}
   * the model reported ({@link ModelStatusScreen}). Nothing here reads whether the reply declined
   * the finding or acknowledged it, so the note does not say it was a decline.
   *
   * <p>The note asks for no further reply. One is weighed like the first: no rule settles this hold
   * on a second reply the way a second reply ends the decline re-check's push-back, and on #1647
   * the model read both replies as a fix and the content check held the finding both times. So the
   * note names the exits that do settle it: changing the code, which lets the model's {@code
   * resolved} stand (editing the description first, for a finding held to the PR description,
   * {@link ModelStatusScreen#DESCRIPTION_HELD_NOTE}); a {@code resolved} directive replied on its
   * thread; and a {@code declined} directive on the PR conversation. The directives are code spans
   * under the installation's mention, as the bot's other hints are, and one full stop ends the
   * reason before them ({@link #endingASentence}).
   *
   * <p>The directives share a line with the model's own words, which come first ({@link
   * #beforeACodeSpan}).
   */
  static String unsettledReplyNote(String reason, BotIdentity botIdentity) {
    var held = beforeACodeSpan(reason);
    return REPLY_LEAD_IN
        + " "
        + endingASentence(held)
        + " To settle it, "
        + (ModelStatusScreen.DESCRIPTION_HELD_NOTE.equals(held)
            ? "edit the description, change the code"
            : "change the code")
        + ", reply `@"
        + botIdentity.primaryMention()
        + " resolved` on its thread, or decline it on the PR conversation with `@"
        + botIdentity.primaryMention()
        + " declined <path>:<line> — <title>` and the reason on the next line.";
  }

  /**
   * {@code text}, which may hold a reply's or a model's words, made ready for the bot to write a
   * code span after it on one line: put on one line, and each of its backticks that no run of its
   * own closes escaped ({@link CodeSpans#selfContained}). Such a backtick would pair with the
   * span's opening one, and the review body would post the mention and placeholders the span holds
   * as escaped text, not as the command they name.
   */
  static String beforeACodeSpan(String text) {
    return CodeSpans.selfContained(MarkdownSafe.oneLine(text));
  }

  /** What ends a sentence: a full stop, a question or exclamation mark, or an ellipsis. */
  private static final String SENTENCE_ENDS = ".?!…";

  /** What may follow the end of a sentence and still close it: closing quotes and brackets. */
  private static final String AFTER_SENTENCE_END = "\"'”’)]";

  /**
   * The markers that close emphasis ({@code *} or {@code _}, once or twice) or a strikethrough
   * ({@code ~~}), which may follow the end of a sentence too ({@link #closesEmphasis}).
   */
  private static final String EMPHASIS_MARKERS = "*_~";

  /**
   * {@code text} as a sentence: as it is when it already ends one, otherwise with a full stop, so
   * that a reason such as "still there" does not run into the sentence after it. It ends one when
   * the character before the closing quotes, brackets and emphasis markers it ends with ({@link
   * #pastClosers}) is a sentence end ({@link #SENTENCE_ENDS}) and those markers close emphasis
   * around it ({@link #closesEmphasis}): "not in the diff.**" does not show its full stop twice,
   * while {@code java.util.*} still gets one. The closers are read once, from the end.
   */
  private static String endingASentence(String text) {
    var tail = pastClosers(text, text.length());
    var ended =
        tail > 0 && SENTENCE_ENDS.indexOf(text.charAt(tail - 1)) >= 0 && closesEmphasis(text, tail);
    return ended ? text : text + ".";
  }

  /**
   * Whether the emphasis markers among the closers that end {@code text} from {@code tail} on close
   * emphasis around the sentence end before them, as in "not in the diff.**", rather than end a
   * pattern, as in {@code src/*.java and .*}: there is none, or the sentence end follows a letter
   * or digit, closing quotes and brackets aside (as in "(the executor).**"), and each marker has a
   * run before {@code tail} that can open emphasis ({@link #opensBefore}). A marker the text holds
   * nowhere before, as in {@code java.util.*}, or only before a blank, as in {@code java.util.* and
   * java.io.*}, opens nothing.
   */
  private static boolean closesEmphasis(String text, int tail) {
    var before = pastClosers(text, tail - 1);
    var afterAWord = before > 0 && Character.isLetterOrDigit(text.charAt(before - 1));
    for (var marker : EMPHASIS_MARKERS.toCharArray()) {
      if (text.indexOf(marker, tail) >= 0 && !(afterAWord && opensBefore(text, marker, tail))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether a run of {@code marker} before {@code end} in {@code text} can open emphasis: one that
   * a character other than a blank follows, as GitHub requires of an opening run. In {@code
   * java.util.* and} the marker is followed by a blank and opens nothing. Read from {@code end}
   * back, the last marker of a run is met first, and it is the one the run's next character
   * follows; {@code end} is right after a sentence end, so that character is in the text.
   */
  private static boolean opensBefore(String text, char marker, int end) {
    for (var at = text.lastIndexOf(marker, end - 1);
        at >= 0;
        at = text.lastIndexOf(marker, at - 1)) {
      var next = text.charAt(at + 1);
      if (next != marker && !isHorizontalSpace(next)) {
        return true;
      }
    }
    return false;
  }

  /** {@code at} moved back past the closing quotes, brackets and emphasis markers before it. */
  private static int pastClosers(String text, int at) {
    var end = at;
    while (end > 0
        && (AFTER_SENTENCE_END.indexOf(text.charAt(end - 1)) >= 0
            || EMPHASIS_MARKERS.indexOf(text.charAt(end - 1)) >= 0)) {
      end--;
    }
    return end;
  }

  /**
   * Lead-in of {@link #unsettledReplyNote}: a reply on the finding's thread was weighed and the
   * finding stays open. The review body surfaces it beside {@link #NOTE_LEAD_IN} ({@link
   * #explainsKeptFinding}).
   */
  static final String REPLY_LEAD_IN = "Reply on this finding's thread weighed, finding kept open:";

  /**
   * Lead-in of {@link #unconfirmedDeclineNote}: the finding was reported declined, but nobody with
   * confirmed write access declined it. The review body surfaces it like the other two ({@link
   * #explainsKeptFinding}).
   */
  static final String UNCONFIRMED_LEAD_IN = "Decline not accepted, finding kept open:";

  /**
   * The note on a finding reported declined with no maintainer behind the decline: which finding,
   * why the replies on its thread did not count, and the two ways someone with write access keeps
   * the decline. The location is the bot's own record of a path in the pull request, so it is
   * rendered as inert inline code.
   */
  static String unconfirmedDeclineNote(ReviewResponse.Finding finding, BotIdentity botIdentity) {
    return UNCONFIRMED_LEAD_IN
        + " no reply on the thread of "
        + ClosedFindingNames.locator(finding.file(), finding.line())
        + " comes from someone whose write access to this repository was confirmed. A reply there"
        + " from someone with write access keeps the decline, as does their `@"
        + botIdentity.primaryMention()
        + " declined <path>:<line> — <title>` comment on the PR conversation.";
  }

  /**
   * Whether {@code note} is one the review body shows as the reason a replied-on finding stays
   * open: a re-checked decline ({@link #NOTE_LEAD_IN}), a weighed reply ({@link #REPLY_LEAD_IN}) or
   * a decline nobody with write access made ({@link #UNCONFIRMED_LEAD_IN}).
   */
  static boolean explainsKeptFinding(String note) {
    return note != null
        && (note.startsWith(NOTE_LEAD_IN)
            || note.startsWith(REPLY_LEAD_IN)
            || note.startsWith(UNCONFIRMED_LEAD_IN));
  }

  /**
   * The added and context lines of the reviewed diff's section for {@code file}, removed lines left
   * out, comments kept: the text a note may quote as what the code says. A section starts at a
   * {@code diff --git} line or a {@code ### path} heading; lines before any section (a bare patch)
   * count as the file's own.
   */
  private static List<String> rightSideLines(String reviewedCode, String file) {
    var kept = new ArrayList<String>();
    var inFile = true;
    for (var line : reviewedCode.split("\n", -1)) {
      if (isHeading(line)) {
        inFile = headingPaths(line).contains(file);
      } else if (inFile && (line.startsWith("+") || line.startsWith(" "))) {
        kept.add(line.substring(1));
      }
    }
    return kept;
  }

  /** Whether {@code line} opens a file's section: a {@code diff --git} line or a heading. */
  private static boolean isHeading(String line) {
    return line.startsWith(DIFF_GIT) || line.startsWith("### ");
  }

  /**
   * The paths a section {@linkplain #isHeading heading} names, the one reading both {@link
   * #rightSideLines} (which section is the finding's file) and {@link #rightSideCode} (which file's
   * lexical profile applies) take: a {@code ### path (…)} heading's {@link #sectionPath}, or a
   * {@code diff --git a/<old> b/<new>} line's old and new path, none when it is not that shape. A
   * finding's file is its section's only by an exact path: {@code b/other/src/A.java} is another
   * file than {@code src/A.java}, and the finding's path is the diff's own spelling (#1022).
   */
  private static List<String> headingPaths(String heading) {
    if (heading.startsWith("### ")) {
      return List.of(sectionPath(heading));
    }
    var paths = heading.substring(DIFF_GIT.length());
    var split = paths.indexOf(" b/");
    if (!paths.startsWith("a/") || split < 0) {
      return List.of();
    }
    return List.of(paths.substring(2, split), paths.substring(split + 3));
  }

  /**
   * The status note of a decline held by {@link #unconfirmedPremise}: the claim, why it is not
   * taken on faith, and how to keep the decline. It says nothing about what the reviewed code
   * states: {@link #STATED_CONCURRENCY} recognizes common phrasings only, so a diff may state the
   * concurrency in words it does not match, and the note must not then claim the code cannot
   * confirm it. Opens with {@link #NOTE_LEAD_IN}, so the review body carries it as it carries a
   * contradiction's note.
   */
  static String unconfirmedPremiseNote(String claim) {
    return NOTE_LEAD_IN
        + REPLY_ARGUES
        + claim
        + "\", but no review has weighed that against this finding, which an earlier review"
        + " raised, so it is not taken on faith: what runs a path concurrently (a server that"
        + " handles each request on its own thread or goroutine, an executor in a file outside the"
        + " diff) is often not in the diff. Reply again to keep the decline.";
  }

  /**
   * Whether {@code rebuttal} asserts a premise of the kind {@link #find} exists to refute — a "this
   * cannot run concurrently" claim — or is too long to be read at all. {@link #find} can only
   * refute such a premise from the code in the reviewed diff, and the dispatch that makes it false
   * often lives outside it (PR #160's unbounded executor sat in a file the pull request never
   * touched). A decline that stands this round is therefore still not safe to remember across pull
   * requests when this is true: the learnings store (#38) keeps only declines whose premise is not
   * one the code could contradict.
   *
   * <p>Unlike {@link #find}, this does not also require the finding to use concurrency words. A
   * race can be described without them ("double-inserts on redelivery"), and here a false positive
   * only means one learning is not stored, while a false negative stores a decline that may
   * suppress a valid finding on every later pull request.
   */
  static boolean assertsRefutablePremise(String rebuttal) {
    if (rebuttal == null) {
      return false;
    }
    return rebuttal.length() > MAX_REBUTTAL_CHARS
        || earliestMatch(NO_CONCURRENCY_CLAIMS, assertedText(rebuttal)) != null;
  }

  /**
   * The reviewed patch reduced to the code the revision actually runs: removed ({@code -}) lines
   * are dropped and every remaining line is passed through {@link LiveCodeScanner}, so a dispatch
   * construct that was deleted, or that survives only inside a comment or a string literal, cannot
   * pose as live evidence. Added ({@code +}) and context lines are kept across every file in the
   * patch — cross-file evidence is intentional — with the leading {@code +} marker dropped: the
   * marker exists for display, not for matching, and a construct whose argument wraps onto a
   * following added line otherwise carries a {@code \n+} in the middle of its argument gap. That
   * broke the serial-pool exclusion of {@link #CONCURRENT_DISPATCHES} — {@code newFixedThreadPool(}
   * with the {@code 1)} on the next added line read as concurrent dispatch, because the {@code +}
   * is neither whitespace nor a comment and hid the count from the lookahead — precisely on the
   * code a pull request introduces (#761). Only the one marker column is dropped; the line's own
   * text (indentation included) stays verbatim, and {@link #clip} still tolerates a marker when
   * quoting.
   *
   * <p>The scanner's state is carried from one hunk body line to the next and reset on every other
   * line, so a text block or a block comment that opens on one added line and closes on the next is
   * read as one literal, while a delimiter left open cannot blank anything past its own hunk. The
   * lines that reset it are the ones that are not code in the first place: the {@code diff --git}
   * and {@code @@} headers, the {@code ### file} heading and the ```` ```diff ```` fence {@code
   * ReviewDiffFormatter} wraps each patch in — whose backticks would otherwise open a template
   * literal over the hunk beneath it. The two that name a file also hand it to the scanner.
   *
   * <p><b>What the scan still cannot decide.</b> Two residues need to know the language, which a
   * union-of-delimiters scan does not (#651). Python's {@code //} floor division reads as a comment
   * start and cuts the line, which loses evidence and keeps the decline — the safe direction. A
   * {@code #} comment is not a comment to this scan at all, so a dispatch named in one still reads
   * as live code, which is the expensive direction; stripping {@code #} everywhere is not the fix,
   * since it would cut a C {@code #include} and a CSS colour. Either needs a per-language comment
   * model, which is more than the per-file profile of delimiter facts the scanner does keep ({@link
   * LiveCodeScanner#fileNamed}): whether a backslash escapes inside a backtick or a triple quote,
   * whether a terminator after a triple quote marks a closer (#791, #814), and whether an
   * apostrophe always opens a string, so quoted dispatch text holding a semicolon in a Python or
   * TypeScript file is blanked rather than read as a Rust lifetime pair (#762). That profile is
   * read off the file the diff names — the {@code diff --git} header of a bare patch, or the {@code
   * ### path (…)} heading {@code ReviewDiffFormatter} puts over each file section, which is the
   * text the bot actually re-checks against: a GitHub patch starts at its first {@code @@} and
   * carries no {@code diff --git} line, so without the heading the profile never applied outside a
   * bare fragment. A fragment that names no file keeps the reading the table always had.
   */
  private static String rightSideCode(String reviewedCode) {
    var scanner = new LiveCodeScanner();
    var kept = new ArrayList<String>();
    for (var line : reviewedCode.split("\n", -1)) {
      // A unified-diff removed line (and the "---" old-file header) starts with '-'.
      if (line.startsWith("-")) {
        continue;
      }
      // An added line starts with '+' and a context line with a space; everything else is a
      // header, a heading or a fence, and carries no lexical state into or out of itself.
      var added = line.startsWith("+");
      var body = added || line.startsWith(" ");
      if (!body) {
        scanner.reset();
      }
      if (isHeading(line)) {
        // The new path names the file whose profile applies; a malformed line is read whole.
        var paths = headingPaths(line);
        scanner.fileNamed(paths.isEmpty() ? line : paths.getLast());
      }
      kept.add(scanner.scanLine(added ? line.substring(1) : line));
      if (!body) {
        scanner.reset();
      }
    }
    return String.join("\n", kept);
  }

  /**
   * The path a {@code ### path (status, +N -M)} section heading names, the shape {@code
   * ReviewDiffFormatter.formatFileSection} writes over every file. The status suffix is cut at its
   * last {@code " ("}, as {@code FindingQuoteValidator} cuts it; a heading without one is the path
   * whole.
   */
  private static String sectionPath(String heading) {
    var path = heading.substring(4);
    var suffix = path.lastIndexOf(" (");
    return suffix < 0 ? path : path.substring(0, suffix);
  }

  /**
   * The leftmost match of any pattern in {@code patterns}, or {@code null} when none matches. Every
   * pattern is tried and the earliest wins, so splitting one alternation into several keeps the
   * leftmost-match semantics the single pattern had and leaves the result independent of list
   * order.
   */
  private static Matcher earliestMatch(List<Pattern> patterns, String text) {
    Matcher earliest = null;
    for (var pattern : patterns) {
      var candidate = pattern.matcher(text);
      if (candidate.find() && (earliest == null || candidate.start() < earliest.start())) {
        earliest = candidate;
      }
    }
    return earliest;
  }

  /**
   * Lead-in of {@link Contradiction#note()}, shared with the review body surface ({@code
   * ReviewPublisher.noIssuesBody}) so a reopened decline can be told apart from an ordinary
   * unresolved note and rendered next to the "previous finding(s) remain unresolved" line (F6).
   */
  static final String NOTE_LEAD_IN = "Decline re-checked against the code and not accepted:";

  /** The quoted claim and the quoted code line that refutes it, both already trimmed for a note. */
  record Contradiction(String claim, String evidence) {

    /** One-line status note naming the contradiction, for {@code previous_findings_status}. */
    String note() {
      return NOTE_LEAD_IN
          + REPLY_ARGUES
          + claim
          + "\", but the reviewed code dispatches this path concurrently — \""
          + evidence
          + "\". A single call site does not serialize work handed to an executor or a new"
          + " thread, so the premise does not refute the finding. Reply again to keep the"
          + " decline.";
    }
  }

  private static String findingText(ReviewResponse.Finding finding) {
    return (finding.title() == null ? "" : finding.title())
        + "\n"
        + (finding.description() == null ? "" : finding.description());
  }

  /**
   * The reply with fenced code blocks, blockquoted lines and inline code spans removed, lower-cased
   * boundaries intact — what the maintainer actually asserts, as opposed to what they quote.
   *
   * <p>Spans are stripped only after the blockquote filter: a span's newline replacement splits its
   * line, and splitting a {@code >} line before the filter would hand the fragment after the span
   * to the filter without its {@code >} prefix — quoted material surviving as an assertion, the
   * over-fire this method exists to prevent. In the other direction the order can change what the
   * span scan sees both ways, and neither outcome is new exposure: an opener whose closer lived on
   * a dropped blockquote line no longer closes and its run stays literal (text the reply carried as
   * visible prose all along, exactly what the scan yields for any unclosed run), and a drop that
   * pulls an opener and closer within the newline bound strips more, which only removes claim
   * matches — the keep-the-decline direction.
   */
  private static String assertedText(String rebuttal) {
    var withoutFences = FENCED_BLOCK.matcher(rebuttal).replaceAll(" ");
    var kept =
        Arrays.stream(withoutFences.split("\n", -1))
            .filter(line -> !line.stripLeading().startsWith(">"))
            .toList();
    // Joined, not terminated: a reply that ends mid-sentence must stay unterminated, so
    // sentenceAround's end-of-text bound is a live case rather than an unreachable guard.
    return stripInlineSpans(String.join("\n", kept));
  }

  /**
   * Removes inline code spans — quoted constructs, never the maintainer's assertion — with a
   * delimiter-aware scan instead of a regex. A backticked quotation in a decline ("the bot's text
   * says {@code `it never runs concurrently`}") must not be matched as the maintainer's own
   * assertion about the code.
   *
   * <p>Per CommonMark, an opening run of N backticks closes at the next run of <em>exactly</em> N
   * backticks, so a body may carry any backtick run of a different length ({@code `a``b`} is one
   * single-backtick span, {@code ``x`y``} one double-backtick span). A run that never closes is
   * literal text, scanned past rather than matched — the delimiter-aware replacement for the regex
   * passes this scanner supersedes, which stopped at any interior backtick and left such spans in
   * place (#697). Two bounds keep untrusted prose from turning one stray backtick into a span that
   * swallows the reply: the closer must sit within {@link #SPAN_BODY_BOUND} characters of the
   * opener, and the body may contain at most one line ending (CommonMark allows a span to cross a
   * line break; a multi-paragraph "span" here is far more likely an unclosed backtick). Anything
   * the scan cannot classify stays in place, which is not new exposure: unstripped text behaves
   * exactly as every reply did before span stripping existed, while stripping only ever removes
   * claim matches.
   *
   * <p>Each span is replaced with a newline, not a space: a space would bridge the words abutting
   * the backticks into a phrase that was never contiguous in the original reply ({@code one at
   * a`beat`time} must not become "one at a time"), turning stripping into a way to <em>add</em> a
   * claim match. The stripped text is matched with the newlines still in it — {@link #assertedText}
   * joins lines with {@code \n}, never a space — and a newline appears inside no claim pattern
   * while being a sentence boundary for the quoted note, so stripping can only remove matches.
   *
   * <p>Runs of three or more backticks are handled like any other length. {@link #FENCED_BLOCK}
   * pairs triple-backtick runs only within its 10000-character bound, and the blockquote filter can
   * re-join runs that were farther apart in the raw reply, so a paired triple run can reach this
   * scan and be closed here even though CommonMark would read the region as a fenced block — an
   * over-strip that only removes claim matches.
   */
  private static String stripInlineSpans(String text) {
    var out = new StringBuilder(text.length());
    var i = 0;
    while (i < text.length()) {
      var c = text.charAt(i);
      if (c != '`') {
        out.append(c);
        i++;
        continue;
      }
      var openerEnd = endOfBacktickRun(text, i);
      var closer = closingRunStart(text, openerEnd, openerEnd - i);
      if (closer < 0) {
        // Unclosed within the bounds: the run is literal text, kept in place.
        out.append(text, i, openerEnd);
        i = openerEnd;
      } else {
        out.append('\n');
        i = closer + (openerEnd - i);
      }
    }
    return out.toString();
  }

  /**
   * Start index of the run of exactly {@code delimiter} backticks closing a span whose body begins
   * at {@code from}, or {@code -1} when no such run sits within {@link #SPAN_BODY_BOUND} characters
   * or the body would contain more than one line ending.
   */
  private static int closingRunStart(String text, int from, int delimiter) {
    var newlines = 0;
    var i = from;
    // +1 so a body of exactly SPAN_BODY_BOUND characters still closes, matching the upper bound
    // carried by the regex passes this scanner replaced.
    var bound = Math.min(text.length(), from + SPAN_BODY_BOUND + 1);
    while (i < bound) {
      var c = text.charAt(i);
      if (c == '`') {
        var runEnd = endOfBacktickRun(text, i);
        if (runEnd - i == delimiter) {
          return i;
        }
        i = runEnd;
      } else {
        if (c == '\n' && ++newlines > 1) {
          return -1;
        }
        i++;
      }
    }
    return -1;
  }

  /** Index just past the maximal run of backticks starting at {@code at}. */
  private static int endOfBacktickRun(String text, int at) {
    var i = at;
    while (i < text.length() && text.charAt(i) == '`') {
      i++;
    }
    return i;
  }

  /** The sentence containing {@code index}, collapsed to one line and clipped for a note. */
  private static String sentenceAround(String text, int index) {
    var start = index;
    while (start > 0 && !isSentenceEnd(text.charAt(start - 1))) {
      start--;
    }
    var end = index;
    while (end < text.length() && !isSentenceEnd(text.charAt(end))) {
      end++;
    }
    return clip(text.substring(start, Math.min(end + 1, text.length())));
  }

  private static boolean isSentenceEnd(char c) {
    return c == '.' || c == '\n' || c == '!' || c == '?' || c == ';';
  }

  /** The source line containing {@code index}, clipped for a note. */
  private static String lineAround(String text, int index) {
    var start = text.lastIndexOf('\n', index) + 1;
    var end = text.indexOf('\n', index);
    return clip(text.substring(start, end < 0 ? text.length() : end));
  }

  /**
   * Collapses whitespace, drops a leading unified-diff marker, and clips to {@link #QUOTE_LIMIT}.
   */
  private static String clip(String raw) {
    var collapsed = raw.replaceAll("\\s+", " ").strip();
    // startsWith, not charAt, so no emptiness guard is needed for a blank quoted line.
    if (collapsed.startsWith("+") || collapsed.startsWith("-")) {
      collapsed = collapsed.substring(1).strip();
    }
    if (collapsed.length() <= QUOTE_LIMIT) {
      return collapsed;
    }
    return collapsed.substring(0, QUOTE_LIMIT).stripTrailing() + "…";
  }
}
