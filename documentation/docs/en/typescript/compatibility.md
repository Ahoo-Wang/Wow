---
title: Compatibility and Versions
description: Which Wow servers, Node.js, React, TypeScript and Fetcher versions the Wow TypeScript packages work with, and how to keep their versions in step.
---

# Compatibility and Versions

## Release status

The packages of Wow 10 are published with every Wow 10 release, from CI and with [npm provenance](https://docs.npmjs.com/generating-provenance-statements). A pre-release goes to the dist-tag of its kind, `alpha`, `beta` or `next` for a release candidate (`pnpm add @ahoo-wang/wow-client@alpha`); `latest` names the newest stable release.

## Wow servers

A package of Wow 10 talks to a Wow 10 service, and generates from a Wow 10 Manifest. The routes, the headers, the waits, the problems and the query language changed from 9.x, so a 9.x service needs the 9.x packages, and a front end moves to 10 with its services ([Migrating from 9.x](../migrate/)).

Within 10, use the packages of the version of the services a front end calls. A service that is newer adds what its Manifest adds: generate again to see it. Note that adding classes, aggregates, or contexts to a Manifest can rename an existing generated type (when a different definition shares its simple name or an aggregate reserves that name, qualifying both) or move a shared type into an earlier-sorted context's `types.ts` (and out of another context's barrel), so review imports after regenerating ([Generated output](../reference/typescript/wow-generator/generated-output#from-a-manifest)). A field the generated types do not name still arrives in the JSON, and the types ignore it.

## Versions

The packages share one version with the Kotlin modules and are released from the same tag. From 10.0.0 on, a stable declaration changes or goes only in a major release; a minor (`x.Y.0`) may add, may change what is [experimental](#experimental-declarations), and may raise the lowest version it takes of a [peer](#runtimes-and-peers) such as React; a patch (`x.y.Z`) breaks nothing. Each break is listed under "Breaking" in the [release notes](https://github.com/Ahoo-Wang/Wow/releases).

- **Use one version for every Wow package of an application.** `wow-react`, `wow-view-engine`, `wow-view-store` and `wow-ai-tools` take `@ahoo-wang/wow-client` as a peer with `~x.y.z`, and `wow-generator` takes it as an optional peer (an OpenAPI-only project need not install it), so the package manager warns when they differ in minor version.
- **Generate with the generator of the same version** as the `wow-client` the generated code compiles against.

### Version ranges

Keep the Wow packages on one minor: they take each other as peers with `~x.y.z`, and a minor may change an [experimental declaration](#experimental-declarations). `pnpm add` and `npm install` save a caret range (`^x.y.z`) by default, which lets a later install pick up the next minor of one package without anyone deciding to. Save a tilde range instead, which accepts the patches of one minor only. pnpm reads the setting from `pnpm-workspace.yaml`:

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

If you publish a shared client library built with `wow-generator`, do not pin an exact `@ahoo-wang/wow-client` version in `peerDependencies`: declare a minor-compatible range instead — `>=10.0.0-rc.37 <10.1.0` during pre-releases, or `~10.0.0` after 10.0.0 GA — and avoid `^10.0.0`, which accepts a minor other than the one your client was generated for. Pin exact versions of `@ahoo-wang/wow-generator` and `@ahoo-wang/wow-client` in `devDependencies` only so the library's own build stays reproducible while consuming frontend apps can upgrade across pre-releases and patches in the same minor line without unmet peer dependency warnings ([Packaging generated clients as a library](./generate#packaging-generated-clients-as-a-library)).

### Upgrading across a repository {#upgrading-across-a-repository}

- **pnpm `minimumReleaseAge`**: Workspaces that enable pnpm's `minimumReleaseAge` supply-chain delay reject freshly published Wow releases if individual pre-release versions are listed by exact string. Exclude the `@ahoo-wang/*` scope instead in `pnpm-workspace.yaml`:

  ```yaml
  minimumReleaseAge: 1440
  minimumReleaseAgeExclude:
    - '@ahoo-wang/*'
  ```

- **Version-pin checklist**: Keep the Wow version aligned across every file in a service repository that pins it:
  1. Gradle version catalog (`gradle/libs.versions.toml` — Wow plugins, BOM, and modules).
  2. TypeScript manifests (`package.json` / `client/package.json` — `@ahoo-wang/wow-*`, leaving `peerDependencies` on a minor-compatible range for published client libraries).
  3. Workspace configuration (`pnpm-workspace.yaml` — `catalog` entries if used, and scope-level `minimumReleaseAgeExclude`).
  4. Helm chart deployment commands (`oci://ghcr.io/ahoo-wang/wow-service --version <wow-version>` and any umbrella `Chart.yaml` dependency).
- **Generated-client drift check**: After updating versions, regenerate with `--strict` or run `wow-generator generate --check` in CI ([Keep the clients in step](./generate#keep-the-clients-in-step)) to verify committed clients remain byte-for-byte consistent with the service's Manifest baseline.

### Experimental declarations

Experimental TypeScript declarations carry `@experimental` in their TSDoc, which an editor shows on hover (corresponding to Kotlin's `@ExperimentalWowApi`, [API Levels](../reference/api-levels#experimental-declarations)). The freeze of the 10.0 API does not cover them: a 10.x minor release may change or remove one, and its release notes say so.

In 10.0.0, `@ahoo-wang/wow-client` (every entry but `/spi`, including the aggregation protocol, dataset queries and actions, and query schema types), `@ahoo-wang/wow-view-store`, the code `@ahoo-wang/wow-generator` writes, view definitions, and the `@ahoo-wang/wow-view-engine` names in use (with the types they bring and the `--fve-*` theming variables) are frozen. `@ahoo-wang/wow-react`, `@ahoo-wang/wow-ai-tools` (all four entries), the programmatic entry of `@ahoo-wang/wow-generator`, `@ahoo-wang/wow-view-engine/spi` (except `MetricFunction` and `NewFilter`, which are also exported from the root entry), `@ahoo-wang/wow-view-engine/react/surface-host` (all 19 exports, which `/react` re-exports), and every other export of `@ahoo-wang/wow-view-engine` (including unused `/testing` exports) carry `@experimental`, and so does all of `@ahoo-wang/wow-client/spi`, the Manifest schema and field lookup helpers that the Wow packages share.

A stored analysis view (`AnalysisViewConfig` in the view store) persists the aggregation protocol's wire names and shapes directly; `validateAnalysis` checks a stored config on open and rejects shapes that do not match the current protocol.

In the view engine, what a host reads by name rather than by type is experimental as well: the message keys (`MessageKey`, `MessageOverrides`), the issue codes (`Issue.code`), and the data a chart draws (`ChartData`, its members and `AnalysisProjection.chart`). The types around them stay frozen: `ViewMessages`, `Issue`, `AnalysisProjection`, `RecordData` and the runtimes. So write a rewording with `satisfies MessageOverrides`, which fails your build when a key changes, and give a branch on an issue code a fallback.

A stored view, or a view definition kept as JSON, may name in `requires` the features whoever reads it has to understand. 10.0.0 writes none and knows none. A release that meets a name it does not know, or a `requires` it cannot read, refuses the whole of it before it reads anything else: a view opens with `config.requires.unsupported` or `config.requires.invalid`, runs no query and cannot be saved over; a panel that needs it is put out while the rest of its board runs; a definition is not usable (`definition.requires.unsupported`, `definition.requires.invalid`). What is stored stays as it was. A later 10.x can therefore give a stored member a new meaning without an older one reading it by the old.

The list is generated from the packages' sources, with the entry each is imported from:

<!-- experimental:begin -->
<!-- Generated by .github/scripts/docs-reference.mjs from the packages' sources; regenerate with `pnpm docs:reference`. Do not edit. -->

| Declaration | Kind | Entry |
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
| React and React DOM (`wow-react`, `wow-view-engine` UI, `wow-ai-tools/registry`) | `^19.0.0` | React 18 is not supported: the build imports `react/compiler-runtime` |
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

A Manifest field of a Kotlin `Long`, `UInt`, `BigInteger`, `ULong`, `BigDecimal` or `Number` (schema format `int64`, `bigint` or `decimal`) is a `string` in the generated types, with its digits and scale normalized to plain decimal spelling (exponents up to 400 digits expanded); the wire still carries JSON numbers ([Generate a Client](./generate#exact-numbers)). 9.x generated `number`.

A query written with literal `projection.include` paths answers records narrowed to those paths; one built with `listQuery` or `pagedQuery`, or with only an exclusion, answers whole records. A calendar filter without a `timeZone` reads its days in UTC ([Read and Query](./queries#relative-time-and-time-zones)).
