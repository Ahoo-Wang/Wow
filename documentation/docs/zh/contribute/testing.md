---
title: 测试层次
description: Wow 自身测试的各个层次：单元、容器、契约和端到端，改动需要哪些，以及拉取请求要通过的 CI 关卡。
---

# 测试层次

Wow 的每个改动都附带测试，放在能覆盖改动内容的最窄层次上。JVM 测试使用 JUnit Jupiter、MockK 和 FluentAssert（`.assert()`，而不是 AssertJ 的 `assertThat()`）。

## 层次 {#the-layers}

| 层次 | 源码集 | 运行方式 | 需要 |
| --- | --- | --- | --- |
| 单元 | `src/test` | `<module>:test`，以及覆盖每个模块的 `:check` | JVM 之外什么都不需要 |
| 容器 | `src/integrationTest` | `<module>:integrationTest`，以及覆盖每个有这个源码集的模块的 `:integrationTest` | Docker，通过 Testcontainers |
| 契约 | 后端中继承 TCK spec 的容器测试 | 该后端的 `integrationTest` | Docker |
| 端到端 | `examples/eshop/e2e` | `:eshop-e2e:integrationTest` | Docker：PostgreSQL、Kafka、ClickHouse |

`:check` 运行每个单元测试、detekt、ABI 检查和 `:architecture:test`，但不运行容器测试。对存储适配器或消息代理的改动，要显式运行它所在模块的容器测试：

```bash
./gradlew :kernel:test
./gradlew :postgres:integrationTest --stacktrace
./gradlew :eshop-e2e:integrationTest --stacktrace
```

只有模块在 `build.gradle.kts` 中注册的层次，对它才存在。

## 领域测试 {#domain-tests}

领域用测试 DSL `:test-dsl`（制品 `wow-test`）测试：`aggregateSpec`、`sagaSpec` 以及投影和反应器的 spec，在内存存储上运行生成的模型：给定事件、一条命令，然后是期望的事件、拒绝或状态（[测试领域代码](../guide/testing)）。eShop 的 domain 模块是参照。没有模块设覆盖率下限：合并只看改动行的覆盖率。

## 契约测试套件 {#the-contract-suites}

后端实现 `:spi` 的端口，它的正确性由契约决定，而不是由它自己的测试决定。TCK 为每个端口提供至少一个抽象 spec：`:tck` 中的 `EventLogSpec`、`SnapshotStoreSpec`、`CheckpointStoreSpec`、`LeaseStoreSpec`、`FailureLedgerSpec`、`ReservationStoreSpec`、`TimerStoreSpec`、`SinkSpec` 和 `TopicTransportSpec`（还有 `FailureLedgerContextsSpec`、`FailureLedgerParkingSpec` 和 `ReservationHoldsSpec`），以及 `:query-tck` 中的 `QueryBackendSpec`、`EventQueryBackendSpec`、`DatasetQueryBackendSpec`、`AccessFilterSpec`、`DatasetAccessSpec`、`DatasetAccessSourcesSpec`、`QueryIndexManagementSpec` 和 `RemovedSnapshotTableSpec`。`StoreTck` 对整个存储运行所有存储端口的 spec，像宿主那样经由提供者打开存储。后端的容器测试为它提供的每种存储类型运行 `StoreTck`，并继承它实现的每个 spec，提供它自己的全新存储：PostgreSQL 和 MongoDB 运行七个存储 spec 以及快照与事件的查询 spec。`:tck-containers` 启动共享的容器，镜像版本固定。[编写后端](./backends)展示怎样做。

## 文档与脚本 {#documentation-and-scripts}

- 文档的检查在仓库根目录运行（`pnpm check:docs-layout && pnpm check:docs-samples && pnpm check:docs-consistency && pnpm check:docs-reference && pnpm check:hygiene`）：`.github/scripts/docs-layout.mjs`、`docs-samples.mjs`（让每个示例与其源码保持一致）、`docs-consistency.mjs`、`docs-reference.mjs`（校验自动生成的参考页与基准数据块）和 `repo-hygiene.mjs`。
- `pnpm --filter documentation docs:build` 构建站点，遇到死链时失败。
- 先 `pnpm --filter 'documentation^...' build`，再在 `documentation/` 里 `pnpm test`：构建站点与 Storybook，再运行站点的测试（`test/*.test.mjs`），其中包括编译 TypeScript 示例。
- `pnpm test:ci-scripts` 测试 CI 脚本本身，以及它们对工作流、标签和发布配置的约束；它作为 `ci.yml` 的 `ci-scripts` 作业在每个拉取请求上运行。
- `pnpm docs:reference` 重新生成来自代码的参考页面；对配置元数据、错误码或注解的改动要提交它的输出。

## CI 关卡 {#the-ci-gates}

`ci.yml` 在每个拉取请求上运行，按它改动的路径确定范围：只改文档或只改 TypeScript 的改动会跳过 JVM 作业。

- **JVM：** 分七个分片的 `:check`（`host`、`apps`、`runtime`、`gradle-plugin`、`compiler`、`manifest-tools` 与 `rest`，最后一个带发布检查），以及分五个分片的 `:integrationTest`。
- **TypeScript：** 静态检查、单元测试矩阵、包检查、Storybook 交互测试、eShop Web 应用和各个控制台。
- **文档：** 站点、它的布局和仓库卫生。
- **覆盖率：** `patch-coverage` 作业要求改动的主代码行至少 80% 被执行（`.github/scripts/patch-coverage.mjs`，即 Codecov 的 80% 目标、0% 阈值；仅部分分支命中的已执行行计为已覆盖），按这次运行自己的报告判定；异步的 `coverage` 作业负责上传到 Codecov，其状态只作参考。`main` 上的夜间运行在总体下降超过 0.5 个百分点或某个标志下降超过 1 个百分点时失败（`coverage-trend.mjs`）；一周前没有报告完整的夜间运行可比较时也失败。Codecov 尝试三次后（对当晚自身的报告则是 20 分钟等待结束时，此时连同当晚的总体覆盖率）仍未应答（5xx、429 或无应答）的总量会被指明并略过，其余总量照常判断；若没有任何总量可比较且其中有总量未获应答，运行失败。

`ci-gate` 是合并信号，分支保护要求它和 PR Safety：所有运行了的门禁作业都通过，并且在有覆盖率的拉取请求上 `patch-coverage` 作业的 patch 判定没有失败，它才通过（只作参考的 `coverage` 和 `coverage-trend` 作业在 `ci-gate` 之外）。在拉取请求和分支推送的 CI 运行中，失败的测试最多再运行两次，以显示它是否不稳定，但只有重试才通过的测试仍然会让构建失败：不稳定的测试要修复，而不是容忍。夜间和手动触发的运行（`workflow_dispatch`，包括 `mongo-cluster.yml`）会禁用 Gradle 测试重试，使并发或容器竞态在首次尝试即失败；任意 Gradle 运行也可以通过 `-Pwow.test.retry=false` 或 `WOW_TEST_NO_RETRY=true` 关闭重试。
