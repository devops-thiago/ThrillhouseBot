# Observability
<!-- docs:observability:start -->

Traces and metrics are exported over OTLP (gRPC) to `OTEL_EXPORTER_ENDPOINT`
(default `http://localhost:4317`). A Quarkus per-signal variable such as
`QUARKUS_OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` sends that one signal elsewhere.

| Signal | Metric |
|---|---|
| Traces | One trace per review: a `review` span, linked to the webhook deliveries it serves (the first 32; `thrillhouse.review.requests` counts all of them), with a span per LLM call (request and response events) inside it |
| `gen_ai.client.token.usage` | Histogram: input and output tokens |
| `gen_ai.client.operation.duration` | Histogram: latency in seconds |
| `thrillhouse.ai.cost.total` | Counter: USD cost by model |
| `thrillhouse.review.skips` | Counter: automatic reviews skipped, tagged with `reason`. It carried a `repository` label through v0.9.2; that label is gone, so update any dashboard or alert that groups by it |
| `thrillhouse.reviews.total` | Counter: finished reviews by `outcome` (`completed`, `completed_degraded`, `failed`, `superseded`, `skipped`) and bounded `category` where applicable |
| `thrillhouse.review.degradations` | Counter: degradation reasons recorded on `completed_degraded` reviews, tagged with `reason` |

The same values are used in `thrillhouse.reviews.total`, the database `reviewsession` row
(`status`, `failurecategory`, `degradedreasons`) and the outgoing webhook:

- **`outcome` (`reviewsession.status`):** `completed` (clean completion), `completed_degraded`
  (posted with disclosed degradations), `failed`, `superseded` (abandoned because a newer head
  took over; session row and metric only, no notification), `skipped` (a label filter stopped
  the review before it posted: session row and metric; a rate-limit or full-queue skip: metric
  only).
- **`category` (`failure.category` / `failurecategory`):** `provider_key_rejected` (401/403 API
  key error), `provider_unavailable` (provider 5xx, 429 throttle, or network failure after
  retries), `ai_timeout`, `ai_context_window_exceeded`, `ai_response_truncated`,
  `token_spend_ceiling`, `ai_error`, `github_auth`, `publish_failed`, `github_api`,
  `interrupted_shutdown` (interrupted by a shutdown, or found unfinished on the next start),
  `interrupted_after_posting` (session only: an interrupted review that had started posting its
  result), `superseded` (session/metric only, never sent
  on `review.failed`), `budget_skipped` (metric-only for auto-review rate window or repository
  queue full), `internal`.
- **`reason` (`degraded_reasons` / `degradedreasons`):** `verifier_failed_open`,
  `summary_degraded`, `token_spend_ceiling`, `response_truncated`, `batch_call_failed`.

Spans and metrics carry `gen_ai.provider.name`, derived from `AI_BASE_URL`
(`deepseek`, `openai`, `groq`, `openrouter`, …). Loopback and unrecognized
endpoints report `unknown`; set `AI_PROVIDER` to name them (a local `ollama` or
`vllm` server, a proxy, a gateway).

Quarkus also records JVM metrics (`jvm.*`) and HTTP server metrics
(`http.server.request.duration`). They are exported over OTLP and, with the
Prometheus endpoint on, served on `/metrics` too. Turn them off with
`OTEL_JVM_METRICS_ENABLED=false` and
`OTEL_HTTP_SERVER_METRICS_ENABLED=false`.

Requests that reach the bot over HTTP/2 are missing from the traces and from
`http.server.request.duration`
([#1936](https://github.com/devops-thiago/ThrillhouseBot/issues/1936)). That
concerns a bot that serves HTTPS itself, or a proxy that speaks HTTP/2 to it.
`QUARKUS_HTTP_HTTP2=false` turns HTTP/2 off, and the requests are recorded again.

Log records stay on the console. Set `OTEL_LOGS_ENABLED=true` to export them
over OTLP to the same endpoint as well.

Every span, metric and log record carries `service.name` (`thrillhousebot`),
`service.version` and `service.instance.id`. The instance id is the `HOSTNAME`
environment variable (the pod name on Kubernetes, the container hostname under
Docker), or a random id generated at startup when `HOSTNAME` is unset, so two
instances exporting to one backend keep separate series and sums across them add
up. To choose it, or to add other resource attributes, set
`OTEL_RESOURCE_ATTRIBUTES`, for example
`OTEL_RESOURCE_ATTRIBUTES=service.instance.id=bot-eu-1,deployment.environment.name=prod`.
A random id changes on every restart, which starts new series; set `HOSTNAME` or
`service.instance.id` to a fixed value if you need continuous series.

OTLP export is at-least-once: when an export fails after the collector has
received it, Quarkus sends the batch again (up to three attempts, not logged),
so a span or metric point can reach the backend twice. Quarkus also uses the
export timeout as the connection's idle timeout, and below the collector's
60-second HTTP/2 keep-alive that closes a connection right after an export
written after a quiet spell, which duplicates it
([quarkusio/quarkus#57107](https://github.com/quarkusio/quarkus/issues/57107)).
`OTEL_EXPORTER_TIMEOUT` therefore defaults to `65s` for traces, metrics and
logs; keep it above 60 seconds.

## Prometheus

With `PROMETHEUS_METRICS_ENABLED=true`, the same metrics are also served in
Prometheus text format at `GET /metrics` on the main HTTP port, with no OTLP
collector needed:

```yaml
scrape_configs:
  - job_name: thrillhousebot
    static_configs:
      - targets: ["your-bot-host:8080"]
```

Metric names follow the Prometheus conversion of the OTel names above (e.g.
`thrillhouse_ai_cost_total`, `gen_ai_client_token_usage`,
`thrillhouse_reviews_total`).

The endpoint is off by default because it is unauthenticated and reveals model
names, token counts, spend, and how many reviews ran, failed or were skipped
and why. It names no repository, pull request or user. On an internet-facing
deployment, restrict `/metrics` at your reverse proxy or firewall before
enabling it. While it is disabled, scrapes return `404`; OTLP export is
unaffected.

## Turning telemetry off

Set `OTEL_SDK_DISABLED=true` to turn telemetry off. Nothing is exported, the
bot makes no connection to `OTEL_EXPORTER_ENDPOINT`, and `/metrics` returns
`404` even with `PROMETHEUS_METRICS_ENABLED=true`. The dashboard's cost and
token figures come from the database, so they still work.

<!-- docs:observability:end -->
