---
title: Saved Views
description: Where the views and preferences readers save are kept — in memory, in one browser, or on Wow's view store service — how to wire WowViewStore, who may write, and how to write a store of your own.
---

# Saved Views

Definitions, and the system views they declare, are code and ship with the front end. What readers make on the page is data: saved views, a whole record view, analysis or board config each, and each reader's preferences on each definition. The engine reads and writes both through one port, [`ViewStore`](../../reference/typescript/wow-view-engine/store.md#api-ViewStore), so changing where they are kept changes no page.

```mermaid
flowchart LR
    Engine["ViewEngine"] --> Port["ViewStore"]
    Port --> Memory["MemoryViewStore<br>in memory"]
    Memory -.-> Local["localStorageSnapshot<br>one browser"]
    Port --> Wow["WowViewStore"]
    Wow --> Service["view store service<br>platform/view-store"]
    Port --> Custom["your own ViewStore"]
```

## Choose by who must see a saved view

| Store | For | Note |
| --- | --- | --- |
| [`MemoryViewStore`](../../reference/typescript/wow-view-engine/store.md#api-MemoryViewStore) | Tests, demos, a page with no saved views | Forgets on reload |
| `MemoryViewStore` with `localStorageSnapshot(key)` | Development; a tool each person uses alone | One browser's views |
| `WowViewStore` from `@ahoo-wang/wow-view-store` | Everyone else: personal, shared and system views kept by Wow's view store service | The service is a Wow service of its own |
| Your own `ViewStore` | Views that must live in a backend that is not Wow | See [below](#a-store-of-your-own) |

Whichever you choose, two rules hold, and the engine's conflict handling rests on them:

1. **Optimistic revision.** Every write carries the revision it read. A mismatch is refused as `CONFLICT`, carrying what the store holds now, and the reader chooses: take theirs, write over, or save a copy.
2. **Idempotent request id.** One logical write has one request id; a retry after a timeout reuses it, and the store answers with the first outcome instead of writing twice.

## In memory, or in one browser

`MemoryViewStore` keeps the rules honest, not convenient: a stale revision conflicts, a replayed request id answers the first outcome, the order of the list and the checks of a definition id, a title, a config and preferences are the server's, a list cursor or a revision it did not issue is refused as `INVALID`, and a write that changes nothing (a rename to the title the view has, preferences as they are stored) answers as it is, its revision unmoved, as the server records nothing for it. A call whose signal is already aborted does nothing, a replayed request id included, and is refused as `UNAVAILABLE`, as `WowViewStore` refuses one its request never sent. Its revisions are `WowViewStore`'s: a personal or shared view's revision and a preferences revision are counts (`'0'`, `'1'`, …), so any other string, `'01'` included, is `INVALID`, and seeding one at another throws a `RangeError` naming it; a stored system view's revision is opaque, as the service's hash of its content is, so another string there is `CONFLICT`. Code that is right against it behaves the same against a real backend. Seeded with a stored system view, and with only administrators allowed to edit system views:

<!-- typecheck: file=memoryStore.ts -->
<!-- typecheck-context
import type { RecordViewConfig } from '@ahoo-wang/wow-view-engine';
declare const openOrders: RecordViewConfig;
declare function isAdmin(): boolean;
-->

```ts
import { MemoryViewStore } from '@ahoo-wang/wow-view-engine';

export const memoryStore = new MemoryViewStore({
  instances: [
    {
      id: 'orders-open',
      definitionId: 'orders',
      title: 'To ship',
      scope: 'system',
      // `stored`: a system view the store keeps and can edit; without it,
      // a read-only configured view.
      stored: true,
      revision: '1',
      config: openOrders,
    },
  ],
  permissions: () => ({
    createPersonal: true,
    createShared: true,
    reorder: true,
    setDefault: true,
    // Left out, it is a refusal: system views are read-only by default.
    editSystem: isAdmin(),
    instance: () => ({ save: true, rename: true, delete: true }),
  }),
});
```

Until a backend keeps the views, `localStorageSnapshot(key)` keeps a memory store in the browser's `localStorage`, as one JSON document:

<!-- typecheck: file=devStore.ts -->

```ts
import {
  localStorageSnapshot,
  MemoryViewStore,
} from '@ahoo-wang/wow-view-engine';

export const devStore = new MemoryViewStore({
  snapshot: localStorageSnapshot('my-app:views'),
  local: true,
});
```

`local: true` tells the engine that nobody else reads these views: it shares none, refuses every change of audience, saves a copy without asking who it is for, and offers no link to a saved view. A write the browser refuses, such as a full quota, fails as `UNAVAILABLE`. Tabs do not overwrite each other: the store reads the document again before every write, merges into what another tab stored, and refuses a write another tab has moved past. The Ops console, Analytics Catalog console and Wow Insights keep views this way by default (`wow.console.view-store.enabled: false`); see [Persisting views with `console-relay`](../../data/insights#persisting-views-with-console-relay) to connect them to `platform/view-store`.

## On Wow's view store {#wowviewstore-views-on-a-wow-service}

Wow's view store service, `platform/view-store`, keeps saved views, preferences and dataset wording as Wow aggregates. The front end reaches it with `WowViewStore`, through the clients generated from the service's Manifest.

### Wire it

`WowViewStore` takes wow-client's options, as every Wow client does (a fetcher, and optionally a gateway's `basePath` and the service's `defaultWaitMs`), and, optionally, `permissions`. **It takes no tenant, owner, user or application**: the fetcher's interceptors carry who is asking, as they do for every other request of the application. The service takes the tenant and the owner from the caller, and keeps every view in the application the request was authorized in.

<!-- typecheck: file=viewStore.ts -->
<!-- typecheck-context
declare function hasRole(role: string): boolean;
-->

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { CoSecConfigurer, CoSecTokenRefresher } from '@ahoo-wang/cosec-fetcher';
import {
  isSystemInstanceId,
  type ViewPermissions,
} from '@ahoo-wang/wow-view-engine';
import { WowViewStore } from '@ahoo-wang/wow-view-store';

// The gateway in front of the view store service. The token, issued for this
// front end's app, is what puts the views in that app: no header names it.
const fetcher = new Fetcher({ baseURL: 'https://api.example.com', timeout: 30_000 });
new CoSecConfigurer({
  tokenRefresher: new CoSecTokenRefresher({
    fetcher: new Fetcher({ baseURL: 'https://api.example.com' }),
    endpoint: '/auth/refresh',
  }),
}).applyTo(fetcher);

/** The roles the service checks: the shared views' writer, the system views' writer. */
const SHARED_WRITER = 'view-store.shared-writer';
const SYSTEM_WRITER = 'view-store.system-writer';

function permissions(): ViewPermissions {
  const sharedWriter = hasRole(SHARED_WRITER);
  return {
    createPersonal: true,
    createShared: sharedWriter,
    reorder: true,
    setDefault: true,
    // Publish, edit and unpublish stored system views; left out, refused.
    editSystem: hasRole(SYSTEM_WRITER),
    instance: id => {
      // A system view declared in code is always read-only.
      const editable = !isSystemInstanceId(id);
      return {
        save: editable,
        rename: editable,
        delete: editable,
        changeAudience: editable && sharedWriter,
      };
    },
  };
}

export const store = new WowViewStore({ fetcher, permissions });
```

Hand `store` to `new ViewEngine({ store, resources })`.

### The owner is the audience

A personal view belongs to the reader. A shared view belongs to the reserved owner `(shared)`, and a stored system view to the owner `(system)` of the tenant `(platform)`; the store acts as them with the `Wow-Scope` header. Naming them is all the header grants: they are the service's reserved targets, which any of its callers names, and they reach no other tenant and no other scope. The service's operator routes read no `Wow-Scope`, so they refuse a request that names one (`400 wow.request.malformed`). "Make shared" and "Make personal" move a view to the other owner in place, keeping its id, so a board that shows it keeps showing it.

Preferences and a dataset's wording are one per space: a reader whose identity names a space reads and writes those of that space, and one that names none those of no space, so what a reader sets in one space neither shows nor blocks what it sets in another. Naming the reserved owner `(shared)` keeps the reader's space, so shared views and the shared preferences are kept apart by space too.

Every reader reads shared and stored system views. Writing shared views (sharing a personal one among them), the shared preferences and the tenant's dataset wording takes the role `view-store.shared-writer`; writing system views takes `view-store.system-writer`, a platform role, which counts only for a caller of the tenant `(platform)`: one of another tenant that holds it is refused on every request ([Platform roles](../../operate/security#platform-roles)). The service authorizes every write; `permissions` in the front end only decides which buttons are enabled, so answer it by the same roles, or a button is enabled whose write is then refused.

| Permission | Buttons | When left out |
| --- | --- | --- |
| `createPersonal`, `createShared` | Save as a personal or a shared view | required |
| `reorder`, `setDefault` | Reorder, set as default | required |
| `instance(id).save`, `rename`, `delete` | Save, rename, delete a view | required |
| `instance(id).changeAudience` | Make shared, make personal | allowed |
| `editSystem` | Publish as a system view; edit and unpublish stored system views | **refused** |
| `editDatasetWording` | Edit the wording of the definition's dataset: its title, record noun and field labels | **refused** |

`editSystem` and `editDatasetWording` are the permissions whose silence refuses: a system view reaches every reader of every tenant, and the wording every reader of the tenant in its space, so only a host that says so opens them.

### System views

A definition's view list merges system views from three places:

| Source | Where | Who changes it |
| --- | --- | --- |
| Code | The definition's `views`, ids `system:…` | Nobody: a release |
| Configured | The service's `wow.view-store.system-views` | Nobody: a restart |
| Stored | Views of the owner `(system)` in the tenant `(platform)` | Readers with `editSystem`, at once |

Publishing a view as a system view makes a copy; the source view stays as it was. A system view never changes audience.

A tenant overrides a system view with a saved view of its id. `GET /view-store/views/{id}` answers a saved view before a system view of the same id. `CreateView` refuses only an id that starts with `system:`, kept for the views declared in code, so a configured or stored system view's id can be taken. A shared view of that id, which a shared writer of the tenant and app creates, answers in the system view's place for every user of that tenant and app. A personal view of that id answers in its place for its owner only. Delete the saved view, and the system view answers again. The view store's contract suite holds this rule: `ViewStoreContract`'s `a view by id should be read personal, then shared, then system, in the caller's application`.

### Long lists

The engine reads a definition's saved views page by page, up to `RuntimeLimits.maxListedViews` (1000 by default). A definition with more lists the first 1000, and the view list and Manage views say "Only the first 1000 views are listed; a link to another still opens it": a view past the cap still opens from its address or a board. A host whose definitions hold more raises the limit (`new ViewEngine({ limits: { maxListedViews: 5000 } })`).

### Writes and retries

- Every write sends the port's request id as `Wow-Request-Id` and the revision as `If-Match`, and waits for the snapshot. The service deduplicates request ids, creations included, so a retry is answered with the first attempt's outcome. A write whose outcome is unknown stays so, under its request id, until a retry is answered from where the write is handled: a gateway's refusal, a sign-in that ran out or a refusal at the service's admission does not settle it.
- A stale revision is `CONFLICT`, carrying the view as it is now.
- The service answers every system view of a definition, each stored one as it is stored; the shared and personal views are read page by page. The engine reads up to `maxListedViews` in all ([Long lists](#long-lists)), and a view past the cut is still read by its id.
- **Read freshness (`Wow-Freshness`)**: `GET /view-store/system-views`, `GET /view-store/views/{id}`, and snapshot cursor queries carry the `Wow-Freshness` header. `WowViewStore` merges the worst reported level (`current < unknown < rebuilding < behind`) across requests and forwards it through `ReadOptions.onFreshness` on `list`, `get`, and `getPreferences` (absent or unrecognized headers report `unknown`). The engine exposes this on `ViewListing.freshness`, `OpenOptions.onFreshness`, `useViewList`, and `useOpenView`, surfacing warning notices in the view list, switcher, view manager, and opened view status bar whenever the store is `rebuilding`, `behind`, or `unknown`.

### Errors

Every rejection is a [`ViewStoreError`](../../reference/typescript/wow-view-engine/store.md#api-ViewStoreError). The store reads the service's error code first, and the HTTP status only when no known code came back:

| Code | From | Meaning |
| --- | --- | --- |
| `CONFLICT` | `wow.aggregate.version-mismatch`, `wow.command.request-id-reused`; 409, 412 | Someone wrote first |
| `NOT_FOUND` | `wow.aggregate.not-found`, `wow.aggregate.deleted`; 404, 410 | The view is gone, or is not the caller's to see |
| `FORBIDDEN` | `wow.auth.*`, `wow.aggregate.forbidden`, a read-only system view; 401, 403 | Not this caller's to change |
| `INVALID` | The view store's validation, a missing application, a request `wow-client` refused before sending (`WowRequestError`); 400, 422; a decision of the service that threw, a 500 | The request is wrong as built, or the service cannot carry it out |
| `UNAVAILABLE` | A retryable problem (unless it settles the command), a timeout, no answer | Unknown outcome: a retry with the same request id is safe |
| `UNSUPPORTED` | A 404 with no error code of the service's; a gateway's own is none | The server offers no view store |

The service's own code stays in `detail.code`; `WowViewStoreErrorCodes` names the view store's codes. The engine handles all of these; do not wrap them.

## In an application made by `createWowViewApp` {#in-a-view-app}

`createWowViewApp` takes the store as its `store` option and decides which one it is once. Every read and write waits for that decision, so a view never lands in a store the list does not read:

| `store` | Where the views are kept |
| --- | --- |
| `'local'` (the default), `{ kind: 'local', ... }` | This browser; nothing is asked of a server |
| `'ephemeral'`, `{ kind: 'ephemeral', seed }` | Memory, until the page is left |
| A store such as a `WowViewStore` | That store, and never another: when its server says it has no view store, `ready()` and every call fail with `UNAVAILABLE` |
| `{ kind: 'auto', remote, fallback }` | `remote`, or `fallback` (`'local'`, or `'ephemeral'`) where the server says it has no view store |

Only a 404, a 501 or `available: false` says there is no view store. A timeout, a server error, a refused caller or a malformed answer is a failure, and `ready()` rejects with it. With `{ kind: 'auto' }` the list fails too, rather than showing the browser's views in place of the server's; a store you gave is still read. The next `ready()`, or the next call, asks again.

With a store that answers `capabilities()`, what a reader may do follows the server's answer for the audience of each view, together with the store's own `permissions`. Until the server has answered, nothing is offered that writes.

## A store of your own {#a-store-of-your-own}

Not for a Wow backend: `WowViewStore` already handles replays, audience moves, system-view versions and error codes, which is where a hand-written store goes wrong. Write a `ViewStore` only for another backend:

- Implement `list`, `get`, `create`, `save`, `rename`, `delete`, `getPreferences` and `setPreferences`. `changeAudience` and `permissions` are optional.
- Keep the two rules: a stale revision throws `CONFLICT` with the current instance; a repeated request id answers the first outcome.
- Answer `list` a page at a time: `{ items, nextCursor }`, the first page without a `cursor` and each next one with the `nextCursor` before it, `null` after the last. Keep the order across pages (system, shared, personal, each oldest first). Every read takes `{ signal }` and every write `{ requestId, signal }`; hand the signal on to the request.
- Never issue an id starting with `system:`, nor the id of a deleted view: boards and preferences keep naming it, and would show the new view in its place.
- Refuse a list cursor or a revision you did not issue as `INVALID`: it is malformed, not stale.
- Map the backend's failures onto the codes the engine knows, and set `undecided: true` on a refusal given before the backend looked the request id up, such as a gateway's 400 or a 401, and on an answer that says this attempt committed nothing, such as a 429 or a read before the write: on a retry, the engine then keeps the write unknown instead of refused, where an earlier attempt may have been carried out. Have the backend say when it did, by sending the id back with its answer. Where it had looked the id up and refused the write, and a read after that failed, set `undecided: false`: no attempt is open any more; if that read fails after any other refusal, set `true`. A write that landed and cannot be read back is `UNAVAILABLE`, whatever refused the read:

<!-- typecheck: file=storeErrors.ts -->

```ts
import {
  ViewStoreError,
  type ViewStoreErrorCode,
} from '@ahoo-wang/wow-view-engine';

const BY_STATUS: Record<number, ViewStoreErrorCode> = {
  400: 'INVALID',
  401: 'FORBIDDEN',
  403: 'FORBIDDEN',
  404: 'NOT_FOUND',
  409: 'CONFLICT',
  410: 'NOT_FOUND',
  412: 'CONFLICT',
  422: 'INVALID',
};

/**
 * One failed answer, as an error the engine reads; `decided` when the backend
 * had looked the write's request id up before it answered.
 */
export function storeError(
  status: number,
  message: string,
  decided: boolean,
): ViewStoreError {
  const code = BY_STATUS[status] ?? 'UNAVAILABLE';
  // The server answered but could not handle it: the engine says "cannot
  // handle it right now" rather than "cannot reach the server".
  if (code === 'UNAVAILABLE')
    return new ViewStoreError(code, message, {
      reachable: true,
      // Nothing took a 429: it leaves no write open.
      ...(status === 429 ? { undecided: true } : {}),
    });
  // A refusal of this attempt alone leaves an earlier one unknown.
  return new ViewStoreError(code, message, decided ? {} : { undecided: true });
}
```

### Run the conformance suite

The port has a conformance suite that `MemoryViewStore` and `WowViewStore` both run: lists, visibility, writes, stale revisions, system views, replays, preferences, audience changes. It is a test file in the repository, [`viewStoreConformance.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/test/conformance/viewStoreConformance.ts), not published to npm. Copy it from the tag of the version you use, point its imports at the package, declare what your store can do, and connect it:

<!-- typecheck: skip — imports the test file copied from the repository and your own store -->

```ts
import { describeViewStoreConformance } from './viewStoreConformance';
import { MyViewStore, openTestBackend } from '../src/myViewStore';

describeViewStoreConformance({
  name: 'MyViewStore',
  capabilities: {
    owners: true, // two owners are two users
    personalViews: true,
    changeAudience: true, // implements the optional changeAudience
    idempotentCreate: true, // a replayed create answers the first view
    systemViews: { definitionId: 'conformance-system' }, // the backend serves at least one read-only system view for it
    storedSystemViews: true, // create({ scope: 'system' }) keeps an editable system view
  },
  connect: async () => {
    const backend = await openTestBackend();
    return ({ owner }) => new MyViewStore({ backend, owner });
  },
});
```

A capability you do not declare skips the cases that need it, by name.
