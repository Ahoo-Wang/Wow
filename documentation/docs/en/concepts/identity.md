---
title: Identity, Tenancy and Access
description: How Wow unifies multi-tenant identity, ownership, attribute-based access policies, and cluster trust boundaries across commands, queries, datasets, and AI tools.
---

# Identity, Tenancy and Access

In most microservice stacks, security is re-implemented in five places—controllers check JWT claims, JPA repositories filter by `tenant_id`, GraphQL resolvers check ownership, BI dashboards bypass application permissions altogether, and AI agents need bespoke wrappers. One missed filter causes a cross-tenant data breach.

Wow answers every security question **once, in one place**. Tenant, owner, space, and custom access policies are defined on the domain model, compiled into the Manifest, and enforced identically across commands, snapshots, event queries, ClickHouse datasets, views, and AI tools.

## An Aggregate Is Addressed by One Value {#an-aggregate-is-addressed-by-one-value}

Every aggregate is uniquely identified by a single immutable **reference**, decided once at admission:

```text
context.aggregate / tenant / id
   └─ e.g.  eshop.order / acme / ord-42
```

- **Tenant is baked into identity**: Two tenants using the exact same aggregate ID (`ord-42`) have different references, hash to different log partitions, and never collide on version constraints, request IDs, or reserved unique keys—unless a key is explicitly reserved across tenants (`ReservationTenancy.SYSTEM`).
- **Command bodies never carry tenant or caller identity**: Payloads hold pure business data (only a property marked `@AggregateId` may name the target aggregate ID when it is naturally part of the payload); tenant, owner, space, and operator always come from the authenticated principal and admission.

## Who an Aggregate Belongs To {#who-an-aggregate-belongs-to}

Every aggregate belongs to a **tenant**, and optionally an **owner** and a **space** (together, its **scope**). A newly created aggregate inherits the creator's scope; afterwards only lifecycle commands (`transfer owner` / `transfer space`) can change it. Every log entry and snapshot stores the current scope so projections, queries, and access policies evaluate it without replaying history.

| Ownership | Belongs to | Typical use |
| --- | --- | --- |
| **Owner (default)** | Tenant + creator's owner and space | Personal or account-owned records: orders, carts, saved views |
| **Tenant** | Tenant + optional space | Shared tenant catalog records: products, price lists |

Owner-owned aggregates can also adopt the owner's ID as their own (one aggregate per owner, such as a shopping cart), giving users clean ID-less routes for their own record.

## Who the Caller Is {#who-the-caller-is}

The host's caller resolver (such as CoSec) translates the authenticated principal into a **caller**:

- **Tenant** (default tenant if none), **subject** (principal ID), and **scope** (owner and space).
- **Cross-scope capability**: whether the caller may act in another tenant or scope via the `Wow-Scope` header.
- **Roles**: the principal's authenticated roles (`Caller.roles`, or `null` when unknown), checked via `Caller.hasRole`.
- **Attributes (claims)**: departments, groups, or other principal claims evaluated by custom access policies.
- **Service flag**: distinguishes internal services from human users.

What a caller reaches of the `OWNER` aggregates depends on its owner and on what its resolver states. **Owner-level** callers (whose scope includes an owner) read and modify only their own. **Tenant-level** callers (such as support staff) have no owner, and their resolver states that they act across their tenant (`Caller.tenantLevel`). A caller with no owner and no such statement, the anonymous caller among them, reaches only the aggregates that record no owner. All are narrowed by space if present.

Only minimal audit identity—the **operator** (subject, operator's own tenant, and whether they acted cross-scope)—is persisted in the log. Roles, claims, and personal profile data never enter the event log.

## Identity Comes From the Principal

Tenant, owner, and space come strictly from the authenticated principal—never from URL paths or JSON bodies (except tenant-level staff addressing a one-per-owner aggregate by path ID). Routes never vary by tenant, so a client cannot spoof another tenant in a URL.

Background commands derived by **sagas**, **compensations**, and **scheduled jobs** automatically inherit the root command's scope and operator—so downstream aggregates belong to the original user and every audit trail records who initiated the chain.

## Request Facts {#request-facts}

Admission attaches authenticated request metadata to each command and records it on commit: the authenticated calling application (`app_id`, never spoofable by a raw header), plus client remote address and user agent on the public port. Sagas inherit portable facts like `app_id`, but not the original HTTP client IP or user agent.

## Access {#access}

Commands, queries, datasets, and AI tools share one layered defense-in-depth model:

```mermaid
flowchart LR
    REQ[External Request] --> PUB[Public Port<br/>Gateway / CoSec Auth]
    PUB --> ADMIT[Admission<br/>Route & Action Auth · Caller Scope]
    ADMIT --> KERNEL[Write Kernel<br/>Scope / Access Policy Check]
    ADMIT --> QUERY[Query Engine<br/>Auto Scope Filter · Policy · Masking]
    QUERY --> SNAP[Snapshots & Events]
    QUERY --> DS[Governed Datasets<br/>Access Lineage]
    QUERY --> AI[View Engine & AI Tools<br/>Withheld Fields · 404 on Deny]
```

1. **Route & action authorization** (for example, CoSec on public routes): decides whether the caller must sign in and whether they may invoke a given route or command.
2. **Read authorization**: optional service-level check deciding whether a caller's role may query a model at all.
3. **Default scope rule**: the kernel blocks commands outside the caller's tenant/owner/space, and query admission injects those filters automatically into every query.
4. **Custom access policies**: aggregates declaring `@Access` attributes (such as department or shared-user lists) must define an explicit access policy—nothing is granted by omission, and missing policies fail startup.
5. **Sensitive masking & 404 stealth**: `@Sensitive` fields are masked automatically, and any unauthorized record returns `404` (never `403`) so callers cannot probe whether an ID exists.

## The Internal Port {#the-internal-port}

Every node separates external traffic from cluster traffic using two ports:

- **Public port**: serves the HTTP API behind your gateway/CoSec authentication layer.
- **Internal port**: serves intra-service command forwarding, cross-service wait signals, synchronous calls (`Wow-Call`), and service-to-service reads.

Because wait signals complete caller waits and internal calls carry inherited scopes, **the internal port must never be exposed outside the cluster**. Network policy restricting access exclusively to platform pods is its trust boundary. Every internal request declares its origin in `Wow-Service` (a configuration guard, not a cryptographic token). Operators can restrict which commands and models each service may access (`wow.callers.<service>`) and whether `DISPLAY`-level sensitive fields may be shared outside the service (`wow.query.sensitivity.display-shared`); `CONFIDENTIAL` values always stay masked.

## Go Deeper

- Write ownership rules, `@Access` attributes, and custom policies: [Ownership and Access](../guide/ownership)
- Harden public/internal ports, CoSec, and Kafka ACLs: [Secure a Deployment](../operate/security)
- See how access policies and masking flow into analytics & AI: [From Model to Views, Analytics & AI](./views-datasets-ai)
- Look up `Wow-Scope` header syntax and masking rules: [HTTP API (`Wow-Scope`)](../reference/http#wow-scope), [Masking and Visibility](../reference/masking-and-visibility)
