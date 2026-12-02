import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  Git, archiveViolations, archivedVersion, changelogSections, changelogViolations, check,
  releasedVersions, repeatedSections, versionsViolations,
} from './check.mjs';
import * as checker from './check.mjs';
import { CRAFTED } from './crafted.mjs';

const CHANGELOG = `# Changelog

## [Unreleased]

## [1.1.0] - 2026-02-01

- Added b.

## [1.0.0] - 2026-01-01

- Added a.
`;

test('only plain vX.Y.Z tags are releases', () => {
  assert.deepEqual([...releasedVersions(['v1.0.0', 'v1.1.0-rc.1', 'nightly', 'v2.0'])], ['1.0.0']);
});

test('a changelog splits into its sections without trailing blank lines', () => {
  const sections = changelogSections(CHANGELOG);
  assert.deepEqual([...sections.keys()], ['Unreleased', '1.1.0', '1.0.0']);
  assert.equal(sections.get('1.1.0'), '## [1.1.0] - 2026-02-01\n\n- Added b.');
});

test('a section heading inside a fenced code block is text of its section', () => {
  const text = '## [1.1.0] - 2026-02-01\n\n```md\n## [Unreleased]\n```\n\n- After the example.\n\n~~~~\n```\n## [0.0.1]\n~~~\n~~~~\n\n## [1.0.0] - 2026-01-01\n\n- Added a.\n';
  const sections = changelogSections(text);
  assert.deepEqual([...sections.keys()], ['1.1.0', '1.0.0']);
  assert.ok(sections.get('1.1.0').endsWith('~~~~'));
  assert.deepEqual(changelogViolations(text, text.replace('- After the example.', '- Edited.'), new Set(['1.1.0', '1.0.0'])),
    ['CHANGELOG.md: the released section [1.1.0] was changed']);
});

test('a fence left open hides no released section', () => {
  const base = '## [Unreleased]\n\n```sh\nexample\n\n## [1.0.0] - 2026-01-01\n\n- Added a.\n';
  assert.deepEqual([...changelogSections(base).keys()], ['Unreleased', '1.0.0']);
  assert.deepEqual(changelogViolations(base, base.replace('- Added a.', '- Edited.'), new Set(['1.0.0'])),
    ['CHANGELOG.md: the released section [1.0.0] was changed']);
  // Closing the fence in the head would otherwise hide the edit behind a section that now exists.
  assert.deepEqual(
    changelogViolations(base, base.replace('example\n', 'example\n```\n').replace('- Added a.', '- Edited.'), new Set(['1.0.0'])),
    ['CHANGELOG.md: the released section [1.0.0] was changed']);
  // A head that opens a fence over a released section is refused for the fence: GitHub would
  // show the section as code. With an edit under it, the edit is reported.
  const closed = '## [Unreleased]\n\n## [1.0.0] - 2026-01-01\n\n- Added a.\n';
  const opened = changelogViolations(closed, closed.replace('## [Unreleased]\n', '## [Unreleased]\n\n```\n'), new Set(['1.0.0']));
  assert.equal(opened.length, 1);
  assert.match(opened[0], /^CHANGELOG\.md: line 3 opens or closes a fenced code block above the released sections/);
  assert.deepEqual(
    changelogViolations(closed, closed.replace('## [Unreleased]\n', '## [Unreleased]\n\n```\n').replace('- Added a.', '- Edited.'), new Set(['1.0.0'])),
    ['CHANGELOG.md: the released section [1.0.0] was changed']);
});

test('a new release section and unreleased edits pass', () => {
  const head = CHANGELOG.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n\n## [1.2.0] - 2026-03-01\n\n- Added c.\n');
  assert.deepEqual(changelogViolations(CHANGELOG, head, new Set(['1.0.0', '1.1.0'])), []);
});

test('releasing the unreleased section passes before its tag exists', () => {
  const base = CHANGELOG.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n');
  const head = CHANGELOG.replace('## [Unreleased]\n', '## [Unreleased]\n\n## [1.2.0] - 2026-03-01\n\n- Fixed c.\n');
  assert.deepEqual(changelogViolations(base, head, new Set(['1.0.0', '1.1.0'])), []);
});

test('an edited, removed or renamed released section fails', () => {
  const released = new Set(['1.0.0', '1.1.0']);
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace('- Added a.', '- Added a, fixed.'), released),
    ['CHANGELOG.md: the released section [1.0.0] was changed']);
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace(/## \[1\.0\.0\][^]*$/, ''), released),
    ['CHANGELOG.md: the released section [1.0.0] was removed or renamed']);
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace('2026-02-01', '2026-02-02'), released),
    ['CHANGELOG.md: the released section [1.1.0] was changed']);
});

test('a section whose version has no tag may still change', () => {
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace('- Added b.', '- Added b and d.'), new Set(['1.0.0'])), []);
});

test('a second section under a released heading fails wherever it is put', () => {
  const released = new Set(['1.0.0', '1.1.0']);
  const original = '## [1.0.0] - 2026-01-01\n\n- Added a.\n';
  const edited = '## [1.0.0] - 2026-01-01\n\n- Rewritten.\n';
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  // An edited copy above the original: the last section of a name used to be the only one read.
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace(original, `${edited}\n${original}`), released), repeated);
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace(original, `${original}\n${edited}`), released), repeated);
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace(original, `${original}\n${original}`), released), repeated);
  // Away from the original, under another release.
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace('## [1.1.0]', `${edited}\n## [1.1.0]`), released), repeated);
  // A heading in a fenced example is not a second section; it is an edit of the section it sits in.
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace('- Added b.', '- Added b.\n\n```md\n## [1.0.0] - 2026-01-01\n```'), released),
    ['CHANGELOG.md: the released section [1.1.0] was changed']);
});

test('a repeated section keeps the text of every copy', () => {
  const text = '## [Unreleased]\n\n- One.\n\n## [1.0.0] - 2026-01-01\n\n- Added a.\n\n## [Unreleased]\n\n- Two.\n';
  assert.deepEqual([...repeatedSections(text)], ['Unreleased']);
  assert.deepEqual([...repeatedSections(CHANGELOG)], []);
  assert.equal(changelogSections(text).get('Unreleased'), '## [Unreleased]\n\n- One.\n\n## [Unreleased]\n\n- Two.');
  // An unreleased name may repeat, and a release that already repeats is held to all of its text.
  assert.deepEqual(changelogViolations(text, text, new Set(['1.0.0', 'Unreleased'])), []);
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.replace('## [Unreleased]\n', '## [Unreleased]\n\n## [Unreleased]\n'), new Set(['1.0.0', '1.1.0'])), []);
  assert.deepEqual(changelogViolations(text, text.replace('- Two.', '- Three.'), new Set(['Unreleased'])),
    ['CHANGELOG.md: the released section [Unreleased] was changed']);
});

const RELEASED = new Set(['1.0.0', '1.1.0']);
const LOOKALIKE = /^CHANGELOG\.md: line \d+ reads as a heading for the released version \[1\.0\.0\] above the released sections \(column 1, "[^"]*"\)$/;
/**
 * Whether {@code violations} is empty, or only says that a line reads as the heading of a
 * released version. That rule looks at the line alone, so it also refuses a line the section
 * reader knows to be text or code.
 */
const noneOrLookalike = (violations) => violations.length === 0 || (violations.length === 1 && LOOKALIKE.test(violations[0]));
/** The changelog with {@code lines} added at the end of its unreleased section. */
const unreleasedWith = (...lines) => CHANGELOG.replace('## [Unreleased]\n', `## [Unreleased]\n\n- Fixed c.\n\n${lines.join('\n')}\n`);

test('a second released section is found in every form Markdown reads as a level-two heading', () => {
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  const headings = [
    [' ## [1.0.0] - 2026-01-01'],
    ['   ## [1.0.0] - 2026-01-01'],
    ['##  [1.0.0] - 2026-01-01'],
    ['##\t[1.0.0] - 2026-01-01'],
    ['## [1.0.0] - 2026-01-01 ##'],
    // Inside a block quote or a list item, as the policy test reads a `###` heading.
    ['> ## [1.0.0] - 2026-01-01'],
    ['- ## [1.0.0] - 2026-01-01'],
    ['   - ## [1.0.0] - 2026-01-01'],
    ['   >   - ## [1.0.0] - 2026-01-01'],
    // A paragraph underlined with dashes.
    ['[1.0.0] - 2026-01-01', '---'],
    ['  [1.0.0] - 2026-01-01', '  -'],
    ['[1.0.0]', 'of 2026-01-01', '----  '],
    // An indented code block ends at the paragraph that follows it.
    ['    code', '[1.0.0] - 2026-01-01', '---'],
    // Up to four columns after a list marker belong to the marker, and a tab is at most four.
    ['-    ## [1.0.0] - 2026-01-01'],
    ['-\t## [1.0.0] - 2026-01-01'],
    ['1.\t## [1.0.0] - 2026-01-01'],
    ['> -  ## [1.0.0] - 2026-01-01'],
    // A quote marker takes one column, so a tab after it leaves at most three before the heading.
    ['>\t## [1.0.0] - 2026-01-01'],
    ['> \t## [1.0.0] - 2026-01-01'],
    ['>  \t## [1.0.0] - 2026-01-01'],
    ['>> \t## [1.0.0] - 2026-01-01'],
    ['> \t- ## [1.0.0] - 2026-01-01'],
    // A list item that holds only a code block has no paragraph for the next line to continue.
    ['-     code', '[1.0.0] - 2026-01-01', '---'],
    // A line of equals signs makes the paragraph above it a title and ends it.
    ['Title', '===', '[1.0.0] - 2026-01-01', '---'],
    // A rule ends the paragraph above it, also behind a list or quote marker, and also when its
    // first dash or star reads as a bullet: three of them with spaces between are a rule first.
    ['text', '- ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '* ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '1. ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '> ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '-\t---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '- - ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '> - ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '- --', '[1.0.0] - 2026-01-01', '---'],
    ['text', '> - --', '[1.0.0] - 2026-01-01', '---'],
    ['text', '* **', '[1.0.0] - 2026-01-01', '---'],
    ['text', '-- -', '[1.0.0] - 2026-01-01', '---'],
    ['- item', '  - ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '- ___', '[1.0.0] - 2026-01-01', '---'],
    // A line four columns in is text of the paragraph, whatever it looks like.
    ['[1.0.0] - 2026-01-01', '    > note', '---'],
    ['[1.0.0] - 2026-01-01', '    ## note', '---'],
    ['[1.0.0] - 2026-01-01', '    - item', '---'],
    ['[1.0.0] - 2026-01-01', '    ***', '---'],
    ['[1.0.0] - 2026-01-01', '\t> note', '---'],
    ['[1.0.0] - 2026-01-01', '  \t## note', '---'],
  ];
  for (const heading of headings) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...heading, '', '- Rewritten.'), RELEASED), repeated, heading.join('\\n'));
  }
  // A line ending may be a carriage return alone.
  assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith('text\r## [1.0.0] - 2026-01-01\r\r- Rewritten.'), RELEASED), repeated);
});

test('a released section written in another heading form is still held to its text', () => {
  for (const heading of ['  ## [1.0.0] - 2026-01-01', '##\t[1.0.0] - 2026-01-01', '[1.0.0] - 2026-01-01\n---']) {
    const base = CHANGELOG.replace('## [1.0.0] - 2026-01-01', heading);
    assert.deepEqual([...changelogSections(base).keys()], ['Unreleased', '1.1.0', '1.0.0'], heading);
    assert.ok(changelogSections(base).get('1.0.0').startsWith(heading), heading);
    assert.ok(!changelogSections(base).get('1.1.0').includes('[1.0.0]'), heading);
    assert.deepEqual(changelogViolations(base, base.replace('- Added a.', '- Edited.'), RELEASED),
      ['CHANGELOG.md: the released section [1.0.0] was changed'], heading);
    assert.deepEqual(changelogViolations(base, base.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n'), RELEASED), [], heading);
  }
});

test('a line Markdown does not read as a level-two heading is no section', () => {
  const texts = [
    // Four spaces or a tab make an indented code block.
    ['    ## [1.0.0] - 2026-01-01'],
    ['\t## [1.0.0] - 2026-01-01'],
    ['    [1.0.0] - 2026-01-01', '    ---'],
    // Five or more columns after a list marker make the rest an indented code block in the item.
    ['-     ## [1.0.0] - 2026-01-01'],
    ['1.     ## [1.0.0] - 2026-01-01'],
    // A marker four spaces in, outside a list item, is text of an indented code block, like
    // the heading after it.
    ['Text.', '', '    - ## [1.0.0] - 2026-01-01'],
    ['Text.', '', '    > ## [1.0.0] - 2026-01-01'],
    ['>     - ## [1.0.0] - 2026-01-01'],
    ['- \t\t## [1.0.0] - 2026-01-01'],
    ['> -     ## [1.0.0] - 2026-01-01'],
    // Two tabs after a quote marker, or five spaces, leave four columns or more: a code block.
    ['>\t\t## [1.0.0] - 2026-01-01'],
    ['> \t\t## [1.0.0] - 2026-01-01'],
    ['>   \t## [1.0.0] - 2026-01-01'],
    ['> > \t## [1.0.0] - 2026-01-01'],
    ['>      ## [1.0.0] - 2026-01-01'],
    ['- -      ## [1.0.0] - 2026-01-01'],
    ['##[1.0.0] - 2026-01-01'],
    ['# [1.0.0] - 2026-01-01'],
    ['### [1.0.0] - 2026-01-01'],
    ['See ## [1.0.0] for the first release.'],
    // A level-one heading, a link definition above a rule, and a rule after a blank line.
    ['[1.0.0] - 2026-01-01', '==='],
    ['[1.0.0] - 2026-01-01', '===', '---'],
    ['[1.0.0] - 2026-01-01', '', '---'],
    // The heading is the whole paragraph, which starts with other text.
    ['As of', '[1.0.0] - 2026-01-01', '---'],
    // A list item takes the line as its own text, and the dashes are then a rule.
    ['- item', '[1.0.0] - 2026-01-01', '---'],
    // Another block ends the paragraph before the dashes.
    ['[1.0.0] - 2026-01-01', '- item', '---'],
    ['[1.0.0] - 2026-01-01', '> quote', '---'],
    ['[1.0.0] - 2026-01-01', '### Fixed', '---'],
    ['[1.0.0] - 2026-01-01', '***', '---'],
    ['[1.0.0] - 2026-01-01', '- - -', '---'],
    ['[1.0.0] - 2026-01-01', '- ---', '---'],
    ['[1.0.0] - 2026-01-01', '-- -', '---'],
    ['[1.0.0] - 2026-01-01', '   > note', '---'],
    ['[1.0.0] - 2026-01-01', '   ## note', '---'],
    // A list item with text after dashes is no rule, so its text goes on in the next line.
    ['text', '- --- x', '[1.0.0] - 2026-01-01', '---'],
    ['  #1318): wrapped text of an entry that names [1.0.0]'],
  ];
  for (const text of texts) {
    const head = unreleasedWith(...text, '', '- More.');
    assert.deepEqual([...changelogSections(head).keys()], ['Unreleased', '1.1.0', '1.0.0'], text.join('\\n'));
    assert.ok(noneOrLookalike(changelogViolations(CHANGELOG, head, RELEASED)), text.join('\\n'));
  }
  // Text that names the version without being a heading of any kind passes.
  for (const text of ['##[1.0.0] - 2026-01-01', 'See ## [1.0.0] for the first release.', '  #1318): wrapped text of an entry that names [1.0.0]', '[1.0.0] - 2026-01-01']) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(text, '', '- More.'), RELEASED), [], text);
  }
  // A link definition above a rule is no section either, and is refused as a link definition.
  const defined = unreleasedWith('[1.0.0]: https://example.com/1.0.0', '---', '', '- More.');
  assert.deepEqual([...changelogSections(defined).keys()], ['Unreleased', '1.1.0', '1.0.0']);
  assert.deepEqual(changelogViolations(CHANGELOG, defined, RELEASED), [
    'CHANGELOG.md: line 7 has `]:` above the released sections (column 7, "[1.0.0]: https://example.c"): it can define a link target for the names in brackets there. Write a link as [text](URL); `]:` in code needs backticks around it on a line with no link or URL and whose paragraph does not start with `[`.',
    'CHANGELOG.md: line 7 reads as a heading for the released version [1.0.0] above the released sections (column 1, "[1.0.0]: https://exa")',
  ]);
  // A fence ends the paragraph before the dashes, and is refused as a fence.
  const fenced = unreleasedWith('[1.0.0] - 2026-01-01', '```', '---', '```', '', '- More.');
  assert.deepEqual([...changelogSections(fenced).keys()], ['Unreleased', '1.1.0', '1.0.0']);
  assert.deepEqual(changelogViolations(CHANGELOG, fenced, RELEASED).map((violation) => violation.slice(0, 62)),
    ['CHANGELOG.md: line 8 opens or closes a fenced code block above', 'CHANGELOG.md: line 7 reads as a heading for the released versi']);
  // A paragraph that runs to the end of the file has no line under it.
  assert.deepEqual([...changelogSections('## [Unreleased]\n\n[1.0.0] - 2026-01-01\nand more').keys()], ['Unreleased']);
});

test('a heading behind a long run of markers is read', () => {
  // Like markers, markers that change at each step, and quote markers between them. How the time
  // to read them grows is tested with the other crafted changelogs below.
  for (const markers of ['- ', '- * ', '- > ', '>\t', '> \t']) {
    const run = markers.repeat(200000 / markers.length);
    const sections = changelogSections(`## [Unreleased]\n\n${run}x\n${run}## [1.0.0]\n`);
    assert.deepEqual([...sections.keys()], ['Unreleased', '1.0.0'], markers);
  }
});

test('a fenced example in the unreleased section adds no section', () => {
  const examples = [
    ['```md', '## [1.0.0] - 2026-01-01', '```'],
    ['  ```', '  ## [1.0.0] - 2026-01-01', '   [1.0.0] - 2026-01-01', '   ---', '  ```  '],
    ['````', '```', '## [1.0.0] - 2026-01-01', '````\t'],
    // A tilde fence may have a backtick in its info string.
    ['~~~ a`b', '## [1.0.0] - 2026-01-01', '~~~~'],
    // A fence in a list item or a block quote, closed inside it.
    ['- ~~~md', '  ## [1.0.0] - 2026-01-01', '', '  - ~~~', '  ~~~'],
    ['1. ~~~', '\t## [1.0.0] - 2026-01-01', '   ~~~'],
    ['> ~~~', '> ## [1.0.0] - 2026-01-01', '> ~~~'],
    // An empty quoted line is inside the quote, and a blank line is inside a list item.
    ['> ~~~', '>', '> ## [1.0.0] - 2026-01-01', '> ~~~'],
    // A fence in a quote inside a quote, closed at its own depth.
    ['> > ~~~', '> > ## [1.0.0] - 2026-01-01', '>> ~~~'],
    ['- ~~~', '', '  ## [1.0.0] - 2026-01-01', '  ~~~'],
    // A marked line inside a fence that is in no list item is text of the block.
    ['~~~', '- ~~~', '## [1.0.0] - 2026-01-01', '~~~'],
    // Four spaces in under a list item, the fence is the item's.
    ['- Example:', '', '    ~~~', '    ## [1.0.0] - 2026-01-01', '    ~~~'],
  ];
  for (const example of examples) {
    const head = unreleasedWith(...example, '', '- More.');
    assert.deepEqual([...changelogSections(head).keys()], ['Unreleased', '1.1.0', '1.0.0'], example.join('\\n'));
    // No second section is reported for any of them. Above the released sections each is refused
    // all the same: for a fence line outside a block quote and less than four spaces in, which
    // read alone may as well open a fence as close one, or for a line that reads as the heading
    // of a released version, which the example holds.
    const violations = changelogViolations(CHANGELOG, head, RELEASED);
    assert.ok(violations.length > 0, example.join('\\n'));
    for (const violation of violations) {
      assert.match(violation, /^CHANGELOG\.md: line \d+ (?:opens or closes a fenced code block|reads as a heading for the released version \[1\.0\.0\]) above the released sections \(column \d+, "/, example.join('\\n'));
    }
  }
});

test('a line that only looks like a code fence hides no section', () => {
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  const second = ['## [1.0.0] - 2026-01-01', '', '- Rewritten.', ''];
  // The second section is reported whatever else is: most of these also have a fence line of the
  // kind that is refused above the released sections.
  const sectionsReported = (head) => changelogViolations(CHANGELOG, head, RELEASED).filter((violation) => !violation.includes('fenced code block') && !LOOKALIKE.test(violation));
  // A backtick fence has no backtick in its info string, so the first line is a paragraph. The
  // fence after the heading is real, and holds the second look-alike as its text.
  assert.deepEqual(sectionsReported(unreleasedWith('``` a`b', '', ...second, '```', '``` a`b', '```')), repeated);
  assert.deepEqual(sectionsReported(unreleasedWith('```` `', '', ...second, '````', '```` `', '````')), repeated);
  // Only spaces and tabs may follow a closing fence, so the second line here is text of the block
  // and the third closes it.
  assert.deepEqual(sectionsReported(unreleasedWith('```', '```\u00a0', '```', '', ...second)), repeated);
  assert.deepEqual([...changelogSections('## [Unreleased]\n\n```\n```\u00a0\n## [1.0.0]\n```\n').keys()], ['Unreleased']);
  assert.deepEqual([...changelogSections('## [Unreleased]\n\n```\n``` md\n## [1.0.0]\n```\n').keys()], ['Unreleased']);
  // A fence that opens a list item or a block quote ends where the item or the quote does, with
  // or without a closing line, so the heading after it is a heading.
  const outside = [
    ['- ~~~', ...second, '~~~', '~~~', '- ~~~'],
    ['- ~~~', '- ## [1.0.0] - 2026-01-01', '', '  - Rewritten.'],
    ['  - ~~~', ' ## [1.0.0] - 2026-01-01', '', '- Rewritten.'],
    ['> ~~~', ...second],
    ['> ~~~', '- ## [1.0.0] - 2026-01-01', '', '- Rewritten.'],
    // A blank line ends a block quote and the fence in it, so the quote after it is a new one,
    // even when that one ends with a line that would have closed the fence.
    ['> ~~~', '', '> ## [1.0.0] - 2026-01-01', '>', '> - Rewritten.', '> ~~~', '> ~~~'],
    ['> ~~~', '  ', '> ## [1.0.0] - 2026-01-01', '', '- Rewritten.'],
    // A line with fewer quote markers than the fence sits behind is outside the inner quote.
    ['> > ~~~', '> ## [1.0.0] - 2026-01-01', '>', '> - Rewritten.', '> ~~~'],
    // A marked line does not close a fence that is in no list item.
    ['~~~', '- ~~~', '~~~', '', ...second, '- ~~~'],
    // Behind both kinds of marker, or five spaces after one, the line is not read as a fence.
    ['> - ~~~', '> - ## [1.0.0] - 2026-01-01', '', '- Rewritten.'],
    ['-      ~~~', ...second],
  ];
  for (const lines of outside) {
    assert.deepEqual(sectionsReported(unreleasedWith(...lines)), repeated, lines.join('\\n'));
  }
  // A closing fence is of the opening character and at least as long.
  assert.deepEqual([...changelogSections('## [Unreleased]\n\n````\n```\n~~~~\n## [1.0.0]\n`````\n').keys()], ['Unreleased']);
});

/** The changelog with {@code text} put in place of {@code target}. */
const swapped = (target, text) => {
  assert.ok(CHANGELOG.includes(target), target);
  return CHANGELOG.replace(target, text);
};
const ONE = '## [1.0.0] - 2026-01-01\n\n- Added a.\n';
const TWO = '## [1.1.0] - 2026-02-01\n\n- Added b.\n\n';

test('the released sections stay as they are on the base branch, byte for byte, whatever the edit looks like', () => {
  const edits = {
    'a word changed': swapped('- Added a.', '- Added a, fixed.'),
    'a line removed': swapped('- Added b.\n', ''),
    'a line added inside a section': swapped('- Added b.\n', '- Added b.\n- Added later.\n'),
    'text added after the last section': `${CHANGELOG}\n- Added later.\n`,
    'a blank line added at the end of the file': `${CHANGELOG}\n`,
    'the last line ending removed': CHANGELOG.slice(0, -1),
    'a space added at the end of a line': swapped('- Added a.\n', '- Added a. \n'),
    'a blank line added between two sections': swapped(`\n${ONE}`, `\n\n${ONE}`),
    'line endings changed': swapped(ONE, ONE.replaceAll('\n', '\r\n')),
    'two sections in the other order': swapped(`${TWO}${ONE}`, `${ONE}\n${TWO.trimEnd()}\n`),
    'a section with an empty name between two releases': swapped(ONE, `## [ ]\n\n- Rewritten.\n\n${ONE}`),
    'an unreleased section between two releases': swapped(ONE, `## [1.0.5]\n\n- Rewritten.\n\n${ONE}`),
    'text under a heading Markdown reads and the check did not, inside a release': swapped(ONE, `## \\[1.0.0] x\n\n- Rewritten.\n\n${ONE}`),
    'an underlined heading in a quote inside a release': swapped(ONE, `> [1.0.0] x\n> ---\n\n- Rewritten.\n\n${ONE}`),
    'a raw heading inside a release': swapped(ONE, `<h2>[1.0.0]</h2>\n\n- Rewritten.\n\n${ONE}`),
    'a heading on a continuation line inside a release': swapped('- Added b.\n', '- Added b.\n    ## [1.0.0] x\n'),
    'a link definition inside a release': swapped('- Added b.\n', '- Added b.\n\n[1.0.0]: https://example.com/\n'),
    'a comment opened inside a release': swapped('- Added b.\n', '- Added b.\n\n<!--\n'),
    'a fence opened inside a release': swapped('- Added b.\n', '- Added b.\n\n```\n'),
    'the heading written another way': swapped('## [1.0.0] - 2026-01-01\n', '[1.0.0] - 2026-01-01\n---\n'),
    'the heading indented': swapped('## [1.0.0]', ' ## [1.0.0]'),
    'the first released heading joined to the line above': swapped('\n## [1.1.0]', 'text ## [1.1.0]'),
    'the first released heading moved into a quote': swapped('\n## [1.1.0]', '\n> ## [1.1.0]'),
    'the file emptied': '',
  };
  const passed = Object.entries(edits).filter(([, head]) => changelogViolations(CHANGELOG, head, RELEASED).length === 0);
  assert.deepEqual(passed.map(([name]) => name), []);
  // Text put on the first released heading's own line is refused for that, whatever the line
  // then reads as.
  const ownLine = 'CHANGELOG.md: the released section [1.1.0] must start on a line of its own';
  for (const name of ['the first released heading joined to the line above', 'the first released heading moved into a quote']) {
    assert.ok(changelogViolations(CHANGELOG, edits[name], RELEASED).includes(ownLine), name);
  }
  assert.deepEqual(changelogViolations(CHANGELOG, CHANGELOG.slice(CHANGELOG.indexOf('## [1.1.0]')), RELEASED), []);
  assert.ok(changelogViolations(CHANGELOG, `x${CHANGELOG.slice(CHANGELOG.indexOf('## [1.1.0]'))}`, RELEASED).includes(ownLine));
});

test('text above the released sections cannot change how their Markdown is read', () => {
  const above = {
    // A fence or an HTML block that is open where the released sections start takes them in.
    'a fence left open': [unreleasedWith('```'), /line 7 .*fenced code block/],
    'a tilde fence left open': [unreleasedWith('  ~~~~ md'), /line 7 .*fenced code block/],
    'a fence three spaces in': [unreleasedWith('   ~~~'), /line 7 opens or closes a fenced code block above the released sections \(column 4, "   ~~~"\)/],
    'a comment left open': [unreleasedWith('<!--'), /line 7 has `<` before a letter/],
    'a comment left open, indented': [unreleasedWith('   <!-- note'), /line 7 has `<` before a letter/],
    'a processing instruction left open': [unreleasedWith('<?x'), /line 7 has `<` before a letter/],
    'a declaration left open': [unreleasedWith('<!DOCTYPE'), /line 7 has `<` before a letter/],
    'a character data block left open': [unreleasedWith('<![CDATA['), /line 7 has `<` before a letter/],
    'a pre block left open': [unreleasedWith('<pre>'), /line 7 has `<` before a letter/],
    'a script block left open': [unreleasedWith('<SCRIPT>'), /line 7 has `<` before a letter/],
    'a style block left open': [unreleasedWith('<style media="x">'), /line 7 has `<` before a letter/],
    'a textarea block left open': [unreleasedWith('<textarea>'), /line 7 has `<` before a letter/],
    // An HTML block of another kind ends at a blank line, so one must be under it.
    'an HTML block with no blank line under it': [swapped('\n## [1.1.0]', '<div>\n## [1.1.0]'), /line 4 has `<` before a letter/],
    'an HTML block of three lines with no blank line under it': [swapped('\n## [1.1.0]', '\n  </p>\ntext\n> more\n## [1.1.0]'), /line 5 has `<` before a letter/],
    // A link definition gives every `[name]` in the released text a target.
    'a link definition for a released heading': [unreleasedWith('[1.0.0]: https://example.com/'), /line 7 .*link/],
    'a link definition in a quote': [unreleasedWith('> [bot]: https://example.com/'), /line 7 .*link/],
    'a link definition over two lines': [unreleasedWith('[1.0.0', ']: https://example.com/'), /line 8 .*link/],
    'a footnote definition': [unreleasedWith('[^1]: note'), /line 7 .*link/],
    // GitHub shows a file that starts with a line of dashes as front matter up to the next one.
    'front matter': [`---\n${CHANGELOG}`, /^CHANGELOG\.md: line 1 is the first line with text .*front matter/],
    'front matter under blank lines': [`\n \n---\n${CHANGELOG}`, /line 3 is the first line with text .*front matter/],
    'front matter with plus signs': [`+++\n${CHANGELOG}`, /line 1 is the first line with text .*front matter/],
    'front matter three spaces in': [`   ----  \n${CHANGELOG}`, /line 1 is the first line with text .*front matter/],
    // Two dollar signs alone may open a block of mathematics that runs on. (`$$$$` is how the
    // helper's replace writes two.)
    'a line of two dollar signs': [unreleasedWith('$$$$'), /line 7 is `\$\$` alone above the released sections \(column 1, "\$\$"\)/],
    'a line of two dollar signs in a quote': [unreleasedWith('  > $$$$ '), /line 7 is `\$\$` alone/],
    // A byte order mark at the start of the file is not part of its first line.
    'a fence left open behind a byte order mark': [`\uFEFF~~~\n${CHANGELOG}`, /line 1 .*fenced code block/],
    'a comment left open behind a byte order mark': [`\uFEFF<!--\n${CHANGELOG}`, /line 1 has `<` before a letter/],
    'front matter behind a byte order mark': [`\uFEFF---\n${CHANGELOG}`, /front matter/],
  };
  const wrong = [];
  for (const [name, [head, message]] of Object.entries(above)) {
    const violations = changelogViolations(CHANGELOG, head, RELEASED);
    if (violations.length !== 1 || !message.test(violations[0])) wrong.push(`${name}: ${JSON.stringify(violations)}`);
  }
  assert.deepEqual(wrong, []);
});

/** Pull requests that leave every released section alone. */
const ALLOWED = {
  'the file as it is': CHANGELOG,
  'a byte order mark at the start of the file': `\uFEFF${CHANGELOG}`,
  'a new entry': unreleasedWith('- Fixed d.'),
  'a new kind of change with entries': unreleasedWith('### Security', '', '- Fixed d.', '- Fixed e.'),
  'an errata entry for a released version': unreleasedWith('### Errata', '', '- The 1.0.0 entry "Added a" should read "Added a and b" ([1.0.0] is not edited).'),
  'an entry wrapped over lines that start with a version or a number': unreleasedWith('- Fixed d, first reported for', '  [1.0.0] and seen again in', '  2. the second form.'),
  'an entry removed from the unreleased section': unreleasedWith('- Fixed d.').replace('- Fixed c.\n\n', ''),
  'blank lines added above the released sections': swapped('## [Unreleased]\n', '## [Unreleased]\n\n\n \t\n'),
  'the introduction reworded': swapped('# Changelog\n', '# Changelog\n\nAll notable changes are listed here.\n'),
  'a new release section': unreleasedWith('## [1.2.0] - 2026-03-01', '', '- Added c.'),
  'the unreleased entries moved under a new release heading': swapped('## [Unreleased]\n', '## [Unreleased]\n\n## [1.2.0] - 2026-03-01\n\n### Fixed\n\n- Fixed c.\n'),
  'inline code with a comment, a bracket and a fence in it': unreleasedWith('- The `<!-- marker -->` line, `[x]` and ` ``` ` are kept, see `a[0]` :', '  and https://example.com/ or [the page](https://example.com/).'),
  'a fenced example in a block quote': unreleasedWith('> ```md', '> ## [2.0.0] - 2027-01-01', '> - Added z.', '> ```'),
  'an indented example in a block quote': unreleasedWith('- Example:', '', '  >     REVIEW_ENABLED=true', '  >     ## [2.0.0]'),
  'a fenced example in a list item, four spaces in': unreleasedWith('- Example:', '', '    ```md', '    ## [2.0.0] - 2027-01-01', '    ```'),
  'an indented code block': unreleasedWith('- Example:', '', '      kept as code', '      ```'),
  'no blank line above the first released section': swapped('\n## [1.1.0]', '- Fixed c.\n## [1.1.0]'),
  'a thematic break and a table': unreleasedWith('---', '', '| a | b |', '|---|---|', '| 1 | 2 |'),
  'carriage returns above the released sections': swapped('## [Unreleased]\n', '## [Unreleased]\r\n\r\n- Fixed c.\r\n'),
};

test('a pull request that leaves the released sections alone passes', () => {
  for (const [name, head] of Object.entries(ALLOWED)) {
    assert.deepEqual(changelogViolations(CHANGELOG, head, RELEASED), [], name);
  }
  // Only a tagged version is locked: the section above the first tagged one may still change.
  assert.deepEqual(changelogViolations(CHANGELOG, swapped('- Added b.', '- Added b and d.'), new Set(['1.0.0'])), []);
  // A branch that lacks a tagged section may take it from another branch.
  const older = CHANGELOG.replace(TWO, '');
  assert.deepEqual(changelogViolations(older, CHANGELOG, RELEASED), []);
  // A byte order mark is not part of the first heading either.
  const marked = `\uFEFF${CHANGELOG.slice(CHANGELOG.indexOf('## [1.1.0]'))}`;
  assert.deepEqual([...changelogSections(marked).keys()], ['1.1.0', '1.0.0']);
  assert.deepEqual(changelogViolations(marked, marked, RELEASED), []);
  assert.deepEqual(changelogViolations(marked, marked.slice(1), RELEASED).length, 1);
  assert.deepEqual(changelogViolations(marked, marked.replace('- Added a.', '- Rewritten.'), RELEASED), ['CHANGELOG.md: the released section [1.0.0] was changed']);
  // Nothing is locked where the base has no released section, or no changelog.
  assert.deepEqual(changelogViolations('# Changelog\n\n## [Unreleased]\n', '```\n<!--\n[1.0.0]: x\n', RELEASED), []);
  assert.deepEqual(changelogViolations('', CHANGELOG, RELEASED), []);
});

test('a section for an older line goes above the newest released one', () => {
  // A patch to an older line is released after a newer version. Its section cannot be put in
  // version order, between two released sections; it goes above the newest one.
  const patch = '## [1.0.5] - 2026-02-15\n\n- Fixed a.\n\n';
  const tagged = new Set([...RELEASED, '1.0.5']);
  assert.deepEqual(changelogViolations(CHANGELOG, swapped('## [1.1.0]', `${patch}## [1.1.0]`), tagged), []);
  const between = changelogViolations(CHANGELOG, swapped('## [1.0.0]', `${patch}## [1.0.0]`), tagged);
  assert.equal(between.length, 1);
  assert.match(between[0], /^CHANGELOG\.md: the text from the released section \[1\.1\.0\] to the end of the file is not what the base branch has/);
});

test('a file with carriage returns and line feeds is locked from the same heading', () => {
  const base = CHANGELOG.replaceAll('\n', '\r\n');
  assert.deepEqual(changelogViolations(base, base.replace('## [Unreleased]\r\n', '## [Unreleased]\r\n\r\n- Fixed c.\r\n'), RELEASED), []);
  assert.deepEqual(changelogViolations(base, base.replace('\r\n## [1.1.0]', '- Fixed c.\r\n\r\n## [1.1.0]'), RELEASED), []);
  const violations = changelogViolations(base, base.replace('\r\n\r\n## [1.0.0]', '\r\n\n## [1.0.0]'), RELEASED);
  assert.equal(violations.length, 1);
  assert.match(violations[0], /first differs on line 8 of the base branch's file, in the section \[1\.1\.0\]$/);
});

test('a section below a released one is locked with it, tagged or not', () => {
  const base = `${CHANGELOG}\n## [0.9.0] - 2025-12-01\n\n- Added first.\n`;
  const violations = changelogViolations(base, base.replace('- Added first.', '- Rewritten.'), RELEASED);
  assert.equal(violations.length, 1);
  assert.match(violations[0], /\[1\.1\.0\] to the end of the file .*line 15 .*\[0\.9\.0\]/);
});

/** Lines that have no raw HTML outside a code span, no link definition and no heading of a released version. */
const PLAIN_LINES = [
  '- The `<details>` element, `<!-- a comment -->` and `</div>` are named in code.',
  '- `<a href="page.html">` is shown, not followed.',
  '- A generic type such as `List<String>` or `Map<String, List<Integer>>`.',
  '- Two backticks hold one: `` `<s>` `` and ``a`<b>`c``.',
  '- Took < 5 ms where a < b, with 1 << 2, x<1, <3, <- and <= left as they are.',
  '- Entities stay text: &lt;div&gt; and &amp;lt;.',
  '- A code span may run over',
  '  the end of `a line and',
  '  close` on the next when no tag is near it.',
  '- A link is written [as text](https://example.com/a?b=c) or bare: https://example.com/.',
  '- The `map[key]: value` form and `a[0]:` are code, and `x]:y` too.',
  '- A version in the text, [1.0.0], and at the start of a wrapped line:',
  '  [1.0.0] was the first.',
  '- **Bold**, _emphasis_, ~~struck~~ and a tag in code: `<tag>`.',
  '### Errata',
  '- The 1.0.0 entry "Added a" should read "Added a and b".',
  '1. A numbered entry with `<br>` in code.',
  '> A quoted note with `<kbd>` in code.',
  '## Notes on 1.0.0',
  '## [2.0.0] is planned',
  '| `<td>` | a < b | `x` and `y` |',
  '- A pipe in code, `a | b`, on a line with no tag.',
];

/** Every head of this file that the check accepts for {@link CHANGELOG} as the base. */
const accepted = () => ({
  ...ALLOWED,
  ...Object.fromEntries(PLAIN_LINES.map((line, index) => [`plain line ${index + 1}`, unreleasedWith(...PLAIN_LINES.slice(0, index + 1))])),
});

test('what a pull request leaves in the file is locked for the next one', () => {
  // The next pull request is checked against this one's file. So each accepted file, taken as
  // the base, must lock the same text from the same heading: a change of one character anywhere
  // in it is refused, and an entry right above it is not.
  const tail = CHANGELOG.slice(CHANGELOG.indexOf('## [1.1.0]'));
  const files = Object.entries(accepted());
  assert.ok(files.length >= 35);
  for (const [name, head] of files) {
    assert.deepEqual(changelogViolations(CHANGELOG, head, RELEASED), [], name);
    assert.ok(head.endsWith(tail), name);
    const at = head.length - tail.length;
    for (const offset of [0, 1, 3, 4, 20, tail.indexOf('Added b'), tail.indexOf('## [1.0.0]') - 1, tail.indexOf('## [1.0.0]') + 1, tail.length - 2, tail.length - 1]) {
      const edited = `${head.slice(0, at + offset)}X${head.slice(at + offset + 1)}`;
      assert.notDeepEqual(changelogViolations(head, edited, RELEASED), [], `${name}, offset ${offset}`);
    }
    assert.deepEqual(changelogViolations(head, `${head.slice(0, at)}\n- One more.\n\n${tail}`, RELEASED), [], name);
    assert.deepEqual(changelogViolations(head, `${head.slice(0, at)}X\n\n${tail}`.replace('X', '- One more with `<s>` in code.'), RELEASED), [], name);
  }
});

test('raw HTML above the released sections is refused wherever it is on the line', () => {
  const lines = [
    // An HTML block behind a marker, behind a list item's indentation, or after another tag.
    '> <!--', '><!--', '- <!--', '+ <!--', '*\t<!--', '1. <!--', '1)\t<!--', '    <!--', '<div><!--', '</div><!--',
    '<div title="', '- <div title="', '<details open="', '> <![CDATA[', '<div><pre>', '  - > <?x',
    // An element left open restyles or folds away everything under it.
    '<details>', '<s>', '<del>', '<a href="https://example.com/">', '<div align="right">', '<sub>', '<code>', '<kbd>', '<b>',
    '<blockquote>', '<ul><li>', '<table><tr><td>', '<h2>[1.0.0]</h2>', '</p>', '<xmp>', '<plaintext>',
    // A tag need not be closed on its line, nor written in small letters.
    '</div', '- x </s y', '</details ', '<DIV title="', '<S', '- x <Kbd y',
    // In the middle of a line too.
    '- note <s> x', '- note <b> x', '- note <code> x', '- note <em> x', '## head <s>', '- note <table> x', 'a<b', '- x </s>',
    // An autolink in angle brackets is refused with them.
    '<https://example.com/>', '- see <mailto:a@example.com>',
    // A code span that is not sure hides nothing: one closed on another line, a backtick with a
    // backslash before it, a run of backticks with no match on the line.
    '- `a` <s> `b`', '- \\`<s>\\`', '- ``<s>`', '- `<s>`` x', '- `<s>', '- <s>`', '- `a`<s>', '- `` ` `` <s> `` ` ``',
    // An address in angle brackets may hold a backtick, and is read before any code span.
    '- <1`@example.com> <s> `', '<1@example.com>', '- <_`a@example.com> </s>`',
  ];
  const html = (line) => new RegExp(`^CHANGELOG\\.md: line ${line} has \`<\` before a letter, \`/\`, \`!\` or \`\\?\` above the released sections \\(column \\d+, "`);
  const wrong = [];
  for (const line of lines) {
    // As an entry, and as one line with a blank line under it right above the first released heading.
    const entry = changelogViolations(CHANGELOG, unreleasedWith(line), RELEASED);
    if (entry.length !== 1 || !html(7).test(entry[0])) wrong.push(`${line}: ${JSON.stringify(entry)}`);
    const last = changelogViolations(CHANGELOG, swapped('\n## [1.1.0]', `\n${line}\n\n## [1.1.0]`), RELEASED);
    if (last.length !== 1 || !html(5).test(last[0])) wrong.push(`${line}, last: ${JSON.stringify(last)}`);
  }
  // A span opened on the line above may close on this one, which turns its spans inside out.
  const carried = [
    // A line that only looks like a heading or a bullet is text of the paragraph.
    ['a `` b', '#x `` <details> `c` ``'],
    ['a `` b', '      - x `` <details> `c` ``'],
    ['a `` b', '####### x `` <details> `c` ``'],
    ['- text `', '  ` <s> `'],
    ['- text `', '  more', '  ` <s> `'],
    ['- text ``', '  `<s>`'],
    ['text \\`', '`<s>`'],
  ];
  for (const text of carried) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED);
    if (violations.length !== 1 || !html(6 + text.length).test(violations[0])) wrong.push(`${text.join('\\n')}: ${JSON.stringify(violations)}`);
  }
  // A table row is cut into cells at each `|` before its code spans are read.
  const rows = [
    ['| a | b |', '|---|---|', '| `</table><details> | x` |'],
    ['a | b', '--- | ---', '`<s> | x`'],
    ['a | b', ':-: | -', 'c | d', '`<s> | x`'],
    ['> a | b', '> -|-', '> `<s> | x`'],
    ['- a | b', '  -|-', '  `<s> | x`'],
  ];
  for (const text of rows) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED);
    if (violations.length !== 1 || !html(6 + text.length).test(violations[0])) wrong.push(`${text.join('\\n')}: ${JSON.stringify(violations)}`);
  }
  // The row of headings is one too, by the line of dashes under it.
  for (const text of [['| `<s> | x` |', '|---|---|'], ['`<s> | x`', '-|-'], ['> `<s> | x`', '> :-|-:']]) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED);
    if (violations.length !== 1 || !html(7).test(violations[0])) wrong.push(`${text.join('\\n')}: ${JSON.stringify(violations)}`);
  }
  assert.deepEqual(wrong, []);
  // Outside a table a `|` in a code span is text of the span.
  for (const text of [['- A name holding a `|` is a `<code>` element, and `a | <b>` is code.'], ['| a |', '|---|', '| b |', '', '- `<s> | x`']]) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED), [], text.join('\\n'));
  }
  // A blank line, a bullet with text and a heading start afresh.
  for (const text of [['- text `', '', '- `<s>`'], ['- text `', '- `<s>`'], ['text `', '### Fixed `<s>`'], ['- text `a', '  b` and', '', '  `<s>` again']]) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED), [], text.join('\\n'));
  }
});

test('backticks do not count on a line with a link or a URL', () => {
  // A link's address and title, an image's, and a bare URL are read as part of the link, backticks
  // and all, so a backtick in one is no code mark, and what looks like a code span after it is
  // text. Which backticks those are takes reading the links; a line with anything of a link or a
  // URL in it has no code spans for these rules at all.
  const lines = [
    'Para [x](a`b) <details><summary>s</summary> `c', '- see https://example.com/a` <s> `', 'Para [x](a`b) <table><tr><td> `c', 'Para [x](a`b) <pre> `c',
    'Para [x](a`b) <h2>[1.0.0] - 2026-01-01</h2> `c', 'Para [x](u "a ` b") <sub> `c', 'Para ![x](a`b) <del> `c', '- www.example.com/x` <b> `', '- WWW.example.com/x` <b> `',
    'Para [x][a`b] <i> `c', '- ftp://example.com/a` <u> `', '- <mailto:a`b@example.com> <s> `', '- x<irc:a` <em> `',
    // Also where the backticks after the link are a code span, since the link is not read.
    '- [the page](page.html) names `<s>`', '- See https://example.com/ for `<details>`.', '- `a` and www.example.com and `<b>`',
  ];
  const wrong = [];
  for (const line of lines) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(line), RELEASED);
    if (violations.length !== 1 || !/^CHANGELOG\.md: line 7 has `<` before a letter/.test(violations[0])) wrong.push(`${line}: ${JSON.stringify(violations)}`);
  }
  assert.deepEqual(wrong, []);
  // A backtick the link took may leave a code span open into the next line of the paragraph.
  for (const text of [['- [x](a`b) `c', '  d` <s> `'], ['- https://example.com/a` and `b` then `c', '  d` <details> `']]) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED);
    if (violations.length !== 1 || !/^CHANGELOG\.md: line 8 has `<` before a letter.* a line above in the same paragraph leaves a run of backticks open\.$/.test(violations[0])) wrong.push(`${text.join('\\n')}: ${JSON.stringify(violations)}`);
  }
  assert.deepEqual(wrong, []);
  // A line with a link and no backtick leaves nothing open.
  assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith('- See https://example.com/ and [the page](page.html),', '  where `<s>` is shown.'), RELEASED), []);
  // `]:` loses the exemption the same way.
  assert.match(changelogViolations(CHANGELOG, unreleasedWith('- see [x](a`b) then c]: d `e'), RELEASED)[0], /^CHANGELOG\.md: line 7 has `\]:`/);
  assert.match(changelogViolations(CHANGELOG, unreleasedWith('- see https://example.com/ and `m[k]: v`'), RELEASED)[0], /^CHANGELOG\.md: line 7 has `\]:`/);
  assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith('- `m[k]: v` is described at https://example.com/'), RELEASED), []);
  // A code span that opens before anything of a link has nothing in front of it that could take
  // its backtick, and what looks like a link inside it is code. So code before the link passes,
  // as do code and link on separate lines of the entry.
  const fine = [
    ['- `<details>` is described at https://example.com/ and in [the page](page.html).'],
    ['- `<a href="https://example.com/">` and `https://api.<host>/v3` are shown as written.'],
    ['- `<details>` is described at', '  https://example.com/ and in [the page](page.html).'],
    ['- See www.example.com.', '- `<s>` is shown.'],
  ];
  for (const text of fine) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED), [], text.join('\\n'));
  }
});

test('a refusal says where it is and what to write instead', () => {
  const long = `- ${'word '.repeat(300)}a map of List<String> to <owner>/<repo>, with x<y.`;
  assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(long), RELEASED), [
    'CHANGELOG.md: line 7 has `<` before a letter, `/`, `!` or `?` above the released sections (column 1516, "d word a map of List<String> to <owner>/"): GitHub may read it as HTML, which can hide or restyle them. Put it in backticks on the same line: a generic type, a placeholder, a comparison written without spaces (`List<String>`, `<owner>/<repo>`, `x<y`), a tag you name. Write a link as a bare URL or as [text](URL), not in angle brackets.',
  ]);
  // In backticks that do not count, the message says why.
  const reasons = {
    '- https://example.com/ and `<s>`': 'a link or a URL stands before them on the line (`](`, `][`, `://` or `www.`); put the code before the link, or on another line of the entry',
    '- \\`x\\` and `<s>`': 'a backtick on the line has a backslash before it',
    '- `<s>` and `x': 'a run of backticks on the line has no match on it',
  };
  for (const [line, reason] of Object.entries(reasons)) {
    const [violation] = changelogViolations(CHANGELOG, unreleasedWith(line), RELEASED);
    assert.ok(violation.endsWith(` It is in backticks here, but they do not count: ${reason}.`), `${line}: ${violation}`);
  }
  assert.ok(changelogViolations(CHANGELOG, unreleasedWith('- text `', '  more `<s>`'), RELEASED)[0].endsWith(' It is in backticks here, but they do not count: a line above in the same paragraph leaves a run of backticks open.'));
  assert.ok(changelogViolations(CHANGELOG, unreleasedWith('| a |', '|---|', '| `<s> | x` |'), RELEASED)[0].endsWith(' It is in backticks here, but they do not count: in a table row a `|` between backticks ends the cell.'));
  // What is printed of the line is cut to forty characters, with nothing in it that is not printable.
  const [control] = changelogViolations(CHANGELOG, unreleasedWith('- a\u0007b\u200B\u001b[31m <s> "q" \u00e9'), RELEASED);
  assert.match(control, /\(column 13, "- a\?b\?\?\[31m <s> 'q' \u00e9"\)/);
  // The other rules name the place the same way.
  assert.match(changelogViolations(CHANGELOG, unreleasedWith(`- ${'x'.repeat(100)} see map[key]: value`), RELEASED)[0], /^CHANGELOG\.md: line 7 has `\]:` above the released sections \(column 115, "xxxxxxxx see map\[key\]: value"\)/);
  assert.match(changelogViolations(CHANGELOG, unreleasedWith('  - ### \\[1.0.0] of 2026'), RELEASED)[0], /reads as a heading for the released version \[1\.0\.0\] above the released sections \(column 1, "  - ### \\\[1\.0\.0\] of "\)$/);
});

test('the check can be loaded with no script on the command line', () => {
  const url = new URL('./check.mjs', import.meta.url).href;
  assert.equal(execFileSync(process.execPath, ['--input-type=module', '-e', `const m = await import(${JSON.stringify(url)}); console.log(typeof m.check);`], { encoding: 'utf8' }).trim(), 'function');
});

test('a line with a link definition is refused, and `]:` in a code span is not one', () => {
  const definition = /^CHANGELOG\.md: line \d+ has `\]:` above the released sections/;
  const refused = [
    ['[1.0.0]:https://example.com/'],
    ['[1.0.0]: <https://example.com/>'],
    ['   [bot]:\t/u'],
    ['- [x]: /u'],
    ['[^note]: text'],
    ['see map[key]: value'],
    // A name may hold backticks, so a line that starts with a bracket is refused with a span too.
    ['[a`b]: /u`'],
    [' [x `]: y`'],
    ['   [x `]: y`'],
    ['- [`a`b]: /u `c`'],
    ['[a', 'b `c]: /u`'],
    ['> [a `b`', '> c `d]: /u`'],
    // A span that is not sure.
    ['- `a]: b', '  c`'],
    ['- \\`a]: b\\`'],
  ];
  for (const text of refused) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED).filter((violation) => !violation.includes('before a letter'));
    assert.equal(violations.length, 1, text.join('\\n'));
    assert.match(violations[0], definition, text.join('\\n'));
  }
  for (const text of [['- The `map[key]: value` form.'], ['- `a[0]:` and `b]:c`.'], ['Text first,', 'then `x]: y` in code.'], ['- [A link](https://example.com/) first.', '- `x]: y` in the next entry.']]) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED), [], text.join('\\n'));
  }
});

test('a paragraph a thematic break or an item numbered 1 ends leaves no backtick or bracket open after it', () => {
  // The reader ends the paragraph there (endsParagraph), so a run of backticks or a bracket that
  // opened above it cannot reach the next line.
  for (const text of [
    ['- text with ` a', '1. restarted', '`<s>`'],
    ['text with ` a', '1) restarted', '`<s>`'],
    ['text with ` a', '***', '`<s>`'],
    ['text with ` a', '---', '`<s>`'],
    ['[Note]', '***', '`a]: b`'],
    ['[Note]', '1. an item', '`a]: b`'],
  ]) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED), [], text.join('\\n'));
  }
  // An item numbered otherwise, and a quote line under a quote line, go on with the paragraph.
  for (const text of [
    ['text with ` a', '2. more', '`<s>`'],
    ['[Note]', '2. more', '`a]: b`'],
    ['> text with ` a', '> more', '> `<s>`'],
  ]) {
    assert.equal(changelogViolations(CHANGELOG, unreleasedWith(...text), RELEASED).length, 1, text.join('\\n'));
  }
});

test('a line that reads as the heading of a released version is refused', () => {
  const headings = [
    ['## \\[1.0.0\\] - 2026-01-01'], ['## \\[1.0.0] x'], ['## [1.0.0\\] x'], ['## &#91;1.0.0] x'], ['## [1.0.0&#93; x'], ['## &#x5B;1.0.0&#X5d;'],
    ['## &lsqb;1.0.0&rsqb;'], ['## &lbrack;1.0.0&rbrack;'], ['## [1&#46;0&period;0]'], ['## [1\\.0\\.0]'], ['## [ 1.0.0]'], ['## [1.0.0 ]'], ['## [&nbsp;1.0.0]'],
    // Characters that do not show, an empty image, a link around the name, and the bare version.
    ['### &#8203;[1.0.0] - 2026-01-01'], ['## [1.0.0\u200B] - x'], ['## \u200B[1.0.0]'], ['## &NoBreak;[1.0.0]'], ['## &zwnj;[&#x2060;1.0.0]'], ['## \uFEFF[1.0.0\u00AD]'],
    ['## ![](x)[1.0.0]'], ['## ![a](b) ![](c)[1.0.0] x'], ['## [[1.0.0]](https://example.com/)'], ['## [[1.0.0]][x]'],
    ['## [1.0.0 - 2026-01-01'], ['[1.0.0', '==='],
    ['## 1.0.0 - 2026-01-01'], ['# 1.0.0'], ['### v1.0.0'], ['## **1.0.0**'], ['1.0.0 - 2026-01-01', '---'], ['> 1.0.0', '> ==='],
    ['## **[1.0.0]**'], ['## __[1.0.0]__ - x'], ['## *[1.0.0]*'], ['## ~~[1.0.0]~~'], ['## `[1.0.0]`'], ['## [**1.0.0**]'], ['## [v1.0.0]'],
    // Any level.
    ['# [1.0.0] - 2026-01-01'], ['### [1.0.0] - 2026-01-01'], ['###### \\[1.0.0]'], ['#\t[1.0.0]'],
    // In a list item, on its continuation line, or in a block quote.
    ['- item', '    ## \\[1.0.0] x'], ['- item', '', '  ### [1.0.0]'], ['> ### [1.0.0] x'], ['1. # [1.0.0]'],
    // Text with a line of dashes or equals signs under it.
    ['\\[1.0.0\\] x', '---'], ['[1.0.0] x', '==='], ['> [1.0.0] x', '> ---'], ['- [1.0.0] x', '  ---'], ['- \\[1.0.0] x', '  of 2026', '  ==='], ['**[1.0.0]**', '-'],
  ];
  for (const heading of headings) {
    const violations = changelogViolations(CHANGELOG, unreleasedWith(...heading, '', '- Rewritten.'), RELEASED);
    assert.ok(violations.length === 1 && (LOOKALIKE.test(violations[0]) || violations[0] === 'CHANGELOG.md: the released section [1.0.0] appears more than once'),
      `${heading.join('\\n')}: ${JSON.stringify(violations)}`);
  }
  // The first line of the text is the one named, and a heading right above the locked text counts.
  assert.match(changelogViolations(CHANGELOG, unreleasedWith('\\[1.0.0\\] a', '\\[1.0.0\\] b', '---'), RELEASED)[0], /^CHANGELOG\.md: line 7 reads as a heading/);
  assert.deepEqual(changelogViolations(CHANGELOG, swapped('\n## [1.1.0]', '\n## [1.0.0] - 2026-01-01\n## [1.1.0]'), RELEASED),
    ['CHANGELOG.md: the released section [1.0.0] appears more than once']);
  // A heading for a version with no tag, a heading that only mentions the version, and text.
  const others = [
    ['## [1.2.0] - 2026-03-01'], ['### [2.0.0]'], ['## \\[9.9.9\\]'], ['### Errata for [1.0.0]'], ['## Notes on 1.0.0'], ['## (1.0.0)'], ['## 1.0.01'], ['## 1.0.0-rc.1'], ['## 11.0.0'],
    ['- [1.0.0] is where it started.'], ['[1.0.0] and more text', '', '---'], ['## [1.0.01]'], ['## [1.0]'],
  ];
  for (const other of others) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...other, '', '- More.'), RELEASED), [], other.join('\\n'));
  }
});

test('the lock starts at a heading on a line of its own under [Unreleased]', () => {
  // A heading for a version in a block quote or a list item, or above [Unreleased], was put
  // there before the version had its tag. It does not start the lock, which would hold the
  // unreleased text under it for good; it is refused until a pull request takes it out.
  const planted = [
    ['> ## [1.1.0]', '# Changelog\n'], ['- ## [1.1.0]', '# Changelog\n'], ['## [1.1.0]', '# Changelog\n'], ['  ## [1.1.0]', '# Changelog\n'],
    ['> ## [1.1.0]', '## [Unreleased]\n'], ['- ## [1.1.0]', '## [Unreleased]\n'], ['  ## [1.1.0]', '## [Unreleased]\n'], ['\t## [1.1.0]', '## [Unreleased]\n'],
  ];
  for (const [line, under] of planted) {
    const base = CHANGELOG.replace(under, `${under}\n${line}\n\n- Planted.\n`);
    const entry = (text) => text.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n');
    const name = `${line} under ${under}`;
    assert.equal(changelogViolations(base, entry(base), RELEASED).length, 1, name);
    assert.match(changelogViolations(base, entry(base), RELEASED)[0], /\[1\.1\.0\] (?:appears more than once$|above the released sections \(column 1, )/, name);
    // The text under it is not locked: it can be changed, and the heading taken out.
    assert.deepEqual(changelogViolations(base, entry(CHANGELOG), RELEASED), [], name);
    assert.deepEqual(changelogViolations(base, CHANGELOG.replace(under, `${under}\n- Planted, reworded.\n`), RELEASED), [], name);
    assert.deepEqual(changelogViolations(base, base.replace('- Added b.', '- Rewritten.'), RELEASED), ['CHANGELOG.md: the released section [1.1.0] was changed'], name);
    // Once it is out, it cannot come back.
    assert.equal(changelogViolations(CHANGELOG, base, RELEASED).length, 1, name);
  }
  // The file a pull request leaves must start its lock at or above the same heading: a second
  // [Unreleased] heading inside the locked text would otherwise take over once the first is gone.
  const second = `${CHANGELOG}\n## [Unreleased]\n\n## [0.9.0] - 2025-12-01\n\n- Added first.\n`;
  const three = new Set([...RELEASED, '0.9.0']);
  assert.deepEqual(changelogViolations(second, second.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n'), three), []);
  const gone = second.replace('## [Unreleased]\n\n## [1.1.0]', '## Next\n\n## [1.1.0]');
  assert.deepEqual(changelogViolations(second, gone, three), ['CHANGELOG.md: the released section [1.1.0] is not read as a section where it starts']);
  assert.deepEqual(changelogViolations(gone, gone.replace('- Added b.', '- Rewritten.'), three), []);
  // The text above [Unreleased] stays free where a released heading is the first line under it.
  assert.deepEqual(changelogViolations(CHANGELOG, swapped('# Changelog\n', '# Changelog\n\nAll notable changes.\n'), RELEASED), []);
});

test('a released section whose only heading is not written plain is locked all the same', () => {
  // The version was given its section in another form before it had its tag. Once tagged, its
  // text is as locked as any: it can be neither changed nor taken out.
  const forms = [
    '  ## [1.1.0] - 2026-02-01', '> ## [1.1.0] - 2026-02-01', '- ## [1.1.0] - 2026-02-01',
    '## *[1.1.0]* - 2026-02-01', '## **[1.1.0]** - 2026-02-01', '## [[1.1.0]](https://example.com/1.1.0) - 2026-02-01',
    '## \\[1.1.0] - 2026-02-01', '## 1.1.0 - 2026-02-01', '## v1.1.0 - 2026-02-01', '## [ 1.1.0 ] - 2026-02-01',
    '*[1.1.0]* - 2026-02-01\n---',
    // Forms the section reader takes as written, which were locked already.
    '## [1.1.0] - 2026-02-01 ##', '##   [1.1.0] - 2026-02-01', '[1.1.0] - 2026-02-01\n---',
  ];
  for (const heading of forms) {
    const base = CHANGELOG.replace('## [1.1.0] - 2026-02-01', heading);
    const removed = base.replace(`${heading}\n\n- Added b.\n\n`, '');
    assert.notEqual(removed, base, heading);
    assert.ok(changelogViolations(base, removed, RELEASED).length > 0, `removed: ${heading}`);
    assert.ok(changelogViolations(base, base.replace('- Added b.', '- Rewritten.'), RELEASED).length > 0, `changed: ${heading}`);
    assert.deepEqual(changelogViolations(base, base.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n'), RELEASED), [], `entry: ${heading}`);
  }
  // A heading of another level that names a released version does not start the lock: unreleased
  // text under it stays free, and the line is refused until it is taken out.
  const level3 = CHANGELOG.replace('## [1.1.0] - 2026-02-01\n\n- Added b.\n\n', '### 1.1.0 notes\n\n- Planted.\n\n');
  assert.deepEqual(changelogViolations(level3, level3.replace('### 1.1.0 notes\n\n- Planted.\n\n', ''), RELEASED), []);
  // A heading written in HTML cannot be brought in above the released sections at all.
  assert.match(changelogViolations(CHANGELOG, unreleasedWith('<h2>[1.2.0] - 2026-03-01</h2>'), RELEASED)[0], /has `<` before a letter/);
});

test('the first released heading stays a heading where the base file writes it with dashes', () => {
  // Such a heading is text of the paragraph above it when no blank line is between them.
  const base = '# Changelog\n\n## [Unreleased]\n\n[1.0.0] - 2026-01-01\n---\n\n- Added a.\n';
  const locked = base.slice(base.indexOf('[1.0.0]'));
  const one = new Set(['1.0.0']);
  assert.deepEqual(changelogViolations(base, base.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n'), one), []);
  assert.deepEqual(changelogViolations(base, base.replace(`\n${locked}`, `- Fixed c.\n${locked}`), one),
    ['CHANGELOG.md: the released section [1.0.0] is not read as a section where it starts']);
  // A copy above, with the real heading taken into a paragraph, is a second section.
  assert.deepEqual(changelogViolations(base, base.replace(locked, `${locked}\n## [0.0.1]\ntext\n${locked}`), one),
    ['CHANGELOG.md: the released section [1.0.0] appears more than once']);
  // A released heading the base branch does not have yet may be brought in above the locked text.
  assert.deepEqual(changelogViolations(base, base.replace(locked, `## [1.1.0] - 2026-02-01\n\n- Added b.\n\n${locked}`), RELEASED), []);
});

test('a paragraph line that cannot start a list is text of the paragraph', () => {
  // Only a list numbered 1 and a bullet with text interrupt a paragraph, so the paragraph goes on
  // to the line of dashes and the heading it makes starts with other text.
  const texts = [
    ['text', '2. ---', '[1.0.0] - 2026-01-01', '---'],
    ['text', '10) ***', '[1.0.0] - 2026-01-01', '---'],
    ['text', '2. ## [1.0.0] - 2026-01-01'],
    ['text', '*', '[1.0.0] - 2026-01-01', '---'],
    ['text', '1.', '[1.0.0] - 2026-01-01', '---'],
    // The paragraph may start right under a heading or a rule.
    ['### Fixed', 'text', '2. ## [1.0.0] - 2026-01-01'],
    ['* * *', 'text', '2. ## [1.0.0] - 2026-01-01'],
  ];
  for (const text of texts) {
    const head = unreleasedWith(...text, '', '- More.');
    assert.deepEqual([...changelogSections(head).keys()], ['Unreleased', '1.1.0', '1.0.0'], text.join('\\n'));
    assert.ok(noneOrLookalike(changelogViolations(CHANGELOG, head, RELEASED)), text.join('\\n'));
  }
  // Outside a paragraph, and in a list item or a block quote, the same line does start a list:
  // an unmarked line under a quoted paragraph is text of that paragraph, which the list then ends.
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  const lists = [
    ['2. ---', '[1.0.0] - 2026-01-01', '---'],
    ['- item', '2. ---', '[1.0.0] - 2026-01-01', '---'],
    ['> quote', 'text', '2. ## [1.0.0] - 2026-01-01'],
    ['> quote', '===', 'text', '2. ## [1.0.0] - 2026-01-01'],
    ['  text', '2. ## [1.0.0] - 2026-01-01'],
  ];
  for (const text of lists) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...text, '', '- Rewritten.'), RELEASED), repeated, text.join('\\n'));
  }
});

test('a fence behind a quote marker and a tab is a fence', () => {
  const examples = [
    ['> \t~~~', '> ## [1.0.0] - 2026-01-01', '> ~~~'],
    ['>\t~~~', '>\t## [1.0.0] - 2026-01-01', '> \t~~~'],
    ['> >\t~~~', '> > ## [1.0.0] - 2026-01-01', '>> ~~~'],
  ];
  for (const example of examples) {
    const head = unreleasedWith(...example, '', '- More.');
    assert.deepEqual([...changelogSections(head).keys()], ['Unreleased', '1.1.0', '1.0.0'], example.join('\\n'));
    assert.ok(noneOrLookalike(changelogViolations(CHANGELOG, head, RELEASED)), example.join('\\n'));
    // With a version that is not released in it, the example passes.
    const unreleased = example.map((line) => line.replace('[1.0.0]', '[2.0.0]'));
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(...unreleased, '', '- More.'), RELEASED), [], example.join('\\n'));
  }
  // Two tabs leave four columns or more: an indented code block, which hides nothing.
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith('>\t\t~~~', '> ## [1.0.0] - 2026-01-01', '', '- Rewritten.', '> ~~~'), RELEASED), repeated);
});

test('a crafted changelog is read a fixed number of times, whatever its length', () => {
  // The check counts what it reads: a line's length for each pattern matched against it, each
  // step of a loop over it, each copy of it. A reading that goes over the same text again and
  // again shows as a count that grows faster than the file, on any machine and under any load.
  const { work } = checker;
  assert.equal(typeof work?.read, 'number', 'the check does not count what it reads');
  const heavy = [];
  const reading = (name, text, read) => {
    work.read = 0;
    read(text);
    const times = work.read / text.length;
    if (!(times >= 1 && times <= 80)) heavy.push(`${name}: ${text.length} characters were read ${times.toFixed(1)} times over`);
    return times;
  };
  const readings = {
    // As the text a pull request puts above the released sections, as the base file's own text,
    // and under or above an edit of the released sections, whose place is then looked for.
    above: [(crafted) => unreleasedWith(crafted), (head) => changelogViolations(CHANGELOG, head, RELEASED)],
    base: [(crafted) => `${crafted}\n${CHANGELOG}`, (base) => changelogViolations(base, base, RELEASED)],
    edited: [(crafted) => `${crafted}\n${CHANGELOG}x`, (head) => changelogViolations(CHANGELOG, head, RELEASED)],
    'edited base': [(crafted) => `${CHANGELOG}\n${crafted}`, (base) => changelogViolations(base, `x${base.slice(1)}`, RELEASED)],
  };
  for (const [shape, crafted] of Object.entries(CRAFTED)) {
    for (const [kind, [file, read]] of Object.entries(readings)) {
      const small = reading(`${shape}, ${kind}`, file(crafted(10_000)), read);
      const large = reading(`${shape}, ${kind}`, file(crafted(40_000)), read);
      if (!(large <= small * 1.2 + 1)) heavy.push(`${shape}, ${kind}: read ${small.toFixed(1)} times over at 10000 characters and ${large.toFixed(1)} at 40000`);
    }
  }
  assert.deepEqual(heavy, []);
});

test('a crafted changelog of half a million characters is read in seconds', () => {
  // A backstop for what the count above does not see, such as a pattern that steps back or a
  // copy that is not counted. The crafted files are read in a process of their own, each by its
  // processor time, so a busy machine does not change the reading. A file takes under a second;
  // read in time that grows with the square of its length it takes many times the limit, and
  // the process is then stopped after five minutes on the clock.
  const script = join(dirname(fileURLToPath(import.meta.url)), 'crafted.mjs');
  let printed;
  try {
    printed = execFileSync(process.execPath, [script, '500000'], { encoding: 'utf8', timeout: 300_000, maxBuffer: 16 * 1024 * 1024 });
  } catch (error) {
    assert.fail(`reading the crafted files did not end: ${error.message.split('\n')[0]}; the last one read was ${String(error.stdout).trim().split('\n').at(-1)}`);
  }
  const lines = printed.trim().split('\n').map((line) => JSON.parse(line));
  assert.deepEqual(lines.map(({ name }) => name), Object.keys(CRAFTED));
  assert.deepEqual(lines.filter(({ milliseconds }) => !(milliseconds < 5000)), []);
});

test('a line of sixteen million characters is read', () => {
  // A pattern that steps back through such a line runs out of stack; the line is read in a loop.
  const lines = {
    'spaced dashes': '- '.repeat(8_000_000),
    'spaced stars after a dash': `- ${'* '.repeat(8_000_000)}x`,
    'dashes and a letter': `${'-'.repeat(16_000_000)}x`,
    'images in a heading': `## ${'![](x)'.repeat(2_600_000)}`,
  };
  for (const [name, line] of Object.entries(lines)) {
    assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith(line), RELEASED), [], name);
  }
});

test('archive paths map to their version', () => {
  assert.equal(archivedVersion('website/src/content/docs/0.9.2/architecture.md'), '0.9.2');
  assert.equal(archivedVersion('website/src/assets/0.9.2/pr-approval.png'), '0.9.2');
  assert.equal(archivedVersion('website/src/content/versions/0.9.2.json'), '0.9.2');
  assert.equal(archivedVersion('website/src/content/docs/architecture.md'), null);
  assert.equal(archivedVersion('website/src/assets/icon.png'), null);
});

test('only an existing archive of a released version is locked', () => {
  const changes = [
    { status: 'modified', path: 'website/src/content/docs/0.9.2/architecture.md' },
    { status: 'added', path: 'website/src/content/docs/0.9.3/architecture.md' },
    { status: 'deleted', path: 'website/src/assets/0.9.2/pr-approval.png' },
    { status: 'modified', path: 'website/src/content/docs/architecture.md' },
    { status: 'added', path: 'website/src/content/docs/0.9.4/index.md' },
  ];
  assert.deepEqual(archiveViolations(changes, new Set(['0.9.2', '0.9.3']), new Set(['0.9.2', '0.9.4'])), [
    'website/src/content/docs/0.9.2/architecture.md: an archived docs file of a released version was modified',
    'website/src/assets/0.9.2/pr-approval.png: an archived docs file of a released version was deleted',
  ]);
});

test('versions.json may gain entries and change current, but not lose or change one', () => {
  const base = JSON.stringify({ current: { label: 'v1.1.0' }, versions: [{ slug: '1.0.0', label: 'v1.0.0' }] });
  const added = JSON.stringify({ current: { label: 'v1.2.0' }, versions: [{ slug: '1.1.0', label: 'v1.1.0' }, { slug: '1.0.0', label: 'v1.0.0' }] });
  assert.deepEqual(versionsViolations(base, added), []);
  assert.equal(versionsViolations(base, JSON.stringify({ versions: [{ slug: '1.0.0', label: 'v1.0' }] })).length, 1);
  assert.equal(versionsViolations(base, null).length, 1);
  assert.deepEqual(versionsViolations(null, added), []);
});

function repo() {
  const dir = mkdtempSync(join(tmpdir(), 'released-history-'));
  const git = (...args) => execFileSync('git', args, { cwd: dir, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
  const write = (path, text) => { mkdirSync(dirname(join(dir, path)), { recursive: true }); writeFileSync(join(dir, path), text); };
  git('init', '-q', '-b', 'main');
  git('config', 'user.email', 'test@example.com');
  git('config', 'user.name', 'Test');
  git('config', 'commit.gpgsign', 'false');
  git('config', 'tag.gpgsign', 'false');
  const commit = (message) => { git('add', '-A'); git('commit', '-q', '-m', message); return git('rev-parse', 'HEAD'); };
  return { dir, git, write, commit, cleanup: () => rmSync(dir, { recursive: true, force: true }) };
}

test('the whole check against a real repository', () => {
  const r = repo();
  try {
    r.write('CHANGELOG.md', CHANGELOG);
    r.write('website/src/content/docs/1.0.0/index.md', 'v1.0.0 docs\n');
    r.write('website/versions.json', JSON.stringify({ versions: [{ slug: '1.0.0', label: 'v1.0.0' }] }));
    const base = r.commit('release');
    r.git('tag', 'v1.0.0');
    r.git('tag', 'v1.1.0');

    r.write('CHANGELOG.md', CHANGELOG.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n'));
    r.write('website/src/content/docs/1.1.0/index.md', 'v1.1.0 docs\n');
    r.write('website/src/content/docs/index.md', 'current docs\n');
    const allowed = r.commit('ok');
    assert.deepEqual(check(new Git(r.dir), base, allowed), []);

    r.write('CHANGELOG.md', CHANGELOG.replace('- Added a.', '- Added a (corrected).'));
    r.write('website/src/content/docs/1.0.0/index.md', 'edited\n');
    const edited = r.commit('rewrite history');
    assert.deepEqual(check(new Git(r.dir), base, edited), [
      'website/src/content/docs/1.0.0/index.md: an archived docs file of a released version was modified',
      'CHANGELOG.md: the released section [1.0.0] was changed',
    ]);
  } finally {
    r.cleanup();
  }
});

test('a changelog that is no regular file, too large or unreadable fails the check', () => {
  const r = repo();
  try {
    r.write('CHANGELOG.md', CHANGELOG);
    const base = r.commit('release');
    r.git('tag', 'v1.0.0');
    r.git('tag', 'v1.1.0');
    const entry = CHANGELOG.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n');
    const sized = (violations) => violations.map((violation) => violation.replace(/\d{7,} bytes/, 'N bytes'));

    // A symbolic link whose text is the changelog with an entry: GitHub shows the file the text
    // names, not the text.
    rmSync(join(r.dir, 'CHANGELOG.md'));
    r.write('target', entry);
    r.git('add', 'target');
    r.git('update-index', '--add', '--cacheinfo', `120000,${r.git('hash-object', '-w', 'target')},CHANGELOG.md`);
    r.git('commit', '-q', '-m', 'link');
    const linked = r.git('rev-parse', 'HEAD');
    assert.deepEqual(check(new Git(r.dir), base, linked), ['CHANGELOG.md: on the pull request it is not a regular file (mode 120000)']);
    // A base in that state fails too, whatever the pull request holds.
    r.git('rm', '-q', '--cached', 'CHANGELOG.md');
    r.write('CHANGELOG.md', entry);
    const file = r.commit('a file again');
    assert.deepEqual(check(new Git(r.dir), linked, file), ['CHANGELOG.md: on the base branch it is not a regular file (mode 120000)']);
    // An executable file is a regular one.
    r.git('update-index', '--chmod=+x', 'CHANGELOG.md');
    r.git('commit', '-q', '-m', 'mode');
    const executable = r.git('rev-parse', 'HEAD');
    assert.deepEqual(check(new Git(r.dir), file, executable), []);

    // A file of exactly the limit is read.
    r.write('CHANGELOG.md', CHANGELOG.replace('## [Unreleased]\n', `## [Unreleased]\n\n${'x'.repeat(8 * 1024 * 1024 - CHANGELOG.length - 2)}\n`));
    const full = r.commit('full');
    assert.deepEqual(check(new Git(r.dir), executable, full), []);
    // Too large to read, as the pull request's file and as the base's.
    r.write('CHANGELOG.md', CHANGELOG.replace('## [Unreleased]\n', `## [Unreleased]\n\n${'x'.repeat(8 * 1024 * 1024)}\n`));
    const large = r.commit('large');
    assert.deepEqual(sized(check(new Git(r.dir), full, large)), ['CHANGELOG.md: on the pull request it is too large to check (N bytes, the limit is 8388608)']);
    r.write('CHANGELOG.md', entry);
    const small = r.commit('small');
    assert.deepEqual(sized(check(new Git(r.dir), large, small)), ['CHANGELOG.md: on the base branch it is too large to check (N bytes, the limit is 8388608)']);

    // A file that is there and cannot be read is not taken for an empty one: with an empty base
    // nothing would be locked, and the edit of a released section under it would pass.
    r.write('CHANGELOG.md', entry.replace('- Added a.', '- Rewritten.'));
    const edited = r.commit('edit');
    class Unreadable extends Git {
      constructor(dir, commit) { super(dir); this.commit = commit; }
      read(commit, path) {
        if (commit === this.commit) throw new Error('spawnSync git ETIMEDOUT\nmore');
        return super.read(commit, path);
      }
    }
    assert.deepEqual(check(new Unreadable(r.dir, small), small, edited), ['CHANGELOG.md: on the base branch it could not be read (spawnSync git ETIMEDOUT)']);
    assert.deepEqual(check(new Unreadable(r.dir, edited), small, edited), ['CHANGELOG.md: on the pull request it could not be read (spawnSync git ETIMEDOUT)']);
    assert.deepEqual(check(new Git(r.dir), small, edited), ['CHANGELOG.md: the released section [1.0.0] was changed']);

    // A changelog the pull request deletes, and one it adds where the base has none.
    r.git('rm', '-q', 'CHANGELOG.md');
    const deleted = r.commit('delete');
    assert.deepEqual(check(new Git(r.dir), small, deleted), [
      'CHANGELOG.md: the released section [1.1.0] was removed or renamed',
      'CHANGELOG.md: the released section [1.0.0] was removed or renamed',
    ]);
    r.write('CHANGELOG.md', CHANGELOG);
    r.write('website/versions.json', JSON.stringify({ versions: [] }));
    assert.deepEqual(check(new Git(r.dir), deleted, r.commit('add')), []);
  } finally {
    r.cleanup();
  }
});

test('a file name with spaces is read whole', () => {
  const r = repo();
  try {
    r.write('website/src/content/docs/1.0.0/a b.md', 'x\n');
    const base = r.commit('release');
    r.git('tag', 'v1.0.0');
    r.write('website/src/content/docs/1.0.0/a b.md', 'y\n');
    const head = r.commit('edit');
    assert.deepEqual(check(new Git(r.dir), base, head),
      ['website/src/content/docs/1.0.0/a b.md: an archived docs file of a released version was modified']);
  } finally {
    r.cleanup();
  }
});

test('every changed file is listed once, in order, with its status', () => {
  const r = repo();
  try {
    for (let i = 0; i < 5; i++) r.write(`f${i}.txt`, 'x\n');
    const base = r.commit('base');
    r.git('tag', 'v1.0.0');
    r.write('f0.txt', 'y\n');
    r.git('rm', '-q', 'f1.txt');
    r.write('f9.txt', 'new\n');
    const head = r.commit('change');
    assert.deepEqual(new Git(r.dir).changes(base, head), [
      { status: 'modified', path: 'f0.txt' },
      { status: 'deleted', path: 'f1.txt' },
      { status: 'added', path: 'f9.txt' },
    ]);
  } finally {
    r.cleanup();
  }
});

test('a branch cut before an archive existed cannot add to it once released', () => {
  const r = repo();
  try {
    r.write('README.md', 'x\n');
    const root = r.commit('root');
    r.write('website/src/content/docs/1.0.0/index.md', 'v1.0.0 docs\n');
    const main = r.commit('archive 1.0.0');
    r.git('tag', 'v1.0.0');
    r.git('checkout', '-q', '-b', 'stale', root);
    r.write('website/src/content/docs/1.0.0/extra.md', 'sneaked in\n');
    const head = r.commit('add to the archive');
    assert.deepEqual(check(new Git(r.dir), main, head),
      ['website/src/content/docs/1.0.0/extra.md: an archived docs file of a released version was added']);
  } finally {
    r.cleanup();
  }
});

test('a repository with no release tag fails closed', () => {
  const r = repo();
  try {
    r.write('CHANGELOG.md', CHANGELOG);
    const base = r.commit('release');
    r.write('CHANGELOG.md', CHANGELOG.replace('- Added a.', '- Rewritten.'));
    const head = r.commit('edit');
    assert.deepEqual(check(new Git(r.dir), base, head),
      ['No vX.Y.Z release tag was found, so nothing can be checked; fetch the tags first']);
  } finally {
    r.cleanup();
  }
});
