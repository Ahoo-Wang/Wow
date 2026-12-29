---
title: Start Here
description: Seven role-based paths through the Wow documentation, each listing the pages to read in order.
---

# Start Here

Pick the path that matches your role. Each lists the shortest reading order to get productive; the rest of the site is there as a reference when you need it.

## Deciding whether to use Wow

1. [Why Wow](./why-wow): what boilerplate and distributed-systems hazards Wow eliminates, verified proof, assumptions, and when not to use it.
2. [Quickstart](./quickstart): run the sample bank service in two minutes or build it from scratch.
3. [Architecture Overview](../concepts/) and [Views, Datasets & AI](../concepts/views-datasets-ai): how one domain model powers writes, subscriptions, queries, views, and AI.
4. [Performance](../guide/performance): dedicated GCP C3 benchmarks, failover recovery, and Axon 4 comparison.
5. [Tutorial](./tutorial): two bounded contexts working together, from a basket checkout to a paid order and web UI.

## Building a service in Kotlin

1. [Quickstart](./quickstart), [Tutorial](./tutorial), or [Multi-Module & Existing Service Adoption](./existing-project).
2. [Developer Guide](../guide/): aggregates, rejections, sagas, projections, queries, ownership & access policies, testing, and the Spring Boot host.
3. [Agent Skills](./skills): use `wow-develop` so your coding agent follows Wow 10 conventions and verifies every change.

## Calling a service & building UIs in TypeScript

1. [TypeScript Overview](../typescript/): all six packages and how they connect to the Manifest.
2. [Generate a Client](../typescript/generate), [Send Commands](../typescript/commands), and [Read and Query](../typescript/queries).
3. [View Engine](../typescript/view-engine/): drop-in tables, analytics charts, and user-configured dashboards.

## Analyzing data & building dashboards

1. [Data in a Wow System](../data/): snapshots, event streams, and ClickHouse datasets under one query language.
2. [Query for Analysis](../data/querying), then the [Query Language](../reference/query-language).
3. [Datasets and the Analytics Catalog](../data/datasets), [Wow Insights](../data/insights), and [The Workbench](../data/workbench).

## Integrating AI assistants & coding agents

1. [AI Tools](../typescript/ai-tools): embed `@ahoo-wang/wow-ai-tools` in MCP servers, CLI agents, or browser apps with descriptor validation, approval gates, and idempotent write recovery.
2. [Ask with an Agent](../data/agents): answer live read-only business questions with `wow-data-query`.
3. [Agent Skills](./skills): install all seven Skills for AI-assisted development, operations, frontend, and migration.

## Running Wow in production

1. [Running Wow](../operate/): deployment topology and storage choices.
2. [Deployment Model](../operate/topology), [Configure a Service](../operate/configuration), and [Kubernetes](../operate/kubernetes).
3. [Health, Metrics and Tracing](../operate/observability), [Troubleshooting](../operate/troubleshooting), and [The Ops Service and Console](../operate/ops-console).

## Moving from 9.x

1. [Migrating from 9.x](../migrate/): what changed and the end-to-end cut-over plan.
2. [9.x Capabilities in V10](../migrate/capabilities), then [Migrate the Source](../migrate/source).
3. [Migrate the Data](../migrate/data) and [Cut Over](../migrate/cutover).

Contributing to Wow itself starts with [Codebase Tour](../contribute/).
