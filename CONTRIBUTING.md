# Contributing to Local Hardware Bridge

Thank you for contributing to **Local Hardware Bridge**! This guide covers local development, testing without physical hardware, code conventions, and the automated upstream-to-enterprise-fork synchronization architecture.

---

## 1. Prerequisites

- **JDK 21+** (Temurin / OpenJDK 21) — used via the bundled Gradle wrapper (`./gradlew`)
- **Go 1.22+** — only required if editing the terminal admin dashboard (`tui/`)
- **Docker** *(optional)* — only required to run the full CUPS-PDF end-to-end suite (`e2e/`)

---

## 2. Building & Running Tests

### Java Bridge (Gradle + JUnit 4 + JaCoCo)

```bash
# Full build: compile + all JUnit tests + JaCoCo coverage report + fat shadow JAR
./gradlew build

# Run unit & integration tests only
./gradlew test

# Run a single test class
./gradlew test --tests "io.github.augustinlr17.localhardwarebridge.ServerCorsPnaAndBridgeTokenTest"
```

After `./gradlew test`, inspect HTML test and coverage reports at:
- `build/reports/tests/test/index.html`
- `build/reports/jacoco/test/html/index.html`

### Go Terminal UI (`tui/`)

```bash
cd tui
gofmt -l .          # Must produce empty output (run `gofmt -w .` to format)
go vet ./...        # Static analysis
go test -v ./...    # Unit tests
go build -o ../build/lhb-tui .
```

---

## 3. Developing & Testing Without Physical Printers (Mock / Dry-Run Mode)

You do **not** need a physical thermal printer, ZPL label printer, or CUPS daemon to develop or test ERP integrations.

Start the compiled shadow JAR in mock mode using environment variables or CLI flags:

```bash
LHB_MOCK=true \
LHB_PORT=57299 \
LHB_TOKEN=dev-secret \
LHB_ALLOWED_ORIGINS="https://erp.example.com" \
java -Dlhb.server=true -jar build/libs/local-hardware-bridge-*.jar
```

Or via CLI flags (`--mock` or `--dry-run`):

```bash
java -Dlhb.server=true -jar build/libs/local-hardware-bridge-*.jar --mock
```

### What Mock Mode Provides

- `GET /health` reports `"mockMode": true` and `"protocolVersion": "2.0"`.
- `GET /system/printers.json` returns three virtual printers (`Mock-A4-Laser`, `Mock-Thermal-80mm`, `Mock-ZPL-Label`) with `acceptingJobs: true, state: "IDLE"`.
- `GET /system/printers/Mock-A4-Laser/trays.json` returns standard trays (`MAIN`, `MANUAL`, `TOP`).
- `POST /printer` and `WS /printer` run full validation (mapping resolution or direct virtual printer name, `qty` in `1..1000`, non-empty content, strict Base64 validation, URL scheme checks), skip the OS spooler, record job metadata in an in-memory 100-entry ring buffer, and return `PrintResult` with `"dryRun": true`.
- Inspect or reset captured jobs with:
  ```bash
  curl -s -H "X-Bridge-Token: dev-secret" http://127.0.0.1:57299/printer/mock/jobs | jq .
  curl -s -X DELETE -H "X-Bridge-Token: dev-secret" http://127.0.0.1:57299/printer/mock/jobs
  ```
- You can also run single dry-run jobs against a non-mock instance by setting `"dry_run": true` in the `POST /printer` JSON payload.

---

## 4. Code & Git Conventions

- **Branching:** Always branch from `master` (e.g. `feat/...`, `fix/...`, `docs/...`). Never commit directly to `master`.
- **Commit Messages:** Follow [Conventional Commits](https://www.conventionalcommits.org/):
  - `feat:` new feature
  - `fix:` bug fix
  - `docs:` documentation only
  - `test:` adding or updating tests
  - `ci:` GitHub Actions / build pipeline changes
  - `chore:` maintenance tasks
- **Line Endings:** Use Unix `LF` (`\n`) in all source, config, script, and documentation files.
- **No Secrets or Company-Specific Data:** Never commit tokens, passwords, internal URLs, corporate printer names, or local runtime files (`config.json`, `log/`, `build/`, `updates/`).
- **Backward Compatibility:** Keep `Config`, `PrintDocument`, and `PrintResult` changes strictly additive so existing clients and pre-2.5 `config.json` files continue working without manual migration.
- **Security Hygiene:**
  - Any rejection in a Javalin `before()` or `wsBeforeUpgrade()` handler **must** call `ctx.skipRemainingHandlers()` before returning.
  - Never log raw configuration JSON or secret values; always pass config JSON through `ConfigService.redactSecrets(...)`.
  - Keep unit tests hermetic whenever possible; if binding a server in an integration test, always use an ephemeral port (`new ServerSocket(0)`), snapshot/restore `ConfigService`, and stop the server in `@After`.

---

## 5. Automatic Upstream -> Enterprise Fork Sync

This repository ships with `.github/workflows/sync-downstream.yml` so organizations running a private or internal enterprise fork can continuously receive upstream fixes and features cleanly without manual cherry-picking.

### Architecture

```mermaid
flowchart LR
    U["Upstream Repo\nAugustinLR17/local-hardware-bridge\n(master)"]
    W["GitHub Actions\nsync-downstream.yml"]
    D["Enterprise Fork\n&lt;ORG&gt;/&lt;REPO&gt;\n(develop)"]
    PR["Promotion PR\ndevelop -> master\n(CI + IT Validation)"]
    M["Enterprise Fork\n&lt;ORG&gt;/&lt;REPO&gt;\n(master / production)"]
    C["Conflict Branch\nsync/upstream-&lt;sha&gt; -> develop"]

    U -- "push to master" --> W
    W -- "clean git merge --no-edit\n(never --force)" --> D
    D -- "gh pr create (reused if open)" --> PR
    PR -- "Create a merge commit ONLY" --> M
    W -. "on merge conflict:\ngit merge --abort" .-> C
```

### How It Works

1. **Opt-in & fork-safe:** The workflow runs only when the repository variable `vars.DOWNSTREAM_REPO` (e.g. `my-org/local-hardware-bridge`) is configured. On public third-party forks where `DOWNSTREAM_REPO` is unset, the job is skipped automatically and never fails.
2. **Authentication:** Uses `secrets.DOWNSTREAM_TOKEN` (a Fine-Grained Personal Access Token or GitHub App token scoped strictly to `contents: write` and `pull_requests: write` on the downstream repository).
3. **Dynamic default branch detection:** Queries `gh api repos/<DOWNSTREAM_REPO> --jq .default_branch` so downstream forks using either `master` or `main` work identically.
4. **Non-destructive merge to `develop`:** Checks out downstream `develop` (creating it from the downstream default branch if it does not exist yet) and performs `git merge --no-edit upstream/<branch>`. It **never** force-pushes `develop`.
5. **Promotion PR (`develop -> master`):** On a clean merge with commits ahead of the downstream default branch, opens a PR from `develop` to the downstream default branch (or updates the existing open PR automatically). Full CI (`ci.yml` and `e2e.yml`) runs automatically on `develop` and on PRs targeting `master`/`main`.
6. **Graceful conflict fallback:** If `git merge` detects a conflict, the workflow aborts the merge, pushes the upstream commit to `sync/upstream-<short_sha>`, and opens a conflict-resolution PR targeting `develop`.
7. **Enterprise customization isolation:** Keep all organization-specific deployment files (corporate `config-template.json`, custom Intune/GPO scripts, site configs) inside `deploy/enterprise/` on the downstream fork so upstream merges remain conflict-free (see [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md#6-enterprise-fork-isolation-convention-deployenterprise)).

> [!CAUTION]
> **MANDATORY MERGE STRATEGY ON THE ENTERPRISE FORK (`develop` -> `master`)**
>
> When promoting the `develop -> master` (or `develop -> main`) Pull Request on the enterprise fork, you **MUST ALWAYS** use **Create a merge commit**.
>
> **NEVER use "Squash & Merge" or "Rebase & Merge"!**
>
> **Why:** Squashing or rebasing rewrites every commit into brand-new commit SHAs on `master` without recording a merge parent from `develop`. Git's commit graph then loses the shared merge-base ancestry between upstream/`develop` and `master`, causing subsequent upstream syncs and future `develop -> master` PRs to replay already-merged changes and trigger recurring phantom merge conflicts.
>
> **Recommended repository setting on the enterprise fork:** Under **Settings -> General -> Pull Requests**, keep **Allow merge commits** enabled and disable **Allow squash merging** and **Allow rebase merging** (or enforce merge commits via branch rulesets on `master`).

### Private Enterprise Mirrors & Signed Release Mirroring

GitHub does not allow changing the visibility of a fork of a public repository to `private`. Organizations requiring a **private** downstream repository should create a standalone private repository initialized from upstream (`master` + `develop`) and set `vars.DOWNSTREAM_REPO` to that private repo. Both `.github/workflows/sync-downstream.yml` and `.github/workflows/release.yml` work identically on standalone private mirrors:

- **Code sync:** Every push to upstream `master` merges cleanly into downstream `develop` and opens/updates the promotion PR `develop -> master` (still requiring **Create a merge commit**).
- **Signed release mirroring (no signing secrets shared):** Windows `.exe` and `.intunewin` binaries are Authenticode-signed exclusively on the upstream repository via SSL.com eSigner. Because Authenticode signatures are embedded directly in the binaries, `release.yml` (`mirror-downstream-release`) and `sync-downstream.yml` (`sync-release`, also runnable on demand via `workflow_dispatch` with `release_tag`) automatically verify `SHA256SUMS` and mirror the exact signed binaries to the private downstream repository without ever sharing code-signing credentials.
- **Preventing duplicate unsigned builds:** `release.yml` automatically skips self-building on downstream mirrors unless `vars.ENABLE_RELEASE_WORKFLOW=true` is explicitly set.
