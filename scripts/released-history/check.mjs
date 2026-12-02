import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';

// A released version is one with a plain vX.Y.Z tag. Its CHANGELOG section and its archived
// docs are a record of what shipped: a correction goes into a later release (an Errata entry),
// never into the released text.
const RELEASE_TAG = /^v(\d+\.\d+\.\d+)$/;
const ARCHIVE_PATHS = [
  /^website\/src\/content\/docs\/(\d+\.\d+\.\d+)\//,
  /^website\/src\/assets\/(\d+\.\d+\.\d+)\//,
  /^website\/src\/content\/versions\/(\d+\.\d+\.\d+)\.json$/,
];
const CHANGELOG = 'CHANGELOG.md';
const VERSIONS = 'website/versions.json';
const safe = (text) => String(text).replaceAll('%', '%25').replaceAll('\r', '%0D').replaceAll('\n', '%0A');

/** The released versions among {@code tags}, without the leading v. */
export function releasedVersions(tags) {
  return new Set(tags.map((tag) => RELEASE_TAG.exec(tag)?.[1]).filter(Boolean));
}

// The released sections are held by their bytes, not by how the pull request's Markdown reads:
// from the first released heading of the base file to its end, the pull request's file must end
// with the same text. Only the base file is read for headings to find where that text starts.
// That lock is the guarantee, and it is exact: a pull request cannot change, remove, reorder or
// add to the released text.
//
// The rules for the text above it (see aboveViolations) are a best-effort guard against text
// that would change how the released part is shown: HTML, a fence that can be left open, a link
// definition, a heading made to pass for a released one. They read lines, they are no Markdown
// parser and they are not complete; a reviewer still reads the diff of that area. A way around
// them is closed by refusing more lines, never by reading more Markdown: each exemption that
// read inline Markdown was got around by something GitHub reads before it.
//
// The line reader below follows CommonMark's rules for the blocks that matter here. It finds the
// sections of the base file, names the section a difference is in, and reports a second heading
// for a released version above the released text; that last report covers the forms the reader
// knows, lookalike covers the others a reader of the page would take for the heading, and
// neither is part of the lock. The policy test (scripts/workflows/policy.test.mjs) reads the
// unreleased section's `###` headings with the same helpers.

/**
 * How much the checker has read: each time a line is matched against a pattern, walked by a loop
 * or copied, its length is added. The tests hold this to a multiple of the file's length, which
 * tells a reading that goes over the same text again and again from one that does not, whatever
 * the machine is doing. The check prints it as a debug line.
 */
export const work = { read: 0 };

/** The match of {@code pattern} in {@code line}, counted as one reading of the line. */
function on(pattern, line) {
  work.read += line.length + 1;
  return pattern.exec(line);
}

/** Whether {@code pattern} matches {@code line}, counted as one reading of the line. */
function has(pattern, line) {
  return on(pattern, line) !== null;
}

// A line ending is a line feed, a carriage return, or both.
const LINE_END = /\r\n|\n|\r/;
// What opens a block quote or a list item, up to three spaces in: `>`, or a bullet or a number
// with a space, a tab or the end of the line after it.
const MARKER = /(>)|(?:[-*+]|\d{1,9}[.)])(?=[ \t]|$)/y;
const SPACES = /[ \t]*/y;
// A code fence opens up to three spaces in with three or more backticks or tildes. A backtick
// fence has no backtick in the rest of its line; such a line is a paragraph with inline code.
const FENCE_OPEN = /^ {0,3}(?:(`{3,})[^`]*|(~{3,})[^]*)$/;
// A closing fence has nothing after it but spaces and tabs.
const FENCE_CLOSE = /^ {0,3}(`{3,}|~{3,})[ \t]*$/;
// A level-two heading written with hashes: up to three spaces, `##`, spaces or tabs, the name.
// A closing run of hashes comes after the name, so it needs no rule here.
const SECTION = /^ {0,3}##[ \t]+\[([^\]]+)\]/;
// A level-two heading written as a paragraph with a line of dashes under it. A `[name]:` line is
// a link definition, not a paragraph.
const UNDERLINED_SECTION = /^ {0,3}\[([^\]]+)\](?!:)/;
const UNDERLINE = /^ {0,3}-+[ \t]*$/;
// The same with equals signs makes a level-one heading.
const TITLE_UNDERLINE = /^ {0,3}=+[ \t]*$/;
const BLANK = /^[ \t]*$/;
const INDENTED = /^(?: {4}| {0,3}\t)/;
// A heading written with hashes, of any level.
const HEADING = /^ {0,3}#{1,6}(?:[ \t]|$)/;
// What raw HTML starts with, block or inline: a tag, a closing tag, a comment, a declaration, a
// processing instruction. An address in angle brackets counts with them, whatever it starts
// with: like a tag it is read before any code span, and it may hold a backtick. `a < b`, `<3`
// and `<-` are none of these.
const TAG = /<(?:[A-Za-z/!?]|[^\s<>]+>)/g;
// What every link and footnote definition has after its name.
const DEFINITION = /\]:/g;
// A line that starts a block of its own, so no code span opened above it goes on into it: a
// bullet with text, an item numbered from 1 with text, or a heading written with hashes. A thematic
// break ends the paragraph too ({@link isBreak}). A quote line does not count: under another quote
// line it goes on with the same paragraph.
const BLOCK_START = /^ {0,3}(?:[-*+][ \t]+\S|1[.)][ \t]+\S|#{1,6}(?:[ \t]|$))/;
// The line under a table's row of headings: dashes, with colons, pipes and spaces. A line of
// dashes alone reads as one here, which is the safe side.
const TABLE_RULE = /^[ \t>|:]*-[|:\- \t]*$/;
// A released version in brackets at the start of a heading's text, as a reader takes it.
// The brackets may be doubled, as around a link, left open, or missing.
const VERSION_NAME = /^\[{0,2}\s*v?(\d+\.\d+\.\d+)(?![\w.-])/;
// Digits as a version has them, read as written: a cheap first test of a line, before it is read
// as a reader takes it. A version written with character references for its digits is not seen.
const VERSION_DIGITS = /\d\.\d+\.\d/;
// Images at the start of a heading's text, which show nothing when they are empty.
const IMAGES = /^(?:!\[[^\]]*\]\([^)]*\)\s*){1,8}/;
// A character written as a reference: by number, or by one of the names that matter here.
const REFERENCE = /&(?:#(\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|([A-Za-z][A-Za-z0-9]{1,31}));/g;
const NAMED = new Map(Object.entries({
  lbrack: '[', lsqb: '[', rbrack: ']', rsqb: ']', period: '.', num: '#', nbsp: ' ', Tab: ' ', NewLine: ' ',
  ensp: ' ', emsp: ' ', thinsp: ' ',
  // Names of characters that do not show.
  ZeroWidthSpace: '', NegativeVeryThinSpace: '', NegativeThinSpace: '', NegativeMediumSpace: '', NegativeThickSpace: '',
  zwnj: '', zwj: '', shy: '', lrm: '', rlm: '', NoBreak: '', InvisibleTimes: '', it: '', InvisibleComma: '', ic: '', ApplyFunction: '', af: '',
}));
// A file whose first line with text is a line of dashes or of plus signs may be shown as front
// matter up to the next such line.
const FRONT_MATTER = /^ {0,3}(?:-{3,}|\+{3,})[ \t]*$/;
// What a link, an image or a bare URL has. Their addresses and titles are read with the link,
// backticks and all, so a backtick there is no code mark. A URL in angle brackets needs no
// sign here: its `<` outside a code span is refused as it is.
const LINKED = /\]\(|\]\[|:\/\/|www\./gi;
// What ends a paragraph without a blank line, besides a code fence and a thematic break: a
// heading, a block quote, or a list item with text (numbered from 1).
const PARAGRAPH_END = /^ {0,3}(?:#{1,6}(?:[ \t]|$)|>|[-*+][ \t]+\S|1[.)][ \t]+\S)/;

/**
 * {@code line} without the block quote and list markers it starts with, however many are nested.
 * A thematic break is left whole, since the dash or star it starts with is no list marker.
 * A list marker takes the spaces and tabs after it when they are one to four columns wide. With
 * five or more the item's text starts one column after the marker and the rest of the line is an
 * indented code block, so it is returned with that indentation and reads as no heading or fence.
 * A quote marker takes one column after it, and a tab there is as wide as the column it starts in
 * makes it, so the text is returned with the columns left over as spaces.
 */
export function withoutContainers(line) {
  return containers(line).text;
}

/**
 * Whether {@code line} is, from index {@code from}, a thematic break: three or more dashes, stars
 * or underscores, with spaces or tabs anywhere between and after them. Its first dash or star is
 * no bullet, whatever follows it.
 */
function breakAt(line, from) {
  const mark = line[from];
  if (mark !== '-' && mark !== '*' && mark !== '_') return false;
  let marks = 0;
  for (let index = from; index < line.length; index += 1) {
    work.read += 1;
    if (line[index] === mark) marks += 1;
    else if (line[index] !== ' ' && line[index] !== '\t') return false;
  }
  return marks >= 3;
}

/** Whether {@code line} is a thematic break, up to three spaces in. */
function isBreak(line) {
  const from = spacesAt(line, 0);
  return from <= 3 && breakAt(line, from);
}

/** How many spaces {@code line} has from index {@code from}, counting no further than four. */
function spacesAt(line, from) {
  let spaces = 0;
  while (spaces < 4 && line[from + spaces] === ' ') spaces += 1;
  work.read += spaces + 1;
  return spaces;
}

/**
 * {@code line} without its markers, as {@link withoutContainers} gives it, and how many of its
 * characters the markers and the spaces and tabs counted with them take. With {@code quotes}
 * given, only that many block quote markers are taken, and the result is undefined when the line
 * starts with fewer.
 *
 * The line is read in place: {@code at} is where the text still to read starts, {@code pad} how
 * many columns of a tab are left over before it and read as spaces, and {@code column} the column
 * that text starts in. No copy of the line is made per marker, so a long run of markers is read
 * in time that grows with its length.
 */
function containers(line, quotes) {
  let at = 0;
  let pad = 0;
  let column = 0;
  let last = '';
  let depth = 0;
  while (quotes === undefined || depth < quotes) {
    const indent = pad + spacesAt(line, at);
    if (indent > 3) break;
    const start = at + indent - pad;
    MARKER.lastIndex = start;
    const match = MARKER.exec(line);
    work.read += 1 + (match?.[0].length ?? 0);
    if (!match || (quotes !== undefined && !match[1])) break;
    // Text left by a marker is a thematic break of that marker's character only when the text
    // before was one too, so a run of like markers is looked at once.
    if (match[0] !== last && breakAt(line, start)) break;
    last = match[0];
    const end = start + match[0].length;
    const after = column + indent + match[0].length;
    SPACES.lastIndex = end;
    const space = copied(SPACES.exec(line)[0]);
    const gap = indentOf(space, after);
    if (match[1]) {
      depth += 1;
      // Spaces alone: the marker takes the first, and the rest are read with what follows. With
      // a tab, the columns left after the marker's one are read as spaces.
      const tabbed = space.includes('\t');
      const taken = tabbed ? space.length : Math.min(space.length, 1);
      at = end + taken;
      pad = tabbed ? gap - 1 : 0;
      column = after + Math.min(gap, 1);
      continue;
    }
    const rest = end + space.length;
    if (rest < line.length && gap >= 5) return { text: copied(' '.repeat(gap - 1) + line.slice(rest)), taken: end };
    at = rest;
    pad = 0;
    column = after + gap;
  }
  if (quotes !== undefined && depth < quotes) return undefined;
  return { text: copied(' '.repeat(pad) + line.slice(at)), taken: at };
}

/** {@code text}, counted as one reading of it: it was copied to be made. */
function copied(text) {
  work.read += text.length + 1;
  return text;
}

/**
 * {@code line} without the first {@code depth} block quote markers it starts with, or undefined
 * when it starts with fewer.
 */
function withoutQuotes(line, depth) {
  return containers(line, depth)?.text;
}

/**
 * How many columns the spaces and tabs at the start of {@code line} take when the line starts in
 * column {@code from}, a tab reaching the next multiple of four.
 */
function indentOf(line, from = 0) {
  let column = from;
  for (const character of line) {
    work.read += 1;
    if (character === ' ') column += 1;
    else if (character === '\t') column += 4 - (column % 4);
    else break;
  }
  return column - from;
}

/** The run of backticks or tildes {@code line} opens a code fence with, or undefined. */
function fenceOpener(line) {
  const match = on(FENCE_OPEN, line);
  return match ? match[1] ?? match[2] : undefined;
}

/** Whether {@code line} closes the fence {@code opener} opened: the same character, at least as long. */
function closesFence(line, opener) {
  const run = on(FENCE_CLOSE, line)?.[1];
  return run !== undefined && run[0] === opener[0] && run.length >= opener.length;
}

/**
 * The code fence {@code line} opens, or null. A fence that opens a block quote or a list item
 * belongs to it: {@code leftBy} tells whether a later line is outside the quote or the item, which
 * ends the fence with no closing line (a blank line is outside a quote and inside an item), and
 * {@code within} gives a later line as the quote or the item holds it. A fence behind both kinds
 * of marker, or behind a list marker followed by a tab, is not read as a fence, so nothing after
 * it is hidden.
 */
function fenceAt(line) {
  const { text, taken } = containers(line);
  const run = fenceOpener(text);
  if (run === undefined) return null;
  const prefix = copied(line.slice(0, taken));
  if (prefix === '') return { run, leftBy: () => false, within: (next) => next };
  if (has(/^[ \t>]*$/, prefix)) {
    // A line with fewer markers than the fence sits behind is outside the quote that holds it.
    const depth = prefix.split('>').length - 1;
    return {
      run,
      leftBy: (next) => withoutQuotes(next, depth) === undefined,
      within: (next) => withoutQuotes(next, depth),
    };
  }
  if (has(/[>\t]/, prefix)) return null;
  const width = prefix.length;
  return {
    run,
    leftBy: (next) => !has(BLANK, next) && indentOf(next) < width,
    within: (next) => ' '.repeat(Math.max(0, indentOf(next) - width)) + copied(next.replace(/^[ \t]*/, '')),
  };
}

/**
 * Tells, for the lines of a Markdown text given in order, which belong to a fenced code block.
 * A fence opens and closes by the CommonMark rules: up to three spaces in, a backtick fence with
 * no backtick in its info string, a closing run of the same character at least as long with only
 * spaces and tabs after it. A fence opened inside a block quote or a list item also ends where
 * the quote or the item does.
 */
export function fenceReader() {
  let fence = null;
  return {
    /** Whether {@code line} opens, is inside or closes a fenced code block. */
    inFence(line) {
      if (fence?.leftBy(line)) fence = null;
      if (fence === null) {
        fence = fenceAt(line);
        return fence !== null;
      }
      if (closesFence(fence.within(line), fence.run)) fence = null;
      return true;
    },
    /** Whether a fence is open after the last line read. */
    isOpen: () => fence !== null,
  };
}

/**
 * Each level-two `[name]` section of a changelog, keyed by name, with trailing blank lines
 * dropped. The heading may be written any way Markdown reads as one: `## [name]` up to three
 * spaces in, with spaces or tabs after the hashes, at the start of a block quote or a list item,
 * or a paragraph starting `[name]` with a line of dashes under it. A heading inside a fenced code
 * block is text of the section around it, not a heading. A fence that is never closed hides
 * nothing: every heading then counts, so a stray fence cannot take the released sections after it
 * out of the check. A name that heads more than one section keeps the text of all of them, in
 * file order, so no copy stands in for another.
 */
export function changelogSections(text) {
  return parse(text).sections;
}

/** The section names of a changelog that head more than one section. */
export function repeatedSections(text) {
  return parse(text).repeated;
}

function parse(text) {
  const lines = copied(text).split(LINE_END);
  const read = unmarked(lines);
  const kinds = kindsOf(read);
  return { lines, ...(sectionsOf(read, kinds, true) ?? sectionsOf(read, kinds, false)) };
}

/**
 * {@code lines} without the byte order mark a file may start with: Markdown does not read it as
 * part of the first line, so the line it is on is a heading, a fence or a rule all the same.
 */
function unmarked(lines) {
  if (!lines[0].startsWith('\uFEFF')) return lines;
  const read = lines.slice();
  read[0] = read[0].slice(1);
  return read;
}

/** Whether {@code line} starts a block of its own, so it cannot continue a paragraph. */
function endsParagraph(line) {
  return has(PARAGRAPH_END, line) || isBreak(line) || fenceOpener(line) !== undefined;
}

/** Whether {@code line} is the start of the file, blank, a heading written with hashes or a thematic break. */
function leavesNoParagraph(line) {
  return line === undefined || has(BLANK, line) || has(HEADING, line) || isBreak(line);
}

// What a line is to the paragraph above it: text of it, text of it that a line of dashes
// follows before the paragraph ends, or its end.
const TEXT = 1;
const UNDERLINED_TEXT = 2;

/**
 * What each of {@code lines} is to a paragraph above it, read once from the last line up, so
 * asking where a paragraph ends costs the same for every line.
 */
function kindsOf(lines) {
  const kinds = new Uint8Array(lines.length + 1);
  for (let index = lines.length - 1; index >= 0; index -= 1) {
    const line = lines[index];
    if (has(BLANK, line) || has(UNDERLINE, line) || has(TITLE_UNDERLINE, line) || endsParagraph(line)) continue;
    const dashes = has(UNDERLINE, lines[index + 1] ?? '') || kinds[index + 1] === UNDERLINED_TEXT;
    kinds[index] = dashes ? UNDERLINED_TEXT : TEXT;
  }
  return kinds;
}

/**
 * The name of the section a paragraph starting at {@code lines[start]} heads, or undefined. The
 * paragraph is a heading when a line of dashes follows its last line.
 */
function underlinedSection(lines, start, kinds) {
  const name = on(UNDERLINED_SECTION, lines[start])?.[1];
  const dashes = has(UNDERLINE, lines[start + 1] ?? '') || kinds[start + 1] === UNDERLINED_TEXT;
  return dashes ? name : undefined;
}

/**
 * The sections of {@code lines} and, in file order, each heading with the index of its line, or
 * null when fences are honoured and one is left open.
 */
function sectionsOf(lines, kinds, honourFences) {
  const sections = new Map();
  const repeated = new Set();
  const headings = [];
  let name = null;
  let body = [];
  const fences = honourFences ? fenceReader() : null;
  // Whether the line before is paragraph text, which the next line then continues. The text of a
  // list item or a block quote is continued by an unmarked line too.
  let paragraph = false;
  // Whether that paragraph is surely in no block quote or list item: it started on an unmarked
  // line with no indentation, under a line that leaves no paragraph open for it to continue.
  // Such a paragraph goes on with every line that is no block of its own, also one that starts
  // with a marker: a number other than 1 or a bullet with no text opens no list there.
  let top = false;
  const close = () => {
    if (name === null) return;
    const text = copied(body.join('\n').trimEnd());
    if (sections.has(name)) repeated.add(name);
    sections.set(name, sections.has(name) ? `${sections.get(name)}\n\n${text}` : text);
  };
  for (const [index, line] of lines.entries()) {
    if (fences?.inFence(line)) {
      paragraph = false;
      top = false;
    } else if (!top || kinds[index] === 0) {
      const text = withoutContainers(line);
      const starts = !paragraph && !has(INDENTED, line);
      const heading = on(SECTION, text)?.[1] ?? (starts ? underlinedSection(lines, index, kinds) : undefined);
      if (heading !== undefined) { close(); name = heading; body = []; headings.push({ name, line: index }); }
      // A line of dashes or, under paragraph text, of equals signs ends the paragraph it follows.
      const underline = has(UNDERLINE, line) || (paragraph && has(TITLE_UNDERLINE, line));
      // The text after a marker starts a paragraph unless it is an indented code block.
      const begins = text === line ? paragraph || starts : !has(INDENTED, text);
      const went = paragraph;
      paragraph = !has(BLANK, text) && !endsParagraph(text) && !underline && begins;
      top = paragraph && text === line && (went ? top : !has(/^[ \t]/, line) && leavesNoParagraph(lines[index - 1]));
    }
    if (name !== null) body.push(line);
  }
  if (fences?.isOpen()) return null;
  close();
  return { sections, repeated, headings };
}

/**
 * What {@code head} does to the released sections of {@code base}.
 *
 * The text from the first released heading of the base file to its end is locked: the head file
 * must end with it, byte for byte. So a released section cannot be edited, moved or removed, and
 * nothing can be put inside one, between two or after the last, however the added text is
 * written, since the pull request's Markdown is not read to decide it. A section below a released
 * one is locked with it. Everything above stays free: new entries, a new release section, a
 * section whose version has no tag yet.
 *
 * The text above is held to the rules of {@link aboveViolations}. A heading for a locked version
 * there is reported as a second section in the forms this file's reader knows, and by
 * {@link lookalike} in the other forms a reader of the page would take for the real heading.
 *
 * A base file with no heading the lock can start at (see {@link lockStart}) is compared section
 * by section as the reader finds them.
 */
export function changelogViolations(base, head, released) {
  const before = parse(base);
  const after = parse(head);
  const first = lockStart(before, released);
  if (first === undefined) return sectionViolations(before, after, released);
  const starts = startsOf(base, before.lines);
  const locked = copied(base.slice(starts[first.line]));
  if (!head.endsWith(locked)) {
    const violations = sectionViolations(before, after, released);
    return violations.length > 0 ? violations : [difference(base, head, before, starts, first.name)];
  }
  const above = unmarked(copied(head.slice(0, head.length - locked.length)).split(LINE_END));
  const names = new Set(before.headings.filter(({ name, line }) => line >= first.line && released.has(name)).map(({ name }) => name));
  const repeated = new Set(after.headings.filter(({ name, line }) => line < above.length - 1 && names.has(name)).map(({ name }) => name));
  const violations = [...repeated].map((name) => `CHANGELOG.md: the released section [${name}] appears more than once`);
  violations.push(...aboveViolations(above, first.name), ...lookalike(above, released, repeated));
  // The next pull request is checked against this file, so its lock must start at the same
  // heading, or above it at a released section this pull request brings in. A lock that starts
  // at a heading the section reader takes as written must start at one again.
  const next = lockStart(after, released, !plainStart(before, first));
  if (violations.length === 0 && !(next?.line <= above.length - 1)) {
    violations.push(`CHANGELOG.md: the released section [${first.name}] is not read as a section where it starts`);
  }
  return violations;
}

/**
 * The heading of {@code file} the lock starts at, or undefined: the first one for a released
 * version that starts its line with no indentation and no block quote or list marker, and comes
 * after the `[Unreleased]` heading when the file has one written that way. A heading in a quote
 * or a list item, or above `[Unreleased]`, is not the start when its version has such a heading
 * further down: it is a copy, which would lock the unreleased text under it for good once its
 * version is tagged, and it is refused until a pull request takes it out.
 *
 * A released version that has no such heading under `[Unreleased]` starts the lock at its first
 * level-two heading in any form a reader takes for one ({@link levelTwoVersionHeadings}): its
 * section was given in another form before the version had its tag, and its text is as locked as
 * that of any other released version.
 */
function lockStart(file, released, anyForm = true) {
  const read = unmarked(file.lines);
  const plain = ({ line }) => !has(/^[ \t]/, read[line]) && withoutContainers(read[line]) === read[line];
  const unreleased = released.has('Unreleased') ? undefined : file.headings.find((heading) => heading.name === 'Unreleased' && plain(heading));
  const under = (heading) => released.has(heading.name) && heading.line > (unreleased?.line ?? -1);
  const plainHeadings = file.headings.filter((heading) => under(heading) && plain(heading));
  const lockedPlain = new Set(plainHeadings.map(({ name }) => name));
  const otherwise = anyForm
    ? [...file.headings, ...levelTwoVersionHeadings(read)].filter((heading) => under(heading) && !lockedPlain.has(heading.name))
    : [];
  return [...plainHeadings, ...otherwise].sort((one, other) => one.line - other.line)[0];
}

/** Whether {@code heading} of {@code file} is one the section reader takes, written plain. */
function plainStart(file, heading) {
  const read = unmarked(file.lines);
  return file.headings.some(({ name, line }) => line === heading.line && name === heading.name)
    && !has(/^[ \t]/, read[heading.line]) && withoutContainers(read[heading.line]) === read[heading.line];
}

/**
 * Each line of {@code lines} outside a fenced code block that a reader of the page takes for a
 * level-two heading of a version, with the version: written with `##`, or as text with a line of
 * dashes under it, in a block quote or a list item or indented, the version read as {@link
 * lookalike} reads it.
 */
function levelTwoVersionHeadings(lines) {
  const headings = [];
  const fences = fenceReader();
  let underlined = null;
  for (const [index, line] of lines.entries()) {
    if (fences.inFence(line) || has(BLANK, line)) {
      underlined = null;
      continue;
    }
    if (underlined !== null && has(/^[ \t>]*-+[ \t]*$/, line)) {
      headings.push(underlined);
      underlined = null;
      continue;
    }
    // Only a line that holds a version can name one, whatever is written around it.
    if (!VERSION_DIGITS.test(line)) continue;
    const text = withoutContainers(line).trimStart();
    const hashes = on(/^#{1,6}(?:[ \t]+|$)/, text)?.[0] ?? '';
    const name = on(VERSION_NAME, plain(text.slice(hashes.length)))?.[1];
    if (name === undefined) continue;
    if (hashes === '') underlined ??= { name, line: index };
    else if (hashes.trimEnd() === '##') headings.push({ name, line: index });
  }
  return headings;
}

/** The released sections of {@code before} that {@code after} removed, changed or repeated, by name. */
function sectionViolations(before, after, released) {
  const violations = [];
  for (const [name, text] of before.sections) {
    if (!released.has(name)) continue;
    if (!after.sections.has(name)) violations.push(`CHANGELOG.md: the released section [${name}] was removed or renamed`);
    else if (after.sections.get(name) !== text) {
      violations.push(after.repeated.has(name) && !before.repeated.has(name)
        ? `CHANGELOG.md: the released section [${name}] appears more than once`
        : `CHANGELOG.md: the released section [${name}] was changed`);
    }
  }
  return violations;
}

/** The index in {@code text} at which each of its {@code lines} starts. */
function startsOf(text, lines) {
  const starts = [];
  let at = 0;
  work.read += text.length + 1;
  for (const line of lines) {
    starts.push(at);
    at += line.length;
    at += text[at] === '\r' && text[at + 1] === '\n' ? 2 : 1;
  }
  return starts;
}

/**
 * Where the locked text of {@code base} stops being what {@code head} ends with, read from the
 * end of both files: the line of the base file and the section it is in.
 */
function difference(base, head, before, starts, first) {
  let same = 0;
  while (same < head.length && base[base.length - 1 - same] === head[head.length - 1 - same]) same += 1;
  work.read += same + starts.length;
  const at = base.length - 1 - same;
  let line = starts.length - 1;
  while (starts[line] > at) line -= 1;
  const section = before.headings.findLast((heading) => heading.line <= line).name;
  return `CHANGELOG.md: the text from the released section [${first}] to the end of the file is not what the base branch has; read from the end, it first differs on line ${line + 1} of the base branch's file, in the section [${section}]`;
}

/**
 * What the lines {@code above} the locked text do that can change how that text is shown, the
 * last of them being the empty one the locked text starts on. Each rule looks at a line as it is
 * written, without reading the Markdown blocks around it, and refuses what could do harm in
 * some reading of it. They are a best effort, not a proof that the text above is harmless:
 *
 * - The locked text starts on a line of its own. A paragraph or a table ends at its heading, and
 *   so does a block quote or a list item, since the heading is not indented.
 * - No line opens or closes a fenced code block outside a block quote and less than four spaces
 *   in: such a fence, left open, runs to the end of the file, and whether a line opens or closes
 *   one depends on the lines before it.
 * - No `<` followed by a letter, `/`, `!` or `?`, wherever it is on the line, unless it is in a
 *   code span that is sure (see codeSpans): it may be HTML, and an element or a comment left open
 *   takes in what follows, in a block quote or a list item as well; which tags do so is for the
 *   browser to say. An autolink in angle brackets is refused with them.
 * - No `]:`, which every link or footnote definition has, unless it is in such a code span and
 *   no line of its paragraph starts with `[`: a definition gives each `[name]` in the released
 *   text, headings included, a target.
 * - The first line with text is no line of dashes or plus signs, which may open front matter,
 *   and no line is `$$` alone, which may open a block of mathematics. Neither was seen on
 *   GitHub's file view; its Markdown API renders neither.
 */
function aboveViolations(above, first) {
  const violations = [];
  if (above.at(-1) !== '') violations.push(`CHANGELOG.md: the released section [${first}] must start on a line of its own`);
  const fence = above.findIndex((line) => fenceOpener(line) !== undefined);
  if (fence >= 0) {
    violations.push(`CHANGELOG.md: line ${fence + 1} opens or closes a fenced code block above the released sections ${place(above[fence], indentOf(above[fence]))}: a fence left open would take them in. Show code in backticks on one line.`);
  }
  violations.push(...inlineViolations(above));
  const text = above.findIndex((line) => !has(BLANK, line));
  if (text >= 0 && has(FRONT_MATTER, above[text])) {
    violations.push(`CHANGELOG.md: line ${text + 1} is the first line with text and is a line of dashes or plus signs ${place(above[text], 0)}: GitHub may read it as the start of front matter, up to the next such line.`);
  }
  const dollars = above.findIndex((line) => withoutContainers(line).trim() === '$$');
  if (dollars >= 0) {
    violations.push(`CHANGELOG.md: line ${dollars + 1} is \`$$\` alone above the released sections ${place(above[dollars], above[dollars].indexOf('$$'))}: GitHub may read it as the start of a block of mathematics, up to the next such line.`);
  }
  return violations;
}

/**
 * The place of a refusal for its message: the column, counted from one, and up to forty
 * characters of {@code line} around it. The line is the pull request's text, so only what can be
 * printed is: a tab becomes a space, any other character that is not shown or steers a terminal
 * becomes `?`, and a double quote a single one, which keeps the quotes around the excerpt its own.
 */
function place(line, at) {
  const excerpt = copied(line.slice(Math.max(0, at - 20), at + 20)).replaceAll('\t', ' ').replace(/[\p{C}\p{Zl}\p{Zp}]/gu, '?').replaceAll('"', "'");
  return `(column ${at + 1}, "${excerpt}")`;
}

/**
 * The refusals of {@code lines} for a `<` that may be HTML and for a link definition, at most one
 * of each, for the first line that has it. Text in a code span counts for neither, where the
 * span is sure (see {@link codeSpans}) and no line above in the same paragraph left a run of
 * backticks without a match, for that run may be closed on this line and turn its spans inside
 * out. A blank line, a bullet with text, an item numbered from 1 with text, a heading and a
 * thematic break start afresh. A table goes on to the next
 * blank line. A line with a backtick whose pairing is in doubt leaves the paragraph in doubt:
 * one that a link took may have left a span open.
 */
function inlineViolations(lines) {
  const violations = [];
  let html = false;
  let definition = false;
  let open = false;
  let bracket = false;
  let table = false;
  for (const [index, line] of lines.entries()) {
    if (has(BLANK, line)) table = false;
    if (has(BLANK, line) || has(BLOCK_START, line) || isBreak(line)) {
      open = false;
      bracket = false;
    }
    bracket ||= withoutContainers(line).trimStart().startsWith('[');
    // A table row, or the row of headings above the line that makes the table.
    const row = table || has(TABLE_RULE, lines[index + 1] ?? '');
    table ||= has(TABLE_RULE, line);
    const { spans, sure, left, doubt } = codeSpans(line, row);
    const unsure = open ? 'a line above in the same paragraph leaves a run of backticks open' : doubt;
    const counted = open ? [] : sure;
    const tag = html ? -1 : outside(line, TAG, counted);
    if (tag >= 0) {
      html = true;
      const why = outside(line, TAG, spans) === tag ? '' : ` It is in backticks here, but they do not count: ${unsure}.`;
      violations.push(`CHANGELOG.md: line ${index + 1} has \`<\` before a letter, \`/\`, \`!\` or \`?\` above the released sections ${place(line, tag)}: GitHub may read it as HTML, which can hide or restyle them. Put it in backticks on the same line: a generic type, a placeholder, a comparison written without spaces (\`List<String>\`, \`<owner>/<repo>\`, \`x<y\`), a tag you name. Write a link as a bare URL or as [text](URL), not in angle brackets.${why}`);
    }
    const colon = definition ? -1 : outside(line, DEFINITION, bracket ? [] : counted);
    if (colon >= 0) {
      definition = true;
      violations.push(`CHANGELOG.md: line ${index + 1} has \`]:\` above the released sections ${place(line, colon)}: it can define a link target for the names in brackets there. Write a link as [text](URL); \`]:\` in code needs backticks around it on a line with no link or URL and whose paragraph does not start with \`[\`.`);
    }
    open ||= left;
  }
  return violations;
}

const LINKED_DOUBT = 'a link or a URL stands before them on the line (`](`, `][`, `://` or `www.`); put the code before the link, or on another line of the entry';
const ROW_DOUBT = 'in a table row a `|` between backticks ends the cell';

/**
 * The code spans of {@code line} as CommonMark pairs them, each from its opening run of backticks
 * to its closing one, the next run of the same length; which of them are sure; whether a backtick
 * whose pairing is in doubt is left for the lines under it; and the doubt, empty when there is
 * none.
 *
 * No span is sure on a line where a backtick has a backslash before it or a run has no match,
 * nor, where the line is a {@code row} of a table, when a span holds a `|`. A link, an image and
 * a bare URL read their address and title with backticks and all, so from the first sign of one
 * outside a code span (`](`, `][`, `://`, `www.`) no later span is sure: the spans
 * before it were paired with nothing in front of them that could take a backtick, the ones after
 * it were not. Links are not read to see which backticks they take.
 */
function codeSpans(line, row) {
  work.read += line.length + 1;
  const runs = [...line.matchAll(/`+/g)];
  const match = new Array(runs.length);
  const next = new Map();
  for (let index = runs.length - 1; index >= 0; index -= 1) {
    match[index] = next.get(runs[index][0].length);
    next.set(runs[index][0].length, index);
  }
  const spans = [];
  let matched = true;
  for (let index = 0; index < runs.length; index += 1) {
    if (match[index] === undefined) matched = false;
    else {
      spans.push([runs[index].index, runs[match[index]].index]);
      index = match[index];
    }
  }
  if (line.includes('\\`')) return { spans, sure: [], left: true, doubt: 'a backtick on the line has a backslash before it' };
  if (!matched) return { spans, sure: [], left: true, doubt: 'a run of backticks on the line has no match on it' };
  // A table row is cut into cells at each `|` before its code spans are read.
  if (row && spans.some(([from, to]) => line.slice(from, to).includes('|'))) return { spans, sure: [], left: true, doubt: ROW_DOUBT };
  const linked = outside(line, LINKED, spans);
  if (linked < 0) return { spans, sure: spans, left: false, doubt: '' };
  const sure = spans.filter(([from]) => from < linked);
  return { spans, sure, left: sure.length < spans.length, doubt: LINKED_DOUBT };
}

/**
 * Where {@code pattern} first matches {@code line} outside {@code spans}, which are in order, or
 * -1. A match is never at the first or last index of a span, which are backticks, so whether the
 * two comparisons take the index itself makes no difference.
 */
function outside(line, pattern, spans) {
  work.read += line.length + 1;
  let span = 0;
  for (const { index } of line.matchAll(pattern)) {
    while (span < spans.length && spans[span][1] < index) span += 1;
    if (span === spans.length || index < spans[span][0]) return index;
  }
  return -1;
}

/**
 * A line of {@code above} that a reader of the page would take for the heading of a released
 * version, in a form the section reader does not report: a heading of any level, written with
 * hashes or as text with a line of dashes or equals signs under it, in a block quote or a list
 * item or indented, whose text starts with a released version, in brackets (also doubled, as
 * around a link) or bare, once backslashes, character references, emphasis and code marks,
 * characters that do not show, images at the start and the spaces in the brackets are taken away.
 * The plain `## [version]` at the start of a line is left to the section reader, which reports
 * it for a version the locked text has and lets it bring in a version it does not have.
 *
 * This stops the forms that pass for the real heading. Text made to look like one in another
 * way is not caught here, and does not need to be for the record's sake: the locked text is what
 * holds the record, and the pull request's diff shows the rest.
 */
function lookalike(above, released, reported) {
  let underlined = null;
  for (const [index, line] of above.entries()) {
    if (has(BLANK, line)) {
      underlined = null;
      continue;
    }
    const text = withoutContainers(line).trimStart();
    if (underlined !== null && has(/^[ \t>]*(?:=+|-+)[ \t]*$/, line)) return [mistakable(above, underlined)];
    const hashes = on(/^#{1,6}(?:[ \t]+|$)/, text)?.[0] ?? '';
    const name = on(VERSION_NAME, plain(text.slice(hashes.length)))?.[1];
    if (name === undefined || !released.has(name) || reported.has(name)) continue;
    if (hashes === '') underlined ??= { index, name };
    else if (!line.startsWith(`## [${name}]`)) return [mistakable(above, { index, name })];
  }
  return [];
}

const mistakable = (above, { index, name }) => `CHANGELOG.md: line ${index + 1} reads as a heading for the released version [${name}] above the released sections ${place(above[index], 0)}`;

/**
 * {@code text} as a reader sees it: character references and backslash escapes resolved, and
 * emphasis and code marks, characters that do not show and images at its start gone.
 */
function plain(text) {
  work.read += text.length + 1;
  return text
    .replace(REFERENCE, (reference, decimal, hex, name) => {
      if (name !== undefined) return NAMED.get(name) ?? reference;
      const code = decimal === undefined ? Number.parseInt(hex, 16) : Number(decimal);
      return code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : reference;
    })
    .replace(/\\([!-/:-@[-`{-~])/g, '$1')
    .replace(/[*_~`\p{Cf}]/gu, '')
    .replace(IMAGES, '');
}

/** The released version an archive path belongs to, or null. */
export function archivedVersion(path) {
  for (const pattern of ARCHIVE_PATHS) {
    const match = pattern.exec(path);
    if (match) return match[1];
  }
  return null;
}

/**
 * Changes to an archived docs version that existed at the base and is released. A new archive (a
 * version with no files at the base) may be added; once it exists, it is not edited.
 */
export function archiveViolations(changes, released, archivedAtBase) {
  return changes
    .filter(({ path }) => {
      const version = archivedVersion(path);
      return version !== null && released.has(version) && archivedAtBase.has(version);
    })
    .map(({ status, path }) => `${path}: an archived docs file of a released version was ${status}`);
}

/** Entries of the base's versions.json that the head removed or changed. */
export function versionsViolations(base, head) {
  if (base === null) return [];
  const entries = (text) => JSON.parse(text).versions ?? [];
  const after = new Set((head === null ? [] : entries(head)).map((entry) => JSON.stringify(entry)));
  return entries(base)
    .filter((entry) => !after.has(JSON.stringify(entry)))
    .map((entry) => `${VERSIONS}: the archived version entry ${JSON.stringify(entry)} was removed or changed`);
}

const STATUS = { M: 'modified', D: 'deleted', A: 'added', T: 'retyped' };

export class Git {
  constructor(cwd = process.cwd()) { this.cwd = cwd; }
  run(...args) {
    return execFileSync('git', args, { cwd: this.cwd, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, timeout: 60000, stdio: ['ignore', 'pipe', 'pipe'] });
  }
  tags() { return this.run('tag', '--list', 'v*').split('\n').filter(Boolean); }
  mergeBase(base, head) { return this.run('merge-base', base, head).trim(); }
  changes(base, head) {
    const fields = this.run('diff', '--name-status', '--no-renames', '-z', base, head).split('\0').filter(Boolean);
    const out = [];
    for (let index = 0; index + 1 < fields.length; index += 2) {
      out.push({ status: STATUS[fields[index][0]] ?? fields[index], path: fields[index + 1] });
    }
    return out;
  }
  show(commit, path) {
    try { return this.run('show', `${commit}:${path}`); } catch { return null; }
  }
  /** The mode and size of the file at {@code path} in {@code commit}, or null when it has none. */
  entry(commit, path) {
    const listed = this.run('ls-tree', '-l', '-z', commit, '--', path).split('\0').find((line) => line.endsWith(`\t${path}`));
    if (listed === undefined) return null;
    const [mode, , , size] = listed.split('\t')[0].split(/ +/);
    return { mode, size: Number(size) };
  }
  /** The text of the file at {@code path} in {@code commit}. Throws when it cannot be read. */
  read(commit, path) { return this.run('show', `${commit}:${path}`); }
  archivedVersions(commit) {
    const listed = this.run('ls-tree', '-r', '--name-only', commit, '--', 'website/src/content/docs', 'website/src/assets', 'website/src/content/versions');
    return new Set(listed.split('\n').map(archivedVersion).filter(Boolean));
  }
}

// A changelog larger than this is not read. The file is a few hundred kilobytes.
const CHANGELOG_LIMIT = 8 * 1024 * 1024;

/**
 * The text of CHANGELOG.md in {@code commit}, empty when the commit has none, or the violation
 * that it cannot be checked: it is no regular file (a symbolic link's text is a path, and GitHub
 * shows the file it points to), it is too large, or reading it failed. A file that cannot be read
 * is never taken for an empty one, which would lock nothing.
 */
function changelogAt(git, commit, where) {
  try {
    const entry = git.entry(commit, CHANGELOG);
    if (entry === null) return { text: '' };
    if (!/^100(?:644|755)$/.test(entry.mode)) return { violation: `CHANGELOG.md: on ${where} it is not a regular file (mode ${entry.mode})` };
    if (entry.size > CHANGELOG_LIMIT) return { violation: `CHANGELOG.md: on ${where} it is too large to check (${entry.size} bytes, the limit is ${CHANGELOG_LIMIT})` };
    return { text: git.read(commit, CHANGELOG) };
  } catch (error) {
    return { violation: `CHANGELOG.md: on ${where} it could not be read (${String(error.message ?? error).split('\n')[0]})` };
  }
}

export function check(git, baseSha, headSha) {
  const base = git.mergeBase(baseSha, headSha);
  const released = releasedVersions(git.tags());
  // No release tag at all means the tags were not fetched, not that nothing was released: every
  // rule but the versions.json one would then pass whatever the pull request changed.
  if (released.size === 0) return ['No vX.Y.Z release tag was found, so nothing can be checked; fetch the tags first'];
  const changes = git.changes(base, headSha);
  // Whether an archive already exists is judged at the base branch's tip, not the merge base:
  // a branch cut before the archive landed would otherwise add to it as if it were new.
  const violations = archiveViolations(changes, released, git.archivedVersions(baseSha));
  if (changes.some(({ path }) => path === CHANGELOG)) {
    const before = changelogAt(git, base, 'the base branch');
    const after = changelogAt(git, headSha, 'the pull request');
    const unread = [before.violation, after.violation].filter(Boolean);
    violations.push(...(unread.length > 0 ? unread : changelogViolations(before.text, after.text, released)));
  }
  if (changes.some(({ path }) => path === VERSIONS)) {
    violations.push(...versionsViolations(git.show(base, VERSIONS), git.show(headSha, VERSIONS)));
  }
  return violations;
}

if (process.argv[1] !== undefined && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { BASE_SHA, HEAD_SHA } = process.env;
  if (!BASE_SHA || !HEAD_SHA) {
    console.error('BASE_SHA and HEAD_SHA are required');
    process.exit(2);
  }
  const violations = check(new Git(), BASE_SHA, HEAD_SHA);
  for (const violation of violations) console.log(`::error::${safe(violation)}`);
  if (violations.length > 0) {
    console.log(`::error::${safe(`${violations.length} change(s) to released history. A released CHANGELOG section and an archived docs version are a record of what shipped; put a correction in the next release instead (an Errata entry; see CONTRIBUTING.md).`)}`);
    process.exit(1);
  }
  console.log(`::debug::${work.read} characters read`);
  console.log('No released CHANGELOG section or archived docs version was changed.');
}
