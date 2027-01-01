# Wow View Store (`view-store-service`)

Persistent backend for [`@ahoo-wang/wow-view-engine`](../../typescript/wow-view-engine) and Wow platform consoles — storing **saved views, dashboards, user preferences, and dataset display wordings** as event-sourced Wow aggregates with built-in multi-tenant, per-application, and per-space access control.

## What it provides

Built on Wow itself, `view-store-service` replaces ad-hoc JSON-blob tables with full audit history, optimistic concurrency, and uniform `@Access` isolation:

| Aggregate | Stores | Visibility & isolation |
| --- | --- | --- |
| `View` (`ViewState`) | Personal, shared, and system saved views & dashboards | Scoped by `app_id`, `tenant`, `owner`, and `space`; shared/system writes gated by `view-store.shared-writer` and `view-store.system-writer` |
| `ViewPreferences` (`ViewPreferencesState`) | Per-user, per-space view order, default view, auto-run, and last-opened dashboard tabs (`order`, `defaultInstanceId`, `autoRun`, `lastTabs`) | Exact space + owner + `app_id` isolation via `AccessPolicy` |
| `DatasetWording` (`DatasetWordingState`) | Per-space friendly labels and descriptions layered over dataset fields | Exact space + `app_id` isolation via `AccessPolicy` |

## Modules

| Module | Gradle project | Contents |
| --- | --- | --- |
| [`view-store-api`](view-store-api) | `:view-store-api` | `view-store` context commands, events, and values |
| [`view-store-domain`](view-store-domain) | `:view-store-domain` | `View`, `ViewPreferences`, and `DatasetWording` aggregates with `@Access` attributes |
| [`view-store-server`](view-store-server) | `:view-store-server` | Spring Boot host (`:8080`, internal `:9090`) and `AccessPolicy` beans |

## Run locally (JDK 21)

From the repository root:

```bash
./gradlew :view-store-server:run
```

Listens on `http://localhost:8080` (Swagger UI: `http://localhost:8080/swagger-ui.html`).

- **Profiles:** runs on the memory backend in `dev` by default; activate `postgres` or `mongo` for durable storage and snapshot queries, `kafka` for cross-context commands, and `cosec` behind the CoSec gateway.
- **Snapshot queries are required:** the service does not start on a node that serves none for its aggregates, such as the memory backend with `wow.query.memory.enabled: false`. While the view snapshots are rebuilding or behind, a view or a claim it cannot decide on is answered `503` (`wow.storage.unavailable`), not as missing; system views still open.
- **Connect from TypeScript:** use `@ahoo-wang/wow-view-store` or `createWowViewApp({ store: { kind: 'auto', ... } })` so apps automatically use `view-store-service` when mounted and fall back cleanly to `localStorage` otherwise.

## Learn more

- [Saved Views & Storage Guide](https://wow.ahoo.me/typescript/view-engine/storage) — `ViewStore`, `createWowViewApp`, and console integration
- [`wow-view-store` Reference](https://wow.ahoo.me/reference/typescript/wow-view-store/) — client API and persistence contract
- [Module Configuration Keys](https://wow.ahoo.me/reference/module-configuration) — `wow.console.view-store.*` relay settings
