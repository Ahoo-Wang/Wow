---
title: Data in a Wow System
description: How one Wow event log powers real-time snapshot queries, audit event streams, governed ClickHouse datasets, self-service workbenches and safe AI assistants with one query language and zero permission drift.
---

# Data in a Wow System

Traditional systems split operational reads, audit history, BI warehouses and AI assistants into separate stacks—each with its own query syntax, ETL scripts and hand-synced permission tables. In Wow, **every queryable model flows from the same event log, speaks the same [Query Language](../reference/query-language), and enforces the same tenant, access policy and `@Sensitive` masking rules**.

| Pain in traditional data stacks | What Wow eliminates |
| --- | --- |
| **Separate REST filters, SQL reports & ETL glue** | Snapshots, event streams and ClickHouse datasets all answer one typed query grammar and self-describe their capabilities via `GET …/query` |
| **Broken BI security & leaked PII** | `@Sensitive` masking and aggregate `AccessPolicy` rules flow automatically into ClickHouse via `wow_catalog` lineage; unauthorized left-join columns mask without distorting totals |
| **Re-coding dashboards for every business question** | Any query route or published dataset plugs straight into [The Workbench](./workbench), [Wow Insights](./insights) or 5-line `<QuickTable />` / `<QuickAnalysis />` embeds |
| **Unsafe text-to-SQL AI bots** | Both the `wow-data-query` Agent Skill and `@ahoo-wang/wow-ai-tools` query only declared descriptors and respect every server-side scope and mask |

```mermaid
flowchart LR
    Log[("Event Log<br>Source of Truth")] --> Snap["Snapshots<br>Current State"]
    Log --> Events["Event Streams<br>Full Audit History"]
    Log -->|ClickHouse Sink + wow_catalog| CH[("ClickHouse<br>Governed Datasets")]
    Snap & Events & CH --> QL["One Query Language<br>Tenant · AccessPolicy · @Sensitive"]
    QL --> UI["Workbench · Wow Insights<br>QuickTable / QuickAnalysis"]
    QL --> AI["AI Assistants & Agents<br>wow-ai-tools · wow-data-query"]
```

## Three models, one query language

| Model | One record is | Route | Read it for |
| --- | --- | --- | --- |
| Snapshots | An aggregate's latest state, with its system fields | `POST /<context>/<aggregate>/snapshot/query` | What things are now: open orders, products by price |
| Event streams | One commit of an aggregate, with its events | `POST /<context>/<aggregate>/events/query` | What happened and when: orders cancelled last week, a product's price changes |
| Datasets | A row of an analytical table over the warehouse | `POST /wow/dataset/<context>/<name>/query` | Analyses across aggregates and services: sales by region and month |

Snapshots and event streams are served directly by the service that owns the aggregate, moments after it commits ([Reading Your Own Writes](../concepts/read-models#reading-your-own-writes); event streams can also lag when read from a replica or an Elasticsearch store via `query.events.store`). Datasets read from the ClickHouse warehouse (or PostgreSQL for local service datasets) that the sink fills from the event log, and are declared either inside a service ([Publish Datasets from a Service](../guide/datasets)) or across services in the [Analytics Catalog](./datasets).

## What a model admits

Each model describes itself. A `GET` on its query route answers its capability descriptor: every field with its types, the operators its filter takes, whether it sorts, groups and aggregates, the collections a query can reach into, and the limits. The descriptor carries a digest of itself as its `ETag`, so a client caches it and asks again with `If-None-Match`. A query that asks for something the model does not admit is refused before it runs, each violation naming its rule ([Errors](../reference/query-language#errors)).

## What a caller sees

A query never names its caller's scope; the service applies it. Each caller reads only the records of its own tenant, and of its own owner and space where the aggregate keeps them; a caller allowed to act across scopes names another in `Wow-Scope`. A dataset's rows carry the tenant, owner and space of their subject, and governed aggregate sources enforce their `AccessPolicy` automatically. A field declared sensitive is masked in every answer of the public port: neither `DISPLAY` nor `CONFIDENTIAL` fields are compared by default (`wow.query.sensitivity.display-comparable: true` enables filtering and sorting on `DISPLAY`; `CONFIDENTIAL` never compares) ([Identity](../concepts/identity)).

## Where to go next

| Role | Task | Read |
| --- | --- | --- |
| Business user / ops | Explore data, build charts and save dashboards with no code | [The Workbench](./workbench) & [Wow Insights](./insights) |
| Data analyst | Filter, group, window and measure with the JSON query language | [Query for Analysis](./querying) |
| Platform data steward | Define, govern, review and publish cross-service ClickHouse wide tables | [Datasets and the Analytics Catalog](./datasets) |
| Platform / app architect | Deploy the self-service BI portal and unify datasets behind one BFF | [Wow Insights & Federated Datasets](./insights) |
| AI / product engineer | Query from a CLI/IDE agent or embed an in-app AI copilot / MCP server | [AI Agents & Assistants](./agents) & [AI Tools](../typescript/ai-tools) |
| Backend / frontend dev | Query from TypeScript or Kotlin, or look up every operator and error code | [Read and Query](../typescript/queries), [Query Snapshots](../guide/queries), [Query Event Streams](../guide/event-queries), [Query Language](../reference/query-language) |
