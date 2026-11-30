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
// with the same text. Only the base file is read for headings to find where that text starts. A
// few plain rules then keep the text above it from changing how the released text is read as
// Markdown and where its links point (see aboveViolations). They do not reach raw HTML: an
// element left open above the released text, such as `<details>`, still takes in what follows
// when GitHub shows the file.
//
// The line reader below follows CommonMark's rules for the blocks that matter here. It finds the
// sections of the base file, names the section a difference is in, and reports a second heading
// for a released version above the released text; that last report covers the forms the reader
// knows and is no part of the lock. The policy test (scripts/workflows/policy.test.mjs) reads the
// unreleased section's `###` headings with the same helpers.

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
// What can open an HTML block that a blank line does not end: a comment, a declaration, a
// processing instruction, character data, or a script, pre, style or textarea element.
const LASTING_HTML = /^ {0,3}<(?:[!?]|(?:script|pre|style|textarea)(?![a-z0-9-]))/i;
// What can open an HTML block of any kind.
const HTML = /^ {0,3}</;
// A file that starts with a line of dashes is shown by GitHub as front matter up to the next one.
const FRONT_MATTER = /^-{3,}[ \t]*$/;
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
    if (!match || (quotes !== undefined && !match[1])) break;
    // Text left by a marker is a thematic break of that marker's character only when the text
    // before was one too, so a run of like markers is looked at once.
    if (match[0] !== last && breakAt(line, start)) break;
    last = match[0];
    const end = start + match[0].length;
    const after = column + indent + match[0].length;
    SPACES.lastIndex = end;
    const space = SPACES.exec(line)[0];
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
    if (rest < line.length && gap >= 5) return { text: ' '.repeat(gap - 1) + line.slice(rest), taken: end };
    at = rest;
    pad = 0;
    column = after + gap;
  }
  if (quotes !== undefined && depth < quotes) return undefined;
  return { text: ' '.repeat(pad) + line.slice(at), taken: at };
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
    if (character === ' ') column += 1;
    else if (character === '\t') column += 4 - (column % 4);
    else break;
  }
  return column - from;
}

/** The run of backticks or tildes {@code line} opens a code fence with, or undefined. */
function fenceOpener(line) {
  const match = FENCE_OPEN.exec(line);
  return match ? match[1] ?? match[2] : undefined;
}

/** Whether {@code line} closes the fence {@code opener} opened: the same character, at least as long. */
function closesFence(line, opener) {
  const run = FENCE_CLOSE.exec(line)?.[1];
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
  const prefix = line.slice(0, taken);
  if (prefix === '') return { run, leftBy: () => false, within: (next) => next };
  if (/^[ \t>]*$/.test(prefix)) {
    // A line with fewer markers than the fence sits behind is outside the quote that holds it.
    const depth = prefix.split('>').length - 1;
    return {
      run,
      leftBy: (next) => withoutQuotes(next, depth) === undefined,
      within: (next) => withoutQuotes(next, depth),
    };
  }
  if (/[>\t]/.test(prefix)) return null;
  const width = prefix.length;
  return {
    run,
    leftBy: (next) => !BLANK.test(next) && indentOf(next) < width,
    within: (next) => ' '.repeat(Math.max(0, indentOf(next) - width)) + next.replace(/^[ \t]*/, ''),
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
  const lines = text.split(LINE_END);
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
  return PARAGRAPH_END.test(line) || isBreak(line) || fenceOpener(line) !== undefined;
}

/** Whether {@code line} is the start of the file, blank, a heading written with hashes or a thematic break. */
function leavesNoParagraph(line) {
  return line === undefined || BLANK.test(line) || /^ {0,3}#{1,6}(?:[ \t]|$)/.test(line) || isBreak(line);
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
    if (BLANK.test(line) || UNDERLINE.test(line) || TITLE_UNDERLINE.test(line) || endsParagraph(line)) continue;
    const dashes = UNDERLINE.test(lines[index + 1] ?? '') || kinds[index + 1] === UNDERLINED_TEXT;
    kinds[index] = dashes ? UNDERLINED_TEXT : TEXT;
  }
  return kinds;
}

/**
 * The name of the section a paragraph starting at {@code lines[start]} heads, or undefined. The
 * paragraph is a heading when a line of dashes follows its last line.
 */
function underlinedSection(lines, start, kinds) {
  const name = UNDERLINED_SECTION.exec(lines[start])?.[1];
  const dashes = UNDERLINE.test(lines[start + 1] ?? '') || kinds[start + 1] === UNDERLINED_TEXT;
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
    const text = body.join('\n').trimEnd();
    if (sections.has(name)) repeated.add(name);
    sections.set(name, sections.has(name) ? `${sections.get(name)}\n\n${text}` : text);
  };
  for (const [index, line] of lines.entries()) {
    if (fences?.inFence(line)) {
      paragraph = false;
      top = false;
    } else if (!top || kinds[index] === 0) {
      const text = withoutContainers(line);
      const starts = !paragraph && !INDENTED.test(line);
      const heading = SECTION.exec(text)?.[1] ?? (starts ? underlinedSection(lines, index, kinds) : undefined);
      if (heading !== undefined) { close(); name = heading; body = []; headings.push({ name, line: index }); }
      // A line of dashes or, under paragraph text, of equals signs ends the paragraph it follows.
      const underline = UNDERLINE.test(line) || (paragraph && TITLE_UNDERLINE.test(line));
      // The text after a marker starts a paragraph unless it is an indented code block.
      const begins = text === line ? paragraph || starts : !INDENTED.test(text);
      const went = paragraph;
      paragraph = !BLANK.test(text) && !endsParagraph(text) && !underline && begins;
      top = paragraph && text === line && (went ? top : !/^[ \t]/.test(line) && leavesNoParagraph(lines[index - 1]));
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
 * The text above is held to the rules of {@link aboveViolations}, and a heading for a released
 * version there is reported as a second section, in the forms this file's reader knows.
 */
export function changelogViolations(base, head, released) {
  const before = parse(base);
  const after = parse(head);
  const violations = sectionViolations(before, after, released);
  const first = before.headings.find(({ name }) => released.has(name));
  if (first === undefined) return violations;
  const starts = startsOf(base, before.lines);
  const locked = base.slice(starts[first.line]);
  if (!head.endsWith(locked)) {
    if (violations.length === 0) violations.push(difference(base, head, before, starts, first.name));
    return violations;
  }
  const above = unmarked(head.slice(0, head.length - locked.length).split(LINE_END));
  violations.push(...aboveViolations(above, first.name));
  // The next pull request is checked against this file, so the reader must find the locked text
  // where it starts: no released heading above it, and the first one on its first line.
  const names = new Set(before.headings.map(({ name }) => name).filter((name) => released.has(name)));
  const found = after.headings.find(({ name }) => names.has(name));
  if (violations.length === 0 && found?.line !== above.length - 1) {
    violations.push(`CHANGELOG.md: the released section [${first.name}] is not read as a section where it starts`);
  }
  return violations;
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
  const at = base.length - 1 - same;
  let line = starts.length - 1;
  while (starts[line] > at) line -= 1;
  const section = before.headings.findLast((heading) => heading.line <= line).name;
  return `CHANGELOG.md: the text from the released section [${first}] to the end of the file is not what the base branch has; read from the end, it first differs on line ${line + 1} of the base branch's file, in the section [${section}]`;
}

/**
 * What the lines {@code above} the locked text do that can change how that text is read as
 * Markdown (which of its lines are headings, text or code) or where its links point, the last of
 * them being the empty one the locked text starts on. Each rule looks at a line as it is written,
 * without reading the Markdown around it, and refuses whatever could do harm in some reading of
 * it:
 *
 * - The locked text starts on a line of its own, and no line that can open an HTML block is in
 *   the lines right above it, up to the first blank one: an HTML block goes on to a blank line.
 *   A paragraph or a table ends at the heading, and so does a block quote or a list item, since
 *   the heading is not indented.
 * - No line opens or closes a fenced code block outside a block quote and less than four spaces
 *   in: such a fence, left open, runs to the end of the file, and whether a line opens or closes
 *   one depends on the lines before it. An example can go in a block quote or, four or more
 *   spaces in, in a list item.
 * - No line starts an HTML block that a blank line does not end.
 * - No line has `]:`, which every link or footnote definition has: a definition gives each
 *   `[name]` in the released text, headings included, a target.
 * - The file does not start with a line of dashes.
 *
 * Raw HTML is outside these rules: the HTML block of an element such as `<details>` ends at a
 * blank line for Markdown, while the element itself stays open in the page until it is closed.
 */
function aboveViolations(above, first) {
  const violations = [];
  if (above.at(-1) !== '') violations.push(`CHANGELOG.md: the released section [${first}] must start on a line of its own`);
  for (let index = above.length - 2; index >= 0 && !BLANK.test(above[index]); index -= 1) {
    if (!HTML.test(above[index])) continue;
    violations.push(`CHANGELOG.md: line ${index + 1} can open an HTML block that takes in the released section [${first}]; put a blank line under it`);
    break;
  }
  const rules = [
    [(line) => fenceOpener(line) !== undefined, 'opens or closes a fenced code block above the released sections, which a fence left open would take in; put the example in a block quote, or four or more spaces in under a list item'],
    [(line) => LASTING_HTML.test(line), 'starts an HTML block above the released sections that a blank line does not end, which would take them in when left open'],
    [(line) => line.includes(']:'), 'has `]:` above the released sections, which can define a link target for the names in brackets there'],
  ];
  for (const [refused, why] of rules) {
    const index = above.findIndex(refused);
    if (index >= 0) violations.push(`CHANGELOG.md: line ${index + 1} ${why}`);
  }
  if (above.length > 1 && FRONT_MATTER.test(above[0])) {
    violations.push('CHANGELOG.md: the file starts with a line of dashes, which GitHub reads as the start of front matter');
  }
  return violations;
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

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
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
  console.log('No released CHANGELOG section or archived docs version was changed.');
}
