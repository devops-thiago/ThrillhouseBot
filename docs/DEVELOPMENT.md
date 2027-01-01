# Development

Local development without Docker needs Java 25+, Node.js 22+ (dashboard) and a
[Smee.io](https://smee.io/) channel to forward webhooks. Use the included Maven
wrapper, `./mvnw`.

## Dev mode

Dev mode reads a `.env` file in the project root. Create it first:

```bash
cp .env.example .env
```

The bot does not start until `GITHUB_APP_ID`, `GITHUB_PRIVATE_KEY`,
`GITHUB_WEBHOOK_SECRET` and `AI_API_KEY` are set. `.env.example` also sets
`GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET`, so it needs
`DASHBOARD_SESSION_KEY` too: generate one with `openssl rand -base64 32`, or
comment those two out to run without dashboard login.

Fill it in from your GitHub App (see [GitHub App setup](GITHUB_APP_SETUP.md#github-app-setup)).
`GITHUB_PRIVATE_KEY` must be a real PEM RSA key; placeholder text fails at boot.
Use the `.pem` GitHub gives you, or generate a throwaway key for local work:

```bash
openssl genrsa -traditional 2048 | awk '{printf "%s\\n", $0}'
```

`-traditional` writes the PKCS#1 format (`BEGIN RSA PRIVATE KEY`) that GitHub's
keys use and the bot parses; OpenSSL 3 otherwise writes PKCS#8. The `awk` step
puts the key on one line with literal `\n` escapes, as `.env` needs. Paste it
unquoted, since quotes are read as part of the key:

```dotenv
GITHUB_PRIVATE_KEY=-----BEGIN RSA PRIVATE KEY-----\nMIIEow...\n-----END RSA PRIVATE KEY-----
```

`GITHUB_WEBHOOK_SECRET` and `AI_API_KEY` only need to be non-empty to boot, but
webhooks and reviews need the real values. A webhook secret shorter than 16
characters logs a warning at start. Then:

```bash
# Terminal 1: Smee proxy
smee -u https://smee.io/YOUR_CHANNEL -t http://localhost:8080/api/webhook

# Terminal 2: Quarkus dev mode
./mvnw quarkus:dev
```

Dev mode serves plain HTTP on port 8080 without `ALLOW_PLAIN_HTTP`; a packaged
build does not.

## Build the dashboard

```bash
cd frontend
npm ci
npm run build
cp -r out/* ../src/main/resources/META-INF/resources/dashboard/
```

## Build the native image

```bash
./mvnw package -Pnative -DskipTests -Dquarkus.native.container-build=true
```

## Run tests and checks

```bash
./mvnw verify
./mvnw spotless:check
```

See [CONTRIBUTING.md](../CONTRIBUTING.md) for the full workflow.

## Tech stack

| Layer | Choice |
|---|---|
| Framework | Quarkus 4.0 (REST) |
| LLM | Quarkus LangChain4j 2.0 (OpenAI-compatible API) |
| Frontend | Next.js 16 + React 19 (static export) |
| Database | H2 (dev) / PostgreSQL 16 or later (prod) + Panache |
| Observability | OpenTelemetry |
| Native | GraalVM / Mandrel |
| Container | UBI9-micro (default) / distroless (`-distroless`) |
