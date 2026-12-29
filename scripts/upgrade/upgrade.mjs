// Upgrades a database that a released version created and used to the candidate image, and checks
// that nothing is lost (#1376). For each release in baselines.mjs, on PostgreSQL 16:
//
//   1. start the released image on an empty database, so it creates its own schema;
//   2. seed rows in every table, and read them through that release's dashboard;
//   3. stop it and, when docs/UPGRADING.md says to add settings, start the candidate without them:
//      it has to refuse and name each one;
//   4. start the candidate with every setting it needs: it has to become ready, with Flyway at the newest
//      migration of this checkout;
//   5. compare every seeded row, then read the rows back through the candidate: the dashboard has
//      to answer what the old release answered, and signed webhooks have to meet the stored pause,
//      delivery id and finding rows.
//
// usage: node scripts/upgrade/upgrade.mjs --candidate <image> [--from <version>]...
//
// The candidate is an image built from this checkout, for example the one CI publishes for a
// commit on main (ghcr.io/devops-thiago/thrillhousebot:<sha>), or a local one:
//
//   ./mvnw package -DskipTests -Dquarkus.package.jar.type=mutable-jar
//   docker build -f src/main/docker/Dockerfile.jvm -t thrillhousebot:candidate .
//
// It needs Docker and a JDK (for keytool). Every key, password and certificate is made for the run
// and deleted with it. The containers sit on a network of their own where github.com is
// fake-github.mjs, and only the bot's port is published, on 127.0.0.1.

import { spawnSync } from 'node:child_process';
import { createHmac, generateKeyPairSync, randomBytes, randomUUID } from 'node:crypto';
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { BASELINES, NODE_IMAGE, POSTGRES_IMAGE } from './baselines.mjs';
import { historyProblems, keptProblems, newestMigration, oldSettingsProblems, rowProblems, unseeded, withGeneratedKeys } from './checks.mjs';
import { request } from './request.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const migrations = join(here, '..', '..', 'src/main/resources/db/migration');

const START_TIMEOUT_MS = 120_000;
const DATABASE = 'thrillhouse';
const REPOSITORY = { id: 737373, name: 'app', full_name: 'upgrade-user/app', default_branch: 'main', owner: { login: 'upgrade-user', id: 1 } };
const INSTALLATION = { id: 424242 };

/** The delivery id seeded in webhook_delivery. */
const SEEN_DELIVERY = '0d6c5e00-0000-11f0-8000-000000000001';

/** What the candidate changes on a seeded row when it starts (docs/OPERATIONS.md, "Restarts and shutdown"). */
const INTERRUPTED = 'Review interrupted before it finished (bot restart or crash)';
const INTERRUPTED_CATEGORY = 'interrupted_shutdown';
const CHANGES = [{ table: 'reviewsession', key: { id: 3 }, values: { status: 'failed', errormessage: INTERRUPTED, failurecategory: INTERRUPTED_CATEGORY } }];

/** A step of the test that did not hold. Its message is all the report needs, without a stack. */
class UpgradeError extends Error {}

/** Reports `what` as held, or fails the upgrade with the problems found. */
function expectNone(problems, what) {
  if (problems.length > 0) throw new UpgradeError(`${what}:\n  - ${problems.join('\n  - ')}`);
  console.log(`  ok: ${what}`);
}

/** Runs a command and returns its standard output; a failure carries what it printed. */
function run(command, args, { env = {}, input, allowFailure = false } = {}) {
  const result = spawnSync(command, args, { encoding: 'utf8', input, env: { ...process.env, ...env }, maxBuffer: 64 * 1024 * 1024 });
  if (result.error) throw new UpgradeError(`${command} could not be run: ${result.error.message}`);
  if (result.status !== 0 && !allowFailure) throw new UpgradeError(`${command} ${args[0]} failed (${result.status}): ${result.stderr.trim()}`);
  return result.stdout;
}

const docker = (args, options) => run('docker', args, options);

/** One upgrade: a network, a database, the stand-in for GitHub and the bots started on them. */
class Installation {
  constructor() {
    this.id = `tb-upgrade-${randomBytes(4).toString('hex')}`;
    this.containers = [];
    this.directory = mkdtempSync(join(tmpdir(), `${this.id}-`));
    this.password = randomBytes(24).toString('hex');
    this.keystorePassword = randomBytes(24).toString('hex');
    this.webhookSecret = randomBytes(32).toString('hex');
    this.settings = {
      GITHUB_APP_ID: '1',
      GITHUB_PRIVATE_KEY: privateKey(),
      GITHUB_WEBHOOK_SECRET: this.webhookSecret,
      GITHUB_CLIENT_ID: `client-${randomBytes(8).toString('hex')}`,
      GITHUB_CLIENT_SECRET: randomBytes(32).toString('hex'),
      AI_API_KEY: randomBytes(16).toString('hex'),
      OTEL_SDK_DISABLED: 'true',
      DATABASE_URL: `jdbc:postgresql://db:5432/${DATABASE}`,
      QUARKUS_DATASOURCE_USERNAME: DATABASE,
      QUARKUS_DATASOURCE_PASSWORD: this.password,
    };
  }

  /** Starts a container under `name`, with `env` passed by name so no value is on a command line. */
  start(name, { env = {}, options = [], image, command = [] }) {
    const container = `${this.id}-${name}`;
    this.containers.push(container);
    const variables = Object.keys(env).flatMap((variable) => ['-e', variable]);
    docker(['run', '-d', '--name', container, '--network', this.id, ...variables, ...options, image, ...command], { env });
    return container;
  }

  async open() {
    docker(['network', 'create', this.id]);
    this.makeCertificate();
    this.database = this.start('db', {
      image: POSTGRES_IMAGE,
      env: { POSTGRES_DB: DATABASE, POSTGRES_USER: DATABASE, POSTGRES_PASSWORD: this.password },
      options: ['--network-alias', 'db'],
    });
    this.github = this.start('github', {
      image: NODE_IMAGE,
      env: { KEYSTORE_PASSWORD: this.keystorePassword },
      options: ['--network-alias', 'github.com', '--network-alias', 'api.github.com', '-v', `${join(this.directory, 'github')}:/work:ro`],
      command: ['node', '/work/fake-github.mjs', '/work/server.p12'],
    });
    // Over TCP: while the image sets the database up, the server listens on its socket only.
    await this.until('PostgreSQL to accept connections', this.database, () =>
      docker(['exec', this.database, 'pg_isready', '-h', '127.0.0.1', '-U', DATABASE, '-d', DATABASE], { allowFailure: true }).includes('accepting'));
    await this.until('the stand-in for GitHub to listen', this.github, () => this.logs(this.github).includes('ready'));
  }

  /** The certificate of github.com on the test's network, and a trust store that holds only it. */
  makeCertificate() {
    const [github, trust] = ['github', 'trust'].map((name) => join(this.directory, name));
    for (const directory of [github, trust]) mkdirSync(directory);
    const keytool = (args) => run(process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'keytool') : 'keytool',
      [...args, '-storetype', 'PKCS12', '-storepass:env', 'KEYSTORE_PASSWORD'], { env: { KEYSTORE_PASSWORD: this.keystorePassword } });
    const [server, certificate] = [join(github, 'server.p12'), join(this.directory, 'github.pem')];
    keytool(['-genkeypair', '-alias', 'github', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '2', '-dname', 'CN=github.com',
      '-ext', 'SAN=dns:github.com,dns:api.github.com', '-keystore', server]);
    keytool(['-exportcert', '-rfc', '-alias', 'github', '-keystore', server, '-file', certificate]);
    keytool(['-importcert', '-noprompt', '-alias', 'github', '-keystore', join(trust, 'trust.p12'), '-file', certificate]);
    copyFileSync(join(here, 'fake-github.mjs'), join(github, 'fake-github.mjs'));
    // The bot runs as user 1001, which is not the user that made these.
    chmodSync(trust, 0o755);
    chmodSync(join(trust, 'trust.p12'), 0o644);
  }

  /** Starts a bot. Its command gets the test's trust store right after the program's name. */
  startBot(name, image, settings) {
    const command = JSON.parse(docker(['image', 'inspect', '--format', '{{json .Config.Cmd}}', image]));
    const trust = ['-Djavax.net.ssl.trustStore=/trust/trust.p12', `-Djavax.net.ssl.trustStorePassword=${this.keystorePassword}`];
    return this.start(name, {
      image,
      env: { ...this.settings, ...settings },
      options: ['-p', '127.0.0.1::8080', '-v', `${join(this.directory, 'trust')}:/trust:ro`],
      command: [command[0], ...trust, ...command.slice(1)],
    });
  }

  /** Starts a bot that is expected to stop by itself: its exit code, null if it did not, and its log. */
  async attempt(name, image, settings) {
    const container = this.startBot(name, image, settings);
    const deadline = Date.now() + START_TIMEOUT_MS;
    while (this.exitCode(container) === null && Date.now() < deadline) await sleep(500);
    return { exitCode: this.exitCode(container), log: this.logs(container) };
  }

  /** Waits for a bot's readiness and returns its address. */
  async ready(container) {
    const address = `http://${docker(['port', container, '8080/tcp']).split('\n')[0].trim()}`;
    await this.until(`${container} to become ready`, container, async () => {
      const answer = await request(`${address}/q/health/ready`).catch(() => null);
      return answer?.status === 200 && JSON.parse(answer.body).status === 'UP';
    });
    return address;
  }

  /** Stops a bot the way an upgrade does: SIGTERM, then the grace period docker-compose.yml sets. */
  stop(container) {
    docker(['stop', '-t', '45', container]);
  }

  /** The exit code of a container, or null while it runs. */
  exitCode(container) {
    const [running, code] = docker(['inspect', '--format', '{{.State.Running}} {{.State.ExitCode}}', container]).trim().split(' ');
    return running === 'true' ? null : Number(code);
  }

  logs(container) {
    const result = spawnSync('docker', ['logs', '--tail', '400', container], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
    return `${result.stdout}${result.stderr}`;
  }

  /** Polls `condition` until it holds; a container that stops meanwhile ends the wait. */
  async until(what, container, condition) {
    const deadline = Date.now() + START_TIMEOUT_MS;
    while (Date.now() < deadline) {
      if (await condition()) return;
      const code = this.exitCode(container);
      if (code !== null) throw new UpgradeError(`waiting for ${what}: ${container} exited with ${code}`);
      await sleep(500);
    }
    throw new UpgradeError(`waited ${START_TIMEOUT_MS / 1000} s for ${what}`);
  }

  /** Runs SQL and returns what it prints, unaligned and without headers. Times are read in UTC. */
  sql(text) {
    return docker(['exec', '-i', '-e', 'PGTZ=UTC', this.database, 'psql', '-X', '-q', '-t', '-A', '-v', 'ON_ERROR_STOP=1', '-U', DATABASE, '-d', DATABASE], { input: text });
  }

  json(query) {
    return JSON.parse(this.sql(`SELECT coalesce(json_agg(r), '[]') FROM (${query}) r;`));
  }

  /** Every table the bot created: its primary key and its rows. */
  tables() {
    const found = this.json(`SELECT c.relname AS name, coalesce((SELECT json_agg(a.attname ORDER BY a.attnum) FROM pg_index i
        JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY (i.indkey) WHERE i.indrelid = c.oid AND i.indisprimary), '[]') AS key
      FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relname <> 'flyway_schema_history' ORDER BY 1`);
    return new Map(found.map(({ name, key }) => [name, { key, rows: this.json(`SELECT * FROM "${name}"`) }]));
  }

  history() {
    return this.json('SELECT version, checksum, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank');
  }

  close(failed) {
    for (const container of [...this.containers].reverse()) {
      if (failed) console.log(`\n--- log of ${container} (last 400 lines)\n${this.logs(container)}`);
      docker(['rm', '-f', '-v', container], { allowFailure: true });
    }
    docker(['network', 'rm', this.id], { allowFailure: true });
    rmSync(this.directory, { recursive: true, force: true });
  }
}

/** A throwaway App key, as the PKCS#1 PEM GitHub gives out. v0.9.3 does not start with it on one line (#1314). */
function privateKey() {
  const { privateKey: pem } = generateKeyPairSync('rsa', {
    modulusLength: 2048,
    publicKeyEncoding: { type: 'spki', format: 'pem' },
    privateKeyEncoding: { type: 'pkcs1', format: 'pem' },
  });
  return pem;
}

// A cookie set with Max-Age=0 is one the browser drops: a login also clears the session cookie an
// earlier version left at another path, under the same name.
const cookieOf = (response, name) => response.headers.getSetCookie()
  .filter((cookie) => !/;\s*max-age=0\s*(?:;|$)/i.test(cookie))
  .map((cookie) => cookie.split(';')[0]).find((cookie) => cookie.startsWith(`${name}=`));

/** Signs in to the dashboard and returns a reader of its API. */
async function signIn(address) {
  const login = await request(`${address}/api/auth/login`, { redirect: 'manual' });
  const state = new URL(login.headers.get('location')).searchParams.get('state');
  const callback = await request(`${address}/api/auth/callback?code=upgrade&state=${encodeURIComponent(state)}`,
    { redirect: 'manual', headers: { cookie: cookieOf(login, 'thrillhouse_oauth_state') } });
  const cookie = cookieOf(callback, 'thrillhouse_session');
  if (!cookie) throw new UpgradeError(`the dashboard sign-in answered ${callback.status}: ${callback.body}`);
  return async (path) => {
    const response = await request(`${address}/api/dashboard/${path}`, { headers: { cookie } });
    if (response.status !== 200) throw new UpgradeError(`GET /api/dashboard/${path} answered ${response.status}: ${response.body}`);
    return JSON.parse(response.body);
  };
}

/** What the dashboard says about the seeded rows. The period starts move with the clock and are left out. */
async function dashboard(read) {
  const { sessions, total } = await read('sessions');
  const details = [];
  for (const { id } of sessions) details.push(await read(`sessions/${id}`));
  const { totalReviews, completedReviews, totalCost, topModel } = await read('summary');
  const { totalCost: monthCost, byModel: costs } = await read('costs');
  const { totalTokens, byModel: tokens } = await read('tokens');
  return {
    sessions, total, details,
    summary: { totalReviews, completedReviews, totalCost, topModel },
    costs: { monthCost, costs },
    tokens: { totalTokens, tokens },
    // The totals only: v0.9.3 and v0.10.0 answer 500 to `?repository=` (#1881). See feedbackRows().
    feedback: await read('feedback'),
    learnings: await read(`learnings?repository=${encodeURIComponent(REPOSITORY.full_name)}`),
  };
}

/** Reads the repository's feedback rows from the candidate, and checks them against the seeded ones. */
async function feedbackRows(read, seeded) {
  const { recent } = await read(`feedback?repository=${encodeURIComponent(REPOSITORY.full_name)}`);
  // PostgreSQL and the bot write the same instant differently.
  const at = (time) => new Date(time).toISOString();
  const stored = seeded.map((row) => ({
    id: row.id, repository: row.repository, prNumber: row.prnumber, githubCommentId: row.githubcommentid,
    findingIndex: row.findingindex, signal: row.signal, source: row.source, reactorLogin: row.reactorlogin,
    githubReactionId: row.githubreactionid, createdAt: at(row.createdat),
  }));
  // The endpoint lists the newest first.
  stored.sort((a, b) => b.createdAt.localeCompare(a.createdAt));
  expectNone(keptProblems(stored, recent.map((event) => ({ ...event, createdAt: at(event.createdAt) }))), 'the dashboard lists the seeded feedback rows');
}

/** The old release's answer with the documented change of the interrupted review applied. */
function withInterruptedClosed(answer) {
  const close = (session) => (session.status === 'in_progress' ? { ...session, status: 'failed', errorMessage: INTERRUPTED, failureCategory: INTERRUPTED_CATEGORY } : session);
  return { ...answer, sessions: answer.sessions.map(close), details: answer.details.map(close) };
}

/** Sends a signed pull_request event, as GitHub does. */
async function deliver(address, secret, action, number, delivery = randomUUID()) {
  const commit = (letter) => ({ sha: letter.repeat(40), ref: 'main' });
  const body = JSON.stringify({
    action, number, repository: REPOSITORY, installation: INSTALLATION, sender: REPOSITORY.owner,
    pull_request: { number, title: 'Upgrade test', body: '', draft: false, labels: [], state: action === 'closed' ? 'closed' : 'open', user: REPOSITORY.owner, head: commit('c'), base: commit('d') },
  });
  const response = await request(`${address}/api/webhook`, {
    method: 'POST',
    body,
    headers: {
      'content-type': 'application/json',
      'x-github-event': 'pull_request',
      'x-github-delivery': delivery,
      'x-hub-signature-256': `sha256=${createHmac('sha256', secret).update(body).digest('hex')}`,
    },
  });
  if (response.status !== 200) throw new UpgradeError(`the webhook answered ${response.status} to ${action} #${number}`);
}

/**
 * Reads back, through webhooks, the stored rows no page shows: a pause, a pause from before v0.9.0,
 * a delivery id and the findings of a pull request.
 */
async function webhooks(installation, candidate, address, read) {
  await deliver(address, installation.webhookSecret, 'synchronize', 102);
  await deliver(address, installation.webhookSecret, 'synchronize', 104);
  await deliver(address, installation.webhookSecret, 'synchronize', 105, SEEN_DELIVERY);
  await deliver(address, installation.webhookSecret, 'closed', 101);
  const skips = { PAUSED: 2, DUPLICATE_DELIVERY: 1 };
  let counted = {};
  await installation.until('the webhooks to be handled', candidate, async () => {
    counted = (await read('summary')).skippedReviewsByReason;
    return Object.values(counted).reduce((sum, count) => sum + count, 0) >= 3
      && installation.json('SELECT 1 FROM finding_state WHERE id = 1 AND prclosedat IS NOT NULL').length === 1;
  });
  expectNone(keptProblems(skips, counted), 'webhooks meet the stored pauses, delivery id and findings');
}

async function upgrade({ version, image, seeds, adds, ...baseline }, candidateImage) {
  console.log(`\nUpgrade from ${version} to ${candidateImage}`);
  const newest = newestMigration(readdirSync(migrations));
  const makeKey = () => randomBytes(32).toString('base64');
  const settings = withGeneratedKeys(baseline.settings, makeKey);
  const installation = new Installation();
  const interrupted = () => {
    installation.close(false);
    process.exit(130);
  };
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, interrupted);
  let failed = true;
  try {
    await installation.open();
    const old = installation.startBot('old', image, settings);
    const oldAddress = await installation.ready(old);
    console.log(`  ok: ${version} created its schema, at version ${installation.history().at(-1).version}`);

    for (const seed of seeds) installation.sql(readFileSync(join(here, seed), 'utf8'));
    const seeded = installation.tables();
    const history = installation.history();
    expectNone(unseeded(Object.fromEntries([...seeded].map(([table, { rows }]) => [table, rows]))), `every table and column of ${version} has a seeded value`);
    const oldAnswer = await dashboard(await signIn(oldAddress));
    expectNone(oldAnswer.total === 3 ? [] : [`it lists ${oldAnswer.total} reviews, not 3`], `the dashboard of ${version} serves the seeded rows`);
    installation.stop(old);

    const needed = Object.keys(adds).join(' and ');
    expectNone(await oldSettingsProblems(adds, () => installation.attempt('refused', candidateImage, settings)),
      needed ? `with the settings of ${version} the candidate refuses to start and names ${needed}` : 'no setting to add, so no start to refuse');

    const candidate = installation.startBot('candidate', candidateImage, { ...settings, ...withGeneratedKeys(adds, makeKey) });
    const address = await installation.ready(candidate);
    console.log('  ok: the candidate is ready');
    expectNone(historyProblems(history, installation.history(), newest), `Flyway is at version ${newest}, the newest migration`);
    const now = installation.tables();
    const problems = [...seeded].flatMap(([table, { key, rows }]) => rowProblems(table, key, rows, now.get(table)?.rows, CHANGES));
    const count = [...seeded.values()].reduce((sum, { rows }) => sum + rows.length, 0);
    expectNone(problems, `all ${count} seeded rows in ${seeded.size} tables kept their values`);

    const read = await signIn(address);
    expectNone(keptProblems(withInterruptedClosed(oldAnswer), await dashboard(read)), `the dashboard answers from the old rows what ${version} answered`);
    await feedbackRows(read, seeded.get('finding_feedback').rows);
    await webhooks(installation, candidate, address, read);
    installation.stop(candidate);
    failed = false;
  } catch (error) {
    if (!(error instanceof UpgradeError)) throw error;
    console.log(`  FAILED: ${error.message}`);
  } finally {
    for (const signal of ['SIGINT', 'SIGTERM']) process.off(signal, interrupted);
    installation.close(failed);
  }
  return !failed;
}

const { values } = parseArgs({ options: { candidate: { type: 'string' }, from: { type: 'string', multiple: true } } });
const wanted = values.from ?? BASELINES.map(({ version }) => version);
const unknown = wanted.filter((version) => !BASELINES.some((baseline) => baseline.version === version));
if (!values.candidate || unknown.length > 0) {
  console.error(unknown.length > 0 ? `No baseline ${unknown.join(', ')} in baselines.mjs` : 'usage: node scripts/upgrade/upgrade.mjs --candidate <image> [--from <version>]...');
  process.exit(2);
}

const inspected = spawnSync('docker', ['image', 'inspect', values.candidate], { stdio: 'ignore' });
if (inspected.status !== 0) docker(['pull', values.candidate]);
const failures = [];
for (const baseline of BASELINES.filter(({ version }) => wanted.includes(version))) {
  docker(['pull', '-q', baseline.image]);
  if (!(await upgrade(baseline, values.candidate))) failures.push(baseline.version);
}
console.log(failures.length > 0 ? `\nThe upgrade failed from ${failures.join(' and ')}` : `\nThe upgrade works from ${wanted.join(' and ')}`);
process.exit(failures.length > 0 ? 1 : 0);
