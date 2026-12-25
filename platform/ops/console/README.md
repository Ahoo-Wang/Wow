# Wow Ops Console

The operator's console of the wow-ops service: every service's parked entries in one place, and an operator's actions on them. Ops never retries or skips anything itself: each action is recorded on the entry and sent by the ops saga to the owning service as the ledger's system command (`wow.ledger.*`), which runs it; what came of it arrives as the service's next record.

It replaces the 9.x compensation dashboard, which left with the 9.x code and stays on `v9`.

## What it does

- **Overview** (the home page, `/#/overview`): the overview's system board (`src/views/overview.ts`), embedded in the view engine's interactive tier. Its one filter is a window over when the entries failed (the last 7 days until another is picked). The numbers: parked in the window and in all, needing attention, scheduled, unrecoverable, resolved; each opens the queue it counts when pressed. One colour per status on every chart of it. Parked over time (by day, a stacked bar per status), by status, the top 10 failure clusters, by context, the top failing subscriptions, and the entries needing attention. A cluster opens its parked entries in the workbench. It reads again every 15 seconds.
- **Parked entries** in the view engine's workbench (`@ahoo-wang/wow-view-engine`), over `POST /ops/parked/snapshot/query`. The system views are an operator's queues: _Needs attention_ (exhausted or unrecoverable), _Scheduled_, _Unrecoverable_, _Resolved_, _Parked_ (not resolved), _All_; and analyses of every parked entry: _Parked by context_, _Failure clusters_ (by error type, context and subscription, with the first and last failure; a row drills into its entries), _Top failing subscriptions_ and _Parked over time_. Every field filters, sorts and groups as the service's descriptor allows: context, service, subscription, aggregate, status, error type, recoverability, the operator's request, the outcome, attempts and the times (`state.failedAt` is the time filter; the times are epoch milliseconds the query engine knows as such, `@QueryTemporal`, so they bucket by day). By default saved views are kept in this browser (`ViewStore.local`): a view is saved without asking who it is for, nobody else sees it, and none offers a link. Enable `wow.console.view-store.enabled: true` on the ops server (see [How it is served](#how-it-is-served)) to store views and preferences in `view-store-service` instead.
- **Detail** of an entry (the address keeps it, `?id=`): its cause (the error type and the message, as the owning service recorded them, with a copy button), the owning aggregate and where it parked, its attempts against its retry spec (durations said for a reader: `PT1M` as 1 min), the operator's last request and how it was resolved. Then its **history**, newest first: the entry's own event streams (`POST /ops/parked/events/query`) read as a timeline — parked, parked again, each retry the service recorded, each operator's request and who asked, and the resolution. It is read whole, newest first, 1,000 streams a request, each request past the oldest version the one before read, until the service says no more matched; past 10 requests (the newest 10,000 streams) the timeline says its earlier steps are not shown, and its oldest record reads as recorded, not compared with one that was not read. A request that fails fails the history. It is read again whenever the entry is.
- **Actions**: retry (with a reason), skip (with a reason), mark recoverable, apply a retry spec. The form checks the spec as the service does (`src/views/kotlinDuration.ts`, Kotlin's `Duration.parse`; the count an `Int` from 0), against one table of inputs the service's own test reads too (`platform/ops/ops-server/src/test/resources/apply-retry-spec-inputs.json`). Each asks first, runs over one entry or a selection, waits for the entry's snapshot (`Wow-Wait: snapshot`), and reports that it was sent to the owning service. A refusal is said in the service's words and code (`application/problem+json`: `ops.parked.resolved`, `ops.parked.invalid`, `wow.auth.forbidden`, ...); a refusal of what the form sent (`wow.command.invalid`, `wow.command.malformed`) brings the form back with what was typed, each violation under its field. Rows are named by the aggregate they park (`Select pay-1b88e0d4`), not the ops id. A resolved entry takes no action.
- **Topology** (`/#/topology`): reads active bounded-context topologies over `POST /ops/topology/snapshot/query` (`state.status = active`), every page of them through the service's cursor, by aggregate id (the context's name) ascending, at its default page size; past 50 pages the page says the map is cut, and the map, the inspector's counts and search say they hold the first contexts by name. A page that fails fails the read (leaving the estate unknown rather than empty when nothing is loaded, or keeping the last known map on a failed refresh); leaving the page stops it. Offers two zoomable views and a right-hand inspector: **L1 Context Map** (all synced bounded contexts and cross-context edges, including commands referenced by class under an unnamed-context placeholder, click to inspect contracts or drill down) and **L2 Context Inside** (inbound and outbound boundaries — including command receipts — grouped by peer context with one-click jump, composite aggregate cards showing commands → `produces` → events, `SAGA` / `Projection` / `Reactor` processors, search showing the first 12 matches and how many more are hidden, layer filters marked on the Layers button and distinguishing switched-off layers from truly empty sections, and handler-level causal chain highlighting). Operators (`ops.operator`) can remove decommissioned contexts (`RemoveTopology`, waiting on `Wow-Wait: snapshot`). Local `manifest.json` files can also be imported in the browser for offline preview.
- **Updates**: every record view and the overview read the entries again every 15 seconds, and right after an action. The ops service streams no changes of its snapshots (a query's `list` can answer as server-sent events, but it ends with the list), so the console polls.
- **Sign-in**: a deployment of the ops service (its `cosec` profile, behind the CoSec gateway that verifies it) takes a CoSec access token: the operator signs in by pasting one (`/#/caller`), which the console keeps where CoSec front ends keep theirs (`cosec-token`, `@ahoo-wang/cosec-fetcher`), so a single sign-on that stored one signs the console in too. Every request to the console's own origin carries it (`Authorization: Bearer`). The app the gateway decides the request in is the one the token is issued for (its `aud`): no header names it (the console sends no `CoSec-App-Id`, which a CoSec 8 gateway would not read), and on a route that names an app (`cosec-app-id`) takes only that app's tokens. The console reads the operator from the token (its subject, tenant and roles); the service needs the role `ops.viewer` or `ops.operator` to read parked entries and topologies, `ops.operator` to act on entries or remove topology contexts, and both are platform roles, which count only for an operator of the platform's tenant, `(platform)`, where every tenant's entries and topologies are. The gateway verifies the token and forwards the operator to the service in `CoSec-Identity`; the service reads only that. The console cannot refresh the token: a token refused (401, by the gateway or the service) signs it out, and the sign-in page says why (expired, or refused). For a local run, the ops service reads the caller from headers instead (`Wow-User`, `Wow-Tenant`, `Wow-Roles`), only in a development profile (`./gradlew :ops-server:run` and the end-to-end suite run it in `dev`; a request without `Wow-User` is 401); the same page names one and keeps it in this browser (`src/services/caller.ts`). A deployment refuses such a caller, which signs it out and says so.
- English and Chinese: the first of the browser's languages it speaks, until the menu picks one.
- Light, dark and system colour modes: follows the system by default until the theme menu picks one, kept in this browser (`wow-ops-console.color-mode`).

What it does not show of the 9.x dashboard: a failure's stack trace. The owning services record a failure as `<exception class>: <message>` (the published entry's `reason`) and send no stack trace, so the cause is that line; the error type is its class (`state.errorType`).

The client is generated from the ops service's Manifest (`src/generated/`, by wow-generator, on `@ahoo-wang/wow-client`); `src/generated.test.ts` regenerates it and compares byte for byte.

## How it is served

The ops server serves the console's build as static files (`spring.web.resources.static-locations`, `platform/ops/ops-server/src/main/resources/application.yaml`): the distribution (`./gradlew :ops-server:installDist`) copies `dist/` into its `ui/` folder, and `./gradlew :ops-server:run` serves `../console/dist/` from the project directory. Build the console first. The console uses a hash router (`/#/overview`, `/#/parked`, `/#/topology`), so the server needs no fallback for its pages.

By default saved views stay in browser storage (`wow.console.view-store.enabled: false`). To store views and preferences in `view-store-service` instead, enable `wow.console.view-store.enabled: true` on the ops server (read by the browser from `GET /console-config.json`): either route `/view-store/**` (optionally under a same-origin `wow.console.view-store.base-path`) through your gateway, or set `wow.console.view-store.upstream-url` to enable the server-side `/view-store/**` relay.

## Develop

From the repository root, once:

```bash
pnpm install
pnpm --filter wow-ops-console^... build
```

Then, in `platform/ops/console`:

```bash
pnpm dev          # Vite on :5173, forwarding /ops and /wow to OPS_SERVER (http://localhost:8088)
pnpm lint
pnpm test         # Vitest: unit and component tests
pnpm build        # tsc and vite build into dist/
pnpm generate     # regenerate src/generated/ from the ops server's Manifest baseline
```

## End to end

`pnpm test:e2e` runs Playwright against the real ops server in a JVM of its own, on its memory backend, which serves its snapshot queries, serving `dist/` (`e2e/start-ops-server.mjs`; Playwright starts and stops it). The owning services' ledgers are the server's ledger simulator (`LedgerSimulatorRoutes`, in the ops server's test classes). Build first, from the repository root, with JDK 21:

```bash
./gradlew :ops-server:installDist :ops-server:testClasses
pnpm --dir platform/ops/console build
pnpm --dir platform/ops/console test:e2e   # OPS_E2E_CHANNEL=chrome uses the installed Chrome
```

A second server runs in its `cosec` profile, as a deployment does, for `e2e/cosec.spec.ts`, behind a stand-in of the CoSec gateway (`e2e/cosec-gateway.mjs`, port `OPS_E2E_COSEC_PORT`, 18189; the server on `OPS_E2E_SERVICE_PORT`, 18190): the suite issues CoSec access tokens, the stand-in verifies them and forwards the caller in `CoSec-Identity` as CoSec's gateway encodes it, a request without a token goes on with no identity, and a client's own `CoSec-Identity` is stripped (the server holds no secret). The operator signs in with a token, a viewer's actions are refused, a principal with neither `ops.viewer` nor `ops.operator` reads nothing (403), every request carries the token and no `CoSec-App-Id`, an expired, refused or revoked token (`token-expired`, `token-invalid`, `token-revoked`, answered as CoSec's gateway answers them) signs the console out, so does a token the gateway holds as expired while the browser's clock still holds it valid (the CoSec client alone would try to refresh it and keep the session), and no identity header a client sends is trusted.

`WOW_OPS_URL` runs the suite (without the CoSec part) against a server already running with the same configuration.
