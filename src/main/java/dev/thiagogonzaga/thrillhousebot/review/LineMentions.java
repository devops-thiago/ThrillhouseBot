package dev.thiagogonzaga.thrillhousebot.review;

import java.util.function.Predicate;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps a finding's own {@code file:line} mentions in step with where the finding is posted
 * (#1320). When the pipeline moves a finding onto the code its quote occupies, or onto the nearest
 * line the diff can take a comment on, its description can still name the line the model cited: the
 * thread then says "at {@code Foo.java:42}" while sitting on line 45.
 *
 * <p>Only mentions of the finding's own file at exactly the old line are rewritten: the bare file
 * name, the full path or a tail of it, or an absolute path ending in it, followed by {@code :line}
 * and no further digit, range or list ({@code 42-50}, {@code 42..50}, {@code 42,44}, {@code 42 to
 * 50}). Mentions of other files and of ranges are left alone, and so is a mention of the old line
 * beside a quote of the code that is on it ({@link QuotedLineClauses}, #1706): the model can cite
 * the line where a defect shows and quote another one for the fix.
 */
final class LineMentions {

  private LineMentions() {}

  /** {@code text} with each mention of {@code file} at line {@code from} moved to {@code to}. */
  static String moved(String text, String file, int from, int to) {
    return moved(text, file, from, to, mention -> false);
  }

  /**
   * {@code text} with each mention of {@code file} at line {@code from} moved to {@code to}, but
   * the ones beside a quote of {@code oldLine} ({@link QuotedLineClauses}).
   *
   * @param oldLine the text of line {@code from}, or null when it is not known: then every mention
   *     is moved
   * @param newCode the code on line {@code to}, with any more the finding quotes
   */
  static String moved(String text, String file, int from, int to, String oldLine, String newCode) {
    if (text == null || oldLine == null || from == to) {
      return moved(text, file, from, to);
    }
    return moved(text, file, from, to, new QuotedLineClauses(text, oldLine, newCode)::nameOldLine);
  }

  private static String moved(
      String text, String file, int from, int to, Predicate<MatchResult> stays) {
    if (text == null || file == null || from == to || from <= 0 || to <= 0) {
      return text;
    }
    int slash = file.lastIndexOf('/');
    String name = file.substring(slash + 1);
    if (name.isEmpty() || !text.contains(name + ":" + from)) {
      return text;
    }
    var mention =
        Pattern.compile(
            // The directories are read possessively: a segment never gives a character back, so
            // the matcher does not keep a stack frame per directory, which overflowed the stack
            // on a path of a few thousand of them. No directory can hold the file name followed
            // by ":", so nothing that matched before needs a segment given back.
            "(?<![\\w./-])(/?(?:[\\w.-]++/)*+"
                + Pattern.quote(name)
                + "):"
                + from
                + "(?!\\d|[-–—]\\d|\\.\\.\\d|,\\s?\\d|\\s+to\\s+\\d)");
    Matcher matcher = mention.matcher(text);
    var out = new StringBuilder(text.length());
    while (matcher.find()) {
      String path = matcher.group(1);
      String replacement =
          namesFile(path, file, name) && !stays.test(matcher) ? path + ":" + to : matcher.group();
      matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private static boolean namesFile(String path, String file, String name) {
    return path.equals(name)
        || file.endsWith("/" + path)
        || file.equals(path)
        || path.endsWith("/" + file);
  }
}
