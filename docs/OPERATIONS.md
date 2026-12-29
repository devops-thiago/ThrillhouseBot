# Operations
<!-- docs:operations:start -->

This guide covers stored data, health probes, shutdown, backups and upgrades.
Commands use the repository's `docker-compose.yml`, with the services
`thrillhousebot` and `db`. Flyway migrates the schema at startup. Back up the database before an upgrade and restore that
backup if you need to return to an older version.

## What is stored, and what is not

The bot keeps eight tables in PostgreSQL:

| Table | Contents |
|---|---|
| `reviewsession` | One row per review: status, tokens, cost, elapsed time, failed model calls, model output and findings, shown on the dashboard |
| `pausedpr` | Pull requests silenced with `/pause` |
| `finding_feedback` | 👍, 👎 and "not useful" replies on findings ([Finding feedback](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/FEEDBACK.md)) |
| `review_learning` | Review learnings, when `REVIEW_LEARNINGS_ENABLED` is on |
| `finding_state` | Each finding of a pull request and its status across review rounds, kept until `FINDINGS_RETENTION` after the pull request is closed or merged |
| `webhook_delivery` | The webhook delivery ids seen within `WEBHOOK_DEDUP_TTL` (default `24h`), so a redelivery after a restart is still dropped as `DUPLICATE_DELIVERY`. Expired rows are deleted at startup and then hourly |
| `dashboard_session` | One row per dashboard login (two browsers make two rows): the SHA-256 of the opaque session id, the GitHub token AES-256-GCM encrypted with `DASHBOARD_SESSION_KEY`, the login, avatar URL and display name, and the creation and expiry times. Expired rows are deleted at startup and then every 15 minutes |
| `dashboard_socket_ticket` | One row per single-use WebSocket ticket: the SHA-256 of the ticket and the session id inside it, encrypted the same way, so a ticket fetched on one replica opens its socket on another. Redeemed at most once, which deletes the row; an unredeemed row is deleted once it expires |

Everything else lives in the process and is lost on a restart:

- the dashboard's WebSocket replay buffer;
- the per-PR auto-review window;
- the findings a superseded review hands to the review that replaces it;
- verdicts held on pending CI, so a held pull request needs a manual `/review`;
- the claims the verifier rejected on a head commit;
- outgoing notifications not yet sent.

The bot's state on GitHub (its reviews, summary comments, check runs and
finding threads) stays on GitHub. A follow-up review reads it back from there,
so a restart does not lose track of the findings on open pull requests.

## Installations and repositories

The bot follows GitHub's installation events (#1222). Uninstalling or
suspending the App stops the dashboard serving that installation at once, open
live connections included; unsuspending brings it back. Removing a repository
from an installation hides it at once; adding it again serves its history,
since rows are kept by repository id. The bot remembers a removal for ten
minutes, long enough for GitHub's own answer to catch up, so a lost unsuspend
or added delivery hides nothing for longer than that. Renaming or transferring
a repository
updates the name its stored rows show; a transferred repository belongs to
another installation and starts fresh there. Renames need the App's
**Repository** event; an App registered before it was in the manifest must
tick it under **Permissions & events → Subscribe to events**.

The bot deletes rows on its own: `finding_state` and `webhook_delivery` rows —
expired delivery ids at startup and hourly, an installation's findings when the
App is uninstalled (not when it is suspended), and a pull request's once it has
been closed or merged for longer than `FINDINGS_RETENTION` (see below) — and the
dashboard's own: expired session and ticket rows at startup and every 15 minutes,
a session row at logout or when GitHub rejects its token, and a ticket row when
it is redeemed. To purge
the rest of an installation's data, for example after it was uninstalled for
good, delete its rows by installation id (the `installation.id` of its webhook
deliveries, or `installationid` in the tables), after taking a backup:

```sql
DELETE FROM reviewsession    WHERE installationid = 123456;
DELETE FROM pausedpr         WHERE installationid = 123456;
DELETE FROM finding_feedback WHERE installationid = 123456;
DELETE FROM review_learning  WHERE installationid = 123456;
DELETE FROM finding_state    WHERE installationid = 123456;
```

## Stored finding state and its retention

Each finding of a pull request has a row in `finding_state` with its status
across review rounds. Closing or merging the pull request starts a retention
period, `FINDINGS_RETENTION` (default `30d`); reopening it before then keeps the
rows, and the next review carries on from them. A sweep runs at startup and once
a day: it deletes the rows of pull requests closed for longer than the retention
period, and asks GitHub about up to 50 pull requests whose rows no review
touched for a day, so a pull request whose `closed` delivery was lost is closed
too. A failed call to GitHub leaves the rows open. The log names what each sweep
deleted or closed.

Without its rows, a review works as it did before the table existed: it reads
which files changed from GitHub, and writes the rows again from the statuses it
gives the earlier findings.

## Scaling

Run exactly one replica. The in-memory state above is not shared, and on
startup the bot marks every review still `in_progress` in the database as
failed (see [Restarts and shutdown](#restarts-and-shutdown)). A second replica
starting next to a running one would mark that replica's reviews failed while
they are still running.

For the same reason, replace the bot by stopping the old process before the new
one starts. `docker compose up -d` does this. In Kubernetes, use
`replicas: 1` with the `Recreate` deployment strategy, not `RollingUpdate`.

Within the one process each review runs on its own virtual thread. Automatic
reviews are limited per repository: at most `AUTO_REVIEW_MAX_CONCURRENT_PER_REPO`
(default `4`) run at once, up to `AUTO_REVIEW_MAX_QUEUED_PER_REPO` (default `50`)
wait for a slot, and one past that asks again every 30 seconds and is skipped
and counted as `REPOSITORY_QUEUE_FULL` after an hour of a full queue, or at once
when 10,000 pull requests, or 1,000 of that repository, already have a review kept for later. Across repositories `AI_MAX_CONCURRENT_CALLS` (default
`16`) caps the model calls in flight, and `REVIEW_MAX_TOKENS_PER_REVIEW`
(default `1000000`) caps what one review spends. A manual `/review` takes no
repository slot. Setting any of these to `0` turns that limit off; then the
model provider is what limits how many reviews run at once.

## Outbound time limits

Every call the bot makes ends within a time limit, the response body included,
so a connection that accepts a request and then goes silent fails that call
instead of holding a review.

| Calls | Limit |
|---|---|
| GitHub App and installation reads through hub4j (repository settings, instructions file, project stack, linked issues, dashboard membership), the installation token request, dashboard sign-in and sign-out | `HTTP_REQUEST_TIMEOUT` (default `10s`) for each request, from connecting to the last byte of the answer. The GitHub App calls ThrillhouseBot makes with its own client and dashboard sign-in and sign-out also stop connecting after `HTTP_CONNECT_TIMEOUT` (default `10s`); the clients the GitHub App extension builds for hub4j set no connect limit of their own |
| The linked-issues GraphQL query | one `HTTP_REQUEST_TIMEOUT` for the token, the check of it and the query together |
| GitHub REST calls (pull request files, reviews, comments, check runs, labels, reactions, thread resolution) | `quarkus.rest-client.read-timeout` to the response headers, and the same time without a byte in either direction afterwards |
| A coverage artifact or job log download | 30 seconds to the response headers, then two minutes for the body |
| A notification to your webhook receiver | `NOTIFICATIONS_WEBHOOK_TIMEOUT` for each attempt, from sending it to the last byte of the answer |
| A model call | `AI_TIMEOUT` |
| A read from PostgreSQL | `DATABASE_SOCKET_TIMEOUT_SECONDS` (default `300`) for each wait on the server's answer |

`quarkus.rest-client.read-timeout` is a Quarkus setting, in milliseconds, with a
default of `30000`; set it as the environment variable
`QUARKUS_REST_CLIENT_READ_TIMEOUT`. The bot reads the global value only: a read
timeout set for one REST client alone still bounds the wait for that client's
response headers, but a silent connection is closed after the global time, so a
per-client value longer than the global one is cut at the global one.

`HTTP_CONNECT_TIMEOUT` and `HTTP_REQUEST_TIMEOUT` must be above zero, and
`quarkus.rest-client.read-timeout` a whole number of milliseconds from 1 to
2147483647. The bot does not start otherwise, and its log names the setting.

`DATABASE_SOCKET_TIMEOUT_SECONDS` is the PostgreSQL driver's `socketTimeout`: the
longest the bot waits for the server to answer one read, a `COMMIT` included. A
connection that was dropped without notice, or a server that stopped answering,
then fails the call after that time with `An I/O error occurred while sending to
the backend` instead of holding a thread and a connection of the pool for good.
The pool discards the connection and opens a new one for the next caller.

- It is a whole number of seconds from `0` to `2147483`. `0` waits with no limit,
  as releases up to v0.10.0 did. A value that is not a whole number, `30s` for
  example, stops the start, and the log says `socketTimeout parameter value must
  be an integer`. An empty value stops it too: leave the line out for the default.
- It limits one wait, not a whole statement, but a statement that sends nothing
  until it is done, such as an index build, a wait for a lock or a `COMMIT`, is
  one wait. The default is far above what the bot's own statements and
  migrations take: building an index over two million rows took under a second
  in a test.
- The statement is not stopped on the server. PostgreSQL finishes it, finds the
  connection gone and rolls the transaction back. A `COMMIT` that timed out may
  still have been carried out: the bot cannot tell.
- A `socketTimeout` in `DATABASE_URL` (`...?socketTimeout=60`) takes precedence
  over the variable.

A notification receiver that answers with a 2xx status and then never finishes
the response counts as a timeout. It is sent again, up to
`NOTIFICATIONS_WEBHOOK_MAX_ATTEMPTS`, with the same delivery id in each attempt,
so a receiver can drop the repeat.

Known limit: when GitHub applies a write and its answer is lost (a timeout, a
connection reset, a 5xx), the bot cannot tell that from a write that never
happened. A finding comment or the summary can then be posted a second time,
and a check run whose creation answer is lost stays in progress.

## Public webhook, private dashboard

When exposing the bot through a tunnel or reverse proxy, GitHub only needs to
reach `POST /api/webhook` on the public host. Keep the dashboard behind your
private gate (such as Cloudflare Access, Tailscale or a VPN), register
`https://<dashboard-host>/api/auth/callback` as the GitHub App's OAuth callback
URL and set `DASHBOARD_URL=https://<dashboard-host>` in `.env`.

`GET /metrics` (when `PROMETHEUS_METRICS_ENABLED=true`) is unauthenticated and
belongs behind the same private gate as the dashboard — do not route `/metrics`
on the public webhook host.

## Health endpoints

The bot serves the SmallRye Health endpoints on its listener: the plain HTTP
port (8080, or `PORT`) with `ALLOW_PLAIN_HTTP=true`, or the HTTPS port (8443,
or `HTTPS_PORT`) with a certificate. The examples below are for the plain
port.

| Endpoint | Checks | Use it for |
|---|---|---|
| `/q/health/live` | None: `200` while the process serves HTTP | Liveness |
| `/q/health/ready` | The PostgreSQL connection: `503` with `"status": "DOWN"` while the database cannot be reached | Readiness |
| `/q/health/started` | None: `200` once the application has started | Startup |
| `/q/health` | All of the above together | Manual checks |

The bot does not start without its database. When PostgreSQL cannot be reached
at boot, Flyway cannot migrate the schema and the process exits with
`Failed to start application`. With `restart: unless-stopped` Compose starts it
again, and the bot service waits for the `db` health check on the first start.

### Docker Compose

The images have no `curl` or `wget`. The default UBI9-micro image has `bash`,
which can make the request itself:

```yaml
services:
  thrillhousebot:
    healthcheck:
      test:
        - CMD
        - bash
        - -c
        - >-
          exec 3<>/dev/tcp/127.0.0.1/8080 &&
          printf 'GET /q/health/ready HTTP/1.0\r\n\r\n' >&3 &&
          read -r status <&3 && [[ $$status == *" 200 "* ]]
      interval: 30s
      timeout: 5s
      retries: 3
      start_period: 30s
```

`$$` keeps Compose from reading `$status` as one of its own variables. This
check speaks plain HTTP, so it needs `ALLOW_PLAIN_HTTP=true`; when the bot
serves only HTTPS, check it from outside the container. The
`-distroless` image has no shell, so this check does not work there; check it
from outside the container, or use Kubernetes probes.

### Kubernetes

Kubernetes probes make the request from the kubelet, so they work with both
images. The manifest below is for a bot behind an ingress that terminates TLS,
started with `ALLOW_PLAIN_HTTP=true`. When the bot serves HTTPS itself, use
port 8443 and add `scheme: HTTPS` to each `httpGet`; the kubelet does not check
the certificate.

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: thrillhousebot
spec:
  replicas: 1
  strategy:
    type: Recreate
  selector:
    matchLabels:
      app: thrillhousebot
  template:
    metadata:
      labels:
        app: thrillhousebot
    spec:
      automountServiceAccountToken: false
      terminationGracePeriodSeconds: 45
      securityContext:
        runAsNonRoot: true
        runAsUser: 1001
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: thrillhousebot
          image: ghcr.io/devops-thiago/thrillhousebot:v0.9.0
          ports:
            - containerPort: 8080
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
            capabilities:
              drop: ["ALL"]
          volumeMounts:
            - name: tmp
              mountPath: /tmp
          envFrom:
            - secretRef:
                name: thrillhousebot
          startupProbe:
            httpGet:
              path: /q/health/started
              port: 8080
            periodSeconds: 5
            failureThreshold: 24
          livenessProbe:
            httpGet:
              path: /q/health/live
              port: 8080
            periodSeconds: 30
          readinessProbe:
            httpGet:
              path: /q/health/ready
              port: 8080
            periodSeconds: 10
      volumes:
        - name: tmp
          emptyDir: {}
```

The secret holds the same variables as `.env`, including `DATABASE_URL`,
`QUARKUS_DATASOURCE_USERNAME` and `QUARKUS_DATASOURCE_PASSWORD`, which Compose
sets for you.

The bot never calls the Kubernetes API, so the pod gets no service account
token. It needs no Linux capabilities, since it listens on port 8080, and
writes only to `/tmp`: Vert.x creates `/tmp/vertx-cache` at startup, and with a
read-only root filesystem and no writable `/tmp` the bot fails to start
(`/tmp/vertx-cache: Read-only file system`). The `emptyDir` gives it that
directory. The default image runs as user 1001. The `-distroless` image runs as
`nonroot`, a name the kubelet cannot check against `runAsNonRoot`, so the
example sets `runAsUser: 1001`, which works with both images.

## Restarts and shutdown

Reviews run in the bot process and are not queued anywhere else. On `SIGTERM`
the HTTP listener closes first, so the readiness probe can no longer connect and
the platform stops routing to the bot. The bot then takes no new work and gives the reviews still running up to
`REVIEW_SHUTDOWN_DRAIN_TIMEOUT` (default `30s`) to finish. Reviews that have not
started by then are not run.

A review still running after that is interrupted, and it records its failure
before the process exits: its check run is concluded as failed, the usual
failure notice with its `/review` retry advice is posted and its session is
marked failed. That takes up to 10 seconds more, so the grace period must cover
the drain timeout plus about 10 seconds.

Docker sends `SIGKILL` 10 seconds after `SIGTERM` unless told otherwise, so set
`stop_grace_period: 45s` on the `thrillhousebot` service to cover the default
30-second drain and the 10 seconds of failure recording. In Kubernetes the
default `terminationGracePeriodSeconds` is 30; the example above sets 45. Raise
both when you raise `REVIEW_SHUTDOWN_DRAIN_TIMEOUT`.

A review that does not finish is not resumed; it is run again from the start.
A review the drain interrupts records itself as failed, as described above. A
crash, a `SIGKILL`, or a grace period too short for the recording leaves its
session and its check run on GitHub in progress. On the next start the bot marks
every session still in progress as failed with "Review interrupted before it finished
(bot restart or crash)", keeping the tokens and cost it had spent, and logs how
many it marked.

Once it is up, the bot looks at the reviews interrupted either way in the last
24 hours, the 20 newest at most and one every two seconds, and runs each of
them again once, as a new session. Neither the start nor the readiness probe
waits for this. The log has one line for each:

| Log line | Meaning |
|---|---|
| `Running the interrupted review of owner/repo #7 again: queued` | It runs again. It says `not now` instead when a review of the pull request is already queued or running |
| `Not running the interrupted review of owner/repo #7 again: …` | It is not needed: the pull request was reviewed since, the review had posted its verdict, it was a re-run already, or the account or repository is no longer this one |
| `Automatic review skipped [reason=…] for owner/repo #7: …` | The pull request rules it out: `PULL_REQUEST_CLOSED`, `PAUSED`, or the reason of a trigger filter such as `DRAFT`. With `INTERRUPTED_NOT_RERUN`, GitHub could not be read. A `/review` is logged this way too |

A re-run that is itself interrupted is not run again, so a review that takes the
bot down with it cannot do so more than twice. A pause, a close or a filter that
arrives while a re-run waits for its turn stops it.

A check run the interrupted review left in progress is concluded: as the review
it had posted says, or as cancelled. The bot knows its check run by the session
link on it, so with no `DASHBOARD_URL` it always ends as cancelled, and a
`/review` replaces it. When GitHub fails at that moment, the bot asks again after
the same waits as below, whether or not the review is running again by then. When
GitHub refuses, for example because a force-push removed the commit, that is
logged and stops nothing.

Keep the host's clock synchronised, for example with NTP, and set
`DASHBOARD_URL`. To tell what an interrupted review had posted, the bot goes by
the time GitHub created that review's check run, which it finds by the session
link. Without the link it has to compare GitHub's times with the host's own, and
a clock that is ahead can then make it miss a comment and post it a second time.

A review that had posted its verdict before the bot stopped is not run again,
unless commits were pushed while the bot was down. Its session then carries the
category `interrupted_after_posting`, and later reviews read its findings like
any earlier round's. The next review of the pull request resolves the threads of
the findings it closed. The rest of what it would have done after posting is
lost: labels, the outgoing notification, and a verdict held on pending CI, which
needs a manual `/review`.

If GitHub cannot be read, each pull request is tried again after 1, 2, 5, 10 and
20 minutes, then counted as skipped (`reason=INTERRUPTED_NOT_RERUN`). That does
not use up its re-run: the next start tries it again while it is young enough.
`REVIEW_RERUN_INTERRUPTED_ENABLED=false` turns the re-runs off; the check run is
then not updated either, and a push or a `/review` reviews the pull request.
Reviews that were waiting for their turn when the bot stopped are not run again.

Webhooks that arrive while the bot is down fail on GitHub's side and are not
sent again by themselves. To replay one, redeliver it from the GitHub App's
settings (Advanced, Recent Deliveries), or comment `/review` on the pull
request.

## Backups

Back up the PostgreSQL database and your `.env`. The database holds the review
history and the data above; `.env` holds the GitHub App's private key, the
webhook secret, the model API key and the dashboard session key
(`DASHBOARD_SESSION_KEY`), and the bot cannot run without them. Keep the backup
of `.env` somewhere as safe as the secrets themselves. The database dump holds
every signed-in user's GitHub token, encrypted with `DASHBOARD_SESSION_KEY`, so
the backup of that key should not be stored together with the dump: whoever
gets both can decrypt every stored token. Losing the key signs every user out
at their next request and loses no other data.

With the bundled Compose file, the database is in the `pgdata` volume. To take
a backup while the bot runs:

```bash
docker compose exec -T db pg_dump -U thrillhouse -d thrillhouse -Fc > thrillhouse-$(date +%F).dump
```

To restore one, stop the bot first, so no review writes to the database during
the restore:

```bash
docker compose stop thrillhousebot
docker compose exec -T db pg_restore -U thrillhouse -d thrillhouse --clean --if-exists --single-transaction < thrillhouse-2026-10-18.dump
docker compose start thrillhousebot
```

Keep `--single-transaction`: with it, a restore that fails, for example on a
truncated file, leaves the database as it was. Without it, the tables are already
emptied by then.

Use your `DB_USER` in place of `thrillhouse` after `-U` if you changed it.

## Upgrades and database changes

Schema changes ship as Flyway migrations, which run on startup in order and
are recorded in the `flyway_schema_history` table. Hibernate then checks that
the schema matches what the release expects, and the start fails with a
`Schema validation` error if it does not. The settings are checked last, so a
start refused over a missing setting may already have migrated the database.
[Upgrading](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/UPGRADING.md)
lists the settings, App permissions and migrations of each version.

Flyway uses the bot's database connections, so `DATABASE_SOCKET_TIMEOUT_SECONDS`
(default `300`) also limits each migration statement. One cut off by it fails
the start with `Failed to execute script` and SQL state `08006`; the migration
is rolled back, and the next start fails the same way. Before a start whose
migration can take longer than that (a very large table, or a change that has
to wait for a lock a backup or a long transaction holds), set
`DATABASE_SOCKET_TIMEOUT_SECONDS=0` or a value long enough, start the bot, and
set it back once the migration is recorded in `flyway_schema_history`.

A database created before v0.9.0 has the tables but no history table. On its
first start Flyway records it as version 1, the v0.8.0 schema
(`Baselining schema "public" to version 1`), and applies only the later
migrations. Upgrade such a database from v0.8.x; an older one should first be
started once on v0.8.x so that its schema reaches the v0.8.0 shape.

From v0.9.2 the `finding_state` table (migration V3) is created on the first
start. It starts empty; each open pull request's rows are written by its next
review, from the earlier rounds' stored sessions.

From v0.9.3 the first start runs two more migrations. V4 creates the
`webhook_delivery` table, which starts empty and holds the delivery ids of the
last `WEBHOOK_DEDUP_TTL`. V5 adds a `failedmodelcalls` column to
`reviewsession`, which is 0 on rows written before it.

From the release after v0.10.0 the first start runs the migrations from V6 on. V9
adds a nullable `statusround` column to `finding_state`: the review session that
last set a finding's status, by which a lost write is told from a finding raised
again. It is null on rows written before it, and the next review of an open pull
request fills it on the rows whose finding it counts. An older row still open for
a finding the stored reviews closed is counted and checked in every review until
one of them closes it, since nothing shows which came last. V8 adds the
`startedby` column to `reviewsession`, which says whether an event, a command or
a restart started the review. V7 adds the `failurecategory` and `degradedreasons`
columns to `reviewsession`. All three are empty on rows written before them. V6
creates the
`dashboard_session` and `dashboard_socket_ticket` tables, which start empty and
hold the dashboard's sign-ins and WebSocket tickets, so they survive a restart
and are shared by every replica on the database. From this version the bot
refuses to start while dashboard OAuth login is enabled and
`DASHBOARD_SESSION_KEY` is not set. Every user is signed out once by the upgrade (the old sessions were
in memory) and signs in again at their next visit.

From v0.9.0 every stored row carries the GitHub App installation id and the
repository's numeric id. On the first start after the upgrade the bot fills them
in for existing rows, matching each `owner/repo` to the installations it can
see, and logs `Scope backfill: matched N repository name(s) and filled M
row(s)`. Rows of a repository it cannot match (deleted, transferred to another
account, or no longer installed) stay hidden from the dashboard and from later
reviews; the bot tries them again on every start. So do rows stored before the
matched repository was created: they belong to an earlier repository of the same
name that was deleted. A name is not proof on its own, since a repository renamed
or transferred to a deleted one's name keeps its creation date, so a review
session is filled only when the commit it reviewed is found in the matched
repository, and feedback and learnings only when every earlier session of their
pull request was. So feedback or a learning on a pull request with no stored
review session, or with a session whose commit cannot be found, stays hidden.
Each start looks up at most 100 distinct commits, in a random order, and logs
`Scope backfill: looked up N reviewed commit(s): F found, A absent, E failed; L
left for the next start`; the rest are looked up on later starts. The lookups
stop early, with a warning that says how many were left, when GitHub throttles
them or after 5 failures in a row, and no new lookup starts once 60 seconds have
passed (the one in flight still finishes or times out). A session whose commit
cannot be found stays hidden. A pause it cannot match is
still honored, and `/resume` lifts it. If GitHub cannot be reached, nothing is
written and the next start tries again.

To upgrade:

1. Read what changes for an existing installation, in
   [Upgrading](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/UPGRADING.md)
   or the release's section in
   [CHANGELOG.md](https://github.com/devops-thiago/ThrillhouseBot/blob/main/CHANGELOG.md),
   for the release and any you skip. Add the new settings first.
2. Back up the database as above.
3. Set `IMAGE_TAG` in `.env` to the new release, if you pin one, and run
   `docker compose pull && docker compose up -d`.
4. Check the log for the `started in` line and `/q/health/ready` for `UP`.

There is no command to roll a schema change back. To go back to the previous
release, stop the bot, restore the backup taken before the upgrade into a new
database, set `IMAGE_TAG` to the previous release and start it again. The restore
command under [Backups](#backups) is not enough here: it keeps the tables the
newer release added, and the next upgrade then fails to create them. The commands
are in
[Go back to the previous release](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/UPGRADING.md#go-back-to-the-previous-release).
Releases from v0.9.0 on do not start on a database a newer one has migrated.
v0.8.0 does start, and changes the schema and rows, so never run it on one.
<!-- docs:operations:end -->
