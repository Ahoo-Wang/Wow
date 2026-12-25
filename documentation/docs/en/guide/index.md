---
title: Developer Guide
description: How to write a Wow service, by task, from the domain model to the read side, other contexts, the contract, tests and the host.
---

# Developer Guide

Write your domain model, access rules, and queries once. Wow turns them into atomic, idempotent writes (**Write**), replay-safe workflows with per-aggregate parking (**Deliver**), and REST APIs, OpenAPI, TypeScript clients, queryable snapshots, governed datasets, and AI tools (**Use**) — with zero hand-written glue code and zero contract drift.

These pages are task-oriented recipes using code from the repository's examples. They build on [Concepts](../concepts/); exhaustive compiler, serialization, compatibility, masking, and retry specifications live in [Reference](../reference/schema-and-serialization).

## Choose the right building block

| You want to… | Use | Start here |
| --- | --- | --- |
| Enforce business invariants & record atomic facts | **Aggregate** (`@AggregateRoot`) | [Write an Aggregate](./aggregates) |
| Coordinate multiple aggregates or contexts reliably | **Saga** (`@Saga`) | [Write a Saga](./sagas) |
| Materialize a custom cross-aggregate read table | **Projection** (`@Projection`) | [Projections and Reactors](./projections) |
| Trigger external side effects (email, webhook, 3rd-party API) | **Reactor** (`@Reactor`) | [Projections and Reactors](./projections) |
| Find, filter, sort, page, or aggregate current states (no projection needed) | **Snapshot Queries** | [Query Snapshots](./queries) |
| Audit an aggregate's history or analyze event frequencies | **Event Queries** | [Query Event Streams](./event-queries) |
| Expose governed BI/analytics tables over ClickHouse or PostgreSQL | **Datasets** | [Publish Datasets](./datasets) |
| Serve a screen-shaped read or non-aggregate endpoint inside the contract | **Service Route** (`@ServiceRoute`) | [Service Routes](./service-routes) |

## Model the domain

| Page | Shows how to |
| --- | --- |
| [Write an Aggregate](./aggregates) | Write commands, command functions, and state; inject services; reserve keys, compensate outside calls, and schedule commands |
| [Rejections and Error Codes](./rejections) | Refuse commands with declared error codes and read them as a caller, peer, saga, or test |
| [Evolve Events](./event-evolution) | Evolve stored events with `@Revision` and `@Upgrade`; rename and retire events; evolve state snapshots |
| [Ownership and Access](./ownership) | Choose `OWNER` vs `TENANT` ownership, declare `@Access` attributes, write and test `AccessPolicy` rules enforced everywhere |
| [Unique Keys](./unique-keys) | Enforce uniqueness across aggregates atomically with `DecideScope.reserve` |
| [Import from Another System](./importing) | Import historical aggregates from a non-Wow system at their original timestamps |

## Processes

| Page | Shows how to |
| --- | --- |
| [Write a Saga](./sagas) | Derive deterministic commands from events; handle receipts and rejections; call peers synchronously |
| [Projections and Reactors](./projections) | Build idempotent custom read models and trigger external side effects |
| [Scheduled Commands](./scheduling) | Schedule delayed or cron commands from decisions or sagas; run recurring `@OnSchedule` jobs |
| [Failures and Retries](./failures) | Tune `@Retry` budgets, classify failures, and handle per-aggregate parking |

## The read side

| Page | Shows how to |
| --- | --- |
| [Read State](./reading-state) | Read an aggregate's state at any version or instant, cache with ETags, and read your own writes |
| [Query Snapshots](./queries) | Query aggregate snapshots in Kotlin or over HTTP without writing projections; declare `@QueryIndex` and `@Sensitive` |
| [Query Event Streams](./event-queries) | Query committed event logs, one row per commit, and analyze events |
| [Publish Datasets from a Service](./datasets) | Declare governed datasets over warehouse tables with inherited masking and access policies |

## Across contexts

| Page | Shows how to |
| --- | --- |
| [Publish and Consume Streams](./published-streams) | Publish masked state-event streams and consume another context's stream with typed views |
| [Call Other Services](./calling-services) | Send commands via the typed `CommandClient` in process, over Kafka, or over HTTP |
| [Call Wow from Other Services](./calling-from-other-services) | Call Wow from non-Wow JVM apps (`WowClient`), other languages (OpenAPI), or Kafka consumers |

## The contract

| Page | Shows how to |
| --- | --- |
| [Serve and Call the HTTP API](./http) | Authenticate callers, send commands, choose `Wow-Wait`, retry safely, stream SSE, and read RFC 9457 problems |
| [Service Routes](./service-routes) | Serve custom contract-backed HTTP routes with `@ServiceRoute` |
| [The Manifest and Compatibility](./manifest) | Build and merge the Manifest, share peer contracts, and catch breaking changes in CI |
| [OpenAPI and springdoc](./openapi) | Export the OpenAPI 3.1 document and merge it into springdoc / Swagger UI |
| [What the Compiler Generates](./generated-code) | Understand KSP-generated model factories, handlers, query fields, binding index, and API contracts |

## Test

| Page | Shows how to |
| --- | --- |
| [Test Domain Code](./testing) | Fast, in-memory domain tests for aggregates, sagas, projections, reactors, jobs, routes, and access policies |
| [Test a Service](./testing-services) | Full-service tests in JVM, on real PostgreSQL/MongoDB/Kafka containers, and against the Manifest baseline |

## Host, extensions, and benchmarks

| Page | Shows how to |
| --- | --- |
| [Host on Spring Boot](./spring-boot) | Wire a service on `wow-spring-boot`: auto-assembled stores, ports, backends, and SPI beans |
| [Reactor, Ids and Models](./extensions) | Optional modules: `wow-reactor`, `wow-cosid`, and `wow-models` |
| [Share State through CoCache](./extensions/cocache) | Serve high-throughput cached state views through CoCache with automatic masking |
| [Host without Spring](./without-spring) | What runs without Spring in 10.0 (domain modules, tests, `WowClient`) |
| [Performance](./performance) | Dedicated GCP C3 benchmark evidence: single-node, 3–8 node scaling, HA, recovery, and Axon Framework 4 comparison |

## Contract specifications in Reference

For exhaustive build-time and runtime contract rules, see:

- [Schema Introspection and Serialization Rules](../reference/schema-and-serialization)
- [Manifest Compatibility Rules](../reference/compatibility-rules)
- [Masking, Visibility, and Access Attribute Rules](../reference/masking-and-visibility)
- [Retry, Idempotency, and Failure Handling Matrix](../reference/retry-and-idempotency)
- [Test DSL Reference](../reference/test-dsl)
