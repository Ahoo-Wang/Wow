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

- **Use one version for every Wow package of an application.** `wow-react` and the view engine take `@ahoo-wang/wow-client` as a peer with `~x.y.z`, and `wow-generator` takes it as an optional peer (an OpenAPI-only project need not install it), so the package manager warns when they differ in minor version.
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

If you publish a shared client library built with `wow-generator`, do not pin an exact `@ahoo-wang/wow-client` version in `peerDependencies`: declare a minor-compatible range instead — `>=10.0.0-rc.32 <10.1.0` during pre-releases, or `~10.0.0` after 10.0.0 GA — and avoid `^10.0.0`, which accepts a minor other than the one your client was generated for. Pin exact versions of `@ahoo-wang/wow-generator` and `@ahoo-wang/wow-client` in `devDependencies` only so the library's own build stays reproducible while consuming frontend apps can upgrade across pre-releases and patches in the same minor line without unmet peer dependency warnings ([Packaging generated clients as a library](./generate#packaging-generated-clients-as-a-library)).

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

Experimental TypeScript declarations mirror Kotlin's `@ExperimentalWowApi` surface ([API Levels](../reference/api-levels#experimental-declarations)) and carry `@experimental` in their TSDoc, which an editor shows on hover. The freeze of the 10.0 API does not cover them: a 10.x minor release may change or remove one, and its release notes say so. The view engine's entry `@ahoo-wang/wow-view-engine/spi` is experimental as a whole, though its declarations do not carry the tag. In 10.0.0, the aggregation protocol, dataset queries and actions, query schema value and semantic types (`QueryValueType`, `QuerySemanticType`), and the view engine's analysis and dataset surfaces graduated to stable.

A stored analysis view (`AnalysisViewConfig` in the view store) persists the aggregation protocol's wire names and shapes directly; `validateAnalysis` checks a stored config on open and rejects shapes that do not match the current protocol.

The list is generated from the packages' sources, with the entry each is imported from:

<!-- experimental:begin -->
<!-- Generated by .github/scripts/docs-reference.mjs from the packages' sources; regenerate with `pnpm docs:reference`. Do not edit. -->

| Declaration | Kind | Entry |
| --- | --- | --- |
| `createWowCatalogProvider` | function | `@ahoo-wang/wow-ai-tools/client` |
| `createWowClientTools` | function | `@ahoo-wang/wow-ai-tools/client` |
| `CreateWowClientToolsOptions` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowAggregateOutput` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCatalogAccessSubject` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCatalogDegradedItem` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowCatalogProviderOptions` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowModelTarget` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowQueryOutput` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `WowVisualSuggestion` | interface | `@ahoo-wang/wow-ai-tools/client` |
| `composeWowTools` | function | `@ahoo-wang/wow-ai-tools/view` |
| `ComposeWowToolsOptions` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `isWithheldToken` | function | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedAnalysisElement` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedAnalysisView` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedDashboardFilter` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedDashboardView` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedRecordView` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `ProjectedViewSnapshot` | type | `@ahoo-wang/wow-ai-tools/view` |
| `projectForAssistant` | function | `@ahoo-wang/wow-ai-tools/view` |
| `WithheldToken` | interface | `@ahoo-wang/wow-ai-tools/view` |
| `DefinitionNarrowing.withheld` | property | `@ahoo-wang/wow-view-engine` |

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
