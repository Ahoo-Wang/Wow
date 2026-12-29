---
title: AI Agents & Assistants
description: Two safe ways to pair AI with Wow data — the read-only wow-data-query Agent Skill for CLI/IDE agents, and @ahoo-wang/wow-ai-tools for in-app copilots and MCP servers.
---

# AI Agents & Assistants

Connecting AI to business data usually fails when a model writes raw SQL against undocumented tables or scrapes a virtual-scrolled UI. Wow gives AI authoritative, machine-readable contracts—**Manifests, query capability descriptors and View Engine runtimes**—so every query respects server-side tenancy, access policies and `@Sensitive` masking automatically.

Wow supports two complementary AI workflows depending on who is asking:

| Workflow | Use when | Tooling | Can write? |
| --- | --- | --- | --- |
| **External CLI / IDE Agent** (this page) | An engineer, analyst or operator asks ad-hoc business questions from their terminal or IDE against a running service | `wow-data-query` Agent Skill ([Agent Skills](../start/skills)) | **Never** — strictly read-only queries with reproducible evidence |
| **In-App Copilot & MCP Server** | End users explore workbenches, prefill forms or trigger allowlisted commands inside a Wow app or via MCP | `@ahoo-wang/wow-ai-tools` ([AI Tools](../typescript/ai-tools)) | **Opt-in (fail-closed)** — allowlists, two-phase approval & idempotent `outcome_unknown` recovery |

The rest of this page covers the `wow-data-query` Agent Skill. To build an embedded assistant or MCP server, continue to [AI Tools](../typescript/ai-tools).

## What `wow-data-query` reads {#what-it-reads}

The `wow-data-query` Skill answers business questions—such as *"how many orders shipped late last week, by warehouse?"*—from a running Wow service across all three models of [Data in a Wow System](./): snapshots for current state, event streams for what happened and when, and datasets for cross-aggregate or cross-service analysis.

Before running any query, it fetches the model's capability descriptor (`GET` on the same route) and stays strictly within what that descriptor admits: fields not listed do not exist for the agent, and unsupported operators or groupings are never attempted.

## What it never does

- **Query production without your consent.** It targets a development or staging service by default. A production URL found in configuration, docs or history is not consent; you must confirm it explicitly in the conversation.
- **Handle your credentials.** It reads credentials from the environment, an exported token or a configured CLI—never asks for a password or token in chat, and never prints one. Every query runs as that caller's tenant, owner and space.
- **Write.** Only read-only query and state routes are used: never commands, snapshot rebuilds, operator routes or anything that mutates state.
- **Work around protection.** Masked fields stay masked, non-comparable fields are never filtered or sorted, and protected fields are never grouped. It never probes masked values through range filters or search.
- **Join aggregates by hand.** Cross-aggregate questions are answered through a published dataset that serves them, or not at all.

## What an answer comes with

- **The direct answer**, with units, covered period and the time zone of any date grouping (days default to UTC unless named, so the agent clarifies or states the business time zone it used).
- **The caveats that affect meaning**:
  - a count or total marked inexact is a lower bound, and a `Wow-Freshness` header other than `current` (`rebuilding`, `behind`, or `unknown`) on a snapshot or dataset response means the read model is still rebuilding, behind, or of unknown freshness;
  - approximate metrics are estimates;
  - a `limit` or top-N may have truncated rows;
  - deleted aggregates are excluded unless explicitly selected;
  - on event streams, `count` counts **commits** (`EventStream` records) rather than individual events (counting one event type uses `aggregate` with `elements` over `events`), and while returned event bodies are upgraded to their current revision, only `events.body.*` paths declared exclusively by revision-1 events can be filtered, searched, sorted or aggregated (paths declared by any event past revision 1 have no query capabilities and are rejected with `400 wow.query.invalid` / `unsupported-capability`);
  - snapshots lag commits by moments, and datasets lag their warehouse sources.
- **Reproducible evidence**: the target environment, descriptor version and exact request body so you can run or audit the query yourself.

## When it is refused

A refused query names its rule in each violation; the agent adjusts the query within the descriptor and retries once. `429 wow.query.busy` waits for `Retry-After`; `409 wow.query.dataset-unavailable` indicates a dataset under revision; `504 wow.query.timeout` means narrowing the query. A second refusal, server error or contradictory result is handed off to the service's developers (diagnosed with the `wow-develop` Skill).

Without a reachable service, the agent still outputs the exact request bodies and commands while clearly stating that no live numbers were read. For views your team opens repeatedly, save one in [The Workbench](./workbench) or explore in [Wow Insights](./insights).
