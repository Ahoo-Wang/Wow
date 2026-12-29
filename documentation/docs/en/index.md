---
layout: home
kaicodeAward: true
title: Domain Model as a Service
hero:
  name: "Wow"
  text: "Domain Model as a Service"
  tagline: "Write only your domain in Kotlin. Get an event-sourced system — APIs, read models, typed TypeScript clients, interactive workbenches, and safe AI tools — that goes live and evolves safely for years."
  image:
    src: /images/logo.svg
    alt: Wow
  actions:
    - theme: brand
      text: Quick Start
      link: /start/quickstart
    - theme: alt
      text: Why Wow
      link: /start/why-wow
    - theme: alt
      text: Performance
      link: /guide/performance
    - theme: alt
      text: GitHub
      link: https://github.com/Ahoo-Wang/Wow
features:
- title: Write only the domain model
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12 3-1.912 5.813a2 2 0 0 1-1.275 1.275L3 12l5.813 1.912a2 2 0 0 1 1.275 1.275L12 21l1.912-5.813a2 2 0 0 1 1.275-1.275L21 12l-5.813-1.912a2 2 0 0 1-1.275-1.275L12 3Z"/></svg>'
  details: "Commands decide, events evolve state, and KSP binds both at build time: coroutines-first, zero controllers, and zero runtime reflection."
  link: /concepts/programming-model
- title: The log is the bus
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M8 6h13"/><path d="M8 12h13"/><path d="M8 18h13"/><path d="M3 6h.01"/><path d="M3 12h.01"/><path d="M3 18h.01"/></svg>'
  details: "One atomic append to PostgreSQL or MongoDB is the only write. Snapshots, sagas, projections, Kafka streams, and ClickHouse follow checkpoints with zero outbox or dual-write loss."
  link: /concepts/event-log
- title: One Manifest, zero drift
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/></svg>'
  details: "The compile-time Manifest drives HTTP routes, RFC 9457 rejections, OpenAPI 3.1, CI compatibility checks, Helm/Dockerfile scaffolding, and typed TypeScript clients."
  link: /concepts/contract
- title: Multi-hop waits & View Engine
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7"/><rect x="14" y="3" width="7" height="7"/><rect x="14" y="14" width="7" height="7"/><rect x="3" y="14" width="7" height="7"/></svg>'
  details: "Follow cross-service sagas with causal WaitPlan SSE streams instead of polling, and ship configurable tables, charts, and dashboards over live queries."
  link: /concepts/views-datasets-ai
- title: Governed datasets & safe AI tools
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>'
  details: "Declare tenant, owner, access policies, and field masking once; enforce them uniformly across writes, queries, ClickHouse datasets, AI tools, and seven Agent Skills."
  link: /typescript/ai-tools
- title: Per-aggregate parking & verified speed
  icon: '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M13 2 3 14h9l-1 8 10-12h-9l1-8z"/></svg>'
  details: "A poison-pill failure parks only the failing aggregate in a ledger managed by the Ops Console — while sustaining 50k+/s on one node and 225k/s at the single-PG WAL ceiling on GCP C3 VMs."
  link: /guide/performance
---

## Write once, get the entire stack

Write your domain decision in plain Kotlin — no controllers, repositories, or DTO mappers:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt#withdraw -->

```kotlin
fun onCommand(command: Withdraw): Withdrawn {
    if (command.amount > state.balance) {
        reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
    }
    return Withdrawn(command.amount)
}
```

Verify it directly against the real kernel in milliseconds, with no server or database:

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

Without writing another line of plumbing, you immediately get:

1. **HTTP routes, RFC 9457 rejections & built-in snapshot queries:**

```bash
curl -X POST localhost:8080/bank/account/alice/withdraw \
  -H 'Content-Type: application/json' -d '{"amount":150}'
# → 409 Conflict (application/problem+json): "code":"bank.account.insufficient-balance"

curl -X POST localhost:8080/bank/account/snapshot/query \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"gte","field":"state.balance","value":100}}'
```

2. **A strongly typed TypeScript client with multi-hop causal waits** (crossing sagas and bounded contexts):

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

- **Contract & delivery:** compile-time `manifest.json`, OpenAPI 3.1, CI compatibility checks (`checkWowManifest`), Helm values, Kustomize YAML, and multi-stage Dockerfiles.
- **Views & AI:** interactive [View Engine workbenches](/storybook/) over snapshots and ClickHouse datasets, plus approval-gated [`@ahoo-wang/wow-ai-tools`](/typescript/ai-tools) for MCP servers and browser assistants.

## Start where your job is

| You want to | Start with |
| --- | --- |
| Decide whether Wow fits your system | [Why Wow](/start/why-wow), then [Performance](/guide/performance) |
| Build a service in Kotlin | [Quickstart](/start/quickstart), then [Developer Guide](/guide/) |
| Call services & build UIs in TypeScript | [TypeScript Overview](/typescript/), then [View Engine](/typescript/view-engine/) |
| Analyze data & publish governed datasets | [Data in a Wow System](/data/), [Wow Insights](/data/insights), and [The Workbench](/data/workbench) |
| Connect AI assistants & coding agents | [AI Tools](/typescript/ai-tools), [Ask with an Agent](/data/agents), and [Agent Skills](/start/skills) |
| Deploy & operate services in production | [Running Wow](/operate/), then [The Ops Service and Console](/operate/ops-console) |
| Move a Wow 9.x application to V10 | [Migrating from 9.x](/migrate/) |

## Recognition

Wow received the [KaiCode’26 Excellent Award](https://www.kaicode.org/2026.html). The official results highlighted its modular DDD/CQRS design, disciplined multi-reviewer code review, Testcontainers-based integration testing, enforced test coverage thresholds, Detekt static analysis, bilingual documentation, and long history of semantically versioned releases on Maven Central.
