# Known limitations
<!-- docs:limitations:start -->

- **GitHub only.** No GitLab or Bitbucket.
- **Large diffs.** A review splits a big PR into up to `REVIEW_MAX_AI_CALLS - 1`
  batch calls, keeping one for the summary; files that still do not fit are named,
  not dropped. See [AI call budget](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#ai-call-budget) and **Batching** under
  [Commands](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/COMMANDS.md#commands).
- **Pure renames.** Files GitHub reports as `renamed` with no changes and no
  patch are left out of the review input; the summary lists a short rollup
  (`N pure renames omitted…`). A rename with edits is reviewed.
- **Single process.** The WebSocket replay buffer, the per-PR
  auto-review window, the per-repository review slots, the findings a superseded review hands to its replacement,
  verdicts held on pending CI and the claims the verifier rejected on a head are
  kept in memory: lost on restart and not shared between replicas. Dashboard
  OAuth login sessions and the tickets that open live sockets are stored in
  PostgreSQL, so a restart keeps logins; every REST lookup reads the
  database, so a logout on any replica ends access at once, and each replica
  re-checks the sessions of its live WebSocket connections every 5 seconds, so a
  logout on another replica stops live events there within about 5 seconds. If
  the database cannot be read for 30 seconds, live events stop until it answers,
  and the events sent in between are not replayed, so reload the page. Review
  history and cost totals are stored in PostgreSQL. Multiple replicas are still
  not supported, because of the other in-memory state.
- **Dashboard access.** GitHub OAuth only, for users who can read a repository
  where the app is installed; no admin UI or guest mode. Access is checked
  against GitHub's repository permissions and cached for five minutes; an
  uninstall, a suspension or a removed repository applies at once. GitHub lets
  only the owner of a private app sign in with it, so anyone else needs the app to be public; set
  `GITHUB_ALLOWED_ACCOUNTS` then, because anyone can install a public app.
- **Production database.** Container and native builds use PostgreSQL. H2 is for
  `quarkus:dev` and the tests only, and its driver is not packaged in the image.
- **OpenAI-compatible APIs only.** The endpoint must implement the
  chat-completions API that LangChain4j expects.
- **Review output.** At most `THRILLHOUSEBOT_REVIEW_MAX_REVIEW_COMMENTS` (50)
  inline comments per review. Lockfiles (`*.lock`, `package-lock.json`,
  `pnpm-lock.yaml`, `go.sum`), minified bundles and sourcemaps, generated code
  (`*.generated.*`, protobuf output) and build or vendor directories (`target/`,
  `node_modules/`, `dist/`, `build/`, `out/`, `.next/`, `vendor/`,
  `__pycache__/`, `.venv/`, `bin/`, `obj/`) are skipped by default and named in
  the summary's scope note; build manifests (`pom.xml`, `build.gradle`,
  `Cargo.toml`, `package.json`, `build.zig`) are reviewed. See
  `THRILLHOUSEBOT_REVIEW_IGNORED_FILES` and
  [Repository configuration](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#repository-configuration).
- **Security scan.** The [security scan](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/CONFIGURATION_GUIDE.md#security-scan) matches a short list of
  patterns on added lines. It does not replace GitHub secret scanning or push
  protection: it reads neither git history nor unchanged lines, and a credential
  in another format is left to the model review. A secret finding has no code
  anchor (that would store the value), so when an older round's finding is no
  longer in the round the bot compares against, it counts as present while its
  file stays in the diff; a reply on its thread or `@thrillhousebot resolved`
  clears it.
- **Self-hosted.** There is no managed offering.

<!-- docs:limitations:end -->
