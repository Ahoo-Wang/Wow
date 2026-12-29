---
title: "One Contract: the Manifest"
description: How Wow compiles one Manifest from your Kotlin domain model to eliminate drift across HTTP routes, OpenAPI, TypeScript clients, views, peer services, and AI tools.
---

# One Contract: the Manifest

In typical microservice teams, every consumer maintains its own copy of a service's shape: backend controllers, hand-annotated OpenAPI specs, frontend TypeScript DTOs, inter-service Feign clients, UI table schemas, and AI tool schemas. Whenever a developer renames a field or adds an error code, something breaks silently in production.

Wow compiles **one authoritative contract—the Manifest**—directly from your Kotlin domain model at build time, and derives every consumer surface from it. Change the domain model once; routes, clients, views, peer checks, and compatibility gates update in lockstep.

## What the Manifest Describes

The Manifest is a single JSON document describing every bounded context in a service using stable logical names (`context.aggregate.Name`) and real JSON Schemas derived from Jackson:

- **Aggregates**: state JSON Schema, snapshot settings, ownership (`OWNER` / `TENANT`), and supported lifecycle commands.
- **Commands**: logical name, payload schema, creation semantics, possible events, and HTTP route.
- **Events**: logical name, `@Alias` legacy names, revision, and schema.
- **Queries & Subscriptions**: queryable fields and every `@Projection`, `@Saga`, and `@Reactor` (including commands a saga derives).
- **Published streams & service routes**: Kafka topic names (and whether full state is included) plus any custom `@ServiceRoute` endpoints declared by the context.
- **Error codes**: framework `wow.*` codes plus every domain `@ErrorCode` with its exact HTTP status and description.

Here is a trimmed excerpt from `examples/quickstart` showing how the compiler records a command and a domain error code (default values like `OWNER` ownership are omitted):

```json
{
  "format": 1,
  "service": { "name": "bank-service" },
  "contexts": [
    {
      "name": "bank",
      "aggregates": [
        {
          "name": "account",
          "commands": [
            {
              "name": "Withdraw",
              "schema": "#/$defs/bank.account.Withdraw",
              "creation": "none",
              "produces": ["Withdrawn"],
              "routes": [{ "method": "POST", "path": "/bank/account/{id}/withdraw" }]
            }
          ]
        }
      ],
      "errors": [
        {
          "code": "bank.account.insufficient-balance",
          "status": 409,
          "description": "The balance does not cover the withdrawal."
        }
      ]
    }
  ]
}
```

## How It Is Built {#how-it-is-built}

```mermaid
flowchart LR
    CODE[Kotlin Domain Model<br/>Aggregates & Processors] --> KSP[KSP Compiler<br/>+ Jackson Schema Gen]
    KSP --> MAN[(Service Manifest<br/>JSON Contract)]
    MAN --> HTTP[HTTP Routes & Admission]
    MAN --> OAPI[OpenAPI / springdoc]
    MAN --> TS[Typed TS Client<br/>wow-generator]
    MAN --> VIEW[View Engine<br/>Default Views & Capabilities]
    MAN --> PEER[Peer Contract Jar<br/>for Other Services]
    MAN --> AI[AI Tools & Agent Skills]
```

Each Gradle domain module compiles a **Manifest fragment** at build time. The Gradle plugin completes every JSON Schema by asking Jackson directly how it serializes the compiled classes—so `@JsonProperty`, naming strategies, and Kotlin defaults match the wire format 100%, with zero runtime reflection—and merges fragments into the service's Manifest. Duplicate context, aggregate, command, event, or subscription names fail startup immediately.

Every running service exposes its Manifest at `GET /wow/manifest` on its internal port (and optionally on the public port when explicitly enabled for authenticated callers).

## What Is Derived From It

| Consumer | What it gets automatically |
| --- | --- |
| **HTTP Runtime & Admission** | Command, query, and state routes; command decoding; wait-plan validation; error-code to HTTP status mapping |
| **OpenAPI** | Complete OpenAPI document, merged automatically into springdoc on Spring Boot |
| **TypeScript Client** | `wow-generator` emits strongly typed commands, query fields, events, and per-aggregate error codes |
| **View Engine** | Default record tables, filterable fields, and allowed actions |
| **AI Tools & Skills** | Accurate schema discovery so agents never hallucinate field names or command parameters |

Datasets are defined at runtime in the Analytics Catalog rather than at build time, so they live outside the Manifest; the View Engine and AI tools read both seamlessly ([From Model to Views, Analytics & AI](./views-datasets-ai)).

## Contracts Between Services {#contracts-between-services}

When Service B sends commands to Service A or subscribes to Service A's published streams, it needs A's public contract—not A's domain implementation.

At build time, Wow extracts the peer-facing subset (`META-INF/wow/contract.json`) and publishes it alongside the API module's types jar as the Gradle `contract` feature. Depending on the upstream API module automatically brings that contract onto the consumer's classpath, enabling compile-time and startup validation of outgoing commands, cross-context wait plans, and subscribed streams with zero manual config. For exact Gradle/Maven coordinates and minor-version forward-compatibility details, see [The Manifest and Compatibility](../guide/manifest).

## Compatibility {#compatibility}

Because clients, peer services, and stored history all depend on the contract, **Wow enforces compatibility at build time** against a committed Manifest baseline (`manifest/baseline.json`) tracked per major version line:

| Change Category | Examples | Build result |
| --- | --- | --- |
| **Additive** | New command, new optional field, or retiring an event while preserving its name | Allowed once recorded in the baseline |
| **Breaking** | Removing a command, adding a required field, or removing/retyping an exposed event or state field | **Fails** on the current major line; allowed only when cutting the next major version |
| **Unreadable** | Deleting an event without retiring it, dropping `@Alias`, lowering a revision, no longer reading a stored field, or renaming an aggregate/context storage key | **Always fails**—no version bump can make stored history readable again (unless a service explicitly discards that history with `-Pwow.manifest.discardHistory`, which still never allows silently dropping fields read by an existing event revision or scheduled command) |

Event revisions protect your service's internal log replay, while the Manifest compatibility gate protects every external reader (queries, state traces, published streams, and clients) from silent breaking changes. See [Compatibility Rules](../reference/compatibility-rules) and [Schema and Serialization](../reference/schema-and-serialization) for the exhaustive field-by-field rules.

## Go Deeper

- Work with baselines, custom serializers, and peer contracts: [The Manifest and Compatibility](../guide/manifest)
- Generate a typed TypeScript client from the Manifest: [Generate a Client](../typescript/generate)
- Inspect the exact JSON structure: [Manifest Format](../reference/manifest)
