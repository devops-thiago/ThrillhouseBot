// The releases an upgrade is tested from, oldest first, and the settings each step needs.
//
// After a release, add it here (docs/RELEASING.md, "Adding the release to the upgrade test"): its version, the digest
// `docker buildx imagetools inspect` prints for its tag, and a seed file for the tables and
// columns it added. The test fails while a table of the release has no seeded row.

const IMAGE = 'ghcr.io/devops-thiago/thrillhousebot';

/** PostgreSQL 16, the version docker-compose.yml runs: the same pin as the native tests in ci.yml. */
export const POSTGRES_IMAGE = 'postgres@sha256:721873c34ceb9f8d8fc265984940dc982404c105f19ad51be9fdc5970a6080ea';

/** node:22-alpine, for the stand-in for github.com. */
export const NODE_IMAGE = 'node@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400';

/** A value made at run time: 32 random bytes in Base64, as `openssl rand -base64 32` prints. */
export const GENERATED_KEY = Symbol('generated key');

/**
 * `settings` is what an installation of that release needs beyond the common ones; `adds` is what
 * docs/UPGRADING.md tells it to add before the upgrade. The candidate has to refuse to start
 * without `adds` and name each of them, and has to start with them. `adds: {}` is right when the
 * next release needs no new setting: the candidate then has to start on `settings` alone.
 */
export const BASELINES = [
  {
    version: 'v0.9.3',
    image: `${IMAGE}@sha256:872f3407a6eb69b9da376bbd6bede6c66e9142be193700fc17197b5d407e20b6`,
    seeds: ['seed-v0.9.3.sql'],
    settings: {},
    adds: { ALLOW_PLAIN_HTTP: 'true', DASHBOARD_SESSION_KEY: GENERATED_KEY },
  },
  {
    version: 'v0.11.0',
    image: `${IMAGE}@sha256:6517528cabfe7f214626dd65606c530046825385ac3e6d5067bf3019e837c0eb`,
    seeds: ['seed-v0.9.3.sql', 'seed-v0.11.0.sql'],
    settings: { ALLOW_PLAIN_HTTP: 'true', DASHBOARD_SESSION_KEY: GENERATED_KEY },
    adds: {},
  },
];
