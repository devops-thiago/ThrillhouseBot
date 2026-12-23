/**
 * Runs the inline scripts of the three installer pages against a minimal DOM stand-in and checks the
 * form they would submit. Nothing is sent anywhere.
 *
 * Usage: node --test scripts/installer/install.test.mjs
 */
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const read = (path) => readFileSync(join(repoRoot, path), "utf8");

const PAGES = {
  offline: "install.html",
  hosted: "website/public/install.html",
  bundled: "src/main/resources/META-INF/resources/install.html",
};
const DEFAULT_ACTION = "https://github.com/settings/apps/new";
const BOT_ORIGIN = "https://bot.example.com";
const FILLED_MANIFEST = JSON.parse(read("manifest.json").replaceAll("<your-host>", "bot.example.com"));

function elementsOf(html) {
  const elements = new Map();
  for (const [tag, id] of html.matchAll(/<[a-z][^<>]*?\sid="([^"]+)"[^<>]*>/g)) {
    const listeners = [];
    elements.set(id, {
      value: "",
      textContent: "",
      disabled: /\sdisabled[\s>/]/.test(tag),
      hidden: /\shidden[\s>/]/.test(tag),
      action: /\saction="([^"]*)"/.exec(tag)?.[1],
      addEventListener: (type, listener) => listeners.push({ type, listener }),
      type(text) {
        this.value = text;
        listeners.filter((entry) => entry.type === "input").forEach((entry) => entry.listener());
      },
    });
  }
  return elements;
}

async function load(
  name,
  { manifest = FILLED_MANIFEST, manifestStatus = true, configured = "https://github.com" } = {},
) {
  const html = read(PAGES[name]);
  const elements = elementsOf(html);
  const context = vm.createContext({
    URL,
    document: { getElementById: (id) => elements.get(id) ?? null },
    window: { location: { origin: BOT_ORIGIN } },
    fetch: async (url) =>
      url === "/api/install/github"
        ? { ok: configured !== null, json: async () => ({ webUrl: configured }) }
        : { ok: manifestStatus, json: async () => manifest },
  });
  for (const [, source] of html.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script[^>]*>/gi)) {
    vm.runInContext(source, context, { filename: PAGES[name] });
  }
  await new Promise(setImmediate);
  const el = (id) => elements.get(id);
  return {
    el,
    appName: (text) => el("app-name").type(text),
    webhookHost: (text) => el("webhook-host").type(text),
    dashboardHost: (text) => el("dashboard-host").type(text),
    address: (text) => el("github-address").type(text),
    organization: (text) => el("github-organization").type(text),
    host: (text) => el("host").type(text),
    action: () => el("manifest-form").action,
    disabled: () => el("submit-btn").disabled,
    appError: () => el("app-error").textContent,
    error: () => el("github-error").textContent,
    preview: () => el("registration-target").textContent,
    envLine: () => (el("github-env").hidden ? "" : el("github-env-line").textContent),
    manifest: () => el("manifest").value,
  };
}

async function ready(name) {
  const page = await load(name);
  if (name === "hosted") page.host("bot.example.com");
  return page;
}

function sharedBlocks(path) {
  const html = read(path);
  return {
    appFields: /<div id="app-fields">[\s\S]*?<\/div>/.exec(html)?.[0],
    githubFields: /<div id="github-fields">[\s\S]*?<\/div>/.exec(html)?.[0],
    manifestOptions: /<script id="manifest-options">[\s\S]*?<\/script>/.exec(html)?.[0],
    githubTarget: /<script id="github-target">[\s\S]*?<\/script>/.exec(html)?.[0],
  };
}

describe("installer pages", () => {
  it("share the same app fields, GitHub fields, manifest options and target script", () => {
    const expected = sharedBlocks(PAGES.offline);
    assert.ok(expected.appFields);
    assert.ok(expected.githubFields);
    assert.ok(expected.manifestOptions);
    assert.ok(expected.githubTarget);
    assert.deepEqual(sharedBlocks(PAGES.hosted), expected);
    assert.deepEqual(sharedBlocks(PAGES.bundled), expected);
  });
});

for (const name of Object.keys(PAGES)) {
  describe(`${name} installer (${PAGES[name]})`, () => {
    it("registers under the personal account on github.com when both fields are empty", async () => {
      const page = await ready(name);
      assert.equal(page.action(), DEFAULT_ACTION);
      assert.equal(page.preview(), DEFAULT_ACTION);
      assert.equal(page.disabled(), false);
      assert.equal(page.error(), "");
      assert.equal(JSON.parse(page.manifest()).public, false);
    });

    it("registers under an organization", async () => {
      const page = await ready(name);
      for (const organization of ["acme", "  Acme-2  ", "a", "a".repeat(39)]) {
        page.organization(organization);
        assert.equal(
          page.action(),
          `https://github.com/organizations/${organization.trim()}/settings/apps/new`,
        );
        assert.equal(page.disabled(), false);
      }
    });

    it("registers on another address, using only its origin", async () => {
      const page = await ready(name);
      const addresses = {
        "https://github.example.com": "https://github.example.com",
        "https://github.example.com/": "https://github.example.com",
        "  HTTPS://GitHub.Example.com:8443  ": "https://github.example.com:8443",
        "https://github.com:443": "https://github.com",
      };
      for (const [typed, origin] of Object.entries(addresses)) {
        page.address(typed);
        page.organization("");
        assert.equal(page.action(), `${origin}/settings/apps/new`, typed);
        page.organization("acme");
        assert.equal(page.action(), `${origin}/organizations/acme/settings/apps/new`, typed);
        assert.equal(page.disabled(), false, typed);
      }
    });

    it("disables the button for an address that is not a bare https origin", async () => {
      const page = await ready(name);
      const invalid = [
        "http://github.com",
        "github.com",
        "//github.com",
        "https:github.com",
        "https:////github.com",
        "https://",
        "javascript:alert(1)",
        "https://user@github.com",
        "https://user:secret@github.com",
        "https://@github.com",
        "https://github.com/enterprise",
        "https://github.com//",
        "https://github.com/.",
        "https://github.com\\enterprise",
        "https://github.com?",
        "https://github.com?a=1",
        "https://github.com#",
        "https://github.com#top",
        "https://git hub.com",
        "https://github.com:99999",
        "https://github.com%2Fenterprise",
        'https://"><img src=x>',
      ];
      for (const address of invalid) {
        page.address(address);
        assert.equal(page.disabled(), true, address);
        assert.match(page.error(), /^Enter the GitHub address as https:\/\/host/, address);
        assert.equal(page.preview(), "-", address);
      }
    });

    it("disables the button for an organization name GitHub would not accept", async () => {
      const page = await ready(name);
      const invalid = [
        "-acme",
        "acme-",
        "ac--me",
        "ac_me",
        "ac me",
        "@acme",
        "..",
        "acme/settings",
        "acme?x=1",
        "<img src=x>",
        "a".repeat(40),
      ];
      for (const organization of invalid) {
        page.organization(organization);
        assert.equal(page.disabled(), true, organization);
        assert.match(page.error(), /^Enter a valid organization name/, organization);
        assert.equal(page.preview(), "-", organization);
      }
    });

    it("enables the button again once the input is fixed", async () => {
      const page = await ready(name);
      page.address("http://github.example.com");
      page.address("https://github.example.com");
      assert.equal(page.disabled(), false);
      assert.equal(page.error(), "");
      page.address("");
      assert.equal(page.action(), DEFAULT_ACTION);
    });

    it("shows the GITHUB_URL line to set for another address", async () => {
      const page = await ready(name);
      assert.equal(page.envLine(), "");
      page.address("  HTTPS://GitHub.Example.com:8443/ ");
      assert.equal(page.envLine(), "GITHUB_URL=https://github.example.com:8443");
      page.address("https://octo.ghe.com");
      assert.equal(page.envLine(), "GITHUB_URL=https://octo.ghe.com");
    });

    it("shows no GITHUB_URL line for github.com or an unusable value", async () => {
      const page = await ready(name);
      for (const address of ["", "https://github.com", "https://GitHub.com:443/", "http://x.example"]) {
        page.address("https://github.example.com");
        page.address(address);
        assert.equal(page.envLine(), "", address);
      }
      page.address("https://github.example.com");
      page.organization("-acme");
      assert.equal(page.envLine(), "");
    });

    it("leaves the manifest as it was", async () => {
      const page = await ready(name);
      const before = page.manifest();
      page.address("https://github.example.com");
      page.organization("acme");
      assert.equal(page.manifest(), before);
    });

    it("keeps the default name, single host and public=false when optional app fields are empty", async () => {
      const page = await ready(name);
      const manifest = JSON.parse(page.manifest());
      assert.equal(manifest.name, "ThrillhouseBot");
      assert.equal(manifest.url, BOT_ORIGIN);
      assert.equal(manifest.hook_attributes.url, `${BOT_ORIGIN}/api/webhook`);
      assert.equal(manifest.redirect_url, BOT_ORIGIN);
      assert.deepEqual(manifest.callback_urls, [`${BOT_ORIGIN}/api/auth/callback`]);
      assert.equal(manifest.public, false);
      assert.equal(page.appError(), "");
      assert.equal(page.disabled(), false);
    });

    it("applies custom App name and separate webhook and dashboard hosts while keeping public=false", async () => {
      const page = await ready(name);
      const defaultManifest = page.manifest();

      page.appName("  Acme Reviewer  ");
      page.webhookHost("hooks.example.com");
      page.dashboardHost("dash.internal.example.com");

      const manifest = JSON.parse(page.manifest());
      assert.equal(manifest.name, "Acme Reviewer");
      assert.equal(manifest.hook_attributes.url, "https://hooks.example.com/api/webhook");
      assert.equal(manifest.url, "https://dash.internal.example.com");
      assert.equal(manifest.redirect_url, "https://dash.internal.example.com");
      assert.deepEqual(manifest.callback_urls, ["https://dash.internal.example.com/api/auth/callback"]);
      assert.equal(manifest.public, false);
      assert.equal(page.el("preview-name").textContent, "Acme Reviewer");
      assert.equal(page.el("preview-url").textContent, "https://dash.internal.example.com");
      assert.equal(page.el("preview-webhook").textContent, "https://hooks.example.com/api/webhook");
      assert.equal(page.el("preview-callback").textContent, "https://dash.internal.example.com/api/auth/callback");
      assert.equal(page.appError(), "");
      assert.equal(page.disabled(), false);

      page.appName("");
      page.webhookHost("");
      page.dashboardHost("");
      assert.equal(page.manifest(), defaultManifest);
      assert.equal(page.disabled(), false);
    });

    it("supports explicit https origins, ports, Smee webhook channels and loopback HTTP dashboard hosts", async () => {
      const page = await ready(name);

      page.webhookHost("https://hooks.example.com:8443/");
      let manifest = JSON.parse(page.manifest());
      assert.equal(manifest.hook_attributes.url, "https://hooks.example.com:8443/api/webhook");
      assert.equal(manifest.url, BOT_ORIGIN);
      assert.equal(manifest.redirect_url, BOT_ORIGIN);
      assert.deepEqual(manifest.callback_urls, [`${BOT_ORIGIN}/api/auth/callback`]);
      assert.equal(page.disabled(), false);

      page.webhookHost("https://smee.io/AbCd1234/");
      manifest = JSON.parse(page.manifest());
      assert.equal(manifest.hook_attributes.url, "https://smee.io/AbCd1234");
      assert.equal(page.disabled(), false);

      page.webhookHost("https://10.0.0.5:8443");
      manifest = JSON.parse(page.manifest());
      assert.equal(manifest.hook_attributes.url, "https://10.0.0.5:8443/api/webhook");
      assert.equal(page.disabled(), false);

      page.webhookHost("");
      page.dashboardHost("http://localhost:8080/");
      manifest = JSON.parse(page.manifest());
      assert.equal(manifest.hook_attributes.url, `${BOT_ORIGIN}/api/webhook`);
      assert.equal(manifest.url, "http://localhost:8080");
      assert.equal(manifest.redirect_url, "http://localhost:8080");
      assert.deepEqual(manifest.callback_urls, ["http://localhost:8080/api/auth/callback"]);
      assert.equal(manifest.public, false);
      assert.equal(page.disabled(), false);

      page.dashboardHost("https://bot.tail1234.ts.net:8443");
      manifest = JSON.parse(page.manifest());
      assert.equal(manifest.url, "https://bot.tail1234.ts.net:8443");
      assert.equal(manifest.redirect_url, "https://bot.tail1234.ts.net:8443");
      assert.deepEqual(manifest.callback_urls, ["https://bot.tail1234.ts.net:8443/api/auth/callback"]);
      assert.equal(page.disabled(), false);

      for (const [typed, origin] of [
        ["localhost:8080", "http://localhost:8080"],
        ["localhost", "http://localhost"],
        ["127.0.0.1:8080/", "http://127.0.0.1:8080"],
        ["[::1]:8080", "http://[::1]:8080"],
        ["https://localhost:8443/", "https://localhost:8443"],
      ]) {
        page.dashboardHost(typed);
        manifest = JSON.parse(page.manifest());
        assert.equal(manifest.url, origin, typed);
        assert.equal(manifest.redirect_url, origin, typed);
        assert.deepEqual(manifest.callback_urls, [`${origin}/api/auth/callback`], typed);
        assert.equal(manifest.public, false, typed);
        assert.equal(page.disabled(), false, typed);
      }
    });

    it("keeps submit disabled when an app field changes while a GitHub field is invalid", async () => {
      const page = await ready(name);
      page.address("http://github.example.com");
      assert.equal(page.disabled(), true);
      page.appName("Acme Reviewer");
      page.webhookHost("hooks.example.com");
      page.dashboardHost("dash.internal.example.com");
      assert.equal(page.disabled(), true);
      page.address("https://github.example.com");
      assert.equal(page.disabled(), false);
    });

    it("disables the button for an invalid App name and re-enables once fixed", async () => {
      const page = await ready(name);
      const invalid = [
        "-acme",
        "acme-",
        "_acme",
        "acme_",
        "---",
        "acme/bot",
        "acme@bot",
        "acme<script>",
        "acme\nbot",
        "a".repeat(35),
      ];
      for (const bad of invalid) {
        page.appName(bad);
        assert.equal(page.disabled(), true, bad);
        assert.match(page.appError(), /^Enter a valid App name/, bad);
      }
      page.appName("a".repeat(34));
      assert.equal(page.disabled(), false);
      assert.equal(page.appError(), "");
    });

    it("disables the button for an invalid webhook host and re-enables once fixed", async () => {
      const page = await ready(name);
      const invalid = [
        "http://hooks.example.com",
        "http://localhost:8080",
        "https://localhost",
        "https://127.0.0.1",
        "127.0.0.1:8443",
        "https://127.0.0.2",
        "https://[::1]",
        "0.0.0.0",
        "https://0.0.0.0:8443",
        "https://[::]",
        "ftp://hooks.example.com",
        "javascript:alert(1)",
        "https:hooks.example.com",
        "//hooks.example.com",
        "https:////hooks.example.com",
        "https://user:secret@hooks.example.com",
        "user@hooks.example.com",
        "https://hooks.example.com/api/webhook",
        "https://hooks.example.com//",
        "https://hooks.example.com/.",
        "https://hooks.example.com\\path",
        "https://hooks.example.com?a=1",
        "https://hooks.example.com#top",
        "https://hooks example.com",
        "https://hooks.example.com:0",
        "https://hooks.example.com:99999",
        "https://hooks.example.com:",
        "hooks.example.com:",
        "https://hooks.example.com%2Ffoo",
        "https://smee.io",
        "https://smee.io/",
        "https://smee.io/a/b",
        "nonsense",
      ];
      for (const bad of invalid) {
        page.webhookHost(bad);
        assert.equal(page.disabled(), true, bad);
        assert.notEqual(page.appError(), "", bad);
      }
      page.webhookHost("hooks.example.com");
      assert.equal(page.disabled(), false);
      assert.equal(page.appError(), "");
    });

    it("disables the button for an invalid dashboard host and re-enables once fixed", async () => {
      const page = await ready(name);
      const invalid = [
        "http://dash.example.com",
        "ftp://dash.example.com",
        "javascript:alert(1)",
        "https:dash.example.com",
        "//dash.example.com",
        "https:////dash.example.com",
        "https://user:secret@dash.example.com",
        "user@dash.example.com",
        "https://dash.example.com/api/auth/callback",
        "https://dash.example.com//",
        "https://dash.example.com/.",
        "https://dash.example.com\\path",
        "https://dash.example.com?a=1",
        "https://dash.example.com#top",
        "https://dash example.com",
        "https://dash.example.com:0",
        "https://dash.example.com:99999",
        "https://dash.example.com:",
        "dash.example.com:",
        "[::1]:",
        "https://dash.example.com%2Ffoo",
        "https://smee.io/AbCd1234",
        "smee.io",
        "nonsense",
      ];
      for (const bad of invalid) {
        page.dashboardHost(bad);
        assert.equal(page.disabled(), true, bad);
        assert.notEqual(page.appError(), "", bad);
      }
      page.dashboardHost("dash.internal.example.com");
      assert.equal(page.disabled(), false);
      assert.equal(page.appError(), "");
    });
  });
}

describe("offline installer readiness", () => {
  it("stays disabled while manifest.json still has placeholders", async () => {
    const page = await load("offline", { manifest: JSON.parse(read("manifest.json")) });
    page.organization("acme");
    assert.equal(page.disabled(), true);
    assert.match(page.el("status").textContent, /^Replace <your-host>/);
  });

  it("stays disabled when manifest.json cannot be loaded", async () => {
    const page = await load("offline", { manifestStatus: false });
    page.organization("acme");
    assert.equal(page.disabled(), true);
    assert.match(page.el("status").textContent, /^Could not load manifest.json/);
  });

  it("enables submit over an unedited manifest.json once both webhook and dashboard hosts are set", async () => {
    const page = await load("offline", { manifest: JSON.parse(read("manifest.json")) });
    page.webhookHost("hooks.example.com");
    assert.equal(page.disabled(), true);
    page.dashboardHost("dash.internal.example.com");
    assert.equal(page.disabled(), false);
    const manifest = JSON.parse(page.manifest());
    assert.equal(manifest.hook_attributes.url, "https://hooks.example.com/api/webhook");
    assert.equal(manifest.url, "https://dash.internal.example.com");
    assert.equal(manifest.redirect_url, "https://dash.internal.example.com");
    assert.deepEqual(manifest.callback_urls, ["https://dash.internal.example.com/api/auth/callback"]);
    assert.equal(manifest.public, false);
  });
});

describe("hosted installer readiness", () => {
  it("stays disabled until the bot host is valid, whatever the GitHub fields say", async () => {
    const page = await load("hosted");
    page.organization("acme");
    assert.equal(page.disabled(), true);
    page.host("bot.example.com");
    assert.equal(page.disabled(), false);
    page.host("nonsense");
    page.organization("other");
    assert.equal(page.disabled(), true);
  });

  it("allows leaving the main host empty when both webhook and dashboard hosts are filled", async () => {
    const page = await load("hosted");
    page.webhookHost("hooks.example.com");
    assert.equal(page.disabled(), true);
    assert.match(page.el("status").textContent, /Dashboard \/ OAuth callback host/);
    page.webhookHost("");
    page.dashboardHost("dash.internal.example.com");
    assert.equal(page.disabled(), true);
    assert.match(page.el("status").textContent, /Webhook host/);
    page.webhookHost("hooks.example.com");
    assert.equal(page.disabled(), false);
    assert.equal(page.el("status").textContent, "");
    const manifest = JSON.parse(page.manifest());
    assert.equal(manifest.hook_attributes.url, "https://hooks.example.com/api/webhook");
    assert.equal(manifest.url, "https://dash.internal.example.com");
    assert.equal(manifest.redirect_url, "https://dash.internal.example.com");
    assert.deepEqual(manifest.callback_urls, ["https://dash.internal.example.com/api/auth/callback"]);
    assert.equal(manifest.public, false);
  });

  it("preserves the main host field's previous normalization and error wording", async () => {
    const page = await load("hosted");
    page.host("nonsense");
    assert.equal(page.disabled(), true);
    assert.equal(page.el("status").textContent, "Enter a valid hostname, e.g. bot.example.com");

    page.host("https://smee.io/");
    assert.equal(page.disabled(), true);
    assert.equal(
      page.el("status").textContent,
      "Enter your full Smee channel URL, e.g. https://smee.io/AbCd1234",
    );

    page.host("http://bot.local/thrillhouse/");
    assert.equal(page.disabled(), false);
    const manifest = JSON.parse(page.manifest());
    assert.equal(manifest.url, "http://bot.local/thrillhouse");
    assert.equal(manifest.hook_attributes.url, "http://bot.local/thrillhouse/api/webhook");
    assert.equal(manifest.redirect_url, "http://bot.local/thrillhouse");
    assert.deepEqual(manifest.callback_urls, ["http://bot.local/thrillhouse/api/auth/callback"]);
  });
});

describe("hosted installer and a Smee channel", () => {
  const channel = "https://smee.io/AbCd1234";

  it("keeps the one-time manifest code away from smee.io", async () => {
    const page = await load("hosted");
    for (const typed of [channel, `${channel}/`, "smee.io/AbCd1234", "HTTPS://SMEE.IO/AbCd1234"]) {
      page.host(typed);
      const manifest = JSON.parse(page.manifest());
      assert.equal(manifest.redirect_url, "http://localhost:8080", typed);
      assert.deepEqual(manifest.callback_urls, ["http://localhost:8080/api/auth/callback"], typed);
      assert.equal(page.disabled(), false, typed);
    }
  });

  it("still registers the webhook at the channel root", async () => {
    const page = await load("hosted");
    page.host(channel);
    assert.equal(JSON.parse(page.manifest()).hook_attributes.url, channel);
    assert.equal(page.el("preview-webhook").textContent, channel);
  });

  it("redirects to the bot's own host when the host is not a Smee channel", async () => {
    const page = await load("hosted");
    page.host("bot.example.com");
    const manifest = JSON.parse(page.manifest());
    assert.equal(manifest.redirect_url, BOT_ORIGIN);
    assert.equal(manifest.hook_attributes.url, `${BOT_ORIGIN}/api/webhook`);
  });

  it("overrides the dashboard and callback host over a Smee main host", async () => {
    const page = await load("hosted");
    page.host(channel);
    page.dashboardHost("dash.internal.example.com");
    const manifest = JSON.parse(page.manifest());
    assert.equal(manifest.hook_attributes.url, channel);
    assert.equal(manifest.url, "https://dash.internal.example.com");
    assert.equal(manifest.redirect_url, "https://dash.internal.example.com");
    assert.deepEqual(manifest.callback_urls, ["https://dash.internal.example.com/api/auth/callback"]);
    assert.equal(manifest.public, false);
  });
});

describe("bundled installer and the configured GitHub address", () => {
  const configured = "https://github.example.com";

  it("is used while the address field is empty", async () => {
    const page = await load("bundled", { configured: `${configured}/` });
    assert.equal(page.action(), `${configured}/settings/apps/new`);
    assert.equal(page.el("github-address").placeholder, configured);
    page.organization("acme");
    assert.equal(page.action(), `${configured}/organizations/acme/settings/apps/new`);
  });

  it("asks for no GITHUB_URL line while the bot's own address is in use", async () => {
    const page = await load("bundled", { configured });
    assert.equal(page.envLine(), "");
  });

  it("gives way to a typed address and comes back when the field is cleared", async () => {
    const page = await load("bundled", { configured });
    page.address("https://other.example.com");
    assert.equal(page.action(), "https://other.example.com/settings/apps/new");
    page.address("http://other.example.com");
    assert.equal(page.disabled(), true);
    page.address("");
    assert.equal(page.action(), `${configured}/settings/apps/new`);
    assert.equal(page.disabled(), false);
  });

  it("falls back to github.com when the lookup fails or answers with no web address", async () => {
    for (const answer of [null, "javascript:alert(1)"]) {
      const page = await load("bundled", { configured: answer });
      assert.equal(page.action(), DEFAULT_ACTION);
      assert.equal(page.disabled(), false);
    }
  });
});
