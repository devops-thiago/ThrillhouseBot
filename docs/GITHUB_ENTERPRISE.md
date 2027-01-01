# GitHub Enterprise
<!-- docs:enterprise:start -->

This guide covers what an organization on GitHub Enterprise has to set up on
GitHub, on top of
[GitHub App setup](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/GITHUB_APP_SETUP.md#github-app-setup).

## Which products work

| Your GitHub address | Product | Supported |
|---|---|---|
| `github.com/your-org` | Enterprise Cloud | Yes |
| `github.yourcompany.com` | Enterprise Server | Yes, with the setting below. Not tested on a real instance |
| `yourcompany.ghe.com` | Enterprise Cloud with data residency | The same setting. Not tested on a real instance |

If the `.env.example` of the release you run does not list `GITHUB_URL`, that
release works with `github.com` only.

## Point the bot at your GitHub

Skip this for Enterprise Cloud on `github.com`. Otherwise set `GITHUB_URL` to
the web address of your GitHub: `https://<host>` on Enterprise Server, or
`https://<subdomain>.ghe.com` with data residency. The other addresses are
derived from it:

| Address | Enterprise Server | Data residency | Override |
|---|---|---|---|
| REST API | `https://<host>/api/v3` | `https://api.<subdomain>.ghe.com` | `GITHUB_API_URL` |
| GraphQL API | `https://<host>/api/graphql` | `https://api.<subdomain>.ghe.com/graphql` | `GITHUB_GRAPHQL_URL` |
| Dashboard sign-in | `https://<host>/login/oauth` | `https://<subdomain>.ghe.com/login/oauth` | `GITHUB_OAUTH_URL` |

Set an override only when your deployment serves that address somewhere else,
such as behind a proxy: a value you set wins. Trailing slashes are ignored and
a blank value counts as unset.

Every address must be `https`, because the bot sends its credentials to it, and
the bot does not start otherwise. At start-up it logs the web, REST and GraphQL
addresses it uses.

None of this has been tested on a real GitHub Enterprise instance. No way to add
an internal certificate authority to the published images is documented yet
([#1493](https://github.com/devops-thiago/ThrillhouseBot/issues/1493)).

## Register the app under the organization

The installer registers the app under **your personal account** unless you say
otherwise. For an app owned by the organization, fill in the **Organization**
field on the install page. On Enterprise Server or data residency, check the
**GitHub address** field too: the page your bot serves starts from `GITHUB_URL`,
the pages in the repository and on this project's site start from `github.com`.
For an address you type, the page shows the `GITHUB_URL` line to set.

If the page you use has no such fields, register the app by hand at
`<GITHUB_URL>/organizations/<ORG>/settings/apps/new`
(`https://github.com/organizations/<ORG>/settings/apps/new` on `github.com`),
with the settings, permissions and events in
[manual registration](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/GITHUB_APP_SETUP.md#option-b-manual-registration).

The app asks for an organization permission, so an organization owner has to
install it. The same applies later: when the app's permissions change, an owner
has to accept the new ones on each installation.

## Generate the `.env` on another GitHub address

After the installer creates the app, GitHub redirects to your host with a
one-time `?code=`. If you turn it into a `.env` with `scripts/GenEnv.java`, the
request has to go to the GitHub the app was registered on, not to `github.com`,
where the code is unknown. Sign `gh` in to that host
(`gh auth login --hostname <github-host>`), then:

```bash
gh api --hostname <github-host> --method POST /app-manifests/<code>/conversions \
  | java scripts/GenEnv.java --host <your-host> --github-url https://<github-host>
```

`--github-url` writes `GITHUB_URL` into the generated `.env`. Without it the
bot would call `github.com` with the new app's credentials. The value must be
an `https` address with no user name or password, the rule the bot applies to
`GITHUB_URL` when it starts; the script refuses anything else and writes no
`.env`. It does the same for an option it does not know and for one given
without a value, so a mistyped `--github-url` is not dropped silently.

The script also writes a new random `DASHBOARD_SESSION_KEY`, which dashboard
sign-in needs, and writes `GITHUB_BOT_LOGINS=<slug>[bot]` whenever the converted
app's `slug` differs from the defaults (`thrillhousebot`, `thrillhouse-bot`),
refusing a malformed `slug` without writing `.env`. `--host` sets
`DASHBOARD_URL` and accepts a bare host name or an explicit `https://` address
(plain `http://` is accepted only for loopback hosts `localhost`, `127.0.0.1`
and `[::1]`, which also default to `http://` when given without a scheme). The
script overwrites an existing `.env`, so running it again on a
bot in use rotates the key and signs every dashboard user out.

## What each credential is for

| Setting | Used for | Needed |
|---|---|---|
| `GITHUB_APP_ID`, `GITHUB_PRIVATE_KEY` | The calls the bot makes as the app. The private key also keys the hidden marker a secret-scan finding carries | Always |
| `GITHUB_WEBHOOK_SECRET` | Checking the signature of each delivery | Always |
| `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | Dashboard sign-in only: starting it, exchanging the code and revoking the token at sign-out | Only for the dashboard |
| `DASHBOARD_SESSION_KEY` | Encrypting, in the database, the GitHub token each dashboard sign-in holds | Only for the dashboard |

Leave both client settings unset to run without the dashboard. Reviews and
commands do not use them.

## Choose who can use it

GitHub limits a
[private app](https://docs.github.com/en/apps/creating-github-apps/registering-a-github-app/making-a-github-app-public-or-private)
owned by an organization to that organization: it installs only there, and only
its members can authorize it, which is what dashboard sign-in does.

Make the app public if it has to serve other accounts. Anyone can install a
public app, so set `GITHUB_ALLOWED_ACCOUNTS` to the accounts you serve.

With Enterprise Managed Users on Enterprise Cloud, GitHub restricts who can
install apps and how far an app can be shared. Check
[the restrictions on managed user accounts](https://docs.github.com/en/enterprise-cloud@latest/admin/managing-iam/understanding-iam-for-enterprises/abilities-and-restrictions-of-managed-user-accounts)
with your enterprise administrator.

## Tell the bot its login

App names are unique across a GitHub, so on `github.com` your app will probably
not get the slug the bot expects by default. If you generated `.env` with
`scripts/GenEnv.java`, it already wrote `GITHUB_BOT_LOGINS=<slug>[bot]` for a
non-default slug: edit that line, and do not add a second one. If
you created `.env` by hand, add it using the slug from the app's public page
address in its settings:

```bash
GITHUB_BOT_LOGINS=<slug>[bot]
```

The bot uses this value to recognize its own comments and reviews, and to build
the mention it answers to (`@<slug>`). It accepts several logins separated by
commas. The first one names the bot in its comments: the slug with its first
letter upper-cased, such as `Acme-reviewer` for `acme-reviewer[bot]`, or
`ThrillhouseBot` for the default logins.

Write each login without the `@`. A login holds only ASCII letters, digits,
hyphens and underscores, optionally followed by `[bot]`. The bot does not start
with any other entry, and its log shows the entry and its position among the
non-empty entries.

## Allow the bot through an IP allow list

If the organization or enterprise has an IP allow list, add the address the bot
calls GitHub from. You can add it to the allow list yourself, or add it to the
[app's own allow list](https://docs.github.com/en/apps/maintaining-github-apps/managing-allowed-ip-addresses-for-a-github-app)
and let the organization take it from installed apps.

## Open the network both ways

GitHub must reach `https://<your-host>/api/webhook` over HTTPS. A proxy must
pass the request body through unchanged, or the signature check fails.

If a firewall filters sources, allow the ones for your product:

- `github.com`: the ranges under `hooks` in <https://api.github.com/meta>;
- data residency: the egress ranges for your region in
  [Network details for GHE.com](https://docs.github.com/en/enterprise-cloud@latest/admin/data-residency/network-details-for-ghecom);
- Enterprise Server: the address of your own instance.

For what the bot connects to, see
[outbound connections](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/RESTRICTED_NETWORK.md#outbound-connections),
which names the `github.com` addresses.

## Define required checks in rulesets

[CI gating](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#ci-gating)
holds an approval while a required check is pending or failing. The bot looks
for required checks in two places:

| Source | Permission GitHub asks for | Readable with the app as documented |
|---|---|---|
| Rulesets (repository and organization) | `Metadata: Read` | Yes |
| Classic branch protection | `Administration: Read` | No |

Define required status checks in **rulesets**. Otherwise:

- if no ruleset applies to the branch, the bot cannot tell which checks are
  required and treats every check on the commit as required;
- if a ruleset applies but the required checks are only in classic branch
  protection, the bot does not see them and does not wait for them.

## Before you require the bot's check or approval

The check run is named `ThrillhouseBot Review`. Before you make it a required
check:

- GitHub counts a
  [neutral conclusion as passing](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks),
  and the bot concludes neutral when it holds an approval for pending CI;
- a required check that is never created blocks the merge, so try the pull
  requests your draft, label, author and branch filters skip.

If your branch rules require approving reviews, confirm on a test pull request
how the bot's approval is counted before you rely on it either way.

## Check the installation

1. In the app's settings, **Advanced → Recent Deliveries** shows successful
   deliveries.
2. A small test pull request gets the `ThrillhouseBot Review` check and a
   review.
3. `/help` gets an answer.
4. `@<slug> review` starts a review, which confirms `GITHUB_BOT_LOGINS`.

Enterprise Server and data residency are not tested on a real instance. If you
run one of them, report what worked and what failed on
[#1487](https://github.com/devops-thiago/ThrillhouseBot/issues/1487), leaving
out host names and secrets.

If no review appears, see
[troubleshooting](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/TROUBLESHOOTING.md#pr-opened-but-no-review-posted).

<!-- docs:enterprise:end -->
