---
title: 兼容性与版本
description: Wow 的 TypeScript 包支持哪些 Wow 服务端、Node.js、React、TypeScript 和 Fetcher 版本，以及怎样让它们的版本保持一致。
---

# 兼容性与版本

## 发布状态 {#release-status}

Wow 10 的包随每个 Wow 10 版本由 CI 发布，并带有 [npm provenance](https://docs.npmjs.com/generating-provenance-statements)。预发布版本发布到对应种类的 dist-tag：`alpha`、`beta`，候选版本为 `next`（`pnpm add @ahoo-wang/wow-client@alpha`）；`latest` 指向最新的稳定版本。

## Wow 服务端 {#wow-servers}

Wow 10 的包与 Wow 10 的服务通信，并从 Wow 10 的 Manifest 生成。路由、请求头、等待、problem 和查询语言都与 9.x 不同，所以 9.x 的服务需要 9.x 的包，前端要与它的服务一起迁移到 10（[从 9.x 迁移](../migrate/)）。

在 10 之内，使用与前端所调用的服务同一版本的包。较新的服务会增加它的 Manifest 所增加的东西：重新生成就能看到。注意：向 Manifest 新增类、聚合或上下文可能使已有生成类型改名（当新类与之同简单名或聚合占用了保留名时，两者都会加上包名限定），或把共用类型移入排序更靠前的上下文的 `types.ts`（并移出另一个上下文的 barrel），因此重新生成后请检查导入与类型名（[生成产物](../reference/typescript/wow-generator/generated-output#从-manifest)）。生成的类型没有指明的字段，仍然会出现在 JSON 中，类型会忽略它。

## 版本 {#versions}

这些包与 Kotlin 模块共用一个版本号，从同一个 tag 发布。破坏性改变只在 `x.Y.0` 版本中发布，并在[发布说明](https://github.com/Ahoo-Wang/Wow/releases)的 “Breaking” 下列出。

- **应用中的每个 Wow 包使用同一个版本。** `wow-react` 和视图引擎以 `~x.y.z` 把 `@ahoo-wang/wow-client` 作为 peer 依赖，`wow-generator` 把它作为可选的 peer 依赖（只用 OpenAPI 的项目不必安装它），所以它们的次版本不同时，包管理器会发出警告。
- **用同一版本的生成器生成**，即与生成代码所编译依赖的 `wow-client` 相同的版本。

### 版本范围 {#version-ranges}

版本号跟随 Wow，而不是语义化版本：次版本（`x.Y.0`）可能改变 TypeScript API，只有补丁版本（`x.y.Z`）才保证兼容，[实验性声明](#experimental-declarations)除外。`pnpm add` 和 `npm install` 默认保存插入符范围（`^x.y.z`），这会让之后的安装在没有任何人决定的情况下拿到下一个次版本。改为保存波浪号范围，它只接受同一个次版本的补丁。pnpm 从 `pnpm-workspace.yaml` 读取这个设置：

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

如果你发布用 `wow-generator` 构建的共享客户端库，不要在 `peerDependencies` 中固定 `@ahoo-wang/wow-client` 的精确版本：改为声明次版本兼容范围——预发布期间用 `>=10.0.0-rc.16 <10.1.0`，10.0.0 GA 后用 `~10.0.0`——并避免使用 `^10.0.0`（因为次版本可能带有破坏性改动）。仅在 `devDependencies` 中固定 `@ahoo-wang/wow-generator` 和 `@ahoo-wang/wow-client` 的精确版本，既保证客户端库自身的构建可复现，又让消费它的各个前端应用在同一个次版本线内升级预发布或补丁版本时不出现 unmet peer 依赖警告（[将生成的客户端打包为共享库](./generate#packaging-generated-clients-as-a-library)）。

### 实验性声明 {#experimental-declarations}

数据集查询、聚合查询及其表达式（连同只由它们引发的查询错误码）、查询 schema 的值类型与语义类型（`QueryValueType`、`QuerySemanticType`），以及视图引擎构建在聚合协议之上的分析接口面（`ViewSource.aggregate`、`compileAnalysis`、`Analysis*` 配置与能力类型、聚合枚举的 `*Name` 别名），都是实验性的，与它们的 Kotlin 声明一样（`@ExperimentalWowApi`，见 [API 级别](../reference/api-levels#experimental-declarations)）。它们的 TypeScript 声明带有 `@experimental`，编辑器悬停时会显示。10.0 API 的冻结与补丁版本的兼容都不包括它们：10.x 的任何版本都可能改动或移除它们，并在发布说明中写明。

已保存的分析视图（视图存储中的 `AnalysisViewConfig`）直接持久化了聚合协议的线缆名称与结构。当某个 10.x 版本改动或移除该协议的一部分时，打开此前按旧形状保存的分析视图将通不过准入检查：`validateAnalysis` 会报告校验错误，运行时拒绝执行该查询，直到该存储配置按该版本发布说明迁移或重新保存为新形状。

下面的列表由各包的源码生成，附上导入每个声明的入口：

<!-- experimental:begin -->
<!-- 由 .github/scripts/docs-reference.mjs 依据各包的源码生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->

| 声明 | 种类 | 入口 |
| --- | --- | --- |
| `CommandInput` | interface | `@ahoo-wang/wow-client` |
| `DatasetActionRequest` | interface | `@ahoo-wang/wow-client` |
| `DatasetActionsClient` | class | `@ahoo-wang/wow-client` |
| `DatasetActionSendOptions` | interface | `@ahoo-wang/wow-client` |
| `DatasetActionsSource` | type | `@ahoo-wang/wow-client` |
| `DatasetActionTarget` | interface | `@ahoo-wang/wow-client` |
| `DatasetClient` | class | `@ahoo-wang/wow-client` |
| `DatasetEntry` | interface | `@ahoo-wang/wow-client` |
| `DatasetList` | interface | `@ahoo-wang/wow-client` |
| `DatasetListOptions` | interface | `@ahoo-wang/wow-client` |
| `DatasetListResult` | type | `@ahoo-wang/wow-client` |
| `DatasetOpenResult` | interface | `@ahoo-wang/wow-client` |
| `DatasetTarget` | type | `@ahoo-wang/wow-client` |
| `QueryModelClient.aggregate` | method | `@ahoo-wang/wow-client` |
| `ReferenceActions` | interface | `@ahoo-wang/wow-client` |
| `ReferenceActionsResult` | type | `@ahoo-wang/wow-client` |
| `ReferenceCommand` | interface | `@ahoo-wang/wow-client` |
| `ReferenceField` | interface | `@ahoo-wang/wow-client` |
| `aggregation` | const | `@ahoo-wang/wow-client/dsl` |
| `AGGREGATION_LIMITS` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationDatePart` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationDateUnit` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationElement` | interface | `@ahoo-wang/wow-client/dsl` |
| `AggregationExpression` | type | `@ahoo-wang/wow-client/dsl` |
| `AggregationExpressionOperator` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationExpressionType` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationFunction` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationGroup` | type | `@ahoo-wang/wow-client/dsl` |
| `AggregationGroupInput` | type | `@ahoo-wang/wow-client/dsl` |
| `AggregationGroupScope` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationGroupScopeOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `AggregationGroupType` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationMetric` | type | `@ahoo-wang/wow-client/dsl` |
| `AggregationMetricOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `AggregationMetricType` | const | `@ahoo-wang/wow-client/dsl` |
| `AggregationQuery` | interface | `@ahoo-wang/wow-client/dsl` |
| `AggregationResult` | interface | `@ahoo-wang/wow-client/dsl` |
| `AnyAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `BinaryAggregationExpression` | interface | `@ahoo-wang/wow-client/dsl` |
| `ComparisonOperator` | const | `@ahoo-wang/wow-client/dsl` |
| `ConstantAggregationExpression` | interface | `@ahoo-wang/wow-client/dsl` |
| `CountAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `DatasetAccessDescriptor` | interface | `@ahoo-wang/wow-client/dsl` |
| `DatasetJoinMaskDescriptor` | interface | `@ahoo-wang/wow-client/dsl` |
| `DateDiffAggregationExpression` | interface | `@ahoo-wang/wow-client/dsl` |
| `DateDiffUnit` | const | `@ahoo-wang/wow-client/dsl` |
| `DateHistogramAggregationGroup` | interface | `@ahoo-wang/wow-client/dsl` |
| `DateHistogramAggregationOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `DatePartAggregationGroup` | interface | `@ahoo-wang/wow-client/dsl` |
| `DatePartAggregationOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `DerivedAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `DerivedExpression` | type | `@ahoo-wang/wow-client/dsl` |
| `DerivedExpressionDsl` | interface | `@ahoo-wang/wow-client/dsl` |
| `DerivedExpressionType` | const | `@ahoo-wang/wow-client/dsl` |
| `DerivedWindow` | type | `@ahoo-wang/wow-client/dsl` |
| `DistinctCountAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `DurationSemantic` | interface | `@ahoo-wang/wow-client/dsl` |
| `EdgeAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `EdgeAggregationOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `ExpressionFilter` | type | `@ahoo-wang/wow-client/dsl` |
| `FieldAggregationExpression` | interface | `@ahoo-wang/wow-client/dsl` |
| `filter.expression` | method | `@ahoo-wang/wow-client/dsl` |
| `FilterOperator.EXPRESSION` | property | `@ahoo-wang/wow-client/dsl` |
| `HavingDsl` | interface | `@ahoo-wang/wow-client/dsl` |
| `HavingExpression` | type | `@ahoo-wang/wow-client/dsl` |
| `HavingExpressionType` | const | `@ahoo-wang/wow-client/dsl` |
| `HistogramAggregationGroup` | type | `@ahoo-wang/wow-client/dsl` |
| `HistogramAggregationOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `NumericAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `NumericDecimal` | interface | `@ahoo-wang/wow-client/dsl` |
| `NumericMoney` | type | `@ahoo-wang/wow-client/dsl` |
| `PercentileAggregationMetric` | interface | `@ahoo-wang/wow-client/dsl` |
| `PercentileAggregationOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.ANY_REQUIRES_SINGLE_VALUE` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.FIRST_LAST_REQUIRES_ORDER_BY` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.FIRST_LAST_REQUIRES_SINGLE_VALUE` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.METRIC_FILTER_ARRAY_FIELD` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.METRIC_FILTER_ELEMENT_MATCH` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.METRIC_FILTER_SEARCH` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.MISSING_KEY_REQUIRES_STRING` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.PREVIOUS_UNSHIFTABLE` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.PROTECTED_AGGREGATION` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.RESIDUAL_GROUPS_EXCEEDED` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.TEMPORAL_AGGREGATION_UNSUPPORTED` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryErrorCodes.TOO_MANY_GROUPS` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryModelDescriptor.access` | property | `@ahoo-wang/wow-client/dsl` |
| `QueryModelDescriptor.metrics` | property | `@ahoo-wang/wow-client/dsl` |
| `QuerySemanticType` | type | `@ahoo-wang/wow-client/dsl` |
| `QuerySemanticTypes` | const | `@ahoo-wang/wow-client/dsl` |
| `QueryValueType` | type | `@ahoo-wang/wow-client/dsl` |
| `QueryValueTypes` | const | `@ahoo-wang/wow-client/dsl` |
| `ReferenceSemantic` | type | `@ahoo-wang/wow-client/dsl` |
| `RunningFunction` | const | `@ahoo-wang/wow-client/dsl` |
| `SemanticMetricDescriptor` | interface | `@ahoo-wang/wow-client/dsl` |
| `TemporalDate` | interface | `@ahoo-wang/wow-client/dsl` |
| `TemporalEpoch` | interface | `@ahoo-wang/wow-client/dsl` |
| `TemporalFormatted` | interface | `@ahoo-wang/wow-client/dsl` |
| `TermsAggregationGroup` | type | `@ahoo-wang/wow-client/dsl` |
| `TermsAggregationOptions` | interface | `@ahoo-wang/wow-client/dsl` |
| `WindowFunction` | const | `@ahoo-wang/wow-client/dsl` |
| `useAggregateQuery` | function | `@ahoo-wang/wow-react` |
| `UseAggregateQueryOptions` | interface | `@ahoo-wang/wow-react` |
| `UseAggregateQueryReturn` | interface | `@ahoo-wang/wow-react` |
| `useDatasetActions` | function | `@ahoo-wang/wow-react` |
| `UseDatasetActionsOptions` | interface | `@ahoo-wang/wow-react` |
| `UseDatasetActionsReturn` | interface | `@ahoo-wang/wow-react` |
| `useDatasets` | function | `@ahoo-wang/wow-react` |
| `UseDatasetsOptions` | interface | `@ahoo-wang/wow-react` |
| `UseDatasetsReturn` | interface | `@ahoo-wang/wow-react` |
| `AggregationDatePartName` | type | `@ahoo-wang/wow-view-engine` |
| `AggregationDateUnitName` | type | `@ahoo-wang/wow-view-engine` |
| `AggregationExpressionOperatorName` | type | `@ahoo-wang/wow-view-engine` |
| `AggregationFieldCapability` | interface | `@ahoo-wang/wow-view-engine` |
| `AggregationFunctionName` | type | `@ahoo-wang/wow-view-engine` |
| `AggregationGroupTypeName` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisCapability` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisColumn` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisColumnView` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisDerivedExpression` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisElement` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisElementCapability` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisExpression` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisGroup` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisHavingExpression` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisLayout` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisLimitBounds` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisLimits` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisMetric` | type | `@ahoo-wang/wow-view-engine` |
| `AnalysisNamed` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisProjection` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisSort` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisSpec` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisTableSpec` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisTop` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisViewConfig` | interface | `@ahoo-wang/wow-view-engine` |
| `AnalysisViewRuntime` | type | `@ahoo-wang/wow-view-engine` |
| `compileAnalysis` | function | `@ahoo-wang/wow-view-engine` |
| `CompileAnalysisOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `DateDiffUnitName` | type | `@ahoo-wang/wow-view-engine` |
| `defaultAnalysisConfig` | function | `@ahoo-wang/wow-view-engine` |
| `DerivedFormat` | type | `@ahoo-wang/wow-view-engine` |
| `FieldAnalysisSpec` | interface | `@ahoo-wang/wow-view-engine` |
| `HavingOperator` | type | `@ahoo-wang/wow-view-engine` |
| `HavingRow` | interface | `@ahoo-wang/wow-view-engine` |
| `MetricFunction` | type | `@ahoo-wang/wow-view-engine` |
| `projectAnalysis` | function | `@ahoo-wang/wow-view-engine` |
| `ProjectAnalysisOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `ProjectedAnalysis` | interface | `@ahoo-wang/wow-view-engine` |
| `SummaryFunction` | type | `@ahoo-wang/wow-view-engine` |
| `validateAnalysis` | function | `@ahoo-wang/wow-view-engine` |
| `ValidateAnalysisOptions` | interface | `@ahoo-wang/wow-view-engine` |
| `ViewSource.aggregate` | method | `@ahoo-wang/wow-view-engine` |
| `WindowFunctionName` | type | `@ahoo-wang/wow-view-engine` |
| `datasetCatalogOf` | function | `@ahoo-wang/wow-view-store` |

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
| React 和 React DOM（`wow-react`、视图引擎的界面） | `^19.0.0` | 不支持 React 18：构建会导入 `react/compiler-runtime` |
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

Kotlin 的 `Long`、`UInt`、`BigInteger`、`ULong`、`BigDecimal` 或 `Number` 类型的 Manifest 字段（schema 格式为 `int64`、`bigint` 或 `decimal`），在生成的类型中是 `string`，数字与服务写出时完全相同；线上仍然传输 JSON 数字（[生成客户端](./generate#exact-numbers)）。9.x 生成的是 `number`。

用字面 `projection.include` 路径写成的查询，返回收窄到这些路径的记录；用 `listQuery` 或 `pagedQuery` 构建的查询，或只有排除项的查询，返回完整的记录。不带 `timeZone` 的日历过滤按 UTC 读取它的日期（[读取与查询](./queries#relative-time-and-time-zones)）。
