# Upgrading
<!-- docs:upgrading:start -->

This guide takes an existing 0.x installation to a newer release: which versions
it can start from, what to set and grant first, what happens to the database,
and how to go back. It covers every release so far, and each new release up to
1.0.0 adds its part.

[CHANGELOG.md](https://github.com/devops-thiago/ThrillhouseBot/blob/main/CHANGELOG.md)
has the full notes of each release. Each release's notes start with what changes
for an existing installation: new or renamed settings, changed defaults and
database changes. New settings default to the previous behaviour unless the
notes say otherwise. What a release may change is in
[Versioning and support](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/VERSIONING.md).

## Supported starting versions

| You run | How to upgrade |
|---|---|
| v0.8.0 or later | Straight to the newest release. The releases in between can be skipped, but not their settings and permissions below |
| Older than v0.8.0 | Start v0.8.0 once on the database, wait for `started in` in the log, then go on from there |

Every migration your database does not have yet runs in order on the first
start. A database from before v0.9.0 has no migration history, so the bot
records it as the v0.8.0 schema, which is why an older one has to be started on
v0.8.0 first.

CI upgrades databases created by the published v0.9.3 and v0.11.0 images on every
pull request, on every code change to `main`, and before a release is published.

## Before you upgrade

1. Find your current version below. Every newer version's settings and
   permissions apply to you.
2. Check that the database is PostgreSQL 16 or later. On an older one the bot
   runs the migrations and then stops, so going back would need the backup.
3. Back up the database and your `.env`
   ([Backups](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/OPERATIONS.md#backups)).
4. Add the settings while the old version still runs. It ignores the ones it
   does not know.
5. Grant new App permissions and events under **Settings → Developer settings →
   GitHub Apps → your app → Permissions & events**, then accept the change on
   each installation.

### Permissions and events by version

An App created from a release's own manifest already has everything up to that
release. An older one keeps what it was registered with.

| Added in | Permission or event | Without it |
|---|---|---|
| v0.1.1 | **Actions: Read** | CI-aware approval cannot read workflow runs |
| v0.2.0 | **Pull request review comment** event | The bot does not see replies on its review threads |
| v0.2.1 | **Commit statuses: Read** | Approval waits on every check, not only the required ones |
| v0.6.8 | **Check suite** and **Status** events | A verdict held on pending CI stays held until the next `/review` |
| v0.9.0 | **Repository** event | A renamed or transferred repository keeps its old name in stored rows |
| v0.9.0 | **Organization → Members: Read** | Organization members do not see the installation-wide skip counters |
| v0.10.0 | **Contents: Read & write** (it was read) | The bot reviews but cannot resolve its review threads |

## Changes by version

Newest first. A version not listed needs no new setting or migration step; its
notes in the changelog say what else changed. An item in bold stops the bot from
starting if you skip it.

### v0.11.0

- **Set `DASHBOARD_SESSION_KEY`** if `GITHUB_CLIENT_ID` and
  `GITHUB_CLIENT_SECRET` are both set. The bot does not start without it. Make
  one with `openssl rand -base64 32` and keep it: a new key signs every user out.
- **PostgreSQL 16 or later is required.** Upgrade an older server before the
  bot. The bundled `docker-compose.yml` already runs `postgres:16`.
- Give the container 45 seconds to stop. The bundled `docker-compose.yml` now
  sets `stop_grace_period: 45s`, enough for the default
  `REVIEW_SHUTDOWN_DRAIN_TIMEOUT` of 30 seconds.
- The bot stops waiting for PostgreSQL after 300 seconds without an answer, during
  the migrations too. A migration that waits for a lock, held by a running
  `pg_dump` or a long transaction, can reach that limit: let those finish before
  you upgrade, or set `DATABASE_SOCKET_TIMEOUT` (a whole number of seconds) higher
  first, as you may want to for a very large database.
- Requests that reach the bot over HTTP/2 are missing from the traces and from
  `http.server.request.duration`. If the bot serves HTTPS itself, or your proxy
  speaks HTTP/2 to it, set `QUARKUS_HTTP_HTTP2=false` to have them recorded.
- `thrillhouse.reviews.total` has more outcomes. A review posted with a disclosed
  gap counts as `completed_degraded`, no longer as `completed`, and the counter
  now counts `superseded` and `skipped` runs too. Update an alert or chart that
  filters on `completed` or adds up every outcome. In the outgoing webhook,
  `failure.category` can now be `provider_key_rejected`, `provider_unavailable`
  or `interrupted_shutdown`.
- `GITHUB_WRITE_RETRY_BUDGET` (`5m`) now also covers a review's GitHub reads and
  the repeats after a GitHub server error. Raise it if you had set it low.
- With your own `GITHUB_BOT_LOGINS`, the bot's texts use that name. Update a chat
  filter or a label search that matches `ThrillhouseBot review of` or
  `Added by ThrillhouseBot`.
- Dashboard users are signed out once and sign in again.
- Reviews a restart interrupts are run again, once each: the 20 newest of the
  last 24 hours, and no older ones. Set `REVIEW_RERUN_INTERRUPTED_ENABLED=false`
  before you upgrade if you do not want that. Of the reviews this upgrade itself
  interrupts, only those the old version left in progress, because it was killed
  or crashed, are run again. v0.10.0 stored no reason for a failed review, so
  one its own shutdown interrupted looks like any other failure and is not run
  again: comment `/review` on it. v0.10.0 did not store what started a review
  either, so a `/review` it left in progress is run again as an automatic
  review, which the trigger filters can stop. It also stored no result before
  posting: inline comments it had posted without a verdict are not recognised,
  and neither is a verdict it had posted as a plain comment, so the re-run can
  post them again.
- Migrations: V6 adds the `dashboard_session` and `dashboard_socket_ticket`
  tables, V7 adds the `failurecategory` and `degradedreasons` columns to
  `reviewsession`, V8 adds its `startedby` column, and V9 adds the `statusround`
  column to `finding_state`. The new columns are empty on older rows. A finding an
  earlier version closed and left open in `finding_state` is counted again on its
  open pull request until a review closes it.

### v0.10.0

- **Choose how the bot listens.** It does not start until you set
  `ALLOW_PLAIN_HTTP=true`, for a proxy that terminates TLS in front of it, or
  `TLS_CERT_FILE` and `TLS_KEY_FILE`, which serve HTTPS on port 8443. The
  bundled `docker-compose.yml` sets `ALLOW_PLAIN_HTTP=true`, so take the new
  file too if you use it.
- **`GITHUB_OAUTH_URL` must be `https`** and carry no user name or password, if
  you set it. The bot does not start otherwise.
- **Each login in `GITHUB_BOT_LOGINS` must be a GitHub login**: ASCII letters,
  digits, hyphens and underscores, optionally followed by `[bot]`, with no `@`.
  The bot does not start otherwise.
- Grant **Contents: Read & write**.
- Automatic reviews are limited by default. Set `AUTO_REVIEW_MIN_INTERVAL`
  (`1m`), `REVIEW_MAX_TOKENS_PER_REVIEW` (`1000000`), `AI_MAX_CONCURRENT_CALLS`
  (`16`), `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO` (`4`) or
  `AUTO_REVIEW_MAX_QUEUED_PER_REPO` (`50`) to `0` for no limit.
- Four features are now on. Set `REVIEW_FOLLOW_UP_SUMMARY_ENABLED`,
  `REVIEW_LARGE_PR_NUDGE_ENABLED`, `REVIEW_AGENT_PROMPT_ENABLED` or
  `REVIEW_BATCHED_INLINE_REVIEW_ENABLED` to `false` for the earlier output.
- Only people with write access can close or decline a finding.
- No migration.

### v0.9.3

- Migrations: V4 adds the `webhook_delivery` table, and V5 adds the
  `failedmodelcalls` column to `reviewsession`, 0 on older rows.

### v0.9.2

- `THRILLHOUSEBOT_REVIEW_MAX_AI_RETRIES` now defaults to `3`.
- Migration: V3 adds the `finding_state` table. It fills as open pull requests
  are reviewed again, and `FINDINGS_RETENTION` (`30d`) says how long its rows
  stay after a pull request closes.

### v0.9.1

- The webhook answers `400` instead of `401` to a missing or wrong signature.
  Adjust a monitor or proxy that checks the code.

### v0.9.0

- Subscribe to the **Repository** event and grant **Organization → Members:
  Read**.
- `thrillhousebot.dashboard.github.account-owner`, when set, only limits the
  dashboard to that account's installations. It no longer shows the owner every
  installed repository.
- Metrics now go to `OTEL_EXPORTER_ENDPOINT`, as traces do. Set it if you only
  configured a traces endpoint.
- Migrations: Flyway takes over the schema, and V2 adds the installation and
  repository ids. The bot then matches the older rows to the App's
  repositories. Rows it cannot match stay hidden, except a pause, which is still
  honored
  ([Upgrades and database changes](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/OPERATIONS.md#upgrades-and-database-changes)).

### v0.7.1

- `pom.xml` is reviewed by default: it left the default
  `THRILLHOUSEBOT_REVIEW_IGNORED_FILES`.
- With `REVIEW_CI_CONTEXT_ENABLED=true`, the logs of failing GitHub Actions jobs
  are read even when `REVIEW_CI_CONTEXT_INCLUDE_LOGS` is off.

### v0.7.0

- `REVIEW_MAX_AI_CALLS` now counts the summary call that every review makes. At
  `1`, a review gets a summary with counts only.

### v0.6.8

- Subscribe to the **Check suite** and **Status** events.
- `GITHUB_WRITE_MAX_WAIT` now defaults to `90s`, and the new
  `GITHUB_WRITE_RETRY_BUDGET` to `5m`.

## Upgrade the bot

With the bundled Compose file:

1. Set `IMAGE_TAG` in `.env` to the new release, if you pin one.
2. Run `docker compose pull && docker compose up -d`.
3. Look for `started in` in `docker compose logs thrillhousebot`, and for `UP`
   at `/q/health/ready`.

Elsewhere, stop the old process before you start the new one: the bot runs as
[one replica](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/OPERATIONS.md#scaling).

If the bot does not start, the log lists every missing or invalid setting in one
message. The migrations run before that check, so **a start refused over a
setting may already have migrated the database**. Correct the settings and start
the new version again, or go back as described below. Releases from v0.9.0 on do
not start on a database a newer one has migrated.

**Do not start v0.8.0 on a migrated database.** It knows no migrations, so it
starts, puts back a unique constraint that V2 removed, and changes rows. Restore
the backup first.

## Go back to the previous release

There is no command that undoes a migration. To go back, restore the backup you
took before the upgrade. What the new version stored since then is not in it.

These steps delete nothing until the previous release runs. They restore the
backup into a new database and then swap the names, so the migrated database is
kept as `thrillhouse_migrated`. Do not restore over the migrated database: that
keeps the tables the new version added, and the next upgrade fails with
`relation "…" already exists`.

The commands are for the database of the bundled Compose file. If `DATABASE_URL`
points at your own server, restore the backup into a new database there and point
`DATABASE_URL` at it instead.

1. Set `IMAGE_TAG` in `.env` to the previous release. Do not start it yet.
2. Put the name of your own backup file in the first line, then run the whole
   block. A step that fails stops the ones after it, and nothing in use changes
   until the backup is restored beside it.

   ```bash
   BACKUP=your-backup.dump
   docker compose exec -T db pg_restore -f /dev/null < "$BACKUP" &&
     docker compose exec -T db createdb -U thrillhouse thrillhouse_restored &&
     docker compose exec -T db pg_restore -U thrillhouse -d thrillhouse_restored --single-transaction < "$BACKUP" &&
     docker compose stop thrillhousebot &&
     docker compose exec -T db psql -U thrillhouse -d postgres --single-transaction -v ON_ERROR_STOP=1 \
       -c 'ALTER DATABASE thrillhouse RENAME TO thrillhouse_migrated' \
       -c 'ALTER DATABASE thrillhouse_restored RENAME TO thrillhouse' &&
     echo "Restored. The migrated database is kept as thrillhouse_migrated."
   ```

   Without that last message, fix what the error names and run the block again.
   If it had already created `thrillhouse_restored`, delete that one first:
   `docker compose exec -T db dropdb -U thrillhouse thrillhouse_restored`.
3. After that message, run `docker compose up -d`. If it fails, fix the error and
   run only this command again: the backup is already in place. Do not run the
   block of step 2 again, and keep `thrillhouse_migrated`.
4. Check that the previous release runs: `started in` in its log, `UP` at
   `/q/health/ready`, and your reviews on the dashboard.
5. Only then delete the migrated database:

   ```bash
   docker compose exec -T db dropdb -U thrillhouse thrillhouse_migrated
   ```

Before step 5 you can still return to the migrated database. Set `IMAGE_TAG` to
the newer release again and swap the names back:

```bash
docker compose stop thrillhousebot &&
  docker compose exec -T db psql -U thrillhouse -d postgres --single-transaction -v ON_ERROR_STOP=1 \
    -c 'ALTER DATABASE thrillhouse RENAME TO thrillhouse_restored' \
    -c 'ALTER DATABASE thrillhouse_migrated RENAME TO thrillhouse' &&
  docker compose up -d
```

Use your `DB_USER` in place of `thrillhouse` after `-U` if you changed it. The
settings and permissions you added can stay.
<!-- docs:upgrading:end -->
