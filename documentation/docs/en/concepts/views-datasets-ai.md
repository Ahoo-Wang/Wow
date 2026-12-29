---
title: From Model to Views, Analytics & AI
description: How Wow's third constitutional value turns a single domain model into interactive View Engine workbenches, governed ClickHouse datasets with access lineage, and safe enterprise AI tools.
---

# From Model to Views, Analytics & AI

Writing a reliable backend is only half the work of shipping a real product. Most engineering organizations end up building **three extra stacks** around their services:

- A frontend team hand-coding repetitive CRUD tables, filters, saved views, and action dialogs that drift from backend schemas.
- A data team building brittle ETL pipelines into a separate BI warehouse that quietly bypasses the application's multi-tenant and row-level security rules.
- An AI team wrapping APIs or raw SQL in ad-hoc LLM tools that hallucinate field names, leak sensitive columns, or trigger unapproved mutations on retry.

Wow's third constitutional value (**Use**) collapses all three into one governed loop derived directly from your domain model, its compiled [Manifest](./contract), and live query capability descriptors.

```mermaid
flowchart TB
    MODEL[Domain Model<br/>Aggregates · Ownership · @Access · @Sensitive] --> MAN[(Manifest)]
    MODEL --> LOG[(Event Log)]
    LOG --> SNAP[Snapshots & Events]
    LOG -->|ClickHouse Sink + wow_catalog| CH[(ClickHouse Warehouse)]
    CH --> CAT[Analytics Catalog<br/>Governed Joins · Rollups · Versioned Views]
    SNAP & CAT --> QE[Unified Query Engine<br/>Capability Descriptors · Scope & Access Lineage · Masking]
    MAN & QE --> TS[TypeScript Client & React]
    MAN & QE --> VE[View Engine & Workbench<br/>Tables · Boards · Charts · Saved Views]
    QE --> INS[Wow Insights<br/>Business Tenant Exploration Portal]
    MAN & QE & VE --> AI[AI Tools & Agent Skills<br/>Discovery · Approval Freeze · Idempotent Writes]
```

## Traditional Stack vs. Wow v10

| Layer | Traditional Stack | Wow v10 |
| --- | --- | --- |
| **Admin & Operational UIs** | Hand-built tables, filter forms, and column configs per screen | **View Engine** derives tables, filters, charts, and actions directly from Manifest + capability descriptors |
| **Cross-Service Analytics** | Custom CDC/ETL scripts into a separate BI tool with duplicated permissions | **ClickHouse Sink + Analytics Catalog** compile versioned views with automatic **Access Lineage** |
| **Row/Column Security on Joins** | Either bypass app policies or drop rows and distort revenue totals | **Non-distorting left-join column masking** hides unauthorized joined columns while keeping primary totals exact |
| **Enterprise AI Assistants** | Brittle DOM scraping or raw SQL tools with hallucination and injection risks | **`@ahoo-wang/wow-ai-tools`** uses authoritative discovery, exact-number protection, approval freezes, and idempotent retries |

## Self-Service Views and the Workbench

`@ahoo-wang/wow-view-engine` turns any Wow snapshot, event stream, or dataset into an interactive **Workbench**—complete with virtualized tables, kanban boards, detail views, charts, dynamic filters, and saved views—without per-screen backend glue:

- **Zero schema duplication**: Field kinds, filterable operators, sortable columns, and masked fields come straight from the Manifest and the route's live `GET` capability descriptor.
- **Manifest-wired actions**: Record actions open validated command forms or execute typed commands with full `WaitPlan` feedback.
- **Flexible view persistence**: Users can save personal, shared, or system views backed by `platform/view-store` (`@ahoo-wang/wow-view-store`)—or fall back to browser storage with zero extra infrastructure.

## Governed Datasets and Access Lineage

Operational queries run on aggregate snapshots, while cross-aggregate and cross-service analytics run on **ClickHouse** fed continuously by Wow's ClickHouse Sink:

1. **Lineage-tracked sources**: The ClickHouse Sink publishes each aggregate's schema, access columns, and `@Sensitive` metadata into `wow_catalog`. Sensitivity only escalates along lineage; downgrading protection requires explicit approval.
2. **Versioned wide tables without raw SQL drift**: Analysts compose joins, pre-aggregated rollups (preventing 1-to-N fan-out double counting), filters, and metrics in the **Analytics Catalog** (`platform/analytics/catalog`). Each publication compiles an immutable versioned ClickHouse view (`_v1`, `_v2`, ...) and rolls out via channels (`stable`, `canary`)—so rollback is an instant pointer switch, and if a source column changes type, stale views refuse to serve silently truncated values (`409`).
3. **Non-distorting left-join column masking**: When a wide table left-joins a policy-governed secondary table and the caller lacks access to a joined row, Wow **masks the joined columns** (treating them as null/empty in filters, groupings, and metrics so raw values cannot be guessed by probing) **without dropping the primary table's row**. Primary counts and revenue totals remain 100% honest.
4. **Resilient, decoupled consumption**: Service nodes cache published dataset descriptors locally, so dashboards keep answering even if the Analytics Catalog is offline. Business tenants explore and embed dashboards through **Wow Insights** (`platform/analytics/insights`)—a stateless portal that holds no warehouse admin credentials and delegates every permission check to upstream services.

## Safe Enterprise AI (`@ahoo-wang/wow-ai-tools` & Skills)

AI assistants fail in production when they guess schemas, scrape partial UI tables, silently truncate 64-bit IDs, or execute unverified writes twice on timeout. `@ahoo-wang/wow-ai-tools` is engineered from first principles for **authoritative, auditable, defense-in-depth AI interaction**:

- **Authoritative discovery, never DOM scraping**: A compact, fixed tool surface (`catalog_discover`, `wow_query`, `wow_aggregate`, view/form/command tools) reads Manifests, live capability descriptors, and View Engine runtime state—never brittle DOM rows—so counts, cross-page selections, and locked scopes are always accurate.
- **Exact numbers & valid bounded JSON**: `int64`, `bigint`, and `decimal` values travel as text so JavaScript `JSON.parse` never silently corrupts IDs or money; read outputs shrink gracefully inside a byte budget with `outputTruncated` instead of handing half-cut JSON to the model.
- **Human-in-the-loop approval with frozen snapshots**: All mutating tools are **opt-in and allowlisted** (`@InternalCommand` commands are never callable). Every write runs preflight validation before prompting the user, and **freezes the exact target and payload** at approval time—if the form or target changes before execution, the approval is invalidated automatically.
- **Idempotent recovery on unknown outcomes**: If a network drop leaves a command's fate uncertain, the tool reports `outcome_unknown` (never lying as "failed" or "cancelled") and retains the deterministic `Request-Id` so retrying the same intent never double-commits.
- **Server-side security boundary**: Protocol tools reject caller-supplied headers, tenants, or scope overrides—so prompt injection hidden in customer notes or tickets can never escalate privileges. View tools withhold sensitive field values from tool outputs (and refuse board edits that would unwire a filter still holding a withheld value, leaving anti-probing to the data source), while protocol query tools (`wow_query` and `wow_aggregate`) reject non-comparable or non-aggregatable fields before sending requests from a browser or Node/MCP host.

For developer, SRE, and analyst workflows outside host apps, Wow also ships seven first-party **Agent Skills**: `wow-develop`, `wow-operate`, `wow-client`, `wow-data-query`, `wow-view-definition`, `wow-view-host`, and `wow-migrate`.

## Go Deeper

- Build interactive views and embed workbenches: [View Engine](../typescript/view-engine/), [The Workbench](../data/workbench)
- Define governed datasets and explore with Wow Insights: [Datasets and the Analytics Catalog](../data/datasets), [Wow Insights & Federated BFF](../data/insights)
- Integrate safe AI tools and Agent Skills: [AI Tools](../typescript/ai-tools), [Ask with an Agent](../data/agents), [Agent Skills](../start/skills)
