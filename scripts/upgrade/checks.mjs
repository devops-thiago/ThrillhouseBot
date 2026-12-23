// What the upgrade test judges, apart from Docker: a function named `...Problems` returns what it found.

import { GENERATED_KEY } from './baselines.mjs';

/** The version of the newest migration among the file names of the migration directory. */
export function newestMigration(names) {
  const versions = names.map((name) => /^V(\d+)__.+\.sql$/.exec(name)?.[1]).filter(Boolean).map(Number);
  if (versions.length === 0) throw new Error('no migration found');
  return String(Math.max(...versions));
}

/**
 * What no seeded row shows: the tables of `rowsByTable` with no row, as `table`, and the columns
 * that are null in every row, as `table.column`.
 */
export function unseeded(rowsByTable) {
  return Object.entries(rowsByTable).flatMap(([table, rows]) => {
    if (rows.length === 0) return [table];
    return Object.keys(rows[0]).filter((column) => rows.every((row) => row[column] === null)).map((column) => `${table}.${column}`);
  });
}

const shown = (value) => (value === undefined ? 'missing' : JSON.stringify(value));
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);

/**
 * Checks that every row of `before` is in `after` with every value it had. Added columns and
 * added rows are fine. `changes` lists the values a new release is documented to change on a row.
 */
export function rowProblems(table, keyColumns, before, after, changes = []) {
  if (keyColumns.length === 0) throw new Error(`${table} has no primary key to match its rows by`);
  if (after === undefined) return [`${table}: the table is gone`];
  const keyOf = (row) => keyColumns.map((column) => `${column}=${row[column]}`).join(' ');
  const kept = new Map(after.map((row) => [keyOf(row), row]));
  const problems = [];
  for (const row of before) {
    const key = keyOf(row);
    const now = kept.get(key);
    if (!now) {
      problems.push(`${table} ${key}: the row is gone`);
      continue;
    }
    const expected = changes.find((change) => change.table === table && keyOf(change.key) === key)?.values ?? {};
    for (const [column, value] of Object.entries(row)) {
      if (!(column in now)) problems.push(`${table} ${key}: column ${column} is gone`);
      else if (column in expected) {
        if (!same(expected[column], now[column])) problems.push(`${table} ${key}: column ${column} should be ${shown(expected[column])}, is ${shown(now[column])}`);
      } else if (!same(value, now[column])) problems.push(`${table} ${key}: column ${column} was ${shown(value)}, is ${shown(now[column])}`);
    }
  }
  return problems;
}

/** Checks the Flyway history: what was applied is still there unchanged, and it ends at `newest`. */
export function historyProblems(before, after, newest) {
  const problems = [];
  const now = new Map(after.map((entry) => [entry.version, entry]));
  for (const { version, checksum } of before) {
    if (!now.has(version)) problems.push(`migration ${version} is missing from the history`);
    else if (now.get(version).checksum !== checksum) problems.push(`migration ${version} changed its checksum from ${checksum} to ${now.get(version).checksum}`);
  }
  for (const { version, success } of after) if (!success) problems.push(`migration ${version} is recorded as failed`);
  const current = after.at(-1)?.version ?? 'none';
  if (current !== newest) problems.push(`Flyway is at version ${current}, the newest migration is ${newest}`);
  return problems;
}

/**
 * Checks a start that has to be refused for `names`. `exitCode` is null when it kept running. A
 * start that stopped over something else, such as a migration, is reported with that cause.
 */
export function refusalProblems(exitCode, log, names) {
  if (exitCode === null) return ['it kept running'];
  if (exitCode === 0) return ['it exited with 0, not with an error'];
  const missing = names.filter((name) => !log.includes(name)).map((name) => `the log does not name ${name}`);
  const cause = [...log.matchAll(/^Caused by: (.+)$/gm)].at(-1)?.[1];
  return missing.length > 0 && cause ? [...missing, `it stopped over ${cause}`] : missing;
}

/**
 * Tries the candidate with the old release's settings and checks that it refuses to start over each
 * setting in `adds`. `start` starts it and answers `{ exitCode, log }`. With nothing in `adds` the
 * old settings are enough, so there is no refusal to look for and nothing is started.
 */
export async function oldSettingsProblems(adds, start) {
  if (Object.keys(adds).length === 0) return [];
  const { exitCode, log } = await start();
  return refusalProblems(exitCode, log, Object.keys(adds));
}

/** `settings` with a key from `makeKey` in place of each GENERATED_KEY. */
export const withGeneratedKeys = (settings, makeKey) =>
  Object.fromEntries(Object.entries(settings).map(([name, value]) => [name, value === GENERATED_KEY ? makeKey() : value]));

/** Checks that `after` says everything `before` said: added fields are fine, lost ones are not. */
export function keptProblems(before, after, path = '') {
  if (Array.isArray(before) && Array.isArray(after)) {
    if (before.length !== after.length) return [`${path || 'answer'}: had ${before.length} entries, has ${after.length}`];
    return before.flatMap((entry, index) => keptProblems(entry, after[index], `${path}[${index}]`));
  }
  if (before !== null && after && typeof before === 'object' && typeof after === 'object') {
    return Object.keys(before).flatMap((name) => keptProblems(before[name], after[name], path ? `${path}.${name}` : name));
  }
  return same(before, after) ? [] : [`${path || 'answer'}: was ${shown(before)}, is ${shown(after)}`];
}
