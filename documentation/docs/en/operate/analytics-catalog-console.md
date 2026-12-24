---
title: The Analytics Catalog Console
description: Deploy the analytics catalog's console, sign the data owners in, and use it to review sources, publish datasets, approve what needs an approver and act on a dataset's rows.
---

# The Analytics Catalog Console

The analytics catalog (the console calls itself Wow Analytics Catalog) is the control plane of the analytics platform: it knows the warehouse's tables as sources, defines datasets as wide tables over them, and publishes each version of a dataset as a ClickHouse view that its nodes and the services subscribed to it serve ([Platform Services](../migrate/platform#dataset-registry-→-analytics-catalog)). Its console is where the data owners do that work: review the sources, draft and publish the datasets, approve what needs an approver, and read the rows of every dataset served. This page explains how the console fits together, how to deploy it, who may do what, and how to work with it. The analytics catalog is incubating: each release ships its server's image, but its modules are not published as Maven artifacts.

## How it fits together

- **The catalog serves the console.** The console is a single-page application the catalog service serves as static files, from its distribution's `ui/` folder. The browser talks to the catalog alone: the catalog's own routes (`/analytics-catalog/…`) and its dataset routes (`/wow/dataset/…`).
- **The catalog decides, the console offers.** Every change is one of the catalog's commands, which the catalog authorizes and checks. The console reads the catalog's settings first (below) to offer only what this catalog does, and says why an action is not offered; it never allows anything the catalog would not.
- **A dataset's rows are the data plane's.** The console reads them as any reader does, through the node's query policies: each caller reads the rows of its own tenant, owner and space, each value masked as its sources say. Reading the rows needs no catalog role.
- **An action on a row goes to the service that owns the aggregate.** A row's reference field holds an aggregate's id; the console offers that aggregate's commands, and the catalog relays the one chosen to its owning service in the data owner's name, so that service authorizes it, not the catalog. An internal command of that service (`@InternalCommand`) is neither offered nor relayed: a direct call of it is `404` on the service's public port, and the catalog refuses it with `wow.command.unhandled`. The catalog reaches a context only through a peer client described by its Manifest (`wow.peers.<context>`, with `contract: manifest`, and `mode: user` to send the data owner's own credential); a context without one offers no actions. The catalog reads the owning service's Manifest in `wow.peer.mode`, `service` by default, as the Kotlin peers do: from the service's internal port (`wow.peers.<context>.url`, or the peers' DNS discovery), so the owning service serves nothing more on its public port, whose Manifest is off (`wow.http.manifest.enabled`); with `wow.peer.mode: user` it reads it from the public port, and the owning service then sets `wow.http.manifest.enabled: true`. The `wow-service` chart's internal NetworkPolicy admits the pods of the same platform in the release's namespace; for a catalog in another namespace, each owning service's release adds the catalog's pods to `networkPolicy.internal.from` (a `namespaceSelector` and a `podSelector` of its labels).

## Deploy it

[`deploy/analytics-catalog`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/analytics-catalog) holds its values for Wow's chart, two nodes on MongoDB (or PostgreSQL, with `values-postgres.yaml`), on the same choices as the eShop services ([Kubernetes](./kubernetes)):

1. Build the console, then the server's distribution, which copies the console's build into its `ui/` folder, then the image.
2. Provide MongoDB and the ClickHouse warehouse the services' Sinks write to. The catalog creates no table in ClickHouse; its account needs `CREATE DATABASE`, `CREATE VIEW` and `DROP VIEW` on the datasets' database, `wow_datasets`, and `SELECT` on the source tables the views read. In each database it reads, an account that may create or alter a table can make a `wow_catalog` whose rows name any writer: the catalog refuses a `wow_catalog` whose `writer` is not `MATERIALIZED currentUser()` on a `ReplacingMergeTree`, but an `ALTER` can make a plain `writer` materialized over rows already inserted. Grant `CREATE TABLE` and `ALTER` in those databases only to an account you trust as a writer (`wow.analytics.catalog.trusted-writers`). `INSERT` on a `wow_catalog` is trusted the same way, and belongs to the sinks' accounts alone. The catalog checks when it starts and every five minutes which configured databases have a `wow_catalog` table; once at least one does, it reads the server's grants and logs a warning that names the accounts outside `trusted-writers` that hold `INSERT` on the table, by a role as well; it refuses nothing, and looks with `wow.analytics.catalog.watch.enabled: false` too. Take the right from an administrator's account as well: `REVOKE INSERT ON <db>.wow_catalog FROM <account>`. For that its account needs `SELECT` on `system.grants` and `system.role_grants` (`GRANT SELECT ON system.grants TO <account>` and `GRANT SELECT ON system.role_grants TO <account>`): without them **nothing is checked**, which the log says once (once a `wow_catalog` table exists). A grant or a revoke on a name that the table's or its database's begins with may be a wildcard, which the server's list does not show: such an account is named apart. On a cluster only the server the catalog is connected to is read, and with no trusted writer there is nothing to check.
3. Run the nodes in the `cosec` profile, behind the CoSec gateway: the gateway verifies each data owner's access token and forwards the identity it verified (`CoSec-Identity`), which the service reads, holding no secret. The service believes that header, so only the gateway may reach its HTTP port; the manifests' network policy says so ([Secure a Deployment](./security#put-the-gateway-in-front)).

The console uses a hash router (`/#/sources`, `/#/datasets`), so the server needs no fallback for its pages.

## Who may do what

The data owner signs in to the console by pasting a CoSec access token, which the console sends with every request (`Authorization: Bearer`). The gateway decides the request in the app the token is issued for (its `aud`), and on a route that names an app (`cosec-app-id`) takes only that app's tokens: no header names the app, and the console sends no `CoSec-App-Id`, which CoSec 8 would not read. A token refused by the gateway or the service (401) signs the console out, and the sign-in page says why, expired or refused. The catalog's callers are of the platform's tenant and have no owner; the catalog reads their roles from the identity:

| Role | May |
| --- | --- |
| `analytics.catalog.viewer` | Read the sources and the datasets |
| `analytics.catalog.editor` | An analyst's work: draft, revise and review the protection of the sources; draft, revise, publish, roll back and retire the datasets |
| `analytics.catalog.approver` | Mark a source reviewed; approve a lower protection; approve a source for datasets; approve or refuse a publication |
| `analytics.catalog.admin` | All an editor does, and mark a source reviewed |

- **The four are platform roles.** They count only for a principal of the platform's tenant, `(platform)`: a principal of another tenant holding one is refused 403 `wow.auth.forbidden` on every request, naming the rule ([Platform roles](./security#platform-roles)). Issue the catalog's accounts in `(platform)`.
- **Reading the catalog** needs one of the four roles. A caller with none reads nothing: its queries of the sources and datasets are refused with 403 `wow.auth.forbidden`, and the console says so. This guards the control plane, the definitions, columns, protections and lineage, not the datasets' rows.
- **The catalog's own commands are internal** ([Keep a command internal](../guide/aggregates#keep-a-command-internal)): syncing a source (`SyncSource`), recompiling a dataset (`RecompileDataset`) and dropping a retired dataset's views (`DropDatasetViews`). The catalog's watcher, its recompilation after a source changes or a publication, and a retirement's schedule send them, and the public port answers their routes `404`, to an admin too. The watcher syncs every table whose listing changed at every `wow.analytics.catalog.refresh-interval` (30 seconds), and every table when a node starts, including each table the catalog holds a source of that the warehouse no longer lists (a table dropped while the catalog was down is marked missing then), so restarting a node is how to sync the whole catalog by hand.
- **An approval is the approver's alone.** An admin cannot approve a lower protection, a source or a publication: these are the privileged reviews, kept apart from whoever manages the catalog.
- **Where CoSec decides** (`wow.cosec.authorizer.enabled: true`), its policies decide every command, and the catalog's roles decide nothing. The console cannot read a policy ahead, so it offers by the roles of the table above all the same: an action whose role the caller's token does not name is offered disabled, saying the role. Give whoever a policy permits the documented role too, or have them send the command through the API. What a policy refuses comes back as the service's answer, `wow.auth.forbidden`.

## Approvals

Two switches decide what takes an approver, both off by default:

| Setting | When on |
| --- | --- |
| `wow.analytics.catalog.require-source-approval` | A dataset reads only the sources an approver approved for datasets, besides being reviewed or adopted |
| `wow.analytics.catalog.require-publication-approval` | Every publication waits for an approver before queries read it |

Some changes take an approver whatever the switches say:

- **A publication that reads sensitive values other than into a column that masks them, joins a source without its access policy (`REFERENCE_ONLY`), or lowers a protection,** waits for an approver; the dataset's detail says why it waits.
- **A lower protection of a Wow table's values**, which its `wow_catalog` row now asks for, applies only once an approver accepts it. A Wow table's protection can otherwise only be tightened.
- **An analyst's source becomes reviewed** only by an approver (or an admin), once its tenant column, or its being a shared dimension, is declared and every string column's protection reviewed.

**A decision holds for the record as it was read.** Every action on a source or a dataset, and every edit of one, carries the version of the record it was decided over, and an approved lower protection names the values that record held pending. If the record changed in between (an editor asked to publish another definition, the warehouse lowered another value), the catalog refuses the command as a conflict and the console reads the record again: look at it and decide anew. The confirmation says what is decided: the values whose lower protection is approved, and what a requested publication takes an approver for.

A publication that waits is in _Awaiting approval_, where an approver approves it, which compiles and publishes it, or refuses it. A refused or waiting publication changes nothing that queries read: the version serving goes on serving.

## The settings it reads

`GET /analytics-catalog/settings` answers what the console needs to know of this catalog, as any caller of it reads it:

```json
{
  "connection": "default",
  "requireSourceApproval": false,
  "requirePublicationApproval": false,
  "rolesDecide": true
}
```

- `connection` is the warehouse connection a source's id starts with (`<connection>:<database>:<table>`), `wow.analytics.catalog.connection`. The console drafts a source on it until another is typed.
- `requireSourceApproval` and `requirePublicationApproval` are the two switches above. The console shows _Awaiting approval_ for sources only when the first is on, and says before a publication when every one waits.
- `rolesDecide` is whether the catalog's roles decide the commands: true without CoSec's authorizer, false where CoSec's policies decide. Either way, an action or an edit form whose role the caller's token does not name is offered disabled, naming the role it takes, and so is an action the record rules out, saying why; sharing a view or a dashboard and wording a dataset's fields take `view-store.shared-writer`, writing a system view `view-store.system-writer`.

The console reads them once a caller is in force.

## Work with the console

- **Sources** (the home page). The warehouse's tables and views: _All_, _To review_ (drafts), _Awaiting approval_ (only where sources take an approver), _Wow tables_, _Analysts' tables_, _Tables gone_ and _By status_. A source's detail shows its connection, table, status and scope, a Wow table's `wow_catalog` row, the lower protection pending an approver (both the protection in force and the lower one) and the rows refused. For an analyst's table it edits the scope (the tenant, owner and space columns, or a shared dimension) and the references (`column=context.aggregate`), and for every source its columns' protection. Its actions: mark reviewed, approve for datasets, approve a lower protection.
- **Datasets.** _All_, _Needs revision_ (with whether each still serves its published version), _Awaiting approval_, _Published_, _Drafts_, _Retired_ and _By status_. A dataset's detail says why it needs revision or an approver, edits its definition (JSON, a mistake said by its line and column) and title, and lists the published versions, the one serving first, each with its view, sources, fields and DDL. Its actions: publish, approve or refuse a publication, roll back to an earlier version (not the one serving, nor one never published), retire.
- **Rows.** A served dataset's rows, as any reader of it reads them. A reference field offers the commands of the aggregate it holds the id of, each with a form of its body; a computed property of the body, which its service computes and never reads, has no field. An integer id is read and sent as its digits, so an id past 2^53 reaches its own aggregate; a row holding such an id as an already rounded number offers no action, and says why. A node without a dataset query backend, such as a local run on the memory backend, serves none, and the page says so.
- **Dashboards.** Boards whose panels are views of any dataset served, side by side. By default (`wow.console.view-store.enabled: false`), saved views and dashboards stay in this browser: nobody else sees them. Enable `wow.console.view-store.enabled: true` on the catalog server to store views, preferences, and dataset wordings in `view-store-service` instead (see below).
- **Draft.** An analyst's table drafted as a source, by its connection, database and table, and a dataset drafted from its definition; each opens on its page once drafted, where it is reviewed and published.

Every action asks for confirmation, works on one record or a selection, waits for the record's snapshot (`Wow-Wait: snapshot`) and reports its outcome. A refusal is said in the service's words, with its code: `analytics.catalog.incomplete`, `analytics.catalog.definition-invalid`, `wow.auth.forbidden`, and so on. The lists are read again every 15 seconds and right after an action: the catalog streams no changes of its snapshots.

The console speaks English and Chinese, the first of the browser's languages it speaks, until the menu at the top right picks one.

To share saved views, preferences, and dataset wordings across browsers in `view-store-service`, set `wow.console.view-store.enabled: true` on the catalog server (the browser reads it from `GET /console-config.json`): either route `/view-store/**` through your gateway (optionally under a same-origin `wow.console.view-store.base-path`), or set `wow.console.view-store.upstream-url` to enable the server-side `/view-store/**` relay (bounded by `wow.console.view-store.timeout`, 15 seconds by default).

## Run it locally

Without the `cosec` profile, a catalog node in the development profile (`dev`) reads its caller from headers instead of CoSec: `Wow-User`, `Wow-Tenant` and `Wow-Roles`. The console's sign-in page names such a caller and keeps it in this browser. A deployment refuses a caller given so, and the console signs it out and says so. The console's [README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog/console) has the commands to build it, run it against a local catalog and run its end-to-end suite.
