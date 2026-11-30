import { pathToFileURL } from 'node:url';
import { changelogViolations } from './check.mjs';

/**
 * Crafted changelogs of about {@code n} characters, by what they make the released-history check
 * read again and again. The tests of the check read each of them, and this file run on its own
 * reads each at the size given and prints the processor time it took, as a backstop for what the
 * check's own count of its reading does not see.
 */
export const CRAFTED = {
  'like list markers': (n) => `${'- '.repeat(n / 2)}x\n${'- '.repeat(n / 2)}## [1.0.0]\n`,
  'list markers that change': (n) => `${'- * '.repeat(n / 4)}x\n`,
  'list and quote markers': (n) => `${'- > '.repeat(n / 4)}x\n`,
  'quote markers': (n) => `${'> '.repeat(n / 2)}x\n`,
  'quote markers and tabs': (n) => `${'>\t'.repeat(n / 2)}x\n`,
  'quote markers, spaces and tabs': (n) => `${'> \t'.repeat(n / 3)}x\n`,
  'quote and list markers and tabs': (n) => `${'>\t-\t'.repeat(n / 4)}x\n`,
  'numbered markers': (n) => `${'1. '.repeat(n / 3)}x\n`,
  'paragraphs that never reach a line of dashes': (n) => '[a]\n2.      x\n'.repeat(n / 14),
  'indented paragraphs that never reach a line of dashes': (n) => ' [a]\n2.      x\n'.repeat(n / 15),
  'bracket lines in one paragraph': (n) => '[a]\n'.repeat(n / 4),
  'bracket lines in list items': (n) => '- item\n[a]\n'.repeat(n / 11),
  'one long line': (n) => `${'x'.repeat(n)}\n`,
  'one long line of spaces': (n) => `${' '.repeat(n)}\n`,
  'one long line of spaces, pipes and colons': (n) => `${' |: >'.repeat(n / 5)}x\n`,
  'one long line of spaces and then a tag': (n) => `${' '.repeat(n)}<s>\n`,
  'one long line of opening angle brackets': (n) => `${'<1'.repeat(n / 2)}\n`,
  'lines of dashes and pipes': (n) => '-|-\n'.repeat(n / 4),
  'one long line of dashes': (n) => `${'- '.repeat(n / 2)}\n`,
  'one long line of spaced stars after a dash': (n) => `- ${'* '.repeat(n / 2)}x\n`,
  'one long line of dashes and a letter': (n) => `${'-'.repeat(n)}x\n`,
  'one long line of equals signs and a letter': (n) => `text\n${'='.repeat(n)}x\n`,
  'one long line of backticks and one more': (n) => `${'`'.repeat(n)} \`\n`,
  'one long line of tildes': (n) => `${'~'.repeat(n)}\n`,
  'one long line of hashes': (n) => `${'#'.repeat(n)}\n`,
  'one long line of digits': (n) => `${'1'.repeat(n)}. x\n`,
  'one long name in brackets that never closes': (n) => `## [${'a'.repeat(n)}\n[${'a'.repeat(n)}\n`,
  'one long line of quote markers with no space': (n) => `${'>'.repeat(n)}\n`,
  'blank lines': (n) => '\n'.repeat(n),
  'carriage returns': (n) => 'x\r'.repeat(n / 2),
  'fence lines': (n) => '```\n'.repeat(n / 4),
  'fence lines in a quote': (n) => '> ~~~\n'.repeat(n / 6),
  'a fence deep in quotes': (n) => `${'>'.repeat(1000)} ~~~\n${`${'>'.repeat(1000)} x\n`.repeat(n / 1002)}`,
  'a fence in a list item': (n) => `- ~~~\n${'  x\n'.repeat(n / 4)}`,
  'fences that never close': (n) => '~~~\n````\n'.repeat(n / 9),
  'comment lines': (n) => '<!--\n'.repeat(n / 5),
  'link definitions': (n) => '[a]: b\n'.repeat(n / 7),
  'headings': (n) => '## [a]\n'.repeat(n / 7),
  'headings of a released version': (n) => '## [1.0.0]\n'.repeat(n / 11),
  'underlined headings': (n) => '[a]\n---\n'.repeat(n / 8),
  'rules behind markers': (n) => 'text\n- ---\n'.repeat(n / 11),
  // What the rules for the text above the released sections read.
  'one long line of short code spans': (n) => `${'`a` '.repeat(n / 4)}<s>\n`,
  'one long line of backtick runs of every length': (n) => `${Array.from({ length: Math.floor(Math.sqrt(n)) }, (_, index) => '`'.repeat(index + 1)).join(' ')} <s>\n`,
  'one long line of tags in one code span': (n) => `\`${'<s>'.repeat(n / 3)}\`\n`,
  'one long line of tags': (n) => `${'<s>'.repeat(n / 3)}\n`,
  'one long line of definitions in one code span': (n) => `\`${']:'.repeat(n / 2)}\`\n`,
  'lines that leave a code span open': (n) => 'a ` b\n'.repeat(n / 6),
  'one long line of character references': (n) => `## ${'&#91;'.repeat(n / 5)}\n`,
  'one long line of backslashes': (n) => `## ${'\\['.repeat(n / 2)}\n`,
  'one long line of emphasis marks': (n) => `## ${'*_'.repeat(n / 2)}[1.0.0]\n`,
  'released names with no line under them': (n) => '\\[1.0.0\\] x\n'.repeat(n / 12),
  'released headings in every form': (n) => '### \\[1.0.0]\n> [1.0.0]\n> ---\n'.repeat(n / 30),
};

const CHANGELOG = '# Changelog\n\n## [Unreleased]\n\n## [1.1.0] - 2026-02-01\n\n- Added b.\n\n## [1.0.0] - 2026-01-01\n\n- Added a.\n';

if (process.argv[1] !== undefined && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const size = Number(process.argv[2]);
  const released = new Set(['1.0.0', '1.1.0']);
  const spent = () => (process.cpuUsage().user + process.cpuUsage().system) / 1000;
  for (const [name, crafted] of Object.entries(CRAFTED)) {
    const head = CHANGELOG.replace('## [Unreleased]\n', `## [Unreleased]\n\n${crafted(size)}\n`);
    const started = spent();
    changelogViolations(CHANGELOG, head, released);
    console.log(JSON.stringify({ name, milliseconds: Math.round(spent() - started) }));
  }
}
