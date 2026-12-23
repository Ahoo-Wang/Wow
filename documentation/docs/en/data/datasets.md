---
title: Datasets and the Analytics Catalog
description: Define a dataset over the warehouse's tables in the analytics catalog, review its sources and their protection, publish it as a version, and keep it serving when its sources change.
---

# Datasets and the Analytics Catalog

A dataset is a table for analysis, queried like a snapshot model. A service declares the datasets over its own tables in a file ([Publish Datasets from a Service](../guide/datasets)). A dataset that joins tables, those of several services, or an analyst's own, is defined in the analytics catalog instead: a service of its own, where analysts draft definitions, approvers review them, and every published version becomes a view. The catalog is incubating in 10.0, on ClickHouse.

The catalog service's own nodes serve the published datasets, and so does each service that subscribes to its publications (`wow.query.dataset.catalog.enabled: true`, off by default). Such a node reads the published versions ahead and answers the queries itself, so a query of a subscribed service never calls the catalog.

## Sources

Every table and view of the warehouse's configured databases is a source, its id `<connection>:<database>:<table>`. Two kinds:

- **A table the ClickHouse sink keeps** describes itself in its `wow_catalog` row: the aggregate it holds, its tenant, owner and space columns, and the protection of each value. The catalog adopts that row only from a writer trusted for the context (`wow.analytics.catalog.trusted-writers.<account>`), and only while the table's identity and columns still match it. It reads the rows only from a `wow_catalog` whose `writer` column is `MATERIALIZED currentUser()` on a `ReplacingMergeTree`, as the sink creates it, so that a row says which account inserted it; syncing a source of a database whose `wow_catalog` has another shape fails, naming the table. Of one content, each account's last row is read, so no account's row hides another's; in a `wow_catalog` made before its sorting key held the writer, a merge still drops one of them for good, until the services write to a new database ([wow_catalog](../operate/clickhouse#wow-catalog)).
- **An analyst's table** is drafted from its columns (`DraftSource`) and reviewed: its tenant, owner and space columns and its references to known aggregates are declared (`ReviseSource`), or it is declared a shared dimension (`tenantless`), a table with no tenant column, such as regions, that any tenant's dataset may join; every string column's protection is recorded (`ReviewSourceSensitivity`); and an approver marks it reviewed (`MarkSourceReviewed`).

A row that says an access policy decides its table's rows is honoured for an analyst's source whoever wrote it, since it only asks for more protection. No analyst drafts such a table, and an analyst's source of a table that gets such a row can be neither reviewed nor approved, and no dataset reads it: a dataset that did needs revision, and its queries are answered 409 `wow.query.dataset-unavailable`. Each writer's last row counts; one that does not say whether a policy decides the rows is read as one that does, unless the same writer has one that says. So a node whose sink feeds the catalog runs a query engine: a sink without one cannot say, and no dataset reads a table that only such nodes write ([wow_catalog](../operate/clickhouse#wow-catalog)). A table created again, or a `wow_catalog` without rows, ends no refusal.

Find the tables concerned, by each writer's last row, with `SELECT database, table, writer, argMax(access, written_at) AS says FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default'`. Then serve the dataset from the service that owns the aggregate ([Publish Datasets from a Service](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)), or have the catalog adopt the table as its Wow source, from a trusted writer's row that matches the table, and revise the dataset. A stale row is not deleted: nobody writes to Wow's tables by hand. When it is of an account no longer used, have the catalog adopt the table from a trusted writer's newer row, which a restart of the service writes: a row written before the adopted one no longer counts. When the row is of another table that has the same rows, such as the one a `Distributed` table stands over, use that other table as the Wow source. When the table is no Wow table any more, copy its rows into a table of another name and draft that one; its reviewer looks at what the policy was for. A source is refused at the next look of the catalog's watcher; with `wow.analytics.catalog.watch.enabled: false` an existing source is refused only when it is reviewed or approved. A row is its table's by the table's uuid as well as by its name, so a table renamed since is found, in the same database and until a new table of the old name gets a row in its place. Tables that a `Distributed` definition links, in the databases the catalog reads, have the same rows: no analyst drafts one while a trusted row describes another, or any row says a policy decides the other's rows. Nothing says so of any other table that gives such rows, such as a view, a `Merge`, `Buffer` or `Dictionary` table, the `TO` table of a materialized view, or a table set aside under another name: its reviewer has to look.

A Wow table's protection can only be tightened in the catalog. When the sink's row lowers it, an approver accepts the change (`ApproveSensitivityChange`) before the datasets see it.

A service's own datasets inherit the same protection, from the service's own Manifest rather than `wow_catalog`, but have no approver: their declarations can only tighten it, and a table of no state of the service needs the author's `"lineage": "none"` ([Protection follows the source](../guide/datasets#protection)). A dataset that must lower a protection, or that reads another service's tables, is defined here.

## Define a dataset

A definition names the sources under aliases, the joins that bring them in, the columns, the filters and the subject, the source whose tenant, owner and space each row takes. The subject is one of the definition's `sources`; a rollup is joined to it and is refused as the subject. Orders with their customers' names:

<!-- sample: fragment -->

```json
{
  "context": "shop",
  "name": "order_customers",
  "definition": {
    "sources": [
      { "alias": "o", "sourceId": "default:wow:shop__order__state" },
      { "alias": "c", "sourceId": "default:crm:customers" }
    ],
    "subject": "o",
    "joins": [
      {
        "alias": "c",
        "kind": "LEFT",
        "on": [
          { "left": "o.tenant_id", "right": "c.tenant" },
          { "left": "o.owner_id", "right": "c.id" }
        ]
      }
    ],
    "columns": [
      { "name": "order_id", "from": "o.id" },
      { "name": "customer", "from": "c.name" },
      { "name": "month", "expression": "toStartOfMonth(o.created_at)" }
    ],
    "filters": ["o.state.status != 'CANCELLED'"],
    "identity": "order_id",
    "eventTime": "month"
  }
}
```

posted as `DraftDataset` to `POST /analytics-catalog/dataset/draft-dataset`; the dataset's id is `<context>.<name>`.

- **Joins** are keyed on the tenant, so no row joins another tenant's, unless the joined source is a shared dimension an approver reviewed: that join is what every tenant shares. The tenant key always pairs whole tenant columns (`<alias>.<column>`); other join keys may reference a whole column (`<alias>.<column>`) or a nested JSON sub-path (`<alias>.<column>.<path>`) on either side, subject to the same `wow_catalog.declared_paths` and sensitivity rules as columns. `kind` is `INNER` by default; a `LEFT` join's missing side is `null`.
- **Columns** take a source's value, `<alias>.<column>`, or a value inside a JSON column, `<alias>.<column>.<path>`, or an `expression`. For a Wow table, a sub-path inside a document column binds only when the aggregate's schema declares it in `wow_catalog.declared_paths` (with `{key}` matching a typed map's key): any undeclared path — a runtime subclass's property, an open object's nested key, or a newer node's field not yet in the adopted schema — is refused, because what the schema does not describe is not known to be safe. An expression is a small language of its own: references, literals, arithmetic and comparisons, `and`, `or`, `not`, `in`, `between`, `is null`, and calls of a fixed set of ClickHouse functions, conversions, dates, text, conditions and arithmetic of one row's values. An expression computes with the double nearest a decimal of more than 38 digits, such as the column of a `BigDecimal` in a Wow table; a column that takes one as it is keeps its every digit, and a conversion, `toDecimal64(o.total, 2)`, `toString(o.total)` or `concat(o.total, ' CNY')`, reads them. So does a call that gives one of its arguments and computes nothing, `ifNull`, `coalesce`, `nullIf`, `if`, `multiIf`, `greatest` or `least`, where each of them is such a decimal of one scale, a whole number or `null`: `ifNull(o.discount, 0)` is exact and sums exactly, and `ifNull(o.discount, 0.5)` is a double. ClickHouse neither adds nor multiplies a double and an `Int256`, the column of a `BigInteger` or a `ULong`: write `toFloat64(o.supply) * o.price`. Nothing that reads other rows, other tables or the server can be called. A division of integers or floats by zero gives `NaN` or an infinity, and a query that returns one [fails](../guide/datasets#query-it): write `o.a / nullIf(o.b, 0)`, which is null there, in a column that is then nullable. `filters` are expressions too, read as a query's filters read. `not`, `!=` and `not in` keep a row whose value is null, a computed value too: there a definition differs from a query, whose [`expression` filter](../reference/query-language#search-and-expressions) does not match a record where the expression has no value, not even under `ne`.
- **Protection** follows lineage: a column computed from a sensitive value is protected as that value is, and a column may declare a protection of its own (`sensitivity`); one that lowers its lineage's needs an approver to publish. The subject's tenant, owner and space columns, which the dataset has as `tenant_id`, `owner_id` and `space_id`, follow their source too: one it marks sensitive is masked in results and limited in comparisons as any column is, while the scope of a caller goes on comparing the stored value. A dataset whose `tenant_id` is protected is read by page or as a list, not by cursor, and its streams do not resume: a position holds the tenant.
- `identity` names the column that identifies a row, and `eventTime` the column a relative-time filter reads by default. Neither may be a protected column, one its lineage protects (unless its `sensitivity` lowers that to none, which takes an approver) or one that declares a protection of its own (a `sensitivity` with a level): a definition that names such a column is refused when it is drafted or revised, as a service's dataset file is ([Publish Datasets from a Service](../guide/datasets#protection)).

The catalog checks a definition against the catalog when it is drafted or revised (`ReviseDataset`), and refuses one that names an unknown source or column, joins across tenants, or calls a function outside the set. A case-insensitive text test, `containsIgnoreCase`, `startsWithIgnoreCase` or `endsWithIgnoreCase`, compares a value with a text written in quotes, `containsIgnoreCase(o.note, 'σ')`, and is refused with anything else as its second operand: it compares both after Unicode's simple case folding, as a query's case-insensitive filters do on every store, so `λόγος` contains `σ` and `Maſſe` starts with `mas`, whatever ClickHouse's own case functions would say.

**A Wow table of an aggregate with an access policy is read under that policy.** Of the subject and of an `INNER` join it decides the rows; of a `LEFT` join it empties that source's columns where the caller may not read them, or decides the rows too with `accessMode: RESTRICT`. A rollup of such a source has one row per group, as any rollup has, and what the group comes to is shown only to a caller who may read every row in it: for any other a `LEFT` join empties the rollup's columns, and an `INNER` join or `accessMode: RESTRICT` leaves the row out, rather than give the total of the rows that caller may read. `REFERENCE_ONLY` reads the joined source without its policy, and takes an approver. A policy written as a declarative rule travels in the table's `wow_catalog` row; the service that owns the aggregate is asked for any other, and without its answer nothing of that source is read. The owning service's sink writes that row ([ClickHouse](../operate/clickhouse#wow-catalog)), with the aggregate's access attributes for its `_state` and `_state_flat` tables. The catalog refuses a definition that reads a governed table without them, or without their columns, when it is drafted, revised or published, and a published dataset that comes to read one needs revision. Serve such a dataset from the owning service instead, in a dataset file bound to the aggregate ([Publish Datasets from a Service](../guide/datasets#rows-of-an-aggregate-with-an-access-policy)). A row whose sink's node runs no query engine (`wow.query.enabled: false`) does not say whether a policy decides the rows, and its table is refused alike.

The row the catalog adopted is not the only one it listens to. Where that row says `default`, no dataset reads the table while another row of it, or of a table with the same rows, says a policy decides them: whoever wrote it, and though the catalog does not adopt it. Each writer's last row counts, when it was written no earlier than the adopted row; once no trusted row describes the table any more, one that does not say counts too. This is what a service looks like whose sink moved to an account the catalog does not trust yet. The datasets that read the table need revision and their queries are answered 409 `wow.query.dataset-unavailable`; the problem and the source's state (`governedBy`) name the rows. To have them served again, add the new account to `wow.analytics.catalog.trusted-writers`; the catalog then adopts its row, and serves the datasets when that says `default`. When the row is stale, of an account no longer used, restart the service whose account the catalog trusts: its sink writes its row again, the next sync adopts that one, and a row written before it no longer counts. A sink writes its rows again at every start, so while nodes of both accounts run, the one started last decides: trust the new account, and stop the former nodes.

## Publish and version

`PublishDataset` compiles the definition into the next version, a ClickHouse view named `ds_<context>_<name>_<digest>_v<N>` in the datasets' database (`wow_datasets`), which is the only DDL the catalog runs. The context and the name are lower-cased, with any character other than a letter, a digit or `_` written `_`; the digest, the first 10 hex digits of the SHA-256 of the exact id `<context>.<name>`, gives ids that differ only by case, `-`, `_` or where the context ends views of their own. Read a version's view from its publication record rather than building its name. Every node of the catalog reads the publications, what changed every 5 seconds and everything every 5 minutes, and from then on answers `POST /wow/dataset/<context>/<name>/query` from that version, each value masked as its sources say. It is ready only once it has read them. A subscribed service asks the catalog for what changed every 30 seconds (`wow.query.dataset.catalog.poll-interval`).

| Command | Does |
| --- | --- |
| `PublishDataset` | Publishes the definition as the next version |
| `ApproveDatasetPublication`, `RefuseDatasetPublication` | Decide a publication that needs an approver. An approval is refused when, since the request, the publication came to need one for a reason the request did not give; publishing again, or switching back again when that asked for it, requests it with that reason |
| `RollbackDataset` | Serves an earlier version again when its definition compiles today as it was published, its view created again if it was dropped; otherwise publishes that definition as the next version, or asks an approver as a publication would. A definition that no longer compiles is refused |
| `ConfigureDatasetDistribution`, `PromoteDatasetChannel` | Pin a published version to a channel (`stable`, `canary`) or to one application. Another version than the current one is pinned only when its definition compiles today, reads its sources as it did, and protects no value more than the version does |
| `RetireDataset` | Stops the queries; the views are dropped after the retention, 7 days by default, and publishing again before then brings the dataset back |

A publication needs an approver when it computes from sensitive values, filters or joins on them, groups a rollup by them, expands an array whose number of elements is protected (the array or a value that holds it is marked, or every value of its elements is `CONFIDENTIAL`), or lowers a protection, and every publication does with `wow.analytics.catalog.require-publication-approval`; `require-source-approval` makes every source wait for `ApproveSource` before a dataset reads it. Both switches are off by default. A join with `REFERENCE_ONLY` always takes an approver too, and its source gives no sensitive value to a column, a filter or its own join keys, and a rollup joined so reads none: such a definition is refused.

## When a source changes

A change to a source recompiles every published dataset that reads it. A dataset that compiles to the same columns, the same names and types, is published as its next version by itself: a stricter mask, another rendering. Anything else marks it `NEEDS_REVISION`: a column that would change, a definition that no longer compiles, or a publication that would now need an approver.

A dataset that needs revision goes on serving its published version as long as that version's view still gives the columns it was published with, reads the numbers of its sources right, and protects no less than its definition would today. Once one of these no longer holds, its queries are answered 409 `wow.query.dataset-unavailable` until a revision is published or the sources come back; the problems are recorded in the dataset's state. So a value marked sensitive, or at a higher level, after it was published, an access policy that now decides a source's rows, or rows scoped by another column end it when the source's change is recompiled. So does a number that a source holds in more digits than when the view was made, a decimal of more than 38 digits or an integer of more than 64 bits now, as when a `Double` of a Wow aggregate became a `BigDecimal`: ClickHouse casts what the view takes as it is, and overflows what it computes, without an error. Publish the dataset again; one whose own columns keep their types is published again by itself. Until the catalog has read the source again, within its `refresh-interval`, the former view still answers ([Rebuild the warehouse](../operate/clickhouse#rebuild-the-warehouse)); a change of an analyst's source counts once it is reviewed. A source gone or under review, and a value its source no longer has, do not end it, and while one of them keeps the definition from compiling, what another source changed counts only where it is a problem of its own, such as an identity column that is sensitive now.

The versions its channels and applications are pinned to are held to the sources too, at each change of a source one of them reads and at each publication. When the same definition would now protect a value more, read or scope the rows otherwise, read a number in more digits, or be refused for more than a source or a value that is not there, the pin moves to the version the dataset serves; the dataset's history shows it as `DatasetDistributionConfigured`. A pin stays while its definition does not compile for now, such as while a source is under review, and while the dataset serves no version. To pin the earlier definition again, switch the dataset back to it (`RollbackDataset`), which publishes it as it is protected now, and pin the version that gives. A pin set before 10.0.0 is checked at the same moments, and at the next `PublishDataset`. After an upgrade of the catalog that reads a view's sources otherwise, a pin to an earlier version moves the same way at the next change of a source it reads, with nothing changed by you.

## Query a dataset

A dataset is queried as a snapshot model is, with the same [query language](../reference/query-language) and the same capability descriptor, from HTTP, `QueryApi.of(caller).datasets(…)` in Kotlin, or the TypeScript `DatasetClient`. Each caller reads only the rows of its own tenant, owner and space, as the subject's columns say. A dataset whose subject is a shared dimension has no tenant column: it is served tenantless, read by the default tenant's callers and by a cross-tenant caller that reads that tenant, and by no other tenant's ([Datasets](../guide/datasets)). A column that refers to an aggregate, a Wow table's `aggregate_id` or a source's declared reference, links each row to the service that owns that aggregate. A dataset is read only: it has no commands of its own, so a view acts on a row through the commands its application declares.

Dataset queries run under their own bulkhead, `wow.query.dataset.max-concurrent` (8) per node, so analyses never take the warehouse from the sink writing to it. A query beyond it waits briefly, then is answered 429 `wow.query.busy`. An unknown dataset is answered 404 `wow.query.dataset-not-found`.

## Roles

| Role | May |
| --- | --- |
| `analytics.catalog.admin` | Everything an editor does, marking sources reviewed, the connections and the trusted writers; no approval |
| `analytics.catalog.approver` | Review sources, accept protection changes, decide publications |
| `analytics.catalog.editor` | Draft and revise sources and datasets, publish, roll back and retire |
| `analytics.catalog.viewer` | Read the catalog |

They are platform roles: they count only for a caller of the platform's tenant, `(platform)`, and one of another tenant that holds one is refused ([Platform roles](../operate/security#platform-roles)). Querying a dataset needs none of them, only the node's query policies. The catalog's configuration is under `wow.analytics.catalog.*`; its [README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog) lists every key. Moving 9.x's dataset registry to the catalog is part of [Platform Services](../migrate/platform).
