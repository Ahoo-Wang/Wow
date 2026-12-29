# GCP CI Accelerator (Opt-In)

Optional Google Cloud infrastructure that accelerates Wow's heavy GitHub Actions jobs using:

1. **Shared Gradle Remote Build Cache (`gradle/build-cache-node`)** on a dedicated `us-central1` GCE VM (`e2-small` + 100 GB `pd-balanced`), eliminating GitHub Actions' 10 GB cache eviction pressure.
2. **Ephemeral Spot VM GitHub Actions Runners (`c3d-standard-16` / `c3d-standard-8`)** launched on demand via a scale-to-zero Cloud Run webhook dispatcher, using a pre-baked Golden Image (`actions/runner` unpacked directly in `/home/runner` with `work_folder: 'work'` for exact `/home/runner/work/<repo>/<repo>` and `/home/runner/work/_temp` path parity with `ubuntu-latest`, pinned Temurin JDK 21 & 25 in `/opt/hostedtoolcache` for offline `actions/setup-java` resolution, Node 24, Docker, pinned & tagged Testcontainers images synced with `WowContainers.kt`, and `/home/runner/.gradle` kept absent so `gradle/actions/setup-gradle` restores GitHub Actions caches cleanly).
3. **Artifact Registry Remote Repositories** proxying Docker Hub and GHCR in `us-central1` (`$0` intra-region egress, no Docker Hub rate limits).
4. **Automatic Monthly Budget Circuit Breaker** that clears the GitHub runner variables if monthly gross spend reaches 90% of your budget, falling back seamlessly to free GitHub-hosted `ubuntu-latest` runners. It is no cap on the bill: a run that had already chosen a GCP runner still starts new machines for its queued jobs, machines already started run on until their job or their time limit ends, and the cache node keeps running.

Everything in this repository stays **100% compatible with GitHub-hosted `ubuntu-latest` runners**. Acceleration activates only when repository variables are set; removing them reverts CI to standard GitHub-hosted execution immediately.

See [README.zh-CN.md](README.zh-CN.md) for the Chinese guide.

## Repository Variables

| Variable | Example Value | Purpose |
| --- | --- | --- |
| `WOW_GCP_RUNNER_HEAVY` | `gcp-c3d-16` | 16 vCPU / 64 GB Spot VMs for heaviest shards (`gradle-plugin`, `runtime`, `rest`, `host`, `integration` heavy shards, `ga-e2e`, `dokka`, `gcp-cache-warm`). |
| `WOW_GCP_RUNNER_MEDIUM` | `gcp-c3d-8` | Optional 8 vCPU / 32 GB Spot VMs for medium JVM/integration shards. Leave unset on GitHub Pro/Team to stack 40+ free `ubuntu-latest` runners alongside GCP 16-vCPU VMs. |
| `WOW_GCP_E2E_RUNNER` | `ubuntu-latest` | Optional runner label for the 6 E2E/Helm/image jobs; defaults to free `ubuntu-latest` so they never consume GCP slots. |
| `WOW_GCP_ENABLE_ON_PUSH` | `false` | Optional `'true'` to also run `push` to `main` CI on GCP; defaults to `'false'` so rapid merges (cancelled by concurrency) never steal GCP slots from PRs. |
| `WOW_GCP_HEAVY_CHECK_SHARDS` | `gradle-plugin,runtime,rest,host` | Optional comma-separated `Check` shards assigned to `WOW_GCP_RUNNER_HEAVY` (tunable without a PR). |
| `WOW_GCP_HEAVY_INTEGRATION_SHARDS` | `eshop,host,mongo-postgres` | Optional comma-separated `Integration Test` shards assigned to `WOW_GCP_RUNNER_HEAVY` (tunable without a PR). |
| `WOW_GCP_FULL_SHARDS` | `false` | Optional `'true'` to force all 7 `Check` + 5 `Integration Test` shards on every PR instead of module-dependency-graph scoping. |
| `WOW_GCP_RUNNER_BENCH` | `gcp-c3d-8-ondemand` | Dedicated non-Spot 8 vCPU VM for low-noise `bench.yml` measurements. |
| `WOW_GCP_CACHE_WARM_ENABLED` | `true` | Enables `.github/workflows/gcp-cache-warm.yml` on pushes to `main`. |
| `WOW_GRADLE_CACHE_URL` | `https://cache.example.com/cache/` | Optional public read-only HTTPS cache URL for GitHub-hosted fallback runners (VPC runners automatically use `$0`-egress `WOW_GRADLE_CACHE_INTERNAL_URL`). |

## Security Model

- **Public repo fork isolation**: Both `ci.yml`'s `scope` job and the Cloud Run dispatcher enforce fork isolation—before minting a JIT runner or launching a VM, the dispatcher queries `GET /repos/{owner}/{repo}/actions/runs/{run_id}` and rejects any run whose `head_repository` does not match `Ahoo-Wang/Wow` (failing closed on API errors). Each VM also installs a root-owned `ACTIONS_RUNNER_HOOK_JOB_STARTED` pre-job guard (`/usr/local/libexec/wow-ci-job-guard.sh`) that verifies `GITHUB_REPOSITORY`, `GITHUB_EVENT_NAME`, and `pull_request.head.repo.full_name` before any step runs, so a queued fork or generic `self-hosted` job can never execute even if it claims a newly booted VM.
- **Single-use ephemeral VMs**: Every job runs with a GitHub App JIT token (`--jitconfig`). The token is in no VM metadata: the dispatcher keeps it in a secret of its own (`wow-ci-jit-*`, deleted after an hour if unasked), and hands it once to the VM's root at `/registration`, against that VM's Compute Engine identity token (Google's signature, the audience, the runner service account, the instance's name). The runner service account has no Secret Manager access. The VM halts immediately on exit, and is deleted by Cloud Run on `workflow_job.completed` only after confirming via GitHub's runner API that the VM is no longer busy (plus parallel `TERMINATED` VM sweeping and GCP `maxRunDuration` + `DELETE` as a hard backstop).
- **Minimal-privilege identities**: Runner VMs carry only `artifactregistry.reader` on the two pull-through mirrors (`dockerhub-mirror`, `ghcr-mirror`), no project-wide role (no Compute, Logging, Secret Manager, or Admin IAM roles). The dispatcher holds the custom role `wowCiDispatcher` (create, list and delete VMs, and what creating one uses), bound under a condition that reaches only instances and disks named `wow-ci-job-*`, so it cannot change or delete the cache node. Nothing writes the runner VMs' logs to Cloud Logging; their serial port output keeps the startup script's.
- **Strict cache isolation**: Deploy workflows (`Documentation Build and Deploy`, `Package Deploy`, `Image Deploy`, `Chart Deploy`) never receive cache URLs, and the startup script always deletes `~/.gradle` before `./run.sh` (keeping deploy runs isolated and ensuring `gradle/actions/setup-gradle` never skips GitHub Actions cache restoration on CI VMs either). Cache writes (`PUT` on port `8081`) are firewalled exclusively to the `wow-ci-cache-writer` tag and isolated behind the dedicated `gcp-c3d-16-cache-writer` runner label, which the dispatcher grants only after verifying via the Runs API that the run is `.github/workflows/gcp-cache-warm.yml` (`GCP Cache Warm`) on `Ahoo-Wang/Wow`'s `main` branch triggered by `push`, `schedule`, or `workflow_dispatch`.

## Deployment Steps

### 1. Prerequisites

- Upgrade the GCP billing account if still on Free Trial restrictions (your remaining `$300` Free Trial credit carries over while unlocking >8 vCPU quotas).
- Request `PREEMPTIBLE_CPUS` / `C3D_CPUS` quota >= 64 vCPU in `us-central1` (**IAM & Admin -> Quotas**).
- Create a GitHub App installed on `Ahoo-Wang/Wow` with repository permissions:
  - **Actions**: Read-only (enables the `Workflow job` webhook event)
  - **Administration**: Read and write (required for `generate-jitconfig`)
  - **Variables**: Read and write (required for the budget circuit breaker)
  - Subscribe to webhook event: **Workflow job** (`workflow_job`)

### 2. Build and Push the Dispatcher Container

```bash
export PROJECT_ID="your-gcp-project-id"
export REGION="us-central1"

gcloud services enable artifactregistry.googleapis.com --project="$PROJECT_ID"
gcloud artifacts repositories create wow-ci-tools \
  --repository-format=docker --location="$REGION" --project="$PROJECT_ID" || true

gcloud builds submit .github/gcp-ci/dispatcher \
  --project="$PROJECT_ID" \
  --tag="${REGION}-docker.pkg.dev/${PROJECT_ID}/wow-ci-tools/dispatcher:v1"
```

### 3. Provision GCP Infrastructure with Terraform

```bash
cd .github/gcp-ci/terraform
cp terraform.tfvars.example terraform.tfvars
# Edit terraform.tfvars with your project_id, billing_account_id, github_app_id, github_app_installation_id, and dispatcher_image

terraform init
terraform apply
```

Populate the two Secret Manager secrets created by Terraform:

```bash
# Webhook secret (generate a random 32-byte hex string and set the same value in your GitHub App / Repo webhook)
openssl rand -hex 32 | gcloud secrets versions add wow-ci-github-webhook-secret \
  --data-file=- --project="$PROJECT_ID"

# GitHub App private key PEM file
gcloud secrets versions add wow-ci-github-app-private-key \
  --data-file=/path/to/github-app.private-key.pem --project="$PROJECT_ID"
```

Configure the GitHub App / Repository webhook URL to the `webhook_url` output from `terraform output`.

### 4. Build the Golden Runner Image

```bash
PROJECT_ID="$PROJECT_ID" REGION="$REGION" ZONE="${REGION}-a" \
  .github/gcp-ci/golden-image/build-image.sh
```

Re-run this script monthly (or after major JDK/Testcontainers bumps) to refresh pre-cached JDKs and pre-pulled Docker images.

> **Rollout order when upgrading from legacy `/home/runner/actions-runner` images**:
> 1. Deploy the updated Cloud Run dispatcher first (its startup script checks for `/home/runner/run.sh` and falls back to `/home/runner/actions-runner` on older images for zero-downtime rollout).
> 2. Rebuild the Golden Image with `build-image.sh` second; new VMs automatically switch to `/home/runner` + `work_folder: 'work'` (`/home/runner/work/Wow/Wow` and `/home/runner/work/_temp`).
> 3. If rolling back the dispatcher to an older revision that hardcodes `/home/runner/actions-runner`, deprecate or roll back the Golden Image family to the prior image first.

### 5. Activate via GitHub Variables

```bash
gh variable set WOW_GCP_RUNNER_HEAVY --body "gcp-c3d-16"
gh variable set WOW_GCP_RUNNER_MEDIUM --body "gcp-c3d-8"
gh variable set WOW_GCP_RUNNER_BENCH --body "gcp-c3d-8-ondemand"
gh variable set WOW_GCP_CACHE_WARM_ENABLED --body "true"
```

### 6. Instant Disable / Fallback to `ubuntu-latest`

```bash
for v in WOW_GCP_RUNNER_HEAVY WOW_GCP_RUNNER_MEDIUM WOW_GCP_RUNNER_BENCH WOW_GCP_CACHE_WARM_ENABLED WOW_GRADLE_CACHE_URL; do
  gh variable delete "$v" || true
done
```
