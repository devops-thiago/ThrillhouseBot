import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import {
  Git, archiveViolations, archivedVersion, changelogSections, changelogViolations, check,
  releasedVersions, repeatedSections, versionsViolations,
} from './check.mjs';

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
    assert.deepEqual(changelogViolations(CHANGELOG, head, RELEASED), [], text.join('\\n'));
  }
  // A link definition above a rule is no section either, and is refused as a link definition.
  const defined = unreleasedWith('[1.0.0]: https://example.com/1.0.0', '---', '', '- More.');
  assert.deepEqual([...changelogSections(defined).keys()], ['Unreleased', '1.1.0', '1.0.0']);
  assert.deepEqual(changelogViolations(CHANGELOG, defined, RELEASED),
    ['CHANGELOG.md: line 7 has `]:` above the released sections, which can define a link target for the names in brackets there']);
  // A fence ends the paragraph before the dashes, and is refused as a fence.
  const fenced = unreleasedWith('[1.0.0] - 2026-01-01', '```', '---', '```', '', '- More.');
  assert.deepEqual([...changelogSections(fenced).keys()], ['Unreleased', '1.1.0', '1.0.0']);
  assert.deepEqual(changelogViolations(CHANGELOG, fenced, RELEASED).map((violation) => violation.slice(0, 62)),
    ['CHANGELOG.md: line 8 opens or closes a fenced code block above']);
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
  const kept = [];
  for (const example of examples) {
    const head = unreleasedWith(...example, '', '- More.');
    assert.deepEqual([...changelogSections(head).keys()], ['Unreleased', '1.1.0', '1.0.0'], example.join('\\n'));
    // No second section is reported for any of them. Above the released sections, though, a
    // fence line outside a block quote and less than four spaces in is refused whether or not
    // the example closes it: read alone, the line may as well open a fence as close one.
    const violations = changelogViolations(CHANGELOG, head, RELEASED);
    if (violations.length === 0) kept.push(example[0]);
    else {
      assert.equal(violations.length, 1, example.join('\\n'));
      assert.match(violations[0], /^CHANGELOG\.md: line \d+ opens or closes a fenced code block above the released sections/, example.join('\\n'));
    }
  }
  assert.deepEqual(kept, ['> ~~~', '> ~~~', '> > ~~~', '- Example:']);
});

test('a line that only looks like a code fence hides no section', () => {
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  const second = ['## [1.0.0] - 2026-01-01', '', '- Rewritten.', ''];
  // The second section is reported whatever else is: most of these also have a fence line of the
  // kind that is refused above the released sections.
  const sectionsReported = (head) => changelogViolations(CHANGELOG, head, RELEASED).filter((violation) => !violation.includes('fenced code block'));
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
    'a comment left open': [unreleasedWith('<!--'), /line 7 .*HTML block/],
    'a comment left open, indented': [unreleasedWith('   <!-- note'), /line 7 .*HTML block/],
    'a processing instruction left open': [unreleasedWith('<?x'), /line 7 .*HTML block/],
    'a declaration left open': [unreleasedWith('<!DOCTYPE'), /line 7 .*HTML block/],
    'a character data block left open': [unreleasedWith('<![CDATA['), /line 7 .*HTML block/],
    'a pre block left open': [unreleasedWith('<pre>'), /line 7 .*HTML block/],
    'a script block left open': [unreleasedWith('<SCRIPT>'), /line 7 .*HTML block/],
    'a style block left open': [unreleasedWith('<style media="x">'), /line 7 .*HTML block/],
    'a textarea block left open': [unreleasedWith('<textarea>'), /line 7 .*HTML block/],
    // An HTML block of another kind ends at a blank line, so one must be under it.
    'an HTML block with no blank line under it': [swapped('\n## [1.1.0]', '<div>\n## [1.1.0]'), /line 4 can open an HTML block .*\[1\.1\.0\]/],
    'an HTML block of three lines with no blank line under it': [swapped('\n## [1.1.0]', '\n  </p>\ntext\n> more\n## [1.1.0]'), /line 5 can open an HTML block .*\[1\.1\.0\]/],
    // A link definition gives every `[name]` in the released text a target.
    'a link definition for a released heading': [unreleasedWith('[1.0.0]: https://example.com/'), /line 7 .*link/],
    'a link definition in a quote': [unreleasedWith('> [bot]: https://example.com/'), /line 7 .*link/],
    'a link definition over two lines': [unreleasedWith('[1.0.0', ']: https://example.com/'), /line 8 .*link/],
    'a footnote definition': [unreleasedWith('[^1]: note'), /line 7 .*link/],
    // GitHub shows a file that starts with a line of dashes as front matter up to the next one.
    'front matter': [`---\n${CHANGELOG}`, /front matter/],
    // A byte order mark at the start of the file is not part of its first line.
    'a fence left open behind a byte order mark': [`\uFEFF~~~\n${CHANGELOG}`, /line 1 .*fenced code block/],
    'a comment left open behind a byte order mark': [`\uFEFF<!--\n${CHANGELOG}`, /line 1 .*HTML block/],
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
  'inline code with a comment, a bracket and a fence in it': unreleasedWith('- The `<!-- marker -->` line, `[x]` and ` ``` ` are kept, see `a[0]` : and <https://example.com/>.'),
  'a fenced example in a block quote': unreleasedWith('> ```md', '> ## [1.0.0] - 2026-01-01', '> ```'),
  'a fenced example in a list item, four spaces in': unreleasedWith('- Example:', '', '    ```md', '    ## [1.0.0] - 2026-01-01', '    ```'),
  'an indented code block': unreleasedWith('- Example:', '', '      <!-- kept -->', '      ```'),
  'an HTML block that a blank line ends': unreleasedWith('<details>', '<summary>More</summary>', '', '- Fixed d.', '', '</details>'),
  'no blank line above the first released section': swapped('\n## [1.1.0]', '- Fixed c.\n## [1.1.0]'),
  'an HTML block and then text with no blank line above the first released section': swapped('\n## [1.1.0]', '\n<div>\n\n- Fixed c.\n## [1.1.0]'),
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

test('what a pull request leaves in the file is locked for the next one', () => {
  // The next pull request is checked against this one's file, so every accepted file must lock
  // the same text when it is the base: an edit to any part of it is then refused.
  const tail = CHANGELOG.slice(CHANGELOG.indexOf('## [1.1.0]'));
  for (const [name, head] of Object.entries(ALLOWED)) {
    assert.ok(head.endsWith(tail), name);
    const at = head.length - tail.length;
    for (const offset of [3, 4, 20, tail.indexOf('Added b'), tail.indexOf('## [1.0.0]') + 1, tail.length - 2]) {
      const edited = `${head.slice(0, at + offset)}X${head.slice(at + offset + 1)}`;
      assert.notDeepEqual(changelogViolations(head, edited, RELEASED), [], `${name}, offset ${offset}`);
    }
  }
});

test('the first released heading stays a heading where the base file writes it with dashes', () => {
  // Such a heading is text of the paragraph above it when no blank line is between them.
  const base = '# Changelog\n\n## [Unreleased]\n\n[1.0.0] - 2026-01-01\n---\n\n- Added a.\n';
  const locked = base.slice(base.indexOf('[1.0.0]'));
  const one = new Set(['1.0.0']);
  assert.deepEqual(changelogViolations(base, base.replace('## [Unreleased]\n', '## [Unreleased]\n\n- Fixed c.\n'), one), []);
  assert.deepEqual(changelogViolations(base, base.replace(`\n${locked}`, `- Fixed c.\n${locked}`), one),
    ['CHANGELOG.md: the released section [1.0.0] was removed or renamed']);
  // A copy above stands in for it by name and text, and is not where the locked text starts.
  assert.deepEqual(changelogViolations(base, base.replace(locked, `${locked}\n## [0.0.1]\ntext\n${locked}`), one),
    ['CHANGELOG.md: the released section [1.0.0] is not read as a section where it starts']);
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
    assert.deepEqual(changelogViolations(CHANGELOG, head, RELEASED), [], text.join('\\n'));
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
    assert.deepEqual(changelogViolations(CHANGELOG, head, RELEASED), [], example.join('\\n'));
  }
  // Two tabs leave four columns or more: an indented code block, which hides nothing.
  const repeated = ['CHANGELOG.md: the released section [1.0.0] appears more than once'];
  assert.deepEqual(changelogViolations(CHANGELOG, unreleasedWith('>\t\t~~~', '> ## [1.0.0] - 2026-01-01', '', '- Rewritten.', '> ~~~'), RELEASED), repeated);
});

/** The processor time this process has used so far, in milliseconds. */
function processorTime() {
  const { user, system } = process.cpuUsage();
  return (user + system) / 1000;
}

/**
 * The least processor time {@code run} takes in three goes, in milliseconds. Processor time,
 * not the time on the clock: a busy machine makes a reading wait, and waits of any length would
 * make the growth below unreadable. A go that takes seconds is not repeated.
 */
function timed(run) {
  let least = Infinity;
  for (let round = 0; round < 3 && (round === 0 || least < 2000); round += 1) {
    const started = processorTime();
    run();
    least = Math.min(least, processorTime() - started);
  }
  return least;
}

/**
 * A list of one complaint when reading {@code input} grows faster than its length, or throws.
 * The size is doubled until one reading takes long enough to time, and then read at four times
 * that: about four times as long when the time grows with the length, sixteen with its square.
 * A first step that looks too long is followed by a second, to sixteen times the size, which has
 * to look so as well. A million characters read in less than the time it takes to measure is no
 * complaint either.
 */
function slowness(name, input, read) {
  try {
    const time = (size) => {
      const text = input(size);
      return timed(() => read(text));
    };
    let size = 16000;
    let small = time(size);
    while (small < 10 && size < 1_000_000) {
      size *= 2;
      small = time(size);
    }
    if (small < 10) return [];
    const large = time(size * 4);
    if (large / small < 8) return [];
    const larger = time(size * 16);
    if (larger / large < 8) return [];
    return [`${name}: ${size} took ${small.toFixed(1)} ms, ${size * 4} took ${large.toFixed(1)} ms and ${size * 16} took ${larger.toFixed(1)} ms`];
  } catch (error) {
    return [`${name}: ${error}`];
  }
}

/** Crafted changelogs of about {@code n} characters, by what they make the check read again and again. */
const CRAFTED = {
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
};

test('a crafted changelog is read in time that grows with its length, above and inside the released sections', () => {
  const slow = [];
  for (const [name, crafted] of Object.entries(CRAFTED)) {
    // As the text a pull request puts above the released sections, and as the base file's own.
    slow.push(...slowness(`${name}, above`, (n) => unreleasedWith(crafted(n)), (head) => changelogViolations(CHANGELOG, head, RELEASED)));
    slow.push(...slowness(`${name}, base`, (n) => `${crafted(n)}\n${CHANGELOG}`, (base) => changelogViolations(base, base, RELEASED)));
  }
  // An edit of the released sections under a long file, whose place is then looked for.
  for (const name of ['one long line', 'blank lines', 'headings of a released version']) {
    slow.push(...slowness(`${name}, edited`, (n) => `${CRAFTED[name](n)}\n${CHANGELOG}x`, (head) => changelogViolations(CHANGELOG, head, RELEASED)));
    slow.push(...slowness(`${name}, edited base`, (n) => `${CHANGELOG}\n${CRAFTED[name](n)}`, (base) => changelogViolations(base, `x${base.slice(1)}`, RELEASED)));
  }
  assert.deepEqual(slow, []);
});

test('a line of sixteen million characters is read', () => {
  // A pattern that steps back through such a line runs out of stack; the line is read in a loop.
  const lines = {
    'spaced dashes': '- '.repeat(8_000_000),
    'spaced stars after a dash': `- ${'* '.repeat(8_000_000)}x`,
    'dashes and a letter': `${'-'.repeat(16_000_000)}x`,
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

    // Too large to read, as the pull request's file and as the base's.
    r.write('CHANGELOG.md', CHANGELOG.replace('## [Unreleased]\n', `## [Unreleased]\n\n${'x'.repeat(8 * 1024 * 1024)}\n`));
    const large = r.commit('large');
    assert.deepEqual(sized(check(new Git(r.dir), executable, large)), ['CHANGELOG.md: on the pull request it is too large to check (N bytes, the limit is 8388608)']);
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
