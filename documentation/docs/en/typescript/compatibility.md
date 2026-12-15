---
title: Compatibility and Versions
description: Which Wow servers, Node.js, React, TypeScript and Fetcher versions the Wow TypeScript packages work with, and how to keep their versions in step.
---

# Compatibility and Versions

## Release status

The packages of Wow 10 are published with every Wow 10 release, from CI and with [npm provenance](https://docs.npmjs.com/generating-provenance-statements). A pre-release goes to the dist-tag of its kind, `alpha`, `beta` or `next` for a release candidate (`pnpm add @ahoo-wang/wow-client@alpha`); `latest` names the newest stable release.

## Wow servers

A package of Wow 10 talks to a Wow 10 service, and generates from a Wow 10 Manifest. The routes, the headers, the waits, the problems and the query language changed from 9.x, so a 9.x service needs the 9.x packages, and a front end moves to 10 with its services ([Migrating from 9.x](../migrate/)).

Within 10, use the packages of the version of the services a front end calls. A service that is newer adds what its Manifest adds: generate again to see it. Note that adding classes, aggregates, or contexts to a Manifest can rename an existing generated type (when a new class shares its simple name or an aggregate reserves that name, qualifying both by package) or move a shared type into an earlier-sorted context's `types.ts` (and out of another context's barrel), so review imports after regenerating ([Generated output](../reference/typescript/wow-generator/generated-output#from-a-manifest)). A field the generated types do not name still arrives in the JSON, and the types ignore it.

## Versions

The packages share one version with the Kotlin modules and are released from the same tag. Breaking changes ship only in an `x.Y.0` release and are listed under "Breaking" in the [release notes](https://github.com/Ahoo-Wang/Wow/releases).

- **Use one version for every Wow package of an application.** `wow-react` and the view engine take `@ahoo-wang/wow-client` as a peer with `~x.y.z`, and `wow-generator` takes it as an optional peer (an OpenAPI-only project need not install it), so the package manager warns when they differ in minor version.
- **Generate with the generator of the same version** as the `wow-client` the generated code compiles against.

### Version ranges

The version follows Wow, not semver: a minor release (`x.Y.0`) may change the TypeScript API, and only patch releases (`x.y.Z`) are guaranteed compatible, except for the [experimental declarations](#experimental-declarations). `pnpm add` and `npm install` save a caret range (`^x.y.z`) by default, which lets a later install pick up the next minor without anyone deciding to. Save a tilde range instead, which accepts the patches of one minor only. pnpm reads the setting from `pnpm-workspace.yaml`:

```yaml
savePrefix: '~'
```

npm reads it from the project's `.npmrc`:

```ini
save-prefix=~
```

Or pin exact versions:

```bash
pnpm add --save-exact @ahoo-wang/wow-client
pnpm add -D --save-exact @ahoo-wang/wow-generator
```

Move to the next minor on purpose, every Wow package together, after reading the "Breaking" section of its release notes. The Fetcher peers follow semver, so a caret range suits them: add them with an explicit range (`pnpm add @ahoo-wang/fetcher@^<version>`) when the tilde setting is on.

If you publish a shared client library built with `wow-generator`, do not pin an exact `@ahoo-wang/wow-client` version in `peerDependencies`: declare a minor-compatible range instead — `>=10.0.0-rc.17 <10.1.0` during pre-releases, or `~10.0.0` after 10.0.0 GA — and avoid `^10.0.0` since minor releases may introduce breaking changes. Pin exact versions of `@ahoo-wang/wow-generator` and `@ahoo-wang/wow-client` in `devDependencies` only so the library's own build stays reproducible while consuming frontend apps can upgrade across pre-releases and patches in the same minor line without unmet peer dependency warnings ([Packaging generated clients as a library](./generate#packaging-generated-clients-as-a-library)).

### Experimental declarations

The dataset queries, the aggregation queries and their expressions (with the query error codes only they raise), the query schema value and semantic types (`QueryValueType`, `QuerySemanticType`), and the view engine's analysis surface built on the aggregation protocol (`ViewSource.aggregate`, `compileAnalysis`, the `Analysis*` config and capability types, and the aggregation enum `*Name` aliases) are experimental, as their Kotlin declarations are (`@ExperimentalWowApi`, [API Levels](../reference/api-levels#experimental-declarations)). Their TypeScript declarations carry `@experimental`, which an editor shows on hover. The freeze of the 10.0 API and the compatibility of patch releases do not cover them: any 10.x release may change or remove them, and its release notes say so.

A stored analysis view (`AnalysisViewConfig` in the view store) persists the aggregation protocol's wire names and shapes directly. When a 10.x release changes or removes part of that protocol, a previously saved analysis view whose config uses the earlier shape fails admission when opened: `validateAnalysis` reports validation errors and the runtime refuses to run the query until the stored config is migrated or re-saved in the new shape, as that release's release notes describe.

The list is generated from the packages' sources, with the entry each is imported from:

<!-- experimental:begin -->
<!-- Generated by .github/scripts/docs-reference.mjs from the packages' sources; regenerate with `pnpm docs:reference`. Do not edit. -->

| Declaration | Kind | Entry |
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

### Support window

The packages follow the support policy of the rest of Wow, stated in the [security policy](https://github.com/Ahoo-Wang/Wow/blob/main/SECURITY.md): fixes land on the latest stable line, and fixes for older lines are decided case by case.

### The `theme-check` command

The view engine's command, `wow-view-engine theme-check`, is part of the 10.0 surface with the options and the exit status [Checking a theme](./view-engine/theming#checking-a-theme) describes. The shape of what `--json` prints is not promised in 10.0: a 10.x release may add, rename or regroup its members. A CI step decides by the exit status; one that reads the JSON pins the package's version.

## Runtimes and peers

| Requirement | Version | Notes |
| --- | --- | --- |
| Node.js | `>=22.12.0` | Declared in `engines` of every package; the generator's CLI needs it too |
| Module format | ES modules only (`"type": "module"`) | Every published package ships ES modules only, so one application always loads one copy of each. CommonJS code on Node.js `>=22.12.0` can still `require()` any package through Node's `require(esm)` without a flag |
| Browsers | Current evergreen browsers | The packages use `fetch`, `ReadableStream`, `TextDecoderStream` and `AbortSignal.any` (Chrome 116, Firefox 124, Safari 17.4) |
| React and React DOM (`wow-react`, the view engine's UI) | `^19.0.0` | React 18 is not supported: the build imports `react/compiler-runtime` |
| `@base-ui/react` (`wow-view-engine/ui` only) | `^1.1.0` | An optional peer: only `/ui` imports it; `1.1.0` is the first release with `@base-ui/react/csp-provider`. Hosts using `/ui` install it directly to share one copy |
| `lucide-react` (`wow-view-engine/ui` only) | `>=0.518.0 <1.0.0 \|\| ^1.0.0` | An optional peer: only `/ui` imports it; `0.518.0` is the first release exporting every `*Icon` symbol `/ui` uses |
| `react-error-boundary` (`wow-view-engine/ui` only) | `^6.0.0` | An optional peer: only `/ui` imports it |
| React Router (`wow-view-engine/react-router` only) | `^7.0.0 \|\| ^8.0.0` | An optional peer: only that entry imports it |
| mingo (`wow-view-engine/testing` only) | `^7.2.4` | An optional peer: only that entry imports it, for `memorySource`'s query semantics; a host's tests install it |
| TypeScript | `>=6.0` | CI type-checks the packed packages as a consumer on TypeScript 6.0 and the latest 7.x; `moduleResolution` `Bundler`, `NodeNext` (ESM and CommonJS via `require(esm)`), or `Node16` (ESM) |
| `@ahoo-wang/fetcher`, `fetcher-eventstream`, `fetcher-decorator` | `^5.1.5 \|\| ^6.0.0 \|\| ^8.0.0-rc.1` | Peers the application installs. Fetcher 7 does not exist; 8 is accepted from its first release candidate. CI builds and tests on fetcher 8, and a floor job reruns the tests and the package check on 5.1.5 ([below](#fetcher-versions-ci-covers)); the package check's consumer installs the newest fetcher in range that is fetcher's `latest`. `fetcher-decorator` is needed only by clients generated from an OpenAPI document |
| `@ahoo-wang/wow-client` (for the other Wow packages) | `~x.y.z` | The same minor version |

pnpm 8 and later and npm 7 and later install missing peers by themselves; Yarn does not, so a Yarn project adds each peer itself.

### Fetcher versions CI covers

- **Fetcher 8**, the newest in range: the workspace develops and tests on it (the default catalog, `^8.0.0`), so every CI job runs on it.
- **5.1.5**, the floor of the range: the `fetcher-floor` job pins every fetcher package to it, reruns the tests of the packages with a fetcher peer, and checks the packed packages as a consumer on it.
- **6.x**, between them: the workspace developed on 6.1.1 until fetcher 8.0.0 was released on 2026-11-26, so every CI run until then built and tested on it, the run of [#7146](https://github.com/Ahoo-Wang/Wow/pull/7146), which admitted 8, among them. No job pins it since.

To repeat the floor job's run on 6.1.1 (fetcher's `latest-6` tag), run this in a clone of the repository; `git checkout pnpm-workspace.yaml pnpm-lock.yaml && pnpm install` puts the workspace back:

```bash
node .github/scripts/fetcher-floor.mjs pin 6.1.1 && pnpm install --no-frozen-lockfile && node .github/scripts/fetcher-floor.mjs verify 6.1.1 && pnpm build:typescript && pnpm --filter @ahoo-wang/wow-client --filter @ahoo-wang/wow-react --filter @ahoo-wang/wow-generator --filter @ahoo-wang/wow-view-store test && node .github/scripts/package-check.mjs --fetcher 6.1.1
```

## Exact numbers and projected results

A Manifest field of a Kotlin `Long`, `UInt`, `BigInteger`, `ULong`, `BigDecimal` or `Number` (schema format `int64`, `bigint` or `decimal`) is a `string` in the generated types, with its digits exactly as the service wrote them; the wire still carries JSON numbers ([Generate a Client](./generate#exact-numbers)). 9.x generated `number`.

A query written with literal `projection.include` paths answers records narrowed to those paths; one built with `listQuery` or `pagedQuery`, or with only an exclusion, answers whole records. A calendar filter without a `timeZone` reads its days in UTC ([Read and Query](./queries#relative-time-and-time-zones)).
