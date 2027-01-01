# Release artifacts
<!-- docs:release-artifacts:start -->

## Verifying a release

Release images and binary tarballs are signed with cosign (keyless, through
Sigstore) and carry build-provenance attestations. To check a release, name the
workflow and the tag that must have produced it. A check that accepts anything
signed from the repository would also accept an artifact signed by another
workflow or from another branch.

```bash
# Signature: signed by the release workflow, for this tag
cosign verify \
  --certificate-identity-regexp='^https://github\.com/devops-thiago/ThrillhouseBot/\.github/workflows/release\.yml@refs/(tags/v0\.11\.0|heads/main)$' \
  --certificate-oidc-issuer='https://token.actions.githubusercontent.com' \
  ghcr.io/devops-thiago/thrillhousebot:v0.11.0

# Provenance (image)
gh attestation verify oci://ghcr.io/devops-thiago/thrillhousebot:v0.11.0 \
  --repo devops-thiago/ThrillhouseBot \
  --signer-workflow devops-thiago/ThrillhouseBot/.github/workflows/release.yml \
  --source-ref refs/tags/v0.11.0

# Provenance (a downloaded binary)
gh attestation verify thrillhousebot-v0.11.0-linux-amd64.tar.gz \
  --repo devops-thiago/ThrillhouseBot \
  --signer-workflow devops-thiago/ThrillhouseBot/.github/workflows/release.yml \
  --source-ref refs/tags/v0.11.0
```

Put the version you are checking in all three places it appears in each command.
The pattern is anchored with `^` and `$` and its dots are escaped, because cosign
matches it anywhere in the identity otherwise. A release is signed from its tag.
One that a maintainer ran again by hand is signed from `main` as well, which is
why the cosign pattern accepts `heads/main`; for such a release, the `gh`
commands pass with `--source-ref refs/heads/main`.

To deploy exactly what you verified, pull by the digest `cosign verify` prints
(`ghcr.io/devops-thiago/thrillhousebot@sha256:…`), not by the tag.

From v0.10.0 on, the release workflow publishes an image only
when it carries provenance showing that CI built it on `main` from the tagged
commit, and only for a signed tag on `main`;
[docs/RELEASING.md](https://github.com/devops-thiago/ThrillhouseBot/blob/main/docs/RELEASING.md) describes the checks.

## Container images

Both images are built from the same native binary and published to GHCR:

- `ghcr.io/devops-thiago/thrillhousebot:latest`: UBI9-micro (default).
- `ghcr.io/devops-thiago/thrillhousebot:latest-distroless`: distroless base
  (`:v0.11.0-distroless`, and so on).
- Snapshot tags: `:snapshot`, `:v<version>-<short-sha>-snapshot` and
  `:<full-sha>`, each with a `-distroless` variant.
  A weekly job keeps the 10 newest snapshot builds of each variant and
  deletes the older ones; pin a release tag, not a snapshot, for anything
  that must keep pulling. `test-*` images are deleted after 30 days.
  The counts and ages are repository variables (`GHCR_KEEP_SNAPSHOTS`,
  `GHCR_TEST_MAX_AGE_DAYS`, `GHCR_MIN_AGE_HOURS`, plus `GHCR_KEEP_TAGS` for
  tags to always keep), listed in `.github/workflows/ghcr-prune.yml`.

Both are multi-arch (linux/amd64, linux/arm64), signed with cosign, and carry
build-provenance attestations (see [Verifying a release](#verifying-a-release)).

<!-- docs:release-artifacts:end -->
