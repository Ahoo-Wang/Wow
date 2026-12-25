# `@ahoo-wang/wow-view-store`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-view-store.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-view-store)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![Docs](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/typescript/view-engine/storage)

[简体中文](./README.zh-CN.md)

**Persist personal, shared and system views, reader preferences and tenant dataset wordings on Wow's view store service (`platform/view-store`)—with optimistic revisions, idempotent request IDs and zero tenant/owner boilerplate.**

`WowViewStore` implements [`@ahoo-wang/wow-view-engine`](../wow-view-engine/README.md)'s `ViewStore` port over two Manifest-generated Wow aggregates, paired with `datasetCatalogOf` and `WowDatasetWordings` for runtime-discovered datasets. Released with Wow, from the same tag and with the same version, together with the view engine.

> **Compatibility.** From 10.0.0 on, only a major release breaks the public
> surface (the exports of the entry and the error codes), and its release
> notes list every break with the steps to follow. Keep the Wow
> packages on one minor, as [version ranges](https://wow.ahoo.me/typescript/compatibility#version-ranges)
> explains.

## Use

Peer dependencies: `@ahoo-wang/fetcher`, `@ahoo-wang/wow-client` and
`@ahoo-wang/wow-view-engine`, and the peers those declare, which a host installs
with them: `@ahoo-wang/fetcher-eventstream` (wow-client's), and the view
engine's optional `react`, `react-dom`, `react-router` and `mingo` where its
own entries need them. Node `>=22.12.0` or a current browser; TypeScript 6 or
later.

`WowViewStore` takes wow-client's options, as every Wow client does (a fetcher,
and optionally a gateway's `basePath` and the service's `defaultWaitMs`), and,
optionally, the permissions that drive the buttons. It takes no tenant, user or
application: the service takes them from
the principal, which the fetcher's interceptors carry as they do for every
other Wow request of the host. A definition's source is the query route's
client itself, `datasetCatalogOf` lists the service's datasets, and
`WowDatasetWordings` keeps the tenant's wording over them.

<!-- typecheck-context
import type { ViewDefinition, ViewPermissions } from '@ahoo-wang/wow-view-engine';
declare const orders: ViewDefinition;
declare const permissionsFromRoles: (definitionId: string) => ViewPermissions;
-->

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { DatasetClient, SnapshotQueryClient } from '@ahoo-wang/wow-client';
import { DatasetResources, ViewEngine } from '@ahoo-wang/wow-view-engine';
import {
  WowDatasetWordings,
  WowViewStore,
  datasetCatalogOf,
} from '@ahoo-wang/wow-view-store';

// The fetcher's interceptors send the authorization: a token issued for this
// front end's app, which the view store keeps its data in (CoSec 8 reads no
// `CoSec-App-Id`). No path names the tenant or the owner.
const fetcher = new Fetcher({ baseURL: 'https://api.example.com' });

const engine = new ViewEngine({
  store: new WowViewStore({ fetcher, permissions: permissionsFromRoles }),
  resources: [
    {
      definition: orders,
      // Any query route's client is a source: a generated `…SnapshotQueryClient` too.
      source: new SnapshotQueryClient(
        { context: 'sales', name: 'order' },
        { fetcher },
      ),
    },
  ],
});

// The service's datasets (`GET /wow/dataset`), worded by the tenant.
const datasets = new DatasetResources(engine, {
  catalogs: {
    ...datasetCatalogOf(new DatasetClient({ fetcher })),
    wordings: new WowDatasetWordings({ fetcher }),
  },
});
await datasets.refresh();
```

`permissions` decides which buttons are enabled, never what a write may do:
the service authorizes each write. Give `createShared` and `changeAudience` by
the role that writes the reserved owner `(shared)` (`view-store.shared-writer`
as shipped) — creating a shared view, claiming one and sharing a personal one
all need it. Left out, everything is allowed — but the engine's `editSystem`
(publishing, editing and unpublishing stored system views) is off unless the
host's answer says `true`: give it by the role that writes `(system)` of
`(platform)`.

`WowDatasetWordings` keeps a tenant's wording over its datasets (the view
engine's dataset overrides: title, record noun, field labels, order and
narrowing), one per dataset and application. `DatasetResources` reads it
before each refresh, registers each dataset in its stored words, and gives the
view manager its wording tab where the host grants `editDatasetWording`.
`set(dataset, wording, revision, { requestId })` writes one whole at the
expected revision (`'0'` for one never written) and `clear` removes it.

### How the store talks to the service

- **Who is asking** comes from the principal; a shared view is written as
  the reserved owner `(shared)` and a stored system view as `(system)` of
  `(platform)`, which the store says itself with `Wow-Scope`.
- **Writes** carry the port's request id as `Wow-Request-Id` and its revision
  as `If-Match`; the service deduplicates every write by its request id,
  creates included, so a retry from any tab is answered with the first
  outcome. Setting a view shared or personal waits for the service's saga
  that moves it to its new owner.
- **Errors** are read by the problem's `code`: a `ViewStoreError` carries it
  as `detail.code` (`WowViewStoreErrorCodes` lists the view store's own), and
  a route the service does not serve (`404` without a code of the service's)
  is `UNSUPPORTED`.
- **A page's total** is the service's default `BOUNDED` count: the service
  refuses an exact total over HTTP.

## Documentation

| To                                                                                              | Read                                                                                                       |
| ----------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| Choose where views live, wire `WowViewStore`, give permissions, serve a host nobody signs in to | [Saved views](https://wow.ahoo.me/typescript/view-engine/storage#wowviewstore-views-on-a-wow-service)      |
| Connect Wow Insights & platform consoles via `console-relay`                                    | [Wow Insights & Federated Datasets](https://wow.ahoo.me/data/insights#persisting-views-with-console-relay) |
| Adopt View Engine progressively (L1 Quick Embed, L2 `createWowViewApp`, L3 Workbench)           | [View Engine Concepts](https://wow.ahoo.me/typescript/view-engine/)                                        |
| The exports, the contract, every request the port sends and how server errors map to the port   | [wow-view-store reference](https://wow.ahoo.me/reference/typescript/wow-view-store/)                       |

## Testing

- `pnpm --filter @ahoo-wang/wow-view-store test` — unit tests against the
  service in memory, the public surface and the API report.
- The port's conformance suite runs over `WowViewStore` against the view store
  service, which `pnpm --dir typescript/integration-test test` starts on
  ports bound to 0 (`test/view-store/`), with the tenant and application
  isolation.

Licensed under the Apache License, Version 2.0.
