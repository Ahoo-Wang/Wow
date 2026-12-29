---
title: TypeScript
description: The Wow TypeScript packages, what boilerplate and drift they eliminate, which a front end needs, and the versions and peers they take.
---

# TypeScript

In a traditional microservice stack, every backend domain change ripples into hand-written TypeScript DTOs, URL strings, polling loops for async workflows, ad-hoc query forms and fragile AI wrappers. In Wow, **one service Manifest drives the entire front-end and AI stack**: routes, waits, exact-number serialization, error codes, query fields, interactive views and AI tool schemas stay in lockstep with the Kotlin domain model.

| Pain in traditional front-end stacks | What Wow TypeScript eliminates |
| --- | --- |
| **Hand-maintained DTOs & API drift** | `wow-generator` generates typed clients directly from `manifest/baseline.json`; `generate --check` breaks CI the moment backend and frontend diverge |
| **Polling loops & duplicate clicks on async workflows** | `WaitPlan` waits across commands, snapshots and cross-context Sagas in a single call (or SSE progress stream), with UUIDv7 `Wow-Request-Id` idempotency built in |
| **Silent `BigDecimal` / `Long` corruption in JS** | `int64`, `bigint` and `decimal` fields type as exact digit `string`s and serialize unquoted on the wire—zero IEEE-754 rounding bugs |
| **Rebuilding list/filter/chart/dashboard pages per entity** | `@ahoo-wang/wow-view-engine` turns any query route or dataset into a configurable workbench, embed or dashboard—starting in 5 lines (`<QuickTable />`, `<QuickAnalysis />`) |
| **Brittle DOM-scraping or unguarded AI copilots** | `@ahoo-wang/wow-ai-tools` exposes 16 manifest- and runtime-grounded tools with fail-closed allowlists, two-phase approval and idempotent write recovery |

```mermaid
flowchart LR
    Model["Kotlin Domain Model<br>Aggregates · @Sensitive · Policies"] --> Manifest["Manifest<br>baseline.json"]
    Manifest --> Gen["wow-generator<br>Typed Clients & Contracts"]
    Gen --> Client["wow-client & wow-react<br>WaitPlan · Query DSL · Hooks"]
    Client --> View["wow-view-engine & wow-view-store<br>Quick Embed · Workbench · Dashboards"]
    View --> AI["wow-ai-tools<br>In-App Copilot & MCP Tools"]
    Manifest -.-> AI
```

## The packages

All six packages live under [`typescript/`](https://github.com/Ahoo-Wang/Wow/tree/main/typescript) and build on [Fetcher](https://fetcher.ahoo.me/), a general HTTP client you configure once with your base URL and auth interceptors:

| Package | Does | Needs |
| --- | --- | --- |
| `@ahoo-wang/wow-client` | Commands with cross-context `WaitPlan`s, state reads, typed snapshot/event/dataset queries (`/dsl`), service routes (`/routes`), Manifest and RFC 9457 problems | `@ahoo-wang/fetcher`, `@ahoo-wang/fetcher-eventstream` |
| `@ahoo-wang/wow-generator` | Generates typed clients and error/wait contracts from a service's Manifest (or any OpenAPI 3 document). CLI `wow-generator` | `wow-client` |
| `@ahoo-wang/wow-react` | React 19 hooks keeping a query, its result, pagination/streaming and loading state | `wow-client`, React 19 |
| `@ahoo-wang/wow-view-engine` | Configurable data views over Wow routes and datasets: 5-line `<QuickTable />` / `<QuickAnalysis />` embeds, workbenches, kanban boards and dashboards | `wow-client`, React 19 |
| `@ahoo-wang/wow-view-store` | Persists saved views, preferences and tenant dataset wordings on Wow's view store service (`platform/view-store`) | `@ahoo-wang/fetcher`, `wow-view-engine`, `wow-client` |
| `@ahoo-wang/wow-ai-tools` | Protocol-neutral AI tools (`/client`, `/registry`, `/view`) for headless MCP servers and in-app copilots with two-phase approval and idempotent writes | `wow-client` (optional: `wow-view-engine`, React 19) |

A front end that only sends commands and queries needs `wow-client` and `wow-generator`. Add `wow-react` for React query hooks, `wow-view-engine` (+ `wow-view-store`) for self-service data views, and `wow-ai-tools` to plug in an AI assistant or MCP server.

## Versions and peers

The packages are released with Wow, from the same tag and with the same version: `@ahoo-wang/wow-client` 10.0.0 belongs to Wow 10.0.0. Use one version for every Wow package of an application, matching the services it calls. Keep the packages on one minor with a `~` range or exact versions; [Compatibility and Versions](./compatibility#versions) explains what a minor may change.

| Requirement | Range |
| --- | --- |
| Node.js, for the generator, MCP servers and SSR | `>=22.12.0` |
| Module format | ES modules only (`"type": "module"`); CommonJS on Node.js `>=22.12.0` loads them via `require(esm)` |
| TypeScript | 6 or later; CI checks the packages on 6.0 and the latest 7.x |
| `@ahoo-wang/fetcher`, `fetcher-eventstream` (and `fetcher-decorator` for OpenAPI clients) | `^5.1.5 \|\| ^6.0.0 \|\| ^8.0.0-rc.1` |
| React and React DOM, for `wow-react`, `wow-view-engine` UI and `wow-ai-tools/registry` | `^19.0.0` |
| `@ahoo-wang/wow-client`, for the other Wow packages | the same minor, `~x.y.z` |

Every peer is installed by the application, so it owns each version.

## Install

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
pnpm add -D @ahoo-wang/wow-generator typescript
```

## Continue by task

| Task | Read |
| --- | --- |
| Generate the typed clients of a service from its Manifest | [Generate a Client](./generate) |
| Send commands and wait across snapshots and Sagas | [Send Commands](./commands) |
| Read aggregate state, query snapshots, events and datasets | [Read and Query](./queries) |
| Run Wow queries inside React components | [React Hooks](./react) |
| Embed quick tables/charts or build a configurable workbench | [View Engine](./view-engine/) |
| Add a safe in-app AI copilot or MCP server | [AI Tools](./ai-tools) |
| Look up a package's full API | [TypeScript reference](../reference/typescript/) |

The routes, headers and problems the clients send and read are listed in the [HTTP API](../reference/http), and the queries in the [Query Language](../reference/query-language).
