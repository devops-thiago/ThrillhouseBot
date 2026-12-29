import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { BASELINES, GENERATED_KEY, POSTGRES_IMAGE } from './baselines.mjs';
import { historyProblems, keptProblems, newestMigration, oldSettingsProblems, refusalProblems, rowProblems, unseeded, withGeneratedKeys } from './checks.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, '..', '..');

test('the newest migration is the highest version, not the last name', () => {
  assert.equal(newestMigration(['V1__baseline.sql', 'V10__ten.sql', 'V9__nine.sql', 'README.md']), '10');
  assert.throws(() => newestMigration(['README.md']), /no migration/);
});

test('a table without a seeded row and a column without a seeded value are named', () => {
  assert.deepEqual(unseeded({ pausedpr: [{ id: 1 }], webhook_delivery: [] }), ['webhook_delivery']);
  assert.deepEqual(unseeded({ pausedpr: [{ id: 1, a: null, b: null }, { id: 2, a: 0, b: null }] }), ['pausedpr.b']);
  assert.deepEqual(unseeded({ pausedpr: [{ id: 1, a: false }] }), []);
});

test('rows that kept every old value pass, whatever was added', () => {
  const before = [{ id: 1, title: 'a', closed: null }];
  const after = [{ id: 1, title: 'a', closed: null, added: 0 }, { id: 2, title: 'new', closed: null, added: 0 }];
  assert.deepEqual(rowProblems('t', ['id'], before, after), []);
});

test('a lost row, a dropped column and a changed value are each reported', () => {
  const before = [{ id: 1, title: 'a', n: 1 }, { id: 2, title: 'b', n: 2 }, { id: 3, title: 'c', n: 3 }];
  const after = [{ id: 1, n: 1 }, { id: 3, title: null, n: 3 }];
  assert.deepEqual(rowProblems('t', ['id'], before, after), [
    't id=1: column title is gone',
    't id=2: the row is gone',
    't id=3: column title was "c", is null',
  ]);
});

test('a row the new release is meant to change is held to the documented change', () => {
  const before = [{ id: 3, status: 'in_progress', n: 1 }];
  const changes = [{ table: 't', key: { id: 3 }, values: { status: 'failed' } }];
  assert.deepEqual(rowProblems('t', ['id'], before, [{ id: 3, status: 'failed', n: 1 }], changes), []);
  assert.deepEqual(rowProblems('t', ['id'], before, [{ id: 3, status: 'in_progress', n: 1 }], changes),
    ['t id=3: column status should be "failed", is "in_progress"']);
  // The change belongs to one row of one table.
  assert.equal(rowProblems('other', ['id'], before, [{ id: 3, status: 'failed', n: 1 }], changes).length, 1);
});

test('a table without a primary key or without rows afterwards is reported', () => {
  assert.throws(() => rowProblems('t', [], [{ a: 1 }], [{ a: 1 }]), /no primary key/);
  assert.deepEqual(rowProblems('t', ['id'], [{ id: 1 }], undefined), ['t: the table is gone']);
});

test('the history must end at the newest migration, all of it applied', () => {
  const before = [{ version: '1', checksum: 11, success: true }];
  const two = { version: '2', checksum: 22, success: true };
  assert.deepEqual(historyProblems(before, [...before, two], '2'), []);
  assert.deepEqual(historyProblems(before, before, '2'), ['Flyway is at version 1, the newest migration is 2']);
  assert.deepEqual(historyProblems(before, [...before, { ...two, success: false }], '2'), ['migration 2 is recorded as failed']);
  assert.deepEqual(historyProblems(before, [{ ...before[0], checksum: 12 }, two], '2'), ['migration 1 changed its checksum from 11 to 12']);
  assert.deepEqual(historyProblems(before, [], '2'), ['migration 1 is missing from the history', 'Flyway is at version none, the newest migration is 2']);
});

test('a refused start must name every setting it is missing', () => {
  assert.deepEqual(refusalProblems(1, 'set A_KEY and B_KEY', ['A_KEY', 'B_KEY']), []);
  assert.deepEqual(refusalProblems(1, 'set A_KEY', ['A_KEY', 'B_KEY']), ['the log does not name B_KEY']);
  const migration = 'ERROR Failed to start\nCaused by: x.Outer: no factory\n\tat x.Y\nCaused by: x.Inner: missing column [a]\n\tat x.Z\n';
  assert.deepEqual(refusalProblems(1, migration, ['A_KEY']), ['the log does not name A_KEY', 'it stopped over x.Inner: missing column [a]']);
  assert.deepEqual(refusalProblems(0, 'A_KEY', ['A_KEY']), ['it exited with 0, not with an error']);
  assert.deepEqual(refusalProblems(null, '', ['A_KEY']), ['it kept running']);
});

test('the old settings are tried only when the upgrade needs new ones', async () => {
  // A candidate that needs nothing new starts on the old settings, so there is no refusal to see.
  let starts = 0;
  const start = (result) => async () => {
    starts += 1;
    return result;
  };
  assert.deepEqual(await oldSettingsProblems({}, start({ exitCode: null, log: '' })), []);
  assert.equal(starts, 0);
  assert.deepEqual(await oldSettingsProblems({ A_KEY: 'x' }, start({ exitCode: 1, log: 'set A_KEY' })), []);
  assert.deepEqual(await oldSettingsProblems({ A_KEY: 'x' }, start({ exitCode: null, log: '' })), ['it kept running']);
  assert.equal(starts, 2);
});

test('a generated key is made once, for a baseline that already needs it and for one that adds it', () => {
  let made = 0;
  const settings = withGeneratedKeys({ A: 'true', B_KEY: GENERATED_KEY }, () => `key ${(made += 1)}`);
  assert.deepEqual(settings, { A: 'true', B_KEY: 'key 1' });
  assert.deepEqual(withGeneratedKeys({}, () => assert.fail('no key was asked for')), {});
});

test('an answer keeps what the old release answered, and may add to it', () => {
  const before = { total: 2, sessions: [{ id: 1, model: 'm' }] };
  assert.deepEqual(keptProblems(before, { total: 2, sessions: [{ id: 1, model: 'm', added: true }], extra: 1 }), []);
  assert.deepEqual(keptProblems(before, { total: 1, sessions: [{ id: 1 }] }), ['total: was 2, is 1', 'sessions[0].model: was "m", is missing']);
  assert.deepEqual(keptProblems([1, 2], [1]), ['answer: had 2 entries, has 1']);
  assert.deepEqual(keptProblems({ a: { b: 1 } }, { a: null }), ['a: was {"b":1}, is null']);
});

test('every baseline is a released image pinned by digest, oldest first', () => {
  const versions = BASELINES.map(({ version }) => version);
  assert.ok(versions.includes('v0.9.3'), 'the last 0.9.x release is a starting point the upgrade guide supports');
  for (const { version, image, seeds, settings, adds } of BASELINES) {
    assert.match(version, /^v\d+\.\d+\.\d+$/);
    assert.match(image, /^ghcr\.io\/devops-thiago\/thrillhousebot@sha256:[0-9a-f]{64}$/);
    for (const seed of seeds) assert.ok(readdirSync(here).includes(seed), `${version} names the missing ${seed}`);
    for (const name of Object.keys(adds)) assert.ok(!(name in settings), `${version} sets ${name} before and after`);
  }
  assert.equal(new Set(BASELINES.map(({ image }) => image)).size, BASELINES.length);
  assert.deepEqual([...versions].sort((a, b) => a.localeCompare(b, 'en', { numeric: true })), versions);
});

test('the upgrade test runs on the PostgreSQL image CI uses', () => {
  const pinned = [...readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8').matchAll(/image: (postgres@\S+)/g)].map((match) => match[1]);
  assert.deepEqual([...new Set(pinned)], [POSTGRES_IMAGE]);
});

test('baselines.mjs points at a heading docs/RELEASING.md has', () => {
  const named = /docs\/RELEASING\.md, "([^"]+)"/.exec(readFileSync(join(here, 'baselines.mjs'), 'utf8'))?.[1];
  assert.ok(readFileSync(join(root, 'docs/RELEASING.md'), 'utf8').includes(`\n## ${named}\n`), `docs/RELEASING.md has no heading "${named}"`);
});

test('the upgrade guide lists every setting the test has to add', () => {
  const guide = readFileSync(join(root, 'docs/UPGRADING.md'), 'utf8');
  for (const { version, adds } of BASELINES) {
    for (const name of Object.keys(adds)) assert.match(guide, new RegExp(`\`${name}(=[^\`]*)?\``), `docs/UPGRADING.md does not name ${name}, needed from ${version}`);
  }
});
