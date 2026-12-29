/// Generate .env from the JSON returned by the GitHub App manifest conversion:
///
///   gh api --method POST /app-manifests/{code}/conversions \
///     | java scripts/GenEnv.java --host thrillhousebot.example.com
///
/// Requires Java 25 (compact source file, JEP 512). Without --host, a
/// `<your-host>` placeholder is written for you to fill in. When webhooks and
/// the dashboard live on different hosts, pass the dashboard host to --host
/// (it sets DASHBOARD_URL). --host accepts a bare host name or an explicit
/// https:// address (plain http:// is only allowed for loopback hosts:
/// localhost, 127.0.0.1 and [::1]); bare loopback hosts default to http://
/// and other bare hosts default to https://.
///
/// When the App slug in the conversion JSON differs from the defaults covered
/// by application.properties (`thrillhousebot`, `thrillhouse-bot`), the script
/// also writes `GITHUB_BOT_LOGINS=<slug>[bot]` (the setting accepts a
/// comma-separated list when combining multiple logins) so loop protection,
/// `/resolve` and summary deduplication recognize the bot's own activity.
///
/// For an app registered on GitHub Enterprise Server or GHE.com, ask that GitHub
/// for the conversion and pass its web address, so the bot calls the same one:
///
///   gh api --hostname github.example.com --method POST /app-manifests/{code}/conversions \
///     | java scripts/GenEnv.java --host thrillhousebot.example.com \
///         --github-url https://github.example.com
///
/// --github-url must be an https address with no user name or password, the same
/// rule the bot applies to GITHUB_URL when it starts. Anything else is refused
/// and no .env is written.
///
/// Both options take their value as the next argument or after an equals sign
/// (--github-url=https://github.example.com). An option the script does not
/// know, or one given without a value, is refused too, and no .env is written.
///
/// The .env also gets a new DASHBOARD_SESSION_KEY (Base64 of 32 random bytes), which
/// the bot requires whenever GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET are set. The
/// script overwrites an existing .env, so running it again on a bot in use rotates
/// the key and signs every dashboard user out.

static final String HOST = "--host";
static final String GITHUB_URL = "--github-url";
static final java.util.Map<String, String> EXAMPLES =
    java.util.Map.of(
        HOST, "thrillhousebot.example.com", GITHUB_URL, "https://github.example.com");
static final java.util.Set<String> DEFAULT_SLUGS =
    java.util.Set.of("thrillhousebot", "thrillhouse-bot");
static final java.util.regex.Pattern VALID_SLUG =
    java.util.regex.Pattern.compile("[A-Za-z0-9_-]+");

void main(String[] args) throws Exception {
  java.util.Map<String, String> options;
  try {
    options = options(args);
  } catch (IllegalArgumentException e) {
    System.err.println("❌ " + e.getMessage() + ". No .env was written.");
    System.exit(1);
    return;
  }
  String host = options.get(HOST);
  String givenGithubUrl = options.get(GITHUB_URL);
  String githubUrl = givenGithubUrl == null ? null : givenGithubUrl.replaceAll("/+$", "");
  var refused = githubUrlProblem(givenGithubUrl);
  if (refused != null) {
    System.err.println(
        "❌ --github-url must be an https address, like https://github.example.com: found "
            + refused
            + ". No .env was written.");
    System.exit(1);
  }
  var githubUrlLine = githubUrl == null ? "" : "GITHUB_URL=" + githubUrl + "\n";
  String dashboardUrl;
  try {
    dashboardUrl = resolveDashboardUrl(host);
  } catch (IllegalArgumentException e) {
    System.err.println("❌ " + e.getMessage() + ". No .env was written.");
    System.exit(1);
    return;
  }

  var json = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

  String appId = numberField(json, "id");
  if (appId == null) {
    System.err.println("❌ No \"id\" found in input — pipe the manifest conversion JSON on stdin.");
    System.exit(1);
  }
  String pem = stringField(json, "pem");
  String webhookSecret = stringField(json, "webhook_secret");
  String clientId = stringField(json, "client_id");
  String clientSecret = stringField(json, "client_secret");
  String slug = stringField(json, "slug");
  String botLogins = null;
  if (slug != null && !slug.isBlank()) {
    if (!VALID_SLUG.matcher(slug).matches()) {
      System.err.println(
          "❌ Invalid \"slug\" in manifest conversion JSON: must contain only ASCII letters,"
              + " digits, hyphens and underscores. No .env was written.");
      System.exit(1);
      return;
    }
    if (!DEFAULT_SLUGS.contains(slug.toLowerCase(java.util.Locale.ROOT))) {
      botLogins = slug + "[bot]";
    }
  }
  var extraGitHubLines =
      githubUrlLine + (botLogins == null ? "" : "GITHUB_BOT_LOGINS=" + botLogins + "\n");

  // A fresh key on every run; like every other secret here, it is never printed.
  var sessionKeyBytes = new byte[32];
  new java.security.SecureRandom().nextBytes(sessionKeyBytes);
  String sessionKey = java.util.Base64.getEncoder().encodeToString(sessionKeyBytes);

  // Collapse the PEM into a single-line value safe for .env files
  String pemOneLine = pem == null ? "" : pem.replace("\n", "\\n").strip();

  var env =
      """
      # ============================================================
      # ThrillhouseBot — Production Environment Variables
      # Generated from GitHub App manifest conversion
      # ============================================================

      IMAGE_TAG=latest

      # --- GitHub App ---
      GITHUB_APP_ID=%s
      GITHUB_PRIVATE_KEY="%s"
      GITHUB_WEBHOOK_SECRET=%s
      %s
      # --- AI / DeepSeek ---
      AI_API_KEY=
      AI_BASE_URL=https://api.deepseek.com/v1
      AI_MODEL=deepseek-chat

      # --- Database (single source of truth; compose derives QUARKUS_DATASOURCE_* from these) ---
      DB_USER=thrillhouse
      DB_PASSWORD=
      DATABASE_URL=jdbc:postgresql://db:5432/thrillhouse

      # --- Dashboard OAuth (GitHub) ---
      GITHUB_CLIENT_ID=%s
      GITHUB_CLIENT_SECRET=%s
      # Encrypts the stored dashboard logins; changing it signs every user out.
      DASHBOARD_SESSION_KEY=%s
      DASHBOARD_URL=%s

      # --- Listener: plain HTTP, for a proxy in front that terminates TLS ---
      # Without a proxy, set this to false and set TLS_CERT_FILE and TLS_KEY_FILE.
      ALLOW_PLAIN_HTTP=true

      # --- OpenTelemetry (optional) ---
      # OTEL_EXPORTER_ENDPOINT=http://<alloy-host>:4317
      # OTEL_SDK_DISABLED=true   # no collector: export nothing

      # --- Network tuning (optional; keepalive <= 0 disables it) ---
      # HTTP_CONNECT_TIMEOUT=10s
      # HTTP_REQUEST_TIMEOUT=10s
      # WEBSOCKET_KEEPALIVE_MS=25000
      """
          .formatted(
              appId, pemOneLine, nullToEmpty(webhookSecret), extraGitHubLines,
              nullToEmpty(clientId), nullToEmpty(clientSecret), sessionKey, dashboardUrl);

  java.nio.file.Files.writeString(java.nio.file.Path.of(".env"), env);

  IO.println("✅ Written to .env");
  IO.println("   App ID      : " + appId);
  IO.println("   Client ID   : " + nullToEmpty(clientId));
  IO.println("   Slug        : " + nullToEmpty(slug));
  IO.println("   PEM         : " + (pem != null && !pem.isBlank()
      ? "✅ included"
      : "❌ missing — download from GitHub settings"));
  IO.println("   Session key : ✅ generated (DASHBOARD_SESSION_KEY)");
  if (host == null) {
    IO.println("   Host        : ⚠️ no --host given — replace <your-host> in DASHBOARD_URL");
  }
  if (!githubUrlLine.isEmpty()) {
    IO.println("   GitHub      : " + githubUrl);
  }
  if (botLogins != null) {
    IO.println("   Bot logins  : " + botLogins);
  }
  IO.println("");
  IO.println("👉 Still needed: AI_API_KEY, DB_PASSWORD");
}

/// The options given, by name, each with its value stripped of surrounding spaces.
/// An argument that is not one of the options, or an option with no value after it,
/// is refused: left out of the .env, a mistyped --github-url would have the bot call
/// github.com with the credentials of an app registered somewhere else.
/// Only an option's name is ever repeated, since a value can hold a password.
java.util.Map<String, String> options(String[] args) {
  var options = new java.util.HashMap<String, String>();
  var rest = new java.util.ArrayDeque<>(java.util.List.of(args));
  while (!rest.isEmpty()) {
    var arg = rest.poll();
    var equals = arg.indexOf('=');
    var name = equals < 0 ? arg : arg.substring(0, equals);
    if (!EXAMPLES.containsKey(name)) {
      throw new IllegalArgumentException(
          (name.matches("--[a-z-]+") ? "Unknown option " + name : "Unexpected argument")
              + ": the options are "
              + HOST
              + " and "
              + GITHUB_URL);
    }
    var value = equals < 0 ? rest.poll() : arg.substring(equals + 1);
    if (value == null || value.isBlank() || (equals < 0 && value.startsWith("--"))) {
      throw new IllegalArgumentException(
          name + " needs a value, like " + name + " " + EXAMPLES.get(name));
    }
    options.put(name, value.strip());
  }
  return options;
}

/// Builds DASHBOARD_URL from --host: accepts an explicit https:// scheme (or
/// http:// only for loopback hosts: localhost, 127.0.0.1 and [::1]), defaults
/// bare loopback hosts to http:// and other bare hosts to https://, validates
/// host name and port (1-65535), and strips a single trailing slash.
/// Throws IllegalArgumentException without repeating the value when --host is unusable.
String resolveDashboardUrl(String host) {
  if (host == null) {
    return "https://<your-host>";
  }
  var trimmed = host.strip();
  if (trimmed.isEmpty()
      || trimmed.startsWith("//")
      || trimmed.chars().anyMatch(Character::isWhitespace)) {
    throw new IllegalArgumentException("--host must be a host name or https:// address");
  }
  var hasHttpScheme = trimmed.matches("(?i)^https?://.*");
  if (!hasHttpScheme && trimmed.matches("(?i)^[a-z][a-z0-9+.-]*:(?!\\d+(?:/|$)).*")) {
    throw new IllegalArgumentException(
        "--host must use https:// (or http:// for localhost, 127.0.0.1 or [::1]), or be a bare"
            + " host name");
  }
  if (hasHttpScheme && !trimmed.matches("(?i)^https?://[^/].*")) {
    throw new IllegalArgumentException("--host must be an https://host address");
  }
  var withScheme = hasHttpScheme ? trimmed : "https://" + trimmed;
  var candidate =
      withScheme.endsWith("/") ? withScheme.substring(0, withScheme.length() - 1) : withScheme;
  java.net.URI uri;
  try {
    uri = new java.net.URI(candidate);
  } catch (java.net.URISyntaxException e) {
    throw new IllegalArgumentException("--host is not a valid host name or URL");
  }
  var hostname = uri.getHost();
  var authority = uri.getRawAuthority();
  if (hostname == null || authority == null) {
    throw new IllegalArgumentException("--host has no valid host name");
  }
  if (authority.endsWith(":")) {
    throw new IllegalArgumentException("--host must not end with a bare ':'");
  }
  var port = uri.getPort();
  if (port != -1 && (port < 1 || port > 65535)) {
    throw new IllegalArgumentException("--host port must be between 1 and 65535");
  }
  if (uri.getRawUserInfo() != null) {
    throw new IllegalArgumentException("--host must not contain a user name or password");
  }
  if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
    throw new IllegalArgumentException("--host must not contain a path");
  }
  if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
    throw new IllegalArgumentException("--host must not contain a query or fragment");
  }
  var lowerHost = hostname.toLowerCase(java.util.Locale.ROOT);
  if (lowerHost.equals("smee.io") || lowerHost.endsWith(".smee.io")) {
    throw new IllegalArgumentException(
        "--host must not be a smee.io address — use the dashboard host (e.g. localhost:8080)");
  }
  var loopback = isLoopbackHost(lowerHost);
  if (!loopback && !isValidHostName(lowerHost)) {
    throw new IllegalArgumentException("--host has no valid host name");
  }
  var scheme = uri.getScheme().toLowerCase(java.util.Locale.ROOT);
  if (!hasHttpScheme && loopback) {
    scheme = "http";
  }
  if (scheme.equals("http") && !loopback) {
    throw new IllegalArgumentException(
        "--host must use https:// (plain http:// is only allowed for localhost, 127.0.0.1 or"
            + " [::1])");
  }
  var defaultPort = scheme.equals("https") ? 443 : 80;
  var portPart = (port == -1 || port == defaultPort) ? "" : ":" + port;
  return scheme + "://" + lowerHost + portPart;
}

boolean isLoopbackHost(String hostname) {
  return hostname.equals("localhost")
      || hostname.equals("127.0.0.1")
      || hostname.equals("[::1]");
}

boolean isValidHostName(String hostname) {
  if (hostname == null || hostname.isEmpty() || hostname.length() > 253) {
    return false;
  }
  if (hostname.startsWith(".") || hostname.endsWith(".") || hostname.contains("..")) {
    return false;
  }
  var labels = hostname.split("\\.", -1);
  if (labels.length < 2) {
    return false;
  }
  for (var label : labels) {
    if (label.isEmpty()
        || label.length() > 63
        || !label.matches("(?i)[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) {
      return false;
    }
  }
  return true;
}

/// What keeps the bot from starting on this GITHUB_URL, or null when it would accept it
/// or none was given.
/// The value is never repeated, since it can hold a password.
String githubUrlProblem(String value) {
  if (value == null || value.isEmpty()) {
    return null;
  }
  java.net.URI uri;
  try {
    uri = new java.net.URI(value);
  } catch (java.net.URISyntaxException e) {
    return "text that is not a URL";
  }
  if (uri.getScheme() == null) {
    return "no scheme";
  }
  var scheme = uri.getScheme().toLowerCase(java.util.Locale.ROOT);
  if (scheme.equals("http")) {
    return "the scheme http";
  }
  if (!scheme.equals("https")) {
    return "a scheme other than https";
  }
  if (uri.getHost() == null) {
    return "no valid host name";
  }
  return uri.getRawUserInfo() == null ? null : "a user name or password in the address";
}

/// First numeric value for the key (the conversion response has the app id first).
String numberField(String json, String key) {
  var m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(json);
  return m.find() ? m.group(1) : null;
}

/// First string value for the key, with JSON escape sequences decoded.
String stringField(String json, String key) {
  var m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"").matcher(json);
  if (!m.find()) {
    return null;
  }
  var sb = new StringBuilder();
  for (int i = m.end(); i < json.length(); i++) {
    char c = json.charAt(i);
    if (c == '"') {
      return sb.toString();
    }
    if (c == '\\' && i + 1 < json.length()) {
      char e = json.charAt(++i);
      switch (e) {
        case 'n' -> sb.append('\n');
        case 'r' -> sb.append('\r');
        case 't' -> sb.append('\t');
        case 'b' -> sb.append('\b');
        case 'f' -> sb.append('\f');
        case 'u' -> {
          sb.append((char) Integer.parseInt(json, i + 1, i + 5, 16));
          i += 4;
        }
        default -> sb.append(e);
      }
    } else {
      sb.append(c);
    }
  }
  return null;
}

String nullToEmpty(String s) {
  return s == null ? "" : s;
}
