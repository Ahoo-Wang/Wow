---
title: 兼容性与版本
description: Wow 的 TypeScript 包支持哪些 Wow 服务端、Node.js、React、TypeScript 和 Fetcher 版本，以及怎样让它们的版本保持一致。
---

# 兼容性与版本

## 发布状态 {#release-status}

Wow 10 的包随每个 Wow 10 版本由 CI 发布，并带有 [npm provenance](https://docs.npmjs.com/generating-provenance-statements)。预发布版本发布到对应种类的 dist-tag：`alpha`、`beta`，候选版本为 `next`（`pnpm add @ahoo-wang/wow-client@alpha`）；`latest` 指向最新的稳定版本。

## Wow 服务端 {#wow-servers}

Wow 10 的包与 Wow 10 的服务通信，并从 Wow 10 的 Manifest 生成。路由、请求头、等待、problem 和查询语言都与 9.x 不同，所以 9.x 的服务需要 9.x 的包，前端要与它的服务一起迁移到 10（[从 9.x 迁移](../migrate/)）。

在 10 之内，使用与前端所调用的服务同一版本的包。较新的服务会增加它的 Manifest 所增加的东西：重新生成就能看到。注意：向 Manifest 新增类、聚合或上下文可能使已有生成类型改名（当内容不同的定义与之同简单名，或聚合占用了保留名时，两者都会加上限定），或把共用类型移入排序更靠前的上下文的 `types.ts`（并移出另一个上下文的 barrel），因此重新生成后请检查导入与类型名（[生成产物](../reference/typescript/wow-generator/generated-output#从-manifest)）。生成的类型没有指明的字段，仍然会出现在 JSON 中，类型会忽略它。

## 版本 {#versions}

这些包与 Kotlin 模块共用一个版本号，从同一个 tag 发布。从 10.0.0 起，稳定的声明只在主版本中改变或移除；次版本（`x.Y.0`）可以新增，可能改动[实验性](#experimental-declarations)的声明，也可能抬高 React 这类 [peer 依赖](#runtimes-and-peers)的最低版本；补丁版本（`x.y.Z`）不破坏任何东西。每个破坏都在[发布说明](https://github.com/Ahoo-Wang/Wow/releases)的 “Breaking” 下列出。

- **应用中的每个 Wow 包使用同一个版本。** `wow-react`、`wow-view-engine`、`wow-view-store` 和 `wow-ai-tools` 以 `~x.y.z` 把 `@ahoo-wang/wow-client` 作为 peer 依赖，`wow-generator` 把它作为可选的 peer 依赖（只用 OpenAPI 的项目不必安装它），所以它们的次版本不同时，包管理器会发出警告。
- **用同一版本的生成器生成**，即与生成代码所编译依赖的 `wow-client` 相同的版本。

### 版本范围 {#version-ranges}

让 Wow 的包停在同一个次版本上：它们以 `~x.y.z` 互为 peer 依赖，而次版本可能改动[实验性声明](#experimental-declarations)。`pnpm add` 和 `npm install` 默认保存插入符范围（`^x.y.z`），这会让之后的安装在没有任何人决定的情况下拿到某个包的下一个次版本。改为保存波浪号范围，它只接受同一个次版本的补丁。pnpm 从 `pnpm-workspace.yaml` 读取这个设置：

```yaml
savePrefix: '~'
```

npm 从项目的 `.npmrc` 读取：

```ini
save-prefix=~
```

或者固定确切版本：

```bash
pnpm add --save-exact @ahoo-wang/wow-client
pnpm add -D --save-exact @ahoo-wang/wow-generator
```

有意地迁移到下一个次版本，所有 Wow 包一起，在读过它发布说明中的 “Breaking” 部分之后。Fetcher 的 peer 依赖遵循语义化版本，所以插入符范围适合它们：打开波浪号设置时，用显式的范围添加它们（`pnpm add @ahoo-wang/fetcher@^<version>`）。

如果你发布用 `wow-generator` 构建的共享客户端库，不要在 `peerDependencies` 中固定 `@ahoo-wang/wow-client` 的精确版本：改为声明次版本兼容范围——预发布期间用 `>=10.0.0-rc.37 <10.1.0`，10.0.0 GA 后用 `~10.0.0`——并避免使用 `^10.0.0`（它会接受与生成你的客户端时不同的次版本）。仅在 `devDependencies` 中固定 `@ahoo-wang/wow-generator` 和 `@ahoo-wang/wow-client` 的精确版本，既保证客户端库自身的构建可复现，又让消费它的各个前端应用在同一个次版本线内升级预发布或补丁版本时不出现 unmet peer 依赖警告（[将生成的客户端打包为共享库](./generate#packaging-generated-clients-as-a-library)）。

### 在多文件仓库中升级 {#upgrading-across-a-repository}

- **pnpm `minimumReleaseAge`**：启用了 pnpm `minimumReleaseAge` 供应链延迟的工作区，如果按精确预发布版本号字符串填写例外，安装刚发布的 Wow 新版本时会被拒绝。改为在 `pnpm-workspace.yaml` 中按作用域排除 `@ahoo-wang/*`：

  ```yaml
  minimumReleaseAge: 1440
  minimumReleaseAgeExclude:
    - '@ahoo-wang/*'
  ```

- **版本固定清单**：在同时包含 JVM 服务和 TypeScript 客户端的仓库中，同步更新以下四处 Wow 版本：
  1. Gradle 版本目录（`gradle/libs.versions.toml` —— Wow 插件、BOM 与模块）。
  2. TypeScript 清单（`package.json` / `client/package.json` —— `@ahoo-wang/wow-*`，共享客户端库的 `peerDependencies` 保持次版本兼容范围）。
  3. 工作区配置（`pnpm-workspace.yaml` —— 使用了 `catalog` 时的条目，以及按作用域配置的 `minimumReleaseAgeExclude`）。
  4. Helm chart 部署命令（`oci://ghcr.io/ahoo-wang/wow-service --version <wow-version>` 以及总 chart 的 `Chart.yaml` 依赖）。
- **生成客户端漂移检查**：升级版本后，使用 `--strict` 重新生成或在 CI 中运行 `wow-generator generate --check`（[让客户端保持同步](./generate#keep-the-clients-in-step)），确认已提交的客户端与服务的 Manifest 基线逐字节一致。

### 实验性声明 {#experimental-declarations}

实验性的 TypeScript 声明在 TSDoc 中带有 `@experimental`（与 Kotlin 的 `@ExperimentalWowApi` 相对应，见 [API 级别](../reference/api-levels#experimental-declarations)），编辑器悬停时会显示。10.0 API 的冻结不覆盖它们：10.x 的次版本可能改动或移除其中的声明，并在发布说明中写明。

在 10.0.0 中，`@ahoo-wang/wow-client`（除 `/spi` 外的全部入口，包括聚合协议、数据集查询与操作以及查询 schema 类型）、`@ahoo-wang/wow-view-store`、`@ahoo-wang/wow-generator` 生成的代码、视图定义以及 `@ahoo-wang/wow-view-engine` 正在使用的导出（连同它们带出的类型与 `--fve-*` 主题变量）已冻结。`@ahoo-wang/wow-react`、`@ahoo-wang/wow-ai-tools`（全部四个入口）、`@ahoo-wang/wow-generator` 的编程入口、`@ahoo-wang/wow-view-engine/spi`（不含同时从根入口导出的 `MetricFunction` 与 `NewFilter`）、`@ahoo-wang/wow-view-engine/react/surface-host`（全部 19 个导出，`/react` 也重新导出它们）以及 `@ahoo-wang/wow-view-engine` 其余未冻结的导出（包括未使用的 `/testing` 导出）均带有 `@experimental` 标记，`@ahoo-wang/wow-client/spi`（各 Wow 包共用的 Manifest schema 与字段查找辅助函数）也全部如此。

已保存的分析视图（视图存储中的 `AnalysisViewConfig`）直接持久化了聚合协议的线缆名称与结构；打开视图时 `validateAnalysis` 会校验存储配置，拒绝不符合当前协议的形状。

视图引擎里，宿主按名字而不是按类型读取的东西同样是实验性的：消息键（`MessageKey`、`MessageOverrides`）、issue code（`Issue.code`），以及图表所画的数据（`ChartData`、它的各个成员与 `AnalysisProjection.chart`）。它们外面的类型仍然冻结：`ViewMessages`、`Issue`、`AnalysisProjection`、`RecordData` 与各个运行时。所以改写措辞时写 `satisfies MessageOverrides`，键一变构建就会失败；按 issue code 分支时留一条兜底。

存储的视图，或以 JSON 保存的视图定义，可以在 `requires` 里写出读取它的一方必须理解的功能。10.0.0 不写任何名字，也不认识任何名字。一个版本遇到不认识的名字，或读不懂的 `requires`，会在读取其余部分之前整个拒绝它：视图打开时带着 `config.requires.unsupported` 或 `config.requires.invalid`，不发查询，也不能被覆盖保存；需要它的面板单独停用，仪表盘的其余部分照常运行；定义不可用（`definition.requires.unsupported`、`definition.requires.invalid`）。存储的内容保持原样。这样，以后的 10.x 可以给已存储的成员新的含义，而旧版本不会按旧的含义去读它。

下面的列表由各包的源码生成，附上导入每个声明的入口：

<!-- experimental:begin -->
<!-- 由 .github/scripts/docs-reference.mjs 依据各包的源码生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

| 声明 | 种类 | 入口 |
| --- | --- | --- |
| `asksForApproval` | function | `@ahoo-wang/wow-ai-tools` |
| `CommandFormOpener` | interface | `@ahoo-wang/wow-ai-tools` |
| `CommandFormOpenInput` | interface | `@ahoo-wang/wow-ai-tools` |
| `CommandFormOpenResult` | type | `@ahoo-wang/wow-ai-tools` |
| `computeStableFingerprint` | function | `@ahoo-wang/wow-ai-tools` |
| `confirmationBodyBound` | function | `@ahoo-wang/wow-ai-tools` |
| `ConfirmationSnapshotStore` | class | `@ahoo-wang/wow-ai-tools` |
| `ConfirmationSnapshotStoreOptions` | interface | `@ahoo-wang/wow-ai-tools` |
| `DEFAULT_MAX_CONFIRMATION_BODY_BYTES` | const | `@ahoo-wang/wow-ai-tools` |
| `DEFAULT_MAX_OUTPUT_BYTES` | const | `@ahoo-wang/wow-ai-tools` |
| `DEFAULT_MAX_SNAPSHOTS` | const | `@ahoo-wang/wow-ai-tools` |
| `DEFAULT_SNAPSHOT_TTL_MS` | const | `@ahoo-wang/wow-ai-tools` |
| `formatWowToolError` | function | `@ahoo-wang/wow-ai-tools` |
| `FormatWowToolErrorOptions` | interface | `@ahoo-wang/wow-ai-tools` |
| `inspectWowToolResult` | function | `@ahoo-wang/wow-ai-tools` |
| `isSensitiveFieldName` | function | `@ahoo-wang/wow-ai-tools` |
| `jsonByteLength` | function | `@ahoo-wang/wow-ai-tools` |
| `REDACTED_VALUE` | const | `@ahoo-wang/wow-ai-tools` |
| `redactSensitiveValues` | function | `@ahoo-wang/wow-ai-tools` |
| `RedactSensitiveValuesOptions` | interface | `@ahoo-wang/wow-ai-tools` |
| `resolveToolRisk` | function | `@ahoo-wang/wow-ai-tools` |
| `runWowToolWithApproval` | function | `@ahoo-wang/wow-ai-tools` |
| `snapshotKeyOf` | function | `@ahoo-wang/wow-ai-tools` |
| `stableFingerprint` | function | `@ahoo-wang/wow-ai-tools` |
| `ToolApprovalDecision` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolApprovalMode` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolApprovalOutcome` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolApprovalPolicy` | interface | `@ahoo-wang/wow-ai-tools` |
| `ToolApprovalRequest` | interface | `@ahoo-wang/wow-ai-tools` |
| `ToolApprovalRunResult` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolCallContext` | interface | `@ahoo-wang/wow-ai-tools` |
| `ToolConfirmationLine` | interface | `@ahoo-wang/wow-ai-tools` |
| `ToolConfirmationPrompt` | interface | `@ahoo-wang/wow-ai-tools` |
| `ToolConfirmDecision` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolJsonArray` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolJsonObject` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolJsonValue` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolPrecheckContext` | interface | `@ahoo-wang/wow-ai-tools` |
| `ToolProfile` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolRisk` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolSafety` | type | `@ahoo-wang/wow-ai-tools` |
| `ToolSchemaObject` | type | `@ahoo-wang/wow-ai-tools` |
| `toToolJsonValue` | function | `@ahoo-wang/wow-ai-tools` |
| `utf8ByteLength` | function | `@ahoo-wang/wow-ai-tools` |
| `visibleText` | function | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogDescribeCommandInput` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogDescribeModelInput` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogListInput` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogListRoutesInput` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogModelKind` | type | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogProvider` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowCatalogScope` | type | `@ahoo-wang/wow-ai-tools` |
| `WowTool` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowToolDomain` | type | `@ahoo-wang/wow-ai-tools` |
| `WowToolErrorCode` | type | `@ahoo-wang/wow-ai-tools` |
| `WowToolObservation` | interface | `@ahoo-wang/wow-ai-tools` |
| `WowToolObserver` | type | `@ahoo-wang/wow-ai-tools` |
| `WowToolResultInspection` | type | `@ahoo-wang/wow-ai-tools` |
| `createWowCatalogProvider` | function | `@ahoo-wang/wow-ai-tools/client` |
| `createWowClientTools` | function | `@ahoo-wang/wow-ai-tools/client` |
| `CreateWowClientToolsOptions` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowAggregateOutput` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCatalogAccessSubject` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCatalogDegradedItem` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCatalogProviderOptions` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCommandExecuteOutput` | type | `@ahoo-wang/wow-ai-tools/client` |
| `WowCommandExecutionContext` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCommandPolicy` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowModelTarget` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowQueryLimits` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowQueryMode` | type | `@ahoo-wang/wow-ai-tools/client` |
| `WowQueryOutput` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowRoutePolicy` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowServiceEndpoint` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowServiceRouteOutput` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowToolErrorOutput` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowVisualSuggestion` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `AnalysisSurfaceBinding` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `createViewToolRegistry` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `CreateViewToolRegistryOptions` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `DashboardSurfaceBinding` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormFieldConstraints` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormFieldDescriptor` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormFieldOption` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormFieldType` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `FormMode` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `FormOptionCandidate` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormOptionSearchResult` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormPrefillOptions` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormPrefillPatch` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormPrefillResult` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormRegistrationEntry` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormRiskLevel` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `FormSnapshot` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `FormSubmitResult` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `FormToolHandle` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `HostDatasetList` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `HostDatasetSummary` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `PendingActionFormOptions` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `RecordDetailBridge` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `RecordDetailBridgeHandle` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `RecordDetailReport` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `RecordDetailStatus` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `RecordSurfaceBinding` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `RegistryResolveResult` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `ReportRecordDetail` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceBindingBase` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceCapabilitiesOverlay` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceKind` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceRegistrationEntry` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceResolveResult` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceRole` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `SurfaceToolBinding` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `ToolHostContext` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `ToolRegistryContext` | const | `@ahoo-wang/wow-ai-tools/registry` |
| `ToolRegistryProvider` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `ToolRegistryProviderProps` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `ToolSurfaceScope` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `ToolSurfaceScopeProps` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `useAttachSurfaceCapabilities` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useRecordDetailBridge` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useRegisterForm` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useRegisterPendingActionForm` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useRegisterSurface` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useReportRecordDetail` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useScopedToolRegistry` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `useToolRegistry` | function | `@ahoo-wang/wow-ai-tools/registry` |
| `ViewToolRegistry` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchActionDescriptor` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchActionPlace` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchActionProvider` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchActionRunInput` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchActionRunResult` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchActionTone` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchBulkActionSummary` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchExploreBridge` | interface | `@ahoo-wang/wow-ai-tools/registry` |
| `WorkbenchSwitchResult` | type | `@ahoo-wang/wow-ai-tools/registry` |
| `AnalysisInspectOutput` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `composeWowTools` | function | `@ahoo-wang/wow-ai-tools/view` |
| `ComposeWowToolsOptions` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `createViewEngineTools` | function | `@ahoo-wang/wow-ai-tools/view` |
| `CreateViewEngineToolsOptions` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `DashboardInspectOutput` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ExportCsvColumn` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ExportCsvHandler` | type | `@ahoo-wang/wow-ai-tools/view` |
| `ExportCsvPayload` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `FormSubmitPolicy` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `isWithheldToken` | function | `@ahoo-wang/wow-ai-tools/view` |
| `projectAnalysisView` | function | `@ahoo-wang/wow-ai-tools/view` |
| `projectDashboardView` | function | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedAnalysisElement` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedAnalysisView` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedDashboardFilter` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedDashboardView` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedRecordView` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedViewSnapshot` | type | `@ahoo-wang/wow-ai-tools/view` |
| `projectForAssistant` | function | `@ahoo-wang/wow-ai-tools/view` |
| `projectRecordView` | function | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectViewOptions` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `RecordInspectOutput` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `RecordInspectPaging` | type | `@ahoo-wang/wow-ai-tools/view` |
| `ViewActionPolicy` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ViewInspectBase` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ViewInspectOutput` | type | `@ahoo-wang/wow-ai-tools/view` |
| `ViewInspectTargetSummary` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ViewInspectViewEntry` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ViewManagePolicy` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `withheldSafeError` | function | `@ahoo-wang/wow-ai-tools/view` |
| `WithheldToken` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `Withholds` | type | `@ahoo-wang/wow-ai-tools/view` |
| `WithholdsPath` | type | `@ahoo-wang/wow-ai-tools/view` |
| `computedNames` | function | `@ahoo-wang/wow-client/spi` |
| `FieldLookup` | interface | `@ahoo-wang/wow-client/spi` |
| `fieldLookupOf` | function | `@ahoo-wang/wow-client/spi` |
| `isComputed` | function | `@ahoo-wang/wow-client/spi` |
| `isNullAlternative` | function | `@ahoo-wang/wow-client/spi` |
| `ManifestSchemaDefs` | type | `@ahoo-wang/wow-client/spi` |
| `ManifestSchemaObject` | type | `@ahoo-wang/wow-client/spi` |
| `ModelField` | interface | `@ahoo-wang/wow-client/spi` |
| `requiredInputNames` | function | `@ahoo-wang/wow-client/spi` |
| `resolveModelField` | function | `@ahoo-wang/wow-client/spi` |
| `schemaPartsOf` | function | `@ahoo-wang/wow-client/spi` |
| `ApiClientConfiguration` | interface | `@ahoo-wang/wow-generator` |
| `CodeGenerator` | class | `@ahoo-wang/wow-generator` |
| `ConsoleLogger` | class | `@ahoo-wang/wow-generator` |
| `ConsoleLoggerOptions` | interface | `@ahoo-wang/wow-generator` |
| `DEFAULT_CONFIG_PATH` | const | `@ahoo-wang/wow-generator` |
| `EXIT_CODES` | const | `@ahoo-wang/wow-generator` |
| `GenerationResult` | interface | `@ahoo-wang/wow-generator` |
| `GeneratorConfiguration` | interface | `@ahoo-wang/wow-generator` |
| `GeneratorError` | class | `@ahoo-wang/wow-generator` |
| `GeneratorErrorKind` | type | `@ahoo-wang/wow-generator` |
| `GeneratorOptions` | interface | `@ahoo-wang/wow-generator` |
| `Logger` | interface | `@ahoo-wang/wow-generator` |
| `LogLevel` | type | `@ahoo-wang/wow-generator` |
| `SchemaDocs` | type | `@ahoo-wang/wow-generator` |
| `SilentLogger` | class | `@ahoo-wang/wow-generator` |
| `QueryExecutor` | type | `@ahoo-wang/wow-react` |
| `QueryHookOptions` | interface | `@ahoo-wang/wow-react` |
| `QueryHookReturn` | interface | `@ahoo-wang/wow-react` |
| `QueryStatus` | type | `@ahoo-wang/wow-react` |
| `StreamExecutor` | type | `@ahoo-wang/wow-react` |
| `useAggregateQuery` | function | `@ahoo-wang/wow-react` |
| `UseAggregateQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseAggregateQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `useCountQuery` | function | `@ahoo-wang/wow-react` |
| `UseCountQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseCountQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `useCursorQuery` | function | `@ahoo-wang/wow-react` |
| `UseCursorQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseCursorQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `useDatasets` | function | `@ahoo-wang/wow-react` |
| `UseDatasetsOptions` | interface | `@ahoo-wang/wow-react` |
| `UseDatasetsReturn` | interface | `@ahoo-wang/wow-react` |
| `useListQuery` | function | `@ahoo-wang/wow-react` |
| `UseListQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseListQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `usePagedQuery` | function | `@ahoo-wang/wow-react` |
| `UsePagedQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UsePagedQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `useQueryDescriptor` | function | `@ahoo-wang/wow-react` |
| `UseQueryDescriptorOptions` | interface | `@ahoo-wang/wow-react` |
| `UseQueryDescriptorReturn` | interface | `@ahoo-wang/wow-react` |
| `useSingleQuery` | function | `@ahoo-wang/wow-react` |
| `UseSingleQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseSingleQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `useStreamQuery` | function | `@ahoo-wang/wow-react` |
| `UseStreamQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseStreamQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `ActionRefusal` | interface | `@ahoo-wang/wow-view-engine` |
| `ActionRow` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisLimitBounds` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisProjection.chart` | property | `@ahoo-wang/wow-view-engine` |
| `BoxplotData` | interface | `@ahoo-wang/wow-view-engine` |
| `BUILTIN_FIELD_KINDS` | const | `@ahoo-wang/wow-view-engine` |
| `builtinFieldKindRegistry` | const | `@ahoo-wang/wow-view-engine` |
| `CachedDatasetList` | interface | `@ahoo-wang/wow-view-engine` |
| `CalendarData` | interface | `@ahoo-wang/wow-view-engine` |
| `CandlestickData` | interface | `@ahoo-wang/wow-view-engine` |
| `CartesianData` | interface | `@ahoo-wang/wow-view-engine` |
| `CartesianData.splitOverlapping` | property | `@ahoo-wang/wow-view-engine` |
| `ChartData` | type | `@ahoo-wang/wow-view-engine` |
| `ChartFit` | interface | `@ahoo-wang/wow-view-engine` |
| `ChartUnfit` | type | `@ahoo-wang/wow-view-engine` |
| `ComparisonOperatorName` | type | `@ahoo-wang/wow-view-engine` |
| `compileAnalysis` | function | `@ahoo-wang/wow-view-engine` |
| `CompileAnalysisOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `compileFilter` | function | `@ahoo-wang/wow-view-engine` |
| `compileRecord` | function | `@ahoo-wang/wow-view-engine` |
| `CompileRecordOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `ConflictingState` | interface | `@ahoo-wang/wow-view-engine` |
| `createFieldKindRegistry` | function | `@ahoo-wang/wow-view-engine` |
| `crossDatasetDrillConditions` | function | `@ahoo-wang/wow-view-engine` |
| `CrossDatasetDrillMatch` | interface | `@ahoo-wang/wow-view-engine` |
| `CrossDatasetDrillResult` | interface | `@ahoo-wang/wow-view-engine` |
| `CsvOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `DashboardValueSource` | type | `@ahoo-wang/wow-view-engine` |
| `DateTimePreset` | type | `@ahoo-wang/wow-view-engine` |
| `DEFAULT_RUNTIME_LIMITS` | const | `@ahoo-wang/wow-view-engine` |
| `defaultAnalysisConfig` | function | `@ahoo-wang/wow-view-engine` |
| `defaultRecordConfig` | function | `@ahoo-wang/wow-view-engine` |
| `defaultRuntimeEnvironment` | function | `@ahoo-wang/wow-view-engine` |
| `defineDataset` | function | `@ahoo-wang/wow-view-engine` |
| `defineView` | function | `@ahoo-wang/wow-view-engine` |
| `DefineViewOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `DefineViewSpec` | interface | `@ahoo-wang/wow-view-engine` |
| `DefinitionLookup` | type | `@ahoo-wang/wow-view-engine` |
| `DefinitionNarrowing.nonNull` | property | `@ahoo-wang/wow-view-engine` |
| `DefinitionNarrowing.presenceDenied` | property | `@ahoo-wang/wow-view-engine` |
| `DefinitionNarrowing.withheld` | property | `@ahoo-wang/wow-view-engine` |
| `DrillContext` | interface | `@ahoo-wang/wow-view-engine` |
| `Dropped` | interface | `@ahoo-wang/wow-view-engine` |
| `emptyPreferences` | function | `@ahoo-wang/wow-view-engine` |
| `EnumLabelExtractor` | type | `@ahoo-wang/wow-view-engine` |
| `enumOptionsFromDescriptor` | function | `@ahoo-wang/wow-view-engine` |
| `EnumOptionsFromDescriptorOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `ExportCancelledError` | class | `@ahoo-wang/wow-view-engine` |
| `ExportColumn` | interface | `@ahoo-wang/wow-view-engine` |
| `ExportFormat` | type | `@ahoo-wang/wow-view-engine` |
| `FilterCompileContext` | interface | `@ahoo-wang/wow-view-engine` |
| `FilterPath` | type | `@ahoo-wang/wow-view-engine` |
| `FunnelData` | interface | `@ahoo-wang/wow-view-engine` |
| `GaugeData` | interface | `@ahoo-wang/wow-view-engine` |
| `hasAsked` | function | `@ahoo-wang/wow-view-engine` |
| `hasResult` | function | `@ahoo-wang/wow-view-engine` |
| `HavingOperator` | type | `@ahoo-wang/wow-view-engine` |
| `HavingRow` | interface | `@ahoo-wang/wow-view-engine` |
| `HeatmapData` | interface | `@ahoo-wang/wow-view-engine` |
| `HierarchyData` | interface | `@ahoo-wang/wow-view-engine` |
| `HttpFetcherLike` | interface | `@ahoo-wang/wow-view-engine` |
| `HttpResponseLike` | interface | `@ahoo-wang/wow-view-engine` |
| `invalidateDatasetDirectoryCache` | function | `@ahoo-wang/wow-view-engine` |
| `isActionInputError` | function | `@ahoo-wang/wow-view-engine` |
| `isBlankFilter` | function | `@ahoo-wang/wow-view-engine` |
| `isExportCancelledError` | function | `@ahoo-wang/wow-view-engine` |
| `isRecordRuntime` | function | `@ahoo-wang/wow-view-engine` |
| `isReferenceLabelTimeoutError` | function | `@ahoo-wang/wow-view-engine` |
| `issue` | function | `@ahoo-wang/wow-view-engine` |
| `Issue.code` | property | `@ahoo-wang/wow-view-engine` |
| `isViewCommandError` | function | `@ahoo-wang/wow-view-engine` |
| `isViewStoreError` | function | `@ahoo-wang/wow-view-engine` |
| `isViewWriteError` | function | `@ahoo-wang/wow-view-engine` |
| `listDatasetsCached` | function | `@ahoo-wang/wow-view-engine` |
| `localViewStore` | function | `@ahoo-wang/wow-view-engine` |
| `LocalViewStore` | interface | `@ahoo-wang/wow-view-engine` |
| `LocalViewStoreOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `MapData` | interface | `@ahoo-wang/wow-view-engine` |
| `MAX_VIEW_CONFIG_BYTES` | const | `@ahoo-wang/wow-view-engine` |
| `MAX_VIEW_TITLE_LENGTH` | const | `@ahoo-wang/wow-view-engine` |
| `MetricCardData` | interface | `@ahoo-wang/wow-view-engine` |
| `MetricMove` | interface | `@ahoo-wang/wow-view-engine` |
| `MetricMoveStop` | interface | `@ahoo-wang/wow-view-engine` |
| `PanelDefinition` | interface | `@ahoo-wang/wow-view-engine` |
| `PanelReference` | interface | `@ahoo-wang/wow-view-engine` |
| `PanelReferences` | type | `@ahoo-wang/wow-view-engine` |
| `ParallelData` | interface | `@ahoo-wang/wow-view-engine` |
| `Picked` | type | `@ahoo-wang/wow-view-engine` |
| `PieData` | interface | `@ahoo-wang/wow-view-engine` |
| `probeRemoteViewStoreCapabilities` | function | `@ahoo-wang/wow-view-engine` |
| `projectAnalysis` | function | `@ahoo-wang/wow-view-engine` |
| `ProjectAnalysisOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `projectRecord` | function | `@ahoo-wang/wow-view-engine` |
| `ProjectRecordOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `RadarData` | interface | `@ahoo-wang/wow-view-engine` |
| `ReferenceFilterValue` | interface | `@ahoo-wang/wow-view-engine` |
| `ReferenceItem` | interface | `@ahoo-wang/wow-view-engine` |
| `ReferenceLabelTimeoutError` | class | `@ahoo-wang/wow-view-engine` |
| `RefusalGroup` | interface | `@ahoo-wang/wow-view-engine` |
| `RelativeDateDirection` | type | `@ahoo-wang/wow-view-engine` |
| `RelativeDateUnit` | type | `@ahoo-wang/wow-view-engine` |
| `resolveDatasetEntry` | function | `@ahoo-wang/wow-view-engine` |
| `sameEntityReference` | function | `@ahoo-wang/wow-view-engine` |
| `SankeyData` | interface | `@ahoo-wang/wow-view-engine` |
| `ScatterData` | interface | `@ahoo-wang/wow-view-engine` |
| `scopedSource` | function | `@ahoo-wang/wow-view-engine` |
| `serializeCsv` | function | `@ahoo-wang/wow-view-engine` |
| `ShapeContext` | interface | `@ahoo-wang/wow-view-engine` |
| `snapshotSource` | function | `@ahoo-wang/wow-view-engine` |
| `SnapshotSourceOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `SourceScope` | type | `@ahoo-wang/wow-view-engine` |
| `SynthesizeDatasetViewsOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `synthesizeDefaultDatasetViews` | function | `@ahoo-wang/wow-view-engine` |
| `TEMPORAL_FIELD_KIND_IDS` | const | `@ahoo-wang/wow-view-engine` |
| `textKeyOf` | function | `@ahoo-wang/wow-view-engine` |
| `ThemeRiverData` | interface | `@ahoo-wang/wow-view-engine` |
| `TreemapData` | interface | `@ahoo-wang/wow-view-engine` |
| `validateAnalysis` | function | `@ahoo-wang/wow-view-engine` |
| `ValidateAnalysisOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `validateDashboard` | function | `@ahoo-wang/wow-view-engine` |
| `ValidateDashboardOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `validateDefinition` | function | `@ahoo-wang/wow-view-engine` |
| `ValidateDefinitionOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `validateFilter` | function | `@ahoo-wang/wow-view-engine` |
| `ValidateFilterOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `validateRecord` | function | `@ahoo-wang/wow-view-engine` |
| `ValidateRecordOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `VIEW_STORE_ERROR_CODES` | const | `@ahoo-wang/wow-view-engine` |
| `ViewBundleImportOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `ViewBundleImportResult` | interface | `@ahoo-wang/wow-view-engine` |
| `ViewCommandError` | class | `@ahoo-wang/wow-view-engine` |
| `viewPermissionsFromCapabilities` | function | `@ahoo-wang/wow-view-engine` |
| `ViewRouteOf` | type | `@ahoo-wang/wow-view-engine` |
| `ViewStoreError` | class | `@ahoo-wang/wow-view-engine` |
| `ViewStoreErrorCode` | type | `@ahoo-wang/wow-view-engine` |
| `ViewWriteError` | class | `@ahoo-wang/wow-view-engine` |
| `WaterfallData` | interface | `@ahoo-wang/wow-view-engine` |
| `withFieldKinds` | function | `@ahoo-wang/wow-view-engine` |
| `withText` | function | `@ahoo-wang/wow-view-engine` |
| `WriteAction` | type | `@ahoo-wang/wow-view-engine` |
| `ActionFailureContext` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ActionRunner` | interface | `@ahoo-wang/wow-view-engine/react` |
| `AnalysisEditorController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `AnalysisFieldOption` | interface | `@ahoo-wang/wow-view-engine/react` |
| `AnalysisResultController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `AnalysisResultInput` | type | `@ahoo-wang/wow-view-engine/react` |
| `AnalysisResultOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `BulkActionView` | interface | `@ahoo-wang/wow-view-engine/react` |
| `BulkFailure` | interface | `@ahoo-wang/wow-view-engine/react` |
| `BulkOutcome` | interface | `@ahoo-wang/wow-view-engine/react` |
| `BulkProgress` | interface | `@ahoo-wang/wow-view-engine/react` |
| `BulkRunning` | interface | `@ahoo-wang/wow-view-engine/react` |
| `BulkSelection` | interface | `@ahoo-wang/wow-view-engine/react` |
| `DashboardChoice` | interface | `@ahoo-wang/wow-view-engine/react` |
| `DashboardController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `DashboardListing` | interface | `@ahoo-wang/wow-view-engine/react` |
| `DashboardOpening` | type | `@ahoo-wang/wow-view-engine/react` |
| `DashboardPanelView` | interface | `@ahoo-wang/wow-view-engine/react` |
| `documentVisibility` | function | `@ahoo-wang/wow-view-engine/react` |
| `DrillTarget` | interface | `@ahoo-wang/wow-view-engine/react` |
| `DropCause` | type | `@ahoo-wang/wow-view-engine/react` |
| `DropNotice` | interface | `@ahoo-wang/wow-view-engine/react` |
| `FilterEditorController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `FilterTreeController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `FollowUp` | interface | `@ahoo-wang/wow-view-engine/react` |
| `FollowUpAction` | type | `@ahoo-wang/wow-view-engine/react` |
| `FollowUpGroup` | interface | `@ahoo-wang/wow-view-engine/react` |
| `FollowUpHost` | type | `@ahoo-wang/wow-view-engine/react` |
| `HeldView` | interface | `@ahoo-wang/wow-view-engine/react` |
| `isPreferencesUnread` | function | `@ahoo-wang/wow-view-engine/react` |
| `LeaveGuard` | interface | `@ahoo-wang/wow-view-engine/react` |
| `LeaveGuardOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `LeaveGuardState` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ManagedInstanceAbilities` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ManagedWording` | interface | `@ahoo-wang/wow-view-engine/react` |
| `MetricRemoval` | type | `@ahoo-wang/wow-view-engine/react` |
| `MountedAnalysisSurface` | interface | `@ahoo-wang/wow-view-engine/react` |
| `MountedDashboardSurface` | interface | `@ahoo-wang/wow-view-engine/react` |
| `MountedRecordSurface` | interface | `@ahoo-wang/wow-view-engine/react` |
| `MountedSurfaceBase` | interface | `@ahoo-wang/wow-view-engine/react` |
| `MountedViewSurface` | type | `@ahoo-wang/wow-view-engine/react` |
| `NewViewOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `OpenViewOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `OpenViewState` | interface | `@ahoo-wang/wow-view-engine/react` |
| `PendingAction` | interface | `@ahoo-wang/wow-view-engine/react` |
| `PendingFieldOptions` | type | `@ahoo-wang/wow-view-engine/react` |
| `PreferencesUnread` | class | `@ahoo-wang/wow-view-engine/react` |
| `QuestionEditing` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordActionsController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordActionsOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordActionTable` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordExportController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordExportExtents` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordExportOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordExportOutcome` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordExportProgress` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordExportTable` | type | `@ahoo-wang/wow-view-engine/react` |
| `RecordKanbanController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecordTableController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RecoveredWrite` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RefreshController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `RowActionView` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SaveAbilities` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SaveCommands` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SaveCommandState` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SettledWrite` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SnapshotOf` | type | `@ahoo-wang/wow-view-engine/react` |
| `SplitOption` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceDetailBridge` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceExploreBridge` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceHostContextData` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceHostDatasetList` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceHostDatasetSummary` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceHostRole` | type | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceScope` | function | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceScopeProps` | interface | `@ahoo-wang/wow-view-engine/react` |
| `SurfaceSwitchResult` | type | `@ahoo-wang/wow-view-engine/react` |
| `ToggleSelectionOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ToggleSortOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `useAnalysisEditor` | function | `@ahoo-wang/wow-view-engine/react` |
| `useAnalysisResult` | function | `@ahoo-wang/wow-view-engine/react` |
| `useCreateViewEngine` | function | `@ahoo-wang/wow-view-engine/react` |
| `useDashboard` | function | `@ahoo-wang/wow-view-engine/react` |
| `useEngine` | function | `@ahoo-wang/wow-view-engine/react` |
| `useFilterEditor` | function | `@ahoo-wang/wow-view-engine/react` |
| `useLeaveGuard` | function | `@ahoo-wang/wow-view-engine/react` |
| `useOpenView` | function | `@ahoo-wang/wow-view-engine/react` |
| `useRecordActions` | function | `@ahoo-wang/wow-view-engine/react` |
| `useRecordExport` | function | `@ahoo-wang/wow-view-engine/react` |
| `useRecordKanban` | function | `@ahoo-wang/wow-view-engine/react` |
| `useRecordTable` | function | `@ahoo-wang/wow-view-engine/react` |
| `useRegisterMountedActionController` | function | `@ahoo-wang/wow-view-engine/react` |
| `useRegisterMountedSurface` | function | `@ahoo-wang/wow-view-engine/react` |
| `useSaveCommands` | function | `@ahoo-wang/wow-view-engine/react` |
| `useSurfaceHost` | function | `@ahoo-wang/wow-view-engine/react` |
| `useViewList` | function | `@ahoo-wang/wow-view-engine/react` |
| `UseViewListOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `useViewManager` | function | `@ahoo-wang/wow-view-engine/react` |
| `useViewRuntime` | function | `@ahoo-wang/wow-view-engine/react` |
| `useWorkbench` | function | `@ahoo-wang/wow-view-engine/react` |
| `ViewListPreferences` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewListRefreshOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewListState` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewManagerAbilities` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewManagerController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewManagerOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewOrigin` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewRuntimeStore` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewSurfaceHost` | interface | `@ahoo-wang/wow-view-engine/react` |
| `ViewSurfaceHostContext` | const | `@ahoo-wang/wow-view-engine/react` |
| `WorkbenchController` | interface | `@ahoo-wang/wow-view-engine/react` |
| `WorkbenchOptions` | interface | `@ahoo-wang/wow-view-engine/react` |
| `AbsoluteDateTimeValue` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `ActionChoice` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `actionsOver` | function | `@ahoo-wang/wow-view-engine/spi` |
| `ActionSplit` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `actionState` | function | `@ahoo-wang/wow-view-engine/spi` |
| `ActionState` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `addFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `analysisCellValue` | function | `@ahoo-wang/wow-view-engine/spi` |
| `analysisScope` | function | `@ahoo-wang/wow-view-engine/spi` |
| `AnalysisScope` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `AnalysisScopeElement` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `asksFirst` | function | `@ahoo-wang/wow-view-engine/spi` |
| `asksForWhole` | function | `@ahoo-wang/wow-view-engine/spi` |
| `bindingsOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `bindPanel` | function | `@ahoo-wang/wow-view-engine/spi` |
| `boardFindings` | function | `@ahoo-wang/wow-view-engine/spi` |
| `boardWidth` | function | `@ahoo-wang/wow-view-engine/spi` |
| `callerStays` | function | `@ahoo-wang/wow-view-engine/spi` |
| `canonicalFieldPath` | function | `@ahoo-wang/wow-view-engine/spi` |
| `CHART_FAMILY` | const | `@ahoo-wang/wow-view-engine/spi` |
| `CHART_TYPES` | const | `@ahoo-wang/wow-view-engine/spi` |
| `ChartFamily` | type | `@ahoo-wang/wow-view-engine/spi` |
| `ChartShape` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `choiceOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `CODE_REVISION` | const | `@ahoo-wang/wow-view-engine/spi` |
| `columnHidden` | function | `@ahoo-wang/wow-view-engine/spi` |
| `columnPinned` | function | `@ahoo-wang/wow-view-engine/spi` |
| `confirmOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `countLeaves` | function | `@ahoo-wang/wow-view-engine/spi` |
| `currencyPathOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `DASHBOARD_FILTER_TYPES` | const | `@ahoo-wang/wow-view-engine/spi` |
| `DASHBOARD_GRID_COLUMNS` | const | `@ahoo-wang/wow-view-engine/spi` |
| `DataPanelSource` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `DateInstant` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `DateTimeFilterValue` | type | `@ahoo-wang/wow-view-engine/spi` |
| `definitionInForce` | function | `@ahoo-wang/wow-view-engine/spi` |
| `definitionOnceDescribed` | function | `@ahoo-wang/wow-view-engine/spi` |
| `describeFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `DescribeFilterOptions` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `drawnResultIssues` | function | `@ahoo-wang/wow-view-engine/spi` |
| `DrilledGroup` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `drillFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `drillGap` | function | `@ahoo-wang/wow-view-engine/spi` |
| `DrillGap` | type | `@ahoo-wang/wow-view-engine/spi` |
| `drillGroups` | function | `@ahoo-wang/wow-view-engine/spi` |
| `drillRecordConditions` | function | `@ahoo-wang/wow-view-engine/spi` |
| `drillSpan` | function | `@ahoo-wang/wow-view-engine/spi` |
| `epochUnitOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `expressionFieldsOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `FileColumn` | type | `@ahoo-wang/wow-view-engine/spi` |
| `filtersOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `filterTypeOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `fitCharts` | function | `@ahoo-wang/wow-view-engine/spi` |
| `fitChartSlots` | function | `@ahoo-wang/wow-view-engine/spi` |
| `focusOn` | function | `@ahoo-wang/wow-view-engine/spi` |
| `foldsSplit` | function | `@ahoo-wang/wow-view-engine/spi` |
| `groupFieldsOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `groupFor` | function | `@ahoo-wang/wow-view-engine/spi` |
| `hiddenMetrics` | function | `@ahoo-wang/wow-view-engine/spi` |
| `initialInput` | function | `@ahoo-wang/wow-view-engine/spi` |
| `instanceAbilities` | function | `@ahoo-wang/wow-view-engine/spi` |
| `InstanceAbilities` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `isBlankLeafValue` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isDateTimeFilterValue` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isEmptyFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isFilterGroup` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isFilterLeaf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isFilterNode` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isMaskedColumn` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isNamedError` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isPresenceOperator` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isReferenceFilterValue` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isSafeContentUrl` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isSimpleTree` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isViewPanel` | function | `@ahoo-wang/wow-view-engine/spi` |
| `isWithheldField` | function | `@ahoo-wang/wow-view-engine/spi` |
| `KernelContext` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `LedgerFeed` | class | `@ahoo-wang/wow-view-engine/spi` |
| `ledgerOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `limitBounds` | function | `@ahoo-wang/wow-view-engine/spi` |
| `mapFilterAcross` | function | `@ahoo-wang/wow-view-engine/spi` |
| `MappedFilter` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `MAX_HEADING_LENGTH` | const | `@ahoo-wang/wow-view-engine/spi` |
| `MAX_MARKDOWN_LENGTH` | const | `@ahoo-wang/wow-view-engine/spi` |
| `MAX_PANEL_LINKS` | const | `@ahoo-wang/wow-view-engine/spi` |
| `momentMetrics` | function | `@ahoo-wang/wow-view-engine/spi` |
| `movingWindow` | function | `@ahoo-wang/wow-view-engine/spi` |
| `offeredAt` | function | `@ahoo-wang/wow-view-engine/spi` |
| `operatorsOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `PanelFields` | type | `@ahoo-wang/wow-view-engine/spi` |
| `panelsOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `panelTab` | function | `@ahoo-wang/wow-view-engine/spi` |
| `PanelTime` | type | `@ahoo-wang/wow-view-engine/spi` |
| `parseCapabilities` | function | `@ahoo-wang/wow-view-engine/spi` |
| `plainFile` | function | `@ahoo-wang/wow-view-engine/spi` |
| `PlainFile` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `PlainReading` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `PresetDateTimeValue` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `QueryFailureReporter` | type | `@ahoo-wang/wow-view-engine/spi` |
| `QueryReadOperation` | type | `@ahoo-wang/wow-view-engine/spi` |
| `readInstant` | function | `@ahoo-wang/wow-view-engine/spi` |
| `RecordSource` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `refusalsByReason` | function | `@ahoo-wang/wow-view-engine/spi` |
| `RelativeDateTimeValue` | interface | `@ahoo-wang/wow-view-engine/spi` |
| `removeFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `removePanel` | function | `@ahoo-wang/wow-view-engine/spi` |
| `removeTab` | function | `@ahoo-wang/wow-view-engine/spi` |
| `replacePanelView` | function | `@ahoo-wang/wow-view-engine/spi` |
| `retypeFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `rootSearch` | function | `@ahoo-wang/wow-view-engine/spi` |
| `rowNameOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `runOne` | function | `@ahoo-wang/wow-view-engine/spi` |
| `sameCaller` | function | `@ahoo-wang/wow-view-engine/spi` |
| `say` | function | `@ahoo-wang/wow-view-engine/spi` |
| `scopeHandedOn` | function | `@ahoo-wang/wow-view-engine/spi` |
| `scopeRefusal` | function | `@ahoo-wang/wow-view-engine/spi` |
| `searchFieldOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `settleAction` | function | `@ahoo-wang/wow-view-engine/spi` |
| `SettledAction` | type | `@ahoo-wang/wow-view-engine/spi` |
| `SettledWriteOutcome` | type | `@ahoo-wang/wow-view-engine/spi` |
| `splitBy` | function | `@ahoo-wang/wow-view-engine/spi` |
| `splitFor` | function | `@ahoo-wang/wow-view-engine/spi` |
| `stageValue` | function | `@ahoo-wang/wow-view-engine/spi` |
| `stepValue` | function | `@ahoo-wang/wow-view-engine/spi` |
| `switchChartType` | function | `@ahoo-wang/wow-view-engine/spi` |
| `targetFieldOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `temporalOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `TextWords` | type | `@ahoo-wang/wow-view-engine/spi` |
| `timeFilterOf` | function | `@ahoo-wang/wow-view-engine/spi` |
| `unbindPanels` | function | `@ahoo-wang/wow-view-engine/spi` |
| `URL_PLACEHOLDER` | const | `@ahoo-wang/wow-view-engine/spi` |
| `validateDataConfig` | function | `@ahoo-wang/wow-view-engine/spi` |
| `validateKanban` | function | `@ahoo-wang/wow-view-engine/spi` |
| `valueCandidateField` | function | `@ahoo-wang/wow-view-engine/spi` |
| `withoutScopeModeWarning` | function | `@ahoo-wang/wow-view-engine/spi` |
| `withRootSearch` | function | `@ahoo-wang/wow-view-engine/spi` |
| `withScopeFilter` | function | `@ahoo-wang/wow-view-engine/spi` |
| `withTimeBindings` | function | `@ahoo-wang/wow-view-engine/spi` |
| `wordReferences` | function | `@ahoo-wang/wow-view-engine/spi` |
| `actionHarness` | function | `@ahoo-wang/wow-view-engine/testing` |
| `ActionHarness` | interface | `@ahoo-wang/wow-view-engine/testing` |
| `ActionHarnessOptions` | interface | `@ahoo-wang/wow-view-engine/testing` |
| `ActionRefusedError` | class | `@ahoo-wang/wow-view-engine/testing` |
| `Admissible` | type | `@ahoo-wang/wow-view-engine/testing` |
| `admit` | function | `@ahoo-wang/wow-view-engine/testing` |
| `AdmitFinding` | type | `@ahoo-wang/wow-view-engine/testing` |
| `AdmitOptions` | interface | `@ahoo-wang/wow-view-engine/testing` |
| `HarnessBulk` | interface | `@ahoo-wang/wow-view-engine/testing` |
| `HarnessField` | interface | `@ahoo-wang/wow-view-engine/testing` |
| `HarnessState` | interface | `@ahoo-wang/wow-view-engine/testing` |
| `matches` | function | `@ahoo-wang/wow-view-engine/testing` |
| `resolveNavigation` | function | `@ahoo-wang/wow-view-engine/testing` |
| `AlertTone` | type | `@ahoo-wang/wow-view-engine/ui` |
| `AnalysisChart` | function | `@ahoo-wang/wow-view-engine/ui` |
| `AnalysisChartProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `AnalysisTable` | function | `@ahoo-wang/wow-view-engine/ui` |
| `AnalysisTableProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `AppliedBar` | function | `@ahoo-wang/wow-view-engine/ui` |
| `AppliedBarProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `CellSurface` | type | `@ahoo-wang/wow-view-engine/ui` |
| `cellText` | function | `@ahoo-wang/wow-view-engine/ui` |
| `cellValue` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ChartMapGeoJson` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ChartMapSource` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `DashboardEditExtensions` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `DashboardEditExtensionsContext` | const | `@ahoo-wang/wow-view-engine/ui` |
| `DashboardExtensionsOptions` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `DashboardGrid` | function | `@ahoo-wang/wow-view-engine/ui` |
| `DashboardGridProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `displayValue` | function | `@ahoo-wang/wow-view-engine/ui` |
| `EditorBand` | function | `@ahoo-wang/wow-view-engine/ui` |
| `EditorBandProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `EmbeddedView` | function | `@ahoo-wang/wow-view-engine/ui` |
| `EmptyWayOut` | type | `@ahoo-wang/wow-view-engine/ui` |
| `ExportOffer` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ExportWindowOptions` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `FilterPanel` | function | `@ahoo-wang/wow-view-engine/ui` |
| `FilterPanelProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `formatIssue` | function | `@ahoo-wang/wow-view-engine/ui` |
| `formatMessage` | function | `@ahoo-wang/wow-view-engine/ui` |
| `HeaderSorting` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `HeadingLevel` | type | `@ahoo-wang/wow-view-engine/ui` |
| `HeadingPanel` | function | `@ahoo-wang/wow-view-engine/ui` |
| `HeadingPanelProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ImagePanel` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ImagePanelProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `KanbanMove` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `LeaveDialog` | function | `@ahoo-wang/wow-view-engine/ui` |
| `LeaveDialogProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `LinksPanel` | function | `@ahoo-wang/wow-view-engine/ui` |
| `LinksPanelProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `MarkdownPanel` | function | `@ahoo-wang/wow-view-engine/ui` |
| `MarkdownPanelProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `MessageFormatters` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `MessageKey` | type | `@ahoo-wang/wow-view-engine/ui` |
| `MessageOverrides` | type | `@ahoo-wang/wow-view-engine/ui` |
| `MessagesProvider` | function | `@ahoo-wang/wow-view-engine/ui` |
| `MessagesProviderProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `NewPanelSpot` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `OnPick` | type | `@ahoo-wang/wow-view-engine/ui` |
| `PickAnchor` | type | `@ahoo-wang/wow-view-engine/ui` |
| `RecordCards` | function | `@ahoo-wang/wow-view-engine/ui` |
| `RecordCardsProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `RecordKanban` | function | `@ahoo-wang/wow-view-engine/ui` |
| `RecordKanbanProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `RecordPagination` | function | `@ahoo-wang/wow-view-engine/ui` |
| `RecordPaginationProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `RecordPaginationTable` | type | `@ahoo-wang/wow-view-engine/ui` |
| `RecordTable` | function | `@ahoo-wang/wow-view-engine/ui` |
| `RecordTableProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `registerChartMap` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ReleasedPins` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ResultToolbar` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ResultToolbarProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `RowActions` | function | `@ahoo-wang/wow-view-engine/ui` |
| `RowActionsProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `SaveActions` | function | `@ahoo-wang/wow-view-engine/ui` |
| `SaveActionsProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `Say` | type | `@ahoo-wang/wow-view-engine/ui` |
| `SelectionContext` | type | `@ahoo-wang/wow-view-engine/ui` |
| `StatusStrip` | function | `@ahoo-wang/wow-view-engine/ui` |
| `StatusStripProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `useDashboardExtensions` | function | `@ahoo-wang/wow-view-engine/ui` |
| `useSay` | function | `@ahoo-wang/wow-view-engine/ui` |
| `useSurfaceDisplay` | function | `@ahoo-wang/wow-view-engine/ui` |
| `useViewExpansion` | function | `@ahoo-wang/wow-view-engine/ui` |
| `useViewMessages` | function | `@ahoo-wang/wow-view-engine/ui` |
| `useViewNavigation` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ViewExpansion` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ViewHeader` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ViewHeaderProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ViewHeaderState` | type | `@ahoo-wang/wow-view-engine/ui` |
| `ViewHostProps.surfaceHost` | property | `@ahoo-wang/wow-view-engine/ui` |
| `ViewManager` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ViewManagerProps` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ViewNavigationItem` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ViewNavigationView` | interface | `@ahoo-wang/wow-view-engine/ui` |
| `ViewSurface` | function | `@ahoo-wang/wow-view-engine/ui` |
| `ViewWriteCallbacks` | interface | `@ahoo-wang/wow-view-engine/ui` |

<!-- experimental:end -->

### 支持窗口 {#support-window}

这些包遵循 Wow 其余部分的支持策略，见[安全策略](https://github.com/Ahoo-Wang/Wow/blob/main/SECURITY.md)：修复进入最新的稳定版本线，较旧版本线的修复逐个决定。

### `theme-check` 命令 {#the-theme-check-command}

视图引擎的命令 `wow-view-engine theme-check` 属于 10.0 的接口面，连同[检查一套主题](./view-engine/theming#检查一套主题)所写的选项与退出码。`--json` 打印的形状在 10.0 不作承诺：10.x 的版本可能增加、改名或重新组织它的成员。CI 的步骤按退出码判断；要读 JSON 的步骤请固定包的版本。

## 运行时与 peer 依赖 {#runtimes-and-peers}

| 要求 | 版本 | 说明 |
| --- | --- | --- |
| Node.js | `>=22.12.0` | 在每个包的 `engines` 中声明；生成器的 CLI 也需要它 |
| 模块格式 | 仅 ES 模块（`"type": "module"`） | 每个发布包都只发布 ES 模块，确保一个应用始终只加载每个包的一份副本。Node.js `>=22.12.0` 上的 CommonJS 代码仍可通过 Node 的 `require(esm)` 无须任何标志直接 `require()` 加载任意包 |
| 浏览器 | 当前的常青浏览器 | 这些包使用 `fetch`、`ReadableStream`、`TextDecoderStream` 和 `AbortSignal.any`（Chrome 116、Firefox 124、Safari 17.4） |
| React 和 React DOM（`wow-react`、视图引擎界面、`wow-ai-tools/registry`） | `^19.0.0` | 不支持 React 18：构建会导入 `react/compiler-runtime` |
| `@base-ui/react`（只有 `wow-view-engine/ui`） | `^1.1.0` | 可选的 peer 依赖：只有 `/ui` 入口导入它；`1.1.0` 是首个提供 `@base-ui/react/csp-provider` 的版本。使用 `/ui` 的宿主自行安装以共用一份副本 |
| `lucide-react`（只有 `wow-view-engine/ui`） | `>=0.518.0 <1.0.0 \|\| ^1.0.0` | 可选的 peer 依赖：只有 `/ui` 入口导入它；`0.518.0` 是首个导出 `/ui` 用到的全部 `*Icon` 符号的版本 |
| `react-error-boundary`（只有 `wow-view-engine/ui`） | `^6.0.0` | 可选的 peer 依赖：只有 `/ui` 入口导入它 |
| React Router（只有 `wow-view-engine/react-router`） | `^7.0.0 \|\| ^8.0.0` | 可选的 peer 依赖：只有那个入口导入它 |
| mingo（只有 `wow-view-engine/testing`） | `^7.2.4` | 可选的 peer 依赖：只有那个入口导入它，用于 `memorySource` 的查询语义；由宿主的测试安装 |
| TypeScript | `>=6.0` | CI 以使用者的身份，在 TypeScript 6.0 和最新的 7.x 上对打包后的包做类型检查；`moduleResolution` 为 `Bundler`、`NodeNext`（ESM 及经 `require(esm)` 的 CommonJS）或 `Node16`（ESM） |
| `@ahoo-wang/fetcher`、`fetcher-eventstream`、`fetcher-decorator` | `^5.1.5 \|\| ^6.0.0 \|\| ^8.0.0-rc.1` | 由应用安装的 peer 依赖。fetcher 没有 7；8 从第一个候选版本起即被接受。CI 在 fetcher 8 上构建和测试，下限作业在 5.1.5 上重新运行测试和包检查（[见下](#fetcher-versions-ci-covers)）；包检查的消费者安装范围内、且是 fetcher `latest` 的最新版本。只有从 OpenAPI 文档生成的客户端才需要 `fetcher-decorator` |
| `@ahoo-wang/wow-client`（用于其他 Wow 包） | `~x.y.z` | 同一个次版本 |

pnpm 8 及以上和 npm 7 及以上会自己安装缺失的 peer 依赖；Yarn 不会，所以 Yarn 项目要自己添加每个 peer 依赖。

### CI 覆盖的 fetcher 版本 {#fetcher-versions-ci-covers}

- **fetcher 8**，范围内最新的版本：工作区在它上面开发和测试（默认 catalog，`^8.0.0`），所以每个 CI 作业都跑在它上面。
- **5.1.5**，范围的下限：`fetcher-floor` 作业把每个 fetcher 包钉到它，重新运行带 fetcher peer 的包的测试，并以消费者的身份在它上面检查打好的包。
- **6.x**，在两者之间：fetcher 8.0.0 于 2026-11-26 发布之前，工作区一直在 6.1.1 上开发，所以在那之前的每次 CI 运行都在它上面构建和测试，接受 8 的 [#7146](https://github.com/Ahoo-Wang/Wow/pull/7146) 的那次运行也在其中。此后没有作业钉到它。

要在 6.1.1（fetcher 的 `latest-6` 标签）上重复下限作业的那一趟，在仓库的克隆里运行下面的命令；`git checkout pnpm-workspace.yaml pnpm-lock.yaml && pnpm install` 把工作区恢复原样：

```bash
node .github/scripts/fetcher-floor.mjs pin 6.1.1 && pnpm install --no-frozen-lockfile && node .github/scripts/fetcher-floor.mjs verify 6.1.1 && pnpm build:typescript && pnpm --filter @ahoo-wang/wow-client --filter @ahoo-wang/wow-react --filter @ahoo-wang/wow-generator --filter @ahoo-wang/wow-view-store test && node .github/scripts/package-check.mjs --fetcher 6.1.1
```

## 精确数字与投影的结果 {#exact-numbers-and-projected-results}

Kotlin 的 `Long`、`UInt`、`BigInteger`、`ULong`、`BigDecimal` 或 `Number` 类型的 Manifest 字段（schema 格式为 `int64`、`bigint` 或 `decimal`），在生成的类型中是 `string`，以普通小数形式保留全部数字与标度（400 位以内的指数记法会展开）；线上仍然传输 JSON 数字（[生成客户端](./generate#exact-numbers)）。9.x 生成的是 `number`。

用字面 `projection.include` 路径写成的查询，返回收窄到这些路径的记录；用 `listQuery` 或 `pagedQuery` 构建的查询，或只有排除项的查询，返回完整的记录。不带 `timeZone` 的日历过滤按 UTC 读取它的日期（[读取与查询](./queries#relative-time-and-time-zones)）。
