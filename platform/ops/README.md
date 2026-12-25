# Wow Ops Service & Console

Centralized, cross-service **failure operations and live bounded-context topology** for Wow v10 deployments — built as a Wow service itself.

## Why it matters

In traditional message-driven systems, one poison-pill message either stalls an entire Kafka partition or lands in an unordered dead-letter queue that breaks per-entity ordering. Wow isolates failures by **per-aggregate parking**: one broken aggregate pauses while every other aggregate keeps flowing.

The Ops Service aggregates parked entries and static topologies from every Wow service into one place:

- **Cross-service failure queues:** filter, group, and inspect failure clusters across all contexts, subscriptions, and error types without touching production databases.
- **Surgical operator actions:** retry, skip, mark recoverable, or override retry backoff per parked aggregate — Ops never mutates another service's store directly; its saga sends `wow.ledger.*` commands to the owning service and tracks every action's full event timeline.
- **Live L1 / L2 topology maps:** inspect every active bounded context, cross-context command/stream edge, aggregate command→event flow, and causal saga chain — or drop a local `manifest.json` for offline inspection.

## Modules

| Module | Gradle project | Contents |
| --- | --- | --- |
| [`ops-api`](ops-api) | `:ops-api` | `ops` context commands, events, and values for `parked` and `topology` aggregates |
| [`ops-domain`](ops-domain) | `:ops-domain` | `Parked` and `Topology` aggregates plus the ops action-dispatch saga |
| [`ops-server`](ops-server) | `:ops-server` | Spring Boot host (`:8088`), serving the console UI and `(platform)`-tenant APIs |
| [`console`](console) | `wow-ops-console` | React + `@ahoo-wang/wow-view-engine` console ([console/README.md](console/README.md)) |

## Run locally

Build the console once, then start the server (JDK 21):

```bash
pnpm install
pnpm --filter wow-ops-console^... build
pnpm --dir platform/ops/console build

./gradlew :ops-server:run
```

Open `http://localhost:8088` (Swagger UI: `http://localhost:8088/swagger-ui.html`).

- **Profiles:** runs in memory in `dev` by default; activate `postgres` or `mongo` for durable storage, `kafka` to ingest parked ledgers from other services, and `cosec` behind the CoSec gateway (`ops.viewer` / `ops.operator` platform roles in tenant `(platform)`).
- **Shared saved views:** set `wow.console.view-store.enabled: true` to persist views and preferences in [`view-store-service`](../view-store) instead of browser localStorage.

## Learn more

- [The Ops Service and Console](https://wow.ahoo.me/operate/ops-console) — deployment, webhooks, RBAC, and operational runbooks
- [Failures and Retries](https://wow.ahoo.me/guide/failures) — `@Retry` budgets, failure classification, and per-aggregate parking
- [Console development & E2E tests](console/README.md)
