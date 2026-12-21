# GCP CI 加速方案（纯变量按需开启，完全兼容现有配置）

利用 Google Cloud 赠金（Google AI Ultra 每月 `$100` 开发者赠金 + `$300` 迎新赠金）为 `Ahoo-Wang/Wow` 提供按需开启、随时无感回退的 CI 加速能力：

1. **共享远程 Gradle Build Cache（`gradle/build-cache-node`）**：部署在 `us-central1` 的 `e2-small` + 100 GB 持久盘，摆脱 GitHub Actions 10 GB 缓存上限的频繁驱逐；同区域内网互访流量 `$0`。
2. **按秒计费、阅后即焚的 GCP Spot VM 自托管 Runner（`c3d-standard-16` / `c3d-standard-8`）**：由零闲置费用的 Cloud Run Webhook 调度器按需拉起，使用预构建 Golden Image（将 `actions/runner` 直接解压到 `/home/runner` 并配合 `work_folder: 'work'`，使工作区与临时目录路径与 `ubuntu-latest` 完全一致：`/home/runner/work/<repo>/<repo>` 与 `/home/runner/work/_temp`；在 `/opt/hostedtoolcache` 预置固定 SHA-256 的 Temurin JDK 21/25 供 `actions/setup-java` 本地离线命中，并内置 Node 24、Docker、与 `WowContainers.kt` 同步并打好本地标签的 Testcontainers 镜像，同时确保 `/home/runner/.gradle` 不存在，使 `gradle/actions/setup-gradle` 正常恢复 GitHub Actions 缓存）。
3. **Artifact Registry 镜像代理缓存**：同区域代理 Docker Hub 和 GHCR，消除限流并实现内网 `$0` 秒拉镜像。
4. **月度预算自动熔断**：当月毛消费达到预算阈值（默认 `$90` 的 90% = `$81`）时，自动清除 GitHub 仓库的 GCP Runner 变量，此后新触发的 CI 运行自动回退免费 `ubuntu-latest`。它不是账单上限：此前已选定 GCP Runner 的运行，仍会为排队中的任务启动新机器；已启动的机器会运行到任务结束或时限为止，缓存节点也继续运行，仍可能产生自费账单。

> **100% 向下兼容**：当下列 GitHub 仓库变量未配置或被删除时，所有工作流自动以原样运行在免费 `ubuntu-latest` 上。

## 一、GitHub 仓库变量一览（`Settings -> Secrets and variables -> Actions -> Variables`）

| 变量名 | 推荐值 | 说明 |
| --- | --- | --- |
| `WOW_GCP_RUNNER_HEAVY` | `gcp-c3d-16` | 16 vCPU / 64 GB Spot VM，承接最重的分片（`gradle-plugin`、`runtime`、`rest`、`host`、重型 `integration` 分片、`ga-e2e`、`dokka`、`gcp-cache-warm`）。 |
| `WOW_GCP_RUNNER_MEDIUM` | `gcp-c3d-8` | 可选：8 vCPU / 32 GB Spot VM。GitHub Pro/Team 建议留空，让中等分片走免费 `ubuntu-latest`（40+ 并发），与 GCP 16 核强机叠加成混合高并发车队。 |
| `WOW_GCP_E2E_RUNNER` | `ubuntu-latest` | 可选：6 个轻量 E2E/Helm/镜像任务的 Runner 标签，默认免费 `ubuntu-latest`（不占 GCP 槽位）。 |
| `WOW_GCP_ENABLE_ON_PUSH` | `false` | 可选：`true` 时 `main` 分支 `push` CI 也走 GCP；默认 `false` 走免费 `ubuntu-latest`，避免高频合并被取消的 `main` 运行抢占待合并 PR 算力。 |
| `WOW_GCP_HEAVY_CHECK_SHARDS` | `gradle-plugin,runtime,rest,host` | 可选：逗号分隔的 `Check` 重分片列表（免 PR 秒调）。 |
| `WOW_GCP_HEAVY_INTEGRATION_SHARDS` | `eshop,host,mongo-postgres` | 可选：逗号分隔的 `Integration Test` 重分片列表（免 PR 秒调）。 |
| `WOW_GCP_FULL_SHARDS` | `false` | 可选：`true` 时强制所有 PR 跑满全部 12 个 JVM/集成测试分片（默认按 Gradle 模块依赖图精准裁剪）。 |
| `WOW_GCP_RUNNER_BENCH` | `gcp-c3d-8-ondemand` | 独享非 Spot 8 vCPU VM，用于 `bench.yml` 低噪声性能基准测试（可充分消化 `$300` 一次性赠金）。 |
| `WOW_GCP_CACHE_WARM_ENABLED` | `true` | 开启 `main` 分支合入后的共享 Gradle Build Cache 预热工作流（`.github/workflows/gcp-cache-warm.yml`）。 |
| `WOW_GRADLE_CACHE_URL` | `https://cache.你的域名/cache/` | 可选：供 GitHub-hosted 回退 Runner 读取的公网 HTTPS 只读缓存地址（GCP 内网 Runner 自动优先走 `$0` 流量的 `WOW_GRADLE_CACHE_INTERNAL_URL`）。 |

## 二、安全与合规保障

- **公开仓库 Fork PR 双重强隔离**：不仅 `ci.yml` 的 `scope` 阶段会将外部 Fork PR 路由回 `ubuntu-latest`，Cloud Run 调度器在签发任何 JIT Token 或创建 VM 之前也会先查询 `GET /repos/{owner}/{repo}/actions/runs/{run_id}`，凡 `head_repository` 不是 `Ahoo-Wang/Wow` 或校验失败（fail-closed）一律拒绝启动 VM；同时每台 VM 启动时均安装 `root` 只读的 `ACTIONS_RUNNER_HOOK_JOB_STARTED` 预检钩子（`/usr/local/libexec/wow-ci-job-guard.sh`），在任何用户步骤执行前校验 `GITHUB_REPOSITORY`、`GITHUB_EVENT_NAME`、`pull_request.head.repo.full_name` 以及写缓存机的精确 `GITHUB_REF`（`refs/heads/main`）与 `GITHUB_WORKFLOW_REF`，杜绝排队中的外部 Fork / 泛 `self-hosted` 任务抢占合法 VM。
- **单次有效阅后即焚**：每个 Job 通过 GitHub App 动态签发一次性 JIT Token（`--jitconfig`）。它不在任何 VM 元数据里：调度器把它放进只有自己能读的密钥（`wow-ci-jit-*`，无人领取则一小时后删除），凭该 VM 的 Compute Engine 身份令牌（Google 签名、受众、Runner 服务账号、实例名）在 `/registration` 上只交给该 VM 的 root 一次。Runner 服务账号没有 Secret Manager 权限。执行完毕立即关机；Cloud Run 仅在通过 GitHub Runner API 确认该 VM 已非 `busy` 后删除对应实例（并并行清扫 `TERMINATED` VM 与由 GCP `maxRunDuration` 自动删除兜底）。
- **最小权限 IAM**：Runner VM 只在两个拉取镜像仓库（`dockerhub-mirror`、`ghcr-mirror`）上有 `artifactregistry.reader`，在项目上没有任何角色（不持有 Compute、Logging、Secret Manager 或管理员权限）。调度器持有自定义角色 `wowCiDispatcher`（创建、列出、删除 VM 及创建所需的权限），绑定带条件，只作用于名为 `wow-ci-job-*` 的实例与磁盘，不能修改或删除缓存节点。Runner VM 不再把日志写入 Cloud Logging；启动脚本的输出仍在串口输出里。
- **严格遵守缓存隔离规则**：发布与文档部署类工作流（如 `Documentation Build and Deploy`）永远不注入任何缓存环境变量，且启动脚本在启动 `./run.sh` 前一律清理 `~/.gradle`（既避免普通 CI 任务因 `~/.gradle` 已存在而被 `gradle/actions/setup-gradle` 跳过缓存恢复，也隔离部署任务）；Build Cache 写端口（`8081`）仅对携带 `wow-ci-cache-writer` 网络标签且绑定独立 `gcp-c3d-16-cache-writer` 标签的实例放行，且调度器仅在通过 Runs API 校验为 `Ahoo-Wang/Wow` `main` 分支由 `push` / `schedule` / `workflow_dispatch` 触发的 `.github/workflows/gcp-cache-warm.yml` 时才签发。

## 三、完整部署步骤

### 1. GCP 与 GitHub 准备

1. **激活完整结算账号（保留 `$300` 赠金）**：如果结算账号仍处于 Free Trial 限制状态（单区域 8 vCPU 上限），在 GCP 控制台 **结算** 中点击**升级/激活完整账号**——剩余 `$300` 迎新赠金会完整保留并优先抵扣（注意其 90 天有效期），同时解除 8 vCPU 限制。
2. **提升 `us-central1` 配额**：在 **IAM 和管理 -> 配额** 中，将 `us-central1` 的 `PREEMPTIBLE_CPUS` 和 `C3D_CPUS` 免费申请提升至 `64` 或 `128`。
3. **创建 GitHub App** 并安装到 `Ahoo-Wang/Wow`，仅授予最小仓库权限：
   - **Actions**: Read-only（用于开启 `Workflow job` 事件订阅）
   - **Administration**: Read and write（用于签发一次性 JIT Runner Token）
   - **Variables**: Read and write（用于预算熔断自动关闭 GCP Runner 变量）
   - 订阅 Webhook 事件：**Workflow job**（`workflow_job`）

### 2. 构建并推送 Cloud Run 调度器镜像

```bash
export PROJECT_ID="你的-gcp-project-id"
export REGION="us-central1"

gcloud services enable artifactregistry.googleapis.com cloudbuild.googleapis.com --project="$PROJECT_ID"
gcloud artifacts repositories create wow-ci-tools \
  --repository-format=docker --location="$REGION" --project="$PROJECT_ID" || true

gcloud builds submit .github/gcp-ci/dispatcher \
  --project="$PROJECT_ID" \
  --tag="${REGION}-docker.pkg.dev/${PROJECT_ID}/wow-ci-tools/dispatcher:v1"
```

### 3. 一键 Terraform 部署全部基础设施

```bash
cd .github/gcp-ci/terraform
cp terraform.tfvars.example terraform.tfvars
# 编辑 terraform.tfvars：填入 project_id、billing_account_id、github_app_id、github_app_installation_id、dispatcher_image

terraform init
terraform apply
```

写入 Secret Manager 密钥（与 GitHub App 配置保持一致）：

```bash
# 生成 Webhook Secret（将同一串填进 GitHub App 的 Webhook Secret）
openssl rand -hex 32 | gcloud secrets versions add wow-ci-github-webhook-secret \
  --data-file=- --project="$PROJECT_ID"

# 上传 GitHub App 私钥 PEM 文件
gcloud secrets versions add wow-ci-github-app-private-key \
  --data-file=/path/to/github-app.private-key.pem --project="$PROJECT_ID"
```

将 `terraform output -raw webhook_url` 输出的地址填入 GitHub App 的 **Webhook URL**。

### 4. 构建 Golden Runner 镜像

```bash
PROJECT_ID="$PROJECT_ID" REGION="$REGION" ZONE="${REGION}-a" \
  .github/gcp-ci/golden-image/build-image.sh
```

后续建议每月（或在重要 JDK / Testcontainers 版本升级后）执行一次，以刷新预装 JDK 与预拉取镜像。

> **从旧版 `/home/runner/actions-runner` 镜像升级的零停机发布顺序**：
> 1. 先部署新版 Cloud Run 调度器（启动脚本会优先检测 `/home/runner/run.sh`，在旧镜像上自动回退到 `/home/runner/actions-runner`，无中断过渡）。
> 2. 再运行 `build-image.sh` 重建 Golden Image；此后拉起的 VM 会自动切换到 `/home/runner` + `work_folder: 'work'`（`/home/runner/work/Wow/Wow` 与 `/home/runner/work/_temp`）。
> 3. 若需将调度器回滚到硬编码 `/home/runner/actions-runner` 的旧版本，请先将 Golden Image 镜像族回滚或弃用至旧版镜像。

### 5. 开启与一键回退

**开启满血加速：**

```bash
gh variable set WOW_GCP_RUNNER_HEAVY --body "gcp-c3d-16"
gh variable set WOW_GCP_RUNNER_MEDIUM --body "gcp-c3d-8"
gh variable set WOW_GCP_RUNNER_BENCH --body "gcp-c3d-8-ondemand"
gh variable set WOW_GCP_CACHE_WARM_ENABLED --body "true"
```

**随时关闭并 100% 回退到免费 `ubuntu-latest`：**

```bash
for v in WOW_GCP_RUNNER_HEAVY WOW_GCP_RUNNER_MEDIUM WOW_GCP_RUNNER_BENCH WOW_GCP_CACHE_WARM_ENABLED WOW_GRADLE_CACHE_URL; do
  gh variable delete "$v" || true
done
```
