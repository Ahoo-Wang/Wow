<p align="center">
  <img width="116" src="documentation/docs/public/images/logo.svg" alt="Wow"/>
</p>

<h1 align="center">Wow</h1>

<p align="center"><strong>Domain Model as a Service</strong></p>

<p align="center">Write only your domain — rules, access, and what you want to see — in Kotlin. Get an event-sourced system with HTTP APIs, PostgreSQL or MongoDB persistence, typed TypeScript clients, interactive data workbenches, and safe AI tools that goes live and evolves safely for years.</p>

<p align="center">
  <a href="https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE"><img src="https://img.shields.io/badge/license-Apache%202-4EB1BA.svg" alt="License"/></a>
  <a href="https://github.com/Ahoo-Wang/Wow/releases"><img src="https://img.shields.io/github/release/Ahoo-Wang/Wow.svg" alt="GitHub release"/></a>
  <a href="https://central.sonatype.com/artifact/me.ahoo.wow/wow-bom"><img src="https://img.shields.io/maven-central/v/me.ahoo.wow/wow-bom" alt="Maven Central"/></a>
  <a href="https://codecov.io/gh/Ahoo-Wang/Wow"><img src="https://codecov.io/gh/Ahoo-Wang/Wow/branch/main/graph/badge.svg?token=uloJrLoQir" alt="Codecov"/></a>
  <a href="https://github.com/Ahoo-Wang/Wow/actions/workflows/ci.yml"><img src="https://github.com/Ahoo-Wang/Wow/actions/workflows/ci.yml/badge.svg" alt="CI"/></a>
  <a href="https://kotlin.link/"><img src="https://kotlin.link/awesome-kotlin.svg" alt="Awesome Kotlin"/></a>
  <a href="https://www.kaicode.org/2026.html"><img src="https://img.shields.io/badge/KaiCode'26-Excellent%20Award-1f6feb.svg" alt="KaiCode'26 Excellent Award"/></a>
</p>

<p align="center">
  <a href="https://wow.ahoo.me/">Documentation</a> &middot;
  <a href="https://wow.ahoo.me/zh/">中文文档</a> &middot;
  <a href="README.zh-CN.md">简体中文</a> &middot;
  <a href="https://wow.ahoo.me/storybook/">Live View Engine (Storybook)</a> &middot;
  <a href="https://wow.ahoo.me/start/quickstart">Quickstart</a>
</p>

> **Wow 10.0 is in pre-release on `main`.** The stable 9.x line lives on [`v9`](https://github.com/Ahoo-Wang/Wow/tree/v9) ([migration guide](https://wow.ahoo.me/migrate/)).

---

## Why teams choose Wow

Building a production service usually means maintaining six parallel layers that constantly drift apart. Wow derives them from one compile-time domain model:

| Pain in a typical stack | How Wow eliminates it |
| --- | --- |
| **Controllers, DTOs, mappers & OpenAPI boilerplate** | KSP compiles aggregates into a single **Manifest** that drives HTTP routes, Jakarta validation, RFC 9457 errors, OpenAPI 3.1, and Helm/Dockerfile scaffolding. |
| **Dual-write bugs & transactional outbox tables** | **The log is the bus.** One atomic append to PostgreSQL or MongoDB is the only write; snapshots, sagas, projections, Kafka streams, and ClickHouse follow checkpoints from it. |
| **CQRS eventual-consistency & read-your-write lag** | Callers declare a **multi-hop `Wow-Wait` / `WaitPlan`** (including SSE progress across sagas and contexts) instead of polling or guessing when state is ready. |
| **Frontend / backend contract drift** | `wow-generator` emits strongly typed TypeScript command, state, and query clients directly from the Manifest; `checkWowManifest` catches breaking changes in CI. |
| **Separate BI stacks & inconsistent data security** | Tenant, owner, access policies, and field masking (`DISPLAY` / `CONFIDENTIAL`) are declared once and enforced uniformly across writes, snapshot/event queries, ClickHouse datasets, and View Engine workbenches. |
| **Ad-hoc AI wrappers & unsafe retry loops** | `@ahoo-wang/wow-ai-tools` exposes descriptor-bounded query tools, approval-gated commands, and idempotent `outcome_unknown` recovery; seven Agent Skills guide coding and ops agents. |

## Write once, get the entire stack

Write your domain decision in plain Kotlin — no controllers, repositories, or reflection:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt#withdraw -->

```kotlin
fun onCommand(command: Withdraw): Withdrawn {
    if (command.amount > state.balance) {
        reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
    }
    return Withdrawn(command.amount)
}
```

Test it against the real kernel in milliseconds with zero server startup:

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt#withdraw -->

```kotlin
@Test
fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
    given(AccountOpened("Alice"), Deposited(100))
    whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
    whenCommand(Withdraw(30)) {
        expectEvents(Withdrawn(30))
        expectState { balance.assert().isEqualTo(70) }
    }
}
```

**What you get immediately, with zero extra code:**

1. **HTTP API, RFC 9457 rejections & built-in snapshot queries:**

```bash
curl -X POST localhost:8080/bank/account/alice/open-account \
  -H 'Content-Type: application/json' -d '{"owner":"Alice"}'
curl -X POST localhost:8080/bank/account/alice/deposit \
  -H 'Content-Type: application/json' -d '{"amount":100}'
curl -X POST localhost:8080/bank/account/alice/withdraw \
  -H 'Content-Type: application/json' -d '{"amount":150}'
# → 409 Conflict (application/problem+json): "code":"bank.account.insufficient-balance"

curl -X POST localhost:8080/bank/account/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"gte","field":"state.balance","value":100}}'
```

2. **Generated TypeScript client with multi-hop causal waits** (crossing sagas and bounded contexts):

```ts
import { WaitPlan } from '@ahoo-wang/wow-client';
import { EshopBasketContract } from './generated/basket/index.js';
import { EshopOrderingContract } from './generated/ordering/index.js';

// `baskets` is the generated BasketCommandClient from `wow-generator`
const placed = await baskets.checkoutBasketOwn(
  {},
  {
    wait: WaitPlan.of(
      EshopBasketContract.Wait.committed(),
      EshopBasketContract.Wait.handled('BasketCheckoutSaga.onBasketCheckedOut'),
      EshopOrderingContract.Wait.committed(),
    ),
    timeout: 10_000,
  },
);
```

3. **Compile-time contract & delivery:** `manifest.json`, OpenAPI 3.1, CI compatibility checks (`checkWowManifest`), Helm values, Kustomize YAML, and multi-stage non-root Dockerfiles.
4. **Interactive data views & safe AI tools:** Drop-in [`DataWorkbench`](https://wow.ahoo.me/storybook/) for user-configured tables, charts, and dashboards over live queries and ClickHouse datasets, plus protocol-neutral [`@ahoo-wang/wow-ai-tools`](typescript/wow-ai-tools) for MCP servers and browser assistants.

## Built on three guarantees: Write · Deliver · Use

Every mechanism in Wow serves one of three [constitutional values](documentation/designs/constitution.md):

- **Write (At-most-once atomic facts):** Commands run in lock-free per-aggregate lanes against the latest state and commit atomically to PostgreSQL or MongoDB; retrying with the same request ID changes state at most once. Bindings are generated at compile time by KSP (coroutines-first, zero runtime reflection), and tenant/owner/access boundaries are enforced at admission.
- **Deliver (Reliable, replayable subscriptions):** The event log is the bus — zero outbox tables or dual writes. Every subscription receives each committed fact at least once from its checkpoint, ordered per aggregate, while redelivered sagas derive deterministic command request IDs. A poison-pill failure **parks only the failing aggregate** in the failure ledger (managed in the Ops Console) without silently skipping events or stalling the partition.
- **Use (One Manifest, zero drift):** What the domain model states is never written twice. Aggregate state is immediately queryable under adaptive query bulkheads, and every read model — snapshots, projections, Elasticsearch indexes, and ClickHouse datasets — is rebuildable from the log and carries tenant, owner, access-lineage, and masking rules into TypeScript clients, the View Engine, and AI tools.

## Architecture

```mermaid
flowchart TB
    subgraph Compile["Compile-time contract"]
        MODEL[Kotlin Domain Model] --> KSP[wow-compiler / KSP] --> MAN[(Manifest)]
    end
    subgraph Write["Write & Event Log"]
        GW[Admission · Identity · Auth] --> RT[Partition Router] --> K[Kernel · Lock-free Lanes] --> LOG[(Event Log<br/>PostgreSQL / MongoDB)]
    end
    subgraph Deliver["Subscriptions (Checkpoints · Leases · Parking)"]
        LOG --> SUB[Subscription Runtime]
        SUB --> SNAP[Snapshots]
        SUB --> PROC[Sagas · Projections · Reactors]
        SUB --> SINK[Kafka · ClickHouse · ES]
    end
    subgraph Use["Read, UI & AI"]
        SNAP & PROC & SINK --> Q[Query Engine & Bulkhead] --> HTTP[HTTP / SSE / Problem+JSON]
        HTTP --> TS[Typed TS Client · View Engine · AI Tools]
    end
    KSP --> K
    PROC --> GW
    HTTP --> GW
    MAN --> HTTP & TS
```

A service runs as one or more nodes sharing PostgreSQL or MongoDB leases. Contexts communicate over Kafka. See [Architecture Overview](https://wow.ahoo.me/concepts/) for the full model.

## Verified performance on dedicated cloud VMs

Every number below is generated from committed benchmark reports on dedicated GCP C3 VMs (Intel Xeon Platinum 8481C, Local NVMe SSD, single-zone VPC, `synchronous_commit=on`, `fsync=on`, JDK 25):

| Benchmark | Result | Notes |
| --- | --- | --- |
| **1-node PostgreSQL 17** (`22-vCPU`, `pool=32`, Kafka on) | **50,259/s** E1 sustained (`p99 24.7 ms`) · **17,485/s** E3 saga | Zero errors across all closed-loop steps up to `c=4,096` (`47,871/s` E1 on 8-vCPU PG) |
| **Multi-node horizontal scaling** (PG 17, `pool=32`, Kafka on) | **81,136/s** 3-node round-robin LB (`p99 63.2 ms`) · **225,250/s** E1 / **66,322/s** E3 8-node single-PG ceiling | 8N on 44-vCPU PG (loadgen partition-aware routing) hits single-PG WAL sync ceiling (~199k committed streams/s, 8N app 36% idle) |
| **Live failover & lease recovery** (3-node PG & MongoDB) | **0** timed-out saga waits on `SIGTERM` handover (`99.997–100%` ok) · **1.2–1.4 s** to re-acquire all 64 leases | Measured across 32 steady & handover runs and a 20.1 s MongoDB pause (`fdbd9dd709`) |
| **vs. Axon Framework 4** (same GCP C3 VMs, PG 17, publishing off) | **2.11–2.53×** writes · **2.38–3.21×** saga chain · **≥ 6.17–6.50×** single hot account | Alternating W-A-A-W batches; **54% less heap allocation/op** |

<sub>Full methodology, hardware specs, and raw reports in [Performance](https://wow.ahoo.me/guide/performance). Transparency note: throughput and Axon figures were measured on build `826f205a09`, which used a direct Reactor Netty ingress path since removed in favor of standard WebFlux (a paired 1-node run found no gain; peak and Axon ratios were not re-measured on WebFlux); handover/recovery figures are from `fdbd9dd709`.</sub>

## Try it in minutes

**Option A — Run the included examples locally (zero external infra, JDK 21+):**

```bash
git clone https://github.com/Ahoo-Wang/Wow.git && cd Wow

# Single bank service in memory on http://localhost:8080
./gradlew :quickstart:run

# Or all 5 eShop microservices (catalog, basket, ordering, inventory, payment) in one JVM
./gradlew :eshop-e2e:eshopLocal
```

**Option B — Start your own service:** apply `id("me.ahoo.wow.service")` in Gradle, write an aggregate, and follow the [Quickstart](https://wow.ahoo.me/start/quickstart) or [Two-Context Tutorial](https://wow.ahoo.me/start/tutorial).

## Ecosystem

### JVM modules

| Area | Artifacts | Purpose |
| --- | --- | --- |
| **Core & Build** | `wow-bom`, `wow-api`, `wow-kernel`, `wow-spring-boot`, `wow-test` | BOM, domain annotations, KSP-generated kernel models, Spring Boot host, and in-memory test DSL |
| **Stores & Sinks** | `wow-postgres`, `wow-mongo`, `wow-kafka`, `wow-clickhouse`, `wow-elasticsearch` | Event logs, snapshots, leases, failure ledger, cross-context transport, warehouse datasets, search |
| **Edge & Extensions** | `wow-cosec`, `wow-cosid`, `wow-cocache`, `wow-observability`, `wow-spring-cloud` | Security/caller integration, distributed IDs, cross-context state cache, OpenTelemetry/Micrometer |

See [Modules and Artifacts](https://wow.ahoo.me/reference/modules) for the complete catalog.

### TypeScript packages

| Package | Purpose |
| --- | --- |
| `@ahoo-wang/wow-client` | Typed command execution with `WaitPlan`/SSE, state reads, snapshot/event/dataset queries, and problem decoding |
| `@ahoo-wang/wow-generator` | Generates strongly typed clients and contracts directly from a service Manifest (or OpenAPI 3) |
| `@ahoo-wang/wow-react` | React 19 hooks for queries, loading states, and subscriptions |
| `@ahoo-wang/wow-view-engine` | Configurable data workbenches: tables, cards, analytics charts, and saved dashboards ([Storybook](https://wow.ahoo.me/storybook/)) |
| `@ahoo-wang/wow-view-store` | Persists user-configured views and dashboards on a Wow service |
| [`@ahoo-wang/wow-ai-tools`](typescript/wow-ai-tools) | Protocol-neutral AI tools for MCP servers, CLI agents, and browser assistants with approval flows and idempotent write recovery |

### Platform services & examples

- [**Ops Service & Console**](platform/ops): inspect and replay parked aggregates across every service.
- [**View Store**](platform/view-store): save and share View Engine configurations and dashboards.
- [**Analytics Catalog**](platform/analytics/catalog) & [**Wow Insights**](platform/analytics/insights): governed cross-service ClickHouse datasets and analytics workbench (incubating).
- [**eShop**](examples/eshop): five bounded contexts on PostgreSQL, Kafka, and ClickHouse with a React web UI.
- [**Quickstart**](examples/quickstart): the runnable bank service used in the Quickstart guide.

### Agent Skills

Seven [Agent Skills](skills) (`wow-develop`, `wow-operate`, `wow-client`, `wow-data-query`, `wow-view-definition`, `wow-view-host`, `wow-migrate`) guide AI coding and operations agents with Wow 10 workflows and guardrails. Install the `ahoo-wow-skills` plugin from Ahoo Skills Hub or copy [`skills/`](skills) from a release tag ([Agent Skills guide](https://wow.ahoo.me/start/skills)).

## Requirements

| Component | Version |
| --- | --- |
| Java | 21+ to build and run (JDK 25 recommended in production) |
| Gradle | 9+ |
| Kotlin | 2.3+ (built with 2.4.21) |
| KSP | 2.3.14 |
| Spring Boot | 4.2+ (4.2.1) |

See [Minimum supported environment](https://wow.ahoo.me/operate/upgrades#minimum-supported-environment) for database server minimums and the 10.x minor-release policy.

## Migrating from 9.x

[Migrating from 9.x](https://wow.ahoo.me/migrate/) covers source rewriting (`wow-migrate` Skill), data import (`migrate-data`), and safe cut-over. The 9.x line remains maintained on [`v9`](https://github.com/Ahoo-Wang/Wow/tree/v9).

## Recognition

<p align="center">
  <a href="https://www.kaicode.org/2026.html"><img width="260" src="documentation/docs/public/images/kaicode-2026-wow.svg" alt="KaiCode'26 Excellent Award"/></a><br/>
  <strong>KaiCode’26 Excellent Award</strong>
</p>

## Community

- Read [Contributing](CONTRIBUTING.md), [Code of Conduct](CODE_OF_CONDUCT.md), and [Security Policy](SECURITY.md).
- Related projects: [CosId](https://github.com/Ahoo-Wang/CosId), [CoSec](https://github.com/Ahoo-Wang/CoSec), [Simba](https://github.com/Ahoo-Wang/Simba), and [FluentAssert](https://github.com/Ahoo-Wang/FluentAssert).

## License

Wow is released under the [Apache 2.0 License](LICENSE).
