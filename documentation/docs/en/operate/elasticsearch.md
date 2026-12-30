---
title: Elasticsearch
description: Keep a service's snapshots on Elasticsearch, as a copy for their queries or as an aggregate's only snapshot store, and search its events through a sink, while its log stays on PostgreSQL or MongoDB.
---

# Elasticsearch

Elasticsearch adds full-text search (`@QueryText`) and high-dimensional aggregations over snapshots and event streams **without dual writes or risking your source of truth**: the event log always stays on PostgreSQL or MongoDB, and Wow's built-in snapshot/event sinks stream updates asynchronously (sustaining **0 lag through 8,000/s** on GCP C3 VMs) with full access-policy and masking parity. Any index can be rebuilt online from the log at any time. The module is `wow-elasticsearch`.

Wow is tested against Elasticsearch 9.5.6. The Elasticsearch Java client, whose version Spring Boot manages (9.5 with Spring Boot 4.2), is supported only against a server of the same or a later minor version ([the client's compatibility rule](https://github.com/elastic/elasticsearch-java#compatibility)), so run a 9.5 or later 9.x server; Wow probes the server version once at startup and logs a warning without refusing startup if it is older than 9.5 ([Minimum supported environment](./upgrades#minimum-supported-environment)).

## A store of type `elasticsearch`

A store of type `elasticsearch` opens over the application's low-level `Rest5Client`, which Spring Boot's Elasticsearch support configures. Name it beside the log's store and point an aggregate's queries at it. The store then keeps a copy of the aggregate's snapshots for its snapshot queries:

<!-- sample: fragment -->

```yaml
wow:
  stores:
    main: { type: postgres }
    search:
      type: elasticsearch
      index-prefix: shop
  log:
    store: main
  aggregates:
    "[shop.order]":
      query:
        snapshot:
          store: search
        events:
          store: search
```

| Key | Sets | Default |
| --- | --- | --- |
| `wow.stores.<name>.client` | The `Rest5Client` bean the store writes through | The only `Rest5Client` |
| `wow.stores.<name>.query-client` | A second `Rest5Client`, a connection pool of the queries' own | The store's `client` |
| `wow.stores.<name>.index-prefix` | A prefix for every index name: `shop_wow_snapshot__…`, `shop_wow_events__…` | None |
| `wow.stores.<name>.refresh` | When a snapshot write becomes searchable: `none` (within the index's refresh interval), `wait-for` (when its write returns — avoid globally or on high-write indices, see [Reading your own write](#reading-your-own-write)) or `immediate` | `none` |
| `wow.stores.<name>.ddl` | Whether it creates its indices and maps the state's and the events' body fields and the access attributes | `wow.ddl` |
| `wow.stores.<name>.reindex-requests-per-second` | How fast an index's earlier documents are indexed again for a field mapped later ([below](#field-mapped-later)); `0` for no limit | `1000` |
| `wow.stores.<name>.operation-timeout` | How long the caller of each of its requests waits for an answer ([below](#a-server-that-stops-answering)) | `wow.elasticsearch.operation-timeout`, `30s` |
| `wow.aggregates.[<context>.<aggregate>].snapshot.store` | The store of an aggregate's snapshots, which its commands load from and its state reads read; Elasticsearch too ([below](#only-snapshot-store)) | `wow.snapshot.store`, else the log's store |
| `wow.aggregates.[<context>.<aggregate>].query.snapshot.store` | The store its snapshot queries read; another store than its own then keeps a copy of its snapshots for them | Its own snapshot store |
| `wow.aggregates.[<context>.<aggregate>].query.events.store` | The store its `events` queries read | The log's store |

Each index records its layout in its `_meta` and refuses a store that expects another.

### Indices and their aliases {#indices-and-aliases}

The store's indices are each aggregate's snapshots, `[<prefix>_]wow_snapshot__<context>__<aggregate>`, the event search Sink's events, `[<prefix>_]wow_events__<context>__<aggregate>` ([Event search](#event-search)), and one more, `[<prefix>_]wow_snapshot_table`: a document per snapshot index, recording the table's claimed state revision, access schema, claim epoch, and rebuild state, as PostgreSQL's and MongoDB's `wow_snapshot_table` record it for their tables. Each index is a pair: a concrete index `<name>--1` behind the alias `<name>`, its write index. The store reads and writes by the name. Every write asks Elasticsearch to refuse it unless the name is an alias (`require_alias`), so a write never creates an index with a mapping Elasticsearch guesses, whatever made the index missing:
- `ddl: auto` creates the pair, the index and its alias in one request.
- `ddl: validate` refuses a store whose alias is missing, naming the pair, and checks the layout of the index behind it.
- **The events indices are checked as the node starts**, each one an aggregate's `query.events.store` routes here, before the node takes a command or a query. One that is missing under `validate`, or that differs as the next points say, fails the start, and the failure names every such index at once. Missing under a sink checkpoint above 0 it was removed, which does not fail the start: the sink pauses, as below. A cluster that cannot be reached, or an account that may not read the index (`403`), does not either (a cluster that accepts connections without answering delays the start by up to `operation-timeout` first): the node starts with a warning that names the sink, retries in the background and reports `sinks` as `DEGRADED` meanwhile.
- Under `auto` and `validate` the index behind an alias that exists must hold every setting Wow's definition declares (such as `index.mapping.ignore_malformed`) and map every parameter its mappings declare as it does: `dynamic`, `date_detection`, `numeric_detection`, the dynamic templates, and each property's type and parameters, down every object and nested property. Otherwise the store is refused, naming each difference by its setting key or mapping path (`index.mapping.ignore_malformed is "false", where this version declares "true"`, `properties.tenant_id.type is "text", where this version maps "keyword"`). Settings outside the definition (such as `refresh_interval`, `number_of_shards`, or `number_of_replicas`) and what the index maps beyond the definition (such as the properties a dynamic object added) are no reason. The index holds nothing the log does not: delete `<name>--1` and rebuild it from the log ([Rebuild](#rebuild)), and `ddl: auto` creates it as declared. A snapshot index made by a 10.0 release candidate that mapped `schedules` as an object needs this once; under `ddl: none`, where nothing compares the mapping, its queries by a schedule are refused until then.
- `ddl: none` creates nothing and checks one thing: an index that exists must record the layout this version reads in its mapping's `_meta` (`wow_index`, `wow_format`), and one of another is refused at its first use, an events index at the start. An index that does not exist yet is looked for again at each use, so one a newer version creates in another layout while the node runs is refused too. A write to a missing alias fails, naming it.
- An alias that points at more than one index, or is not its index's write alias, is refused, naming it. Wow writes through no such alias.
- **An index deleted under a running node** fails the next write instead of being created again with a guessed mapping. A snapshot index whose table has a record in `wow_snapshot_table` is not created again: its table was removed under its record, and is served no more until its generation is raised ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)); its queries are refused under every `ddl`, `none` included. An events index missing under a sink checkpoint above 0 of the current generation is not created again either: writes and startup preparation fail as systemic (`SinkDestinationRemovedException`), pausing the partition without parking aggregates, and `events` queries answer `409` `wow.query.dataset-unavailable` (including under `ddl: none` or on a node without the sink) until `wow.stores.<name>.sink.generation` is raised and the nodes restart ([Rebuild](#rebuild)). An index emptied in place or recreated by hand cannot be told apart from a complete one: raise the generation instead.
- **A concrete index of the alias's own name** (instead of a write alias) is refused by the store, naming it: delete it and fill it again from the log ([Rebuild](#rebuild)).
- **An index `<name>--1` that stands without its alias** is refused under `auto` and `validate`, naming it: a write that asks for no alias (such as the rewrite a 10.0 release candidate ran) had Elasticsearch create it again after it was deleted, or the alias was removed. `ddl: auto` cannot create the pair beside it. Inspect it, delete it and fill it again from the log ([Rebuild](#rebuild)): `ddl: auto` creates the pair at the next start.

The `--1` leaves room for a later version to reindex behind the same alias; nothing in 10.0 moves it. Such a reindex needs every document in the new index before the alias moves to it, and the alias on that index alone: the event search sink's stamps read each document by its id, which Elasticsearch refuses through an alias of several indices, and pass over a version the index does not hold ([Event search](#event-search)). `ddl: auto` and `validate` refuse an alias of several indices; under `ddl: none` nothing checks it, and a stamp through it fails. For a node whose account may not create indices, create the pair once with `ddl: auto` from an account that may. Or create it by hand: `<name>--1` with the mapping `ddl: auto` gives it, and `"aliases": {"<name>": {"is_write_index": true}}`.

### A server that stops answering {#a-server-that-stops-answering}

Each request of the store, a write, a load or a query, has its caller wait at most `operation-timeout` for an answer, as a MongoDB or PostgreSQL store's calls do (the background snapshot-shape freshness check waits at least 2 minutes with a 115-second server search timeout, unless the client's own response timeout ends it first): past it the caller fails with a transient error. A timeout of zero or below refuses the start, naming the key. A command whose load fails replays its log, and a snapshot subscription whose write fails pauses its partition and retries.

The bound is the caller's, not the connection's. The store cancels no request: HttpClient 5 keeps a reused connection whose exchange is cancelled, and it re-runs a request cancelled before its bytes are written on a new connection that nothing then releases. The request runs on in the application's `Rest5Client`, and its connection is freed when the server answers or resets it, or at the client's own response timeout. While a server is paused, the client's pool can fill: later requests wait for a connection while their callers still fail at the bound, and the connections come back once the server answers again.

The client decides how long a connection is held:

- **Spring Boot's client** (`spring.elasticsearch.*`) has no response timeout. `spring.elasticsearch.socket-timeout` (30 seconds by default) does not end an exchange on a connection the pool reuses, so a paused server holds its connections until it answers. A `Rest5ClientBuilderCustomizer` bean sets the response timeout:

<!-- sample: fragment -->

```kotlin
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.core5.util.Timeout
import org.springframework.boot.elasticsearch.autoconfigure.Rest5ClientBuilderCustomizer
import org.springframework.context.annotation.Bean

@Bean
fun elasticsearchResponseTimeout(): Rest5ClientBuilderCustomizer = object : Rest5ClientBuilderCustomizer {
    override fun customize(builder: Rest5ClientBuilder) = Unit

    override fun customize(builder: RequestConfig.Builder) {
        builder.setResponseTimeout(Timeout.ofSeconds(30))
    }
}
```

- **A client built by hand** sets it with `setRequestConfigCallback { it.setResponseTimeout(Timeout.ofSeconds(30)) }` on its `Rest5Client.builder`.

A request with no answer within the client's response timeout fails and its connection is closed, and it is not re-run. The response timeout bounds every request of the client, so it is set above the longest one the store makes, such as a search or a batch write.

## Snapshot queries

An aggregate whose `query.snapshot.store` names the Elasticsearch store has its snapshot queries served from there, with the same [query language](../reference/query-language) and capability descriptor as any backend. The queries of a store run under its query bulkhead: `wow.stores.<name>.query.max-concurrent`, by default a quarter of the write pool's connections per route, at least two, or the whole pool of a `query-client`. A query beyond it waits briefly, then is answered 429 `wow.query.busy`.

**What a projection saves.** A snapshot's numbers read as they were written, scale included. Elasticsearch gives a part of a document with its decimals as doubles, so a query whose projection keeps any field of the state reads the whole snapshots from it, and the node cuts them: a page of 100 snapshots of 8 KB is about 860 KB on that connection, however few fields it shows. A projection of fields outside the state, such as `aggregateId` and `version`, leaves the state in Elasticsearch, about 10 KB for the same page. The `events` queries do the same with a commit's events, whose numbers read as committed, also once its access attributes are stamped again.

**An answer too large for memory.** The client holds each answer in memory and takes none above 100 MiB, about 10,000 snapshots of 10 KB; Elasticsearch refuses a search that its own memory does not hold (its circuit breaker). A list asks for up to 10,000 records a request. Where that is too much it asks again for a tenth of them, down to one, and goes on at that size, so it comes whole however large its snapshots are. A `cursor` page does the same. A resumable stream does it for each chunk anew, so for snapshots above about 200 KB set `wow.query.stream.chunk-size` lower.

- **A `paged` query is one request**, its rows and its total of one moment. A page of 100 exceeds the limit from about 1 MB a snapshot, one of 1,000 from about 100 KB, however few fields of the state it shows. It fails with `wow.query.failed`, whose message names the limit, or with `wow.storage.unavailable` where Elasticsearch refused, and a retry gets the same. Ask for a smaller `size`, or read with a `cursor`.
- **An Elasticsearch node with a heap hardly larger than the first request** may refuse the smaller ones after it too. The list then fails with `wow.storage.unavailable`, and until the heap is free again the node refuses other requests too, snapshot writes and loads among them: give the node more heap, or read with a `cursor` of a small `size`.

**Point-in-time renewal on slow streams.** A multi-page list stream or composite aggregation keeps its Elasticsearch point in time renewed in the background for as long as the consumer reads it, so slow per-record work does not hit `search_context_missing_exception` after one minute. While a stream stays open, Elasticsearch retains the segments referenced by its point in time and the stream holds one permit of the store's query bulkhead (starting at 2 on a shared default 10-connection-per-route pool when `max-concurrent` is unset, adaptive up to 5; a dedicated `query-client` starts at its whole pool), so stalled consumers with `wow.query.unbounded-timeout` set to `0` keep those resources until the stream ends or is cancelled and can cause other queries on that store to answer 429 `wow.query.busy`. A restarted Elasticsearch node still loses open points in time, in which case the stream fails and the caller must run it again.

A `contains`, `starts-with` or `ends-with` that ignores case is sent as a `regexp`, each letter of `value` the class of the characters it folds with (`äR` is `[Ää][Rr]`), since Elasticsearch's own `case_insensitive` folds ASCII letters only. It compares as every backend does, by Unicode's simple case folding ([query language](../reference/query-language#strings)). Its pattern holds at most 1,000 characters, Elasticsearch's default `index.max_regex_length`, about 250 letters of `value`: a longer `value` is answered `storage-unsupported`, before any request. Raising the index setting does not raise the bound.

**Leading-wildcard cost for `contains` and `ends-with`.** A case-sensitive `contains` or `ends-with` filter translates to a leading-wildcard `wildcard` query (`*value*` or `*value`) on the `keyword` field, and a case-insensitive `contains` or `ends-with` translates to a leading-wildcard `regexp` query. Unlike `eq` or a case-sensitive `starts-with` (which compiles to a `prefix` query), a leading wildcard scans the field's entire term dictionary on every shard; its cost scales with the number of distinct values in that field and can become slow or CPU-heavy on high-cardinality fields and large indices. Prefer `eq`, case-sensitive `starts-with`, or word-based `search` on `@QueryText` fields ([Full-text search](#full-text-search)) when matching prose at scale.

Inside an aggregation's `elements` scope (evaluated over nested documents that hold only each element's fields, not the root record's key), `ANY`, `FIRST` and `LAST` cannot break ties by the root record's key (`tenantId`, `aggregateId`, or `version`): `ANY` returns the most frequent value among the matching elements rather than the first by record key, and `FIRST` and `LAST` break ties on `orderBy` by the shard's internal order (which can differ across shard counts). At the root record level, all three follow the standard tie-breaking rule.

**Aggregations that run scripts.** `stddev` and `variance` run as a `scripted_metric` aggregation, and an aggregation over an expression or a derived metric runs scripts too, all of them inline Painless. Elasticsearch allows these by default. A cluster that restricts scripts must keep `inline` in `script.allowed_types`, name the contexts `aggs_init`, `aggs_map`, `aggs_combine` and `aggs_reduce` where it sets `script.allowed_contexts`, and leave `search.aggs.only_allowed_metric_scripts` at `false`; otherwise it refuses a query that asks for `stddev` or `variance`.

State and event body string fields are mapped as `keyword` with `ignore_above: 8191` so values past Lucene's 32,766-byte term limit do not fail writes. A string longer than 8,191 characters is stored in `_source` and returned intact by snapshot loads and list rows, and root-level `exists` and `isNull` filters still recognize it through `_ignored`, but it is not indexed and has no doc value: equality, range, literal matches, sorts, `TERMS` groups, expressions, and doc-value-backed `ANY`, `FIRST` and `LAST` aggregations skip it. The descriptor lists every affected field in the `overlong-keyword-skipped` constraint.

A date string of the state or of an event body is mapped as `date`, which keeps milliseconds. Filters lose nothing by it, since a query compares a date at its millisecond on every store. A sort does: two instants within one millisecond count as equal, so only the sort's next field tells them apart. Wow does not map `date_nanos`, which would keep the rest of the fraction, because it holds dates from about 1970 to 2262 only. Any other date, such as a birthday in 1965 or an open end in 9999, would stay in `_source` without an index (`index.mapping.ignore_malformed`), and filters and sorts would miss it without an error.

An integer that may be past a `Long`, a `BigInteger` or a `ULong` of the state or of an event body, or one whose schema names no `format`, takes presence filters only: no match by its value, no range, no sort and no aggregation. No Elasticsearch field holds every such integer. The index maps it as a `long`, a value past that stays in `_source` without an index as such a date does, and a query by the field would miss its record without an error. The descriptor lists no other operator of the field, and a query that uses one is refused (`unsupported-capability`). Query it on the aggregate's own store, or hold it as a `Long` or a `String`.

### Reading your own write {#reading-your-own-write}

A command's `snapshot` wait never covers the copy: it ends once the aggregate's own snapshot store has the commit. Its `queryable` wait ends once the copy's subscription, `wow.snapshot:<store>`, has written it ([Waiting](../concepts/waits)). With the default `refresh: none`, a search sees the commit within the index's refresh interval after that write, so a page that submits a command and then reloads a list can still miss it.

A page that reloads a list after it submits waits `queryable` on a store with `refresh: wait-for`. Each write to the copy then returns once a search sees it, so the list the page reloads holds the commit. That costs every command the page waits for: the wait ends up to a refresh interval later. It also caps the copy's subscription at four writes in flight a refresh interval, each of at most `wow.snapshot.write-batch` snapshots, 256 by default, so about a thousand aggregates a second at Elasticsearch's default interval of a second. Beyond that, the copy falls behind. Avoid enabling `refresh: wait-for` globally or on high-write indices: under sustained write traffic, waiting on every batch amplifies index refreshes and Lucene segment merges across the cluster. Internal metadata (`wow_snapshot_table`) and stale-mark (`markStale`) writes never refresh, and background rebuild rewrites do not wait for a refresh under `refresh: wait-for`. Cross-aggregate snapshot batches use Elasticsearch's multi-index `_bulk` endpoint, which requires the default `rest.action.multi.allow_explicit_index: true` setting.

The alternative is to leave the type's queries on its own store, with no copy. Its lists then read the database the commands write, `queryable` and `snapshot` are one wait, and nothing waits for a refresh. Choose the copy for the queries a search engine serves better than the database: full-text search, aggregations over a large population.

A map (an object of any keys, such as a `Map<String, String>` or `Map<String, Item>` property) is mapped as one `flattened` field with `ignore_above: 8191`, whether the state holds it, an item of one of the state's lists does, or an event's body. In a list item or an event's body, a filter asks for a key inside the `element-match` of its array. What a value under a key takes follows from the field:

- **A string is matched by its whole value**: `eq`, `ne`, `in`, `not-in` and `is-empty-string`, and `contains-all` where the key holds a list of strings. A string longer than 8,191 characters is stored but not indexed, so `eq` and `in` miss it, and `ne` and `not-in` keep it.
- **`exists`, `is-null` and their opposites are refused**, since Elasticsearch does not name a value that a `flattened` field left out as too long. So is `is-not-empty-string`, which asks for presence too. Only an index you map yourself, whose `flattened` field sets no `ignore_above`, takes them.
- **A number, a boolean or a date takes no match by its value.** The field indexes each value as text, and a query compares a number by its amount and a date by its instant.
- **Nothing under a key takes** `starts-with`, `contains` or `ends-with`, a range, a relative time, a sort or an aggregation.
- **A map that is itself a list item (`List<Map<...>>`) and strings inside a list of objects under a key (`Map<String, List<Item>>`)** are listed in `dynamic` for reading with empty operators: their array is inside a `flattened` field rather than `nested`, so it takes no `element-match` or filter operators on Elasticsearch.

A query that asks for any of these is refused (`unsupported-capability`). The descriptor's `dynamic` lists the pattern of every map that a query can read, with exactly the operators above. Those of a `Map<String, Long>` are empty, and its `types` still tell a client to read its numbers exactly.

A snapshot's document, and an event search document, also hold `access_present`: `true` under each access attribute the aggregate holds, a single one with a value, a multiple one empty or not. Elasticsearch indexes nothing for an empty array, so an access policy reads there whether an attribute is present, and grants on Elasticsearch the aggregates it grants on any store and to a state read. A document written before an attribute was declared lacks it, as the attribute is missing from it, until the aggregate's next commit or the access walk writes it again.

They also hold `access_null`: a sorted `keyword` array naming each declared attribute the document's stamp holds as an explicit null; the built-in owner and space, and declared attributes with a value, are not named. Elasticsearch indexes nothing for a null either, so it alone tells an attribute declared without a value, which a policy's `isNull()` grants as a single term on `access_null`, from one declared since, which grants neither way ([Ownership and Access](../guide/ownership)). A filter's `exists` and `not exists` of a declared attribute read whether either `access_present.<name>` or `access_null` holds it, as MongoDB and PostgreSQL read a key: a null one is there; of a built-in they read its value, since those stores leave a null built-in out. The field is in the mapping every index is created with.

## Full-text search {#full-text-search}

A string field of the state or of an event body is mapped as a `keyword`: matched by its whole value, as equality, `contains`, `startsWith`, sorts and groups match it. It is searched by words only where its schema marks it as prose: `@QueryText` on the property ([Describe what types cannot](../guide/queries#describe-what-types-cannot)), `x-wow-text` in the Manifest, `text()` in a declaration in code. A marked field gets a `text` sub-field, analyzed by the index's default analyzer, and the capability descriptor lists it among the fields a `search` may name: `record.search.fields`, or its element's.

- **A `search` that names fields** reads those, each of which must be marked; another is answered `unsupported-capability`.
- **A `search` that names no field** reads the marked fields of the record, outside its elements, the ones `record.search.fields` lists. Where none is marked, it is answered `model-search-unsupported`.
- **A phrase** needs every field it reads to take one, as every `text` sub-field does.

Mark only prose a reader searches by words, such as a name, a description, a note or a reason. Ids, enums, codes and references are matched by their whole value, and an index of each of their words only costs space and indexing time.

Marking a field later adds the `text` sub-field to the index and indexes the documents written before it again ([below](#field-mapped-later)). Removing a marker leaves the sub-field in the mapping, and the field is no longer searched by words. When an index name covers several indices, an alias over rollover indices, and only some of them map the sub-field, the field keeps its whole-value matches and is searched by words once every index maps it.

## A field mapped later {#field-mapped-later}

The state's and the events' body fields are mapped when a query first loads the aggregate's schema (under `ddl: auto`), so a field added to a schema later is mapped on an index that already holds documents. Those documents are indexed again in the background, by one node, page by page, which keeps each document as it is, so that they are found by the new field too. The rewrite reads the index as last refreshed, so the node refreshes the index first: a document written just before the mapping is indexed again as well. Until the rewrite ends, a query that filters, sorts or groups on the new field misses the documents written before the field was mapped: its results are incomplete, and every query of the index — snapshots or events, whichever fields it names — carries `Wow-Freshness: rebuilding` (under `ddl: validate` or `none`, the node reads the mapping again apart from queries at most every 10 seconds to clear it once `_meta.wow_rewrite` is gone).

Because the rewrite keeps each document's `_source` unchanged, it does **not** replay events and does **not** update `schema_fingerprint` on snapshot documents. Even after it finishes cleanly (no document refused and `_meta.wow_rewrite` cleared), any untouched snapshot written before a state-schema change keeps its older `schema_fingerprint`, so snapshot queries keep reporting `Wow-Freshness: behind` (checked at startup and hourly) until every older-shape snapshot is rewritten — raise `@AggregateRoot(stateRevision)` to rebuild them upfront ([Change the state's structure](../guide/event-evolution#change-the-state-s-structure)).

The access attributes are mapped the same way, by their declared kinds: a string as a `keyword`, an integer as a `long`, a boolean as a `boolean`, a multiple attribute as its values; an event search index maps the built-in owner and space too, as strings. A snapshot index's are also mapped at the node's start. Elasticsearch would otherwise map an attribute only once a document holds a value of it, and until then a policy that compares it, `sharedWith contains` while nothing is shared with anyone, would be refused instead of answered. Their mapping indexes nothing again: no document holds a value of an attribute the index did not map. Under `ddl: validate` a node refuses to start while a snapshot index lacks a declared attribute's mapping or maps a declared attribute or state field with another kind than declared, naming it. Under `ddl: auto`, a snapshot index that already maps a declared attribute or state field with another kind starts the node, which still maps the fields the index lacks, but keeps readiness `DOWN` on every node until the index is recreated: Elasticsearch cannot change a field's kind in place, so recreate the index, deleting it and raising its generation, which fills it again from the log ([Rebuild and Replay](./replay)). Under `auto` and `validate`, each node logs such fields once at ERROR, those of an event search index too, naming each field, the kind it is mapped as, the kind it is declared as and this remedy. An event search index's access attributes are mapped under `ddl: auto` only, and no start check covers those mappings: under `validate` or `none`, add those mappings yourself, or a policy that compares an attribute no stream holds a value of is refused. Where nothing maps them, an event search index under `validate` or `none` and a snapshot index under `none`, a node warns once per index of the declared attributes the index lacks, naming them. An index a 10.0 pre-release created is recreated with the upgrade ([Upgrades](./upgrades#stores-and-formats)); one kept gains the mappings it lacks at the next start, as any index does.

The rewrite runs at `reindex-requests-per-second` documents a second, 1,000 by default, in pages of at most 200. At the default a million documents take about 17 minutes, and ten million about 3 hours. Lower it for a cluster under load; raise it, or set `0` for no limit, when the field is needed sooner.

Each page is written through the alias, as every write of the store is (`require_alias`), and leaves alone a document that changed since the page read it: that write indexed the new field already. So an index deleted while it is rewritten stays deleted: the next page fails, and the rewrite is dropped, since nothing is left to index again.

The node that runs it logs `Elasticsearch index [<index>] indexes its earlier documents again for [<fields>], in pages` as it starts, and `Elasticsearch index [<index>] indexed its earlier documents again for [<fields>] in pages` once it ended clean: the queries by the new field are complete from then on. Every other node that loads the schema follows that run: a query of the index has it looked at, at most once each 10 seconds on each node, apart from the query, which neither waits for the look nor fails with it.

**One node rewrites the index, however many load the schema**: a rolling release of ten nodes indexes the documents again once, at `reindex-requests-per-second`, not ten times over. The nodes agree on it through the index, whose mapping records what is owed and which run is under way in `_meta.wow_rewrite`, beside `wow_index` and `wow_format` (the layout checks ignore it; `ddl: validate` and `none` read it to report `Wow-Freshness: rebuilding` without taking the rewrite over):

```json
{
    "fields": ["state.name", "state.code"],
    "covers": ["state.name"],
    "claim": "<owner>:<n>"
}
```

- `fields` are the fields that owe a rewrite. The entry goes once none does.
- `covers` are the fields the run under way settles. A field another release maps meanwhile joins `fields` alone, and gets one run of its own once this one has ended.
- `claim` is the run under way. A node writes its claim, waits two seconds, and starts only if its claim still stands; it renews the claim each minute as it goes. A claim that stays the same for three minutes is that of a node that stopped: another node takes the rewrite over, and starts it again from the first page.

Elasticsearch replaces a mapping's `_meta` whole and compares nothing, so a mapping request held up for longer than those two seconds can still lead to a second run. It indexes the same documents again as they are, which costs time and nothing else, and the run whose claim is gone stops at its next renewal.

A page that Elasticsearch cannot take for now (`429`, `502`, `503`, `504`, a connection reset or timed out) does not end the run: it is retried in place while the point in time is open, up to ten attempts whose pauses grow from 100 milliseconds to 10 seconds, about half a minute in all, and where only some of its documents were rejected, those alone are written again. The refresh that ends a run is retried the same way. Only a run that still fails, or whose node stopped, starts again from the first page. A run that fails is logged at WARN with the index, the fields and when it runs again: at a query of the index once a back-off has passed, 10 seconds at first and doubling with each failure of the same rewrite, up to 10 minutes. A mapping that not every node acknowledged yet, or one whose call failed after the cluster applied it, has its rewrite run at a later look too, once the index is read to owe it. If a node stops while the rewrite is unfinished, a node that loads the schema under `ddl: auto` (the restarted node or a peer) takes it over once the claim stood for three minutes. If the entry cannot be cleared once the run ended, clearing it is retried at a later look, without another run.

A document whose value does not fit the new mapping is skipped, and every other one is indexed again: each run would meet that document. The node logs once at ERROR how many documents were refused, naming the first ten. When any document was refused, the rewrite stays owed in `_meta.wow_rewrite` and queries of the index on `ddl: auto` nodes carry `Wow-Freshness: behind` (`ddl: validate` and `none` nodes keep reporting `Wow-Freshness: rebuilding` until `_meta.wow_rewrite` is cleared) — only those refused documents are missing from searches by the new field, while every other earlier document is indexed. That node does not run the rewrite again; a node that loads the schema later runs it again and clears the debt once each refused document is written again, or the index is rebuilt ([Rebuild](#rebuild)).

The mapping and its rewrite use the account of the store's queries, that of its `query-client` where it has one. Under `ddl: auto` that account needs, beside `read`, the privileges `write` and `manage` on the index, to index its documents again, refresh it and write its mapping.

A 10.0 release candidate recorded the owed fields as a bare array, or the run as a `task` in place of the `claim`. The array is not carried over: an index left with one owes nothing any more. If its rewrite had not ended when you upgraded, rebuild the index ([Rebuild](#rebuild)). A `task` is followed as a claim is: a node takes the rewrite over once the entry stood for three minutes.

The index's mapping says whether it owes a rewrite, and answers `{}` once every earlier document is indexed again:

```bash
curl "$ELASTICSEARCH_URL/shop_wow_events__shop__order/_mapping?filter_path=*.mappings._meta.wow_rewrite"
```

To change the rate of a run under way, restart the nodes with another `reindex-requests-per-second`: the rewrite starts again from the first page.

## The field limit of an index {#field-limit}

An index maps at most `index.mapping.total_fields.limit` fields, 1,000 by default, and Elasticsearch refuses a mapping that passes it whole. Under `ddl: auto` the store counts before it maps, against the limit the index has now, as Elasticsearch counts:

- each field of the state, or of the events' bodies, where a field several events declare alike counts once;
- each object, and each list of objects, as a field of its own beside the fields it holds;
- the `text` sub-field of a string marked with [`@QueryText`](#full-text-search);
- each access attribute, and its marker `access_present.<name>`, which a document adds once it holds a value of the attribute, so its room is kept free;
- a map as one field, whatever its keys;
- Wow's own fields, 33 in a snapshot index and 22 in an events index. The `schedules` of a snapshot take 9 of them, whatever the number of its keys.

An index without room for all of them gets none of them: nothing is mapped, and no rewrite is owed. For a snapshot index the node does not start; for an event search index each `events` query of the aggregate fails until the limit is raised, while the sink goes on writing. The store logs the refusal at ERROR, with how many fields the index holds and how many it would gain, the limit, and the request that raises it. Raise the limit on the index, which needs no rebuild and lies outside Wow's layout check, then start the node again; a running node's next `events` query maps the fields by itself:

```bash
curl -X PUT "$ELASTICSEARCH_URL/shop_wow_events__shop__order/_settings" \
  -H 'Content-Type: application/json' \
  -d '{"index.mapping.total_fields.limit": 2000}'
```

An index created later, by a rebuild for one, starts at the default again. Set the limit in an index template whose `index_patterns` match the concrete index name (`<name>--1`, such as `"<name>*"` or `"shop_wow_events__*"`), not just the alias, so that `ddl: auto` creates it with the limit:

```bash
curl -X PUT "$ELASTICSEARCH_URL/_index_template/shop-wow-events" \
  -H 'Content-Type: application/json' \
  -d '{"index_patterns": ["shop_wow_events__*"], "priority": 500, "template": {"settings": {"index.mapping.total_fields.limit": 2000}}}'
```

Elasticsearch applies only the matching template of the highest priority, so keep the limit and every other setting of those indices, such as `number_of_shards`, in one template.

### Snapshot index template {#snapshot-index-template}

Under `ddl: auto`, Wow creates concrete snapshot indices (`[<prefix>_]wow_snapshot__<context>__<aggregate>--1`) without declaring `number_of_shards`, `number_of_replicas`, or `refresh_interval`, so Elasticsearch applies cluster defaults (typically `1` primary + `1` replica = `2` shards per aggregate index and `refresh_interval: 1s`). On multi-service clusters with many aggregate types, apply an index template matching `[<prefix>_]wow_snapshot__*` **before** nodes create the indices so shard counts stay within `cluster.max_shards_per_node` (default `1,000` per data node) and cluster-state/heap budgets, and dynamic snapshot fields stay within your chosen field limit:

```bash
curl -X PUT "$ELASTICSEARCH_URL/_index_template/shop-wow-snapshots" \
  -H 'Content-Type: application/json' \
  -d '{
    "index_patterns": ["shop_wow_snapshot__*"],
    "priority": 500,
    "template": {
      "settings": {
        "number_of_shards": 1,
        "number_of_replicas": 1,
        "index.mapping.total_fields.limit": 2000
      }
    }
  }'
```

- **Keep template edits to non-layout settings:** `number_of_shards`, `number_of_replicas`, `refresh_interval`, `index.mapping.total_fields.limit`, and `index.mapping.nested_objects.limit` all lie outside Wow's layout check and are merged cleanly when `ddl: auto` creates `<name>--1`.
- **Replicas & `refresh_interval` trade-offs:** Keep `number_of_replicas: 1` (or higher) on any aggregate that uses Elasticsearch as its **only snapshot store** ([below](#only-snapshot-store))—with `number_of_replicas: 0`, losing one data node makes those indices unavailable (`503` on state reads and nodes leave readiness). Setting `number_of_replicas: 0` to halve shard counts is only safe for **query copies** whose temporary unavailability until rebuild is acceptable. Raising `refresh_interval` (for example, to `"5s"`) reduces segment churn on write-heavy query copies, but increases search visibility lag under `refresh: none`, increases command wait latency under `refresh: wait-for`, and lowers the 4-batch-per-refresh write cap proportionally (from ~1,000 to ~200 aggregates/s at `5s`).
- **Do not override Wow's declared settings or mappings:** Never set `index.mapping.ignore_malformed: false` or add conflicting `mappings` (`dynamic`, `date_detection`, `numeric_detection`, `dynamic_templates`, or system property types) in the template—`ddl: auto` and `ddl: validate` refuse an index whose layout differs from Wow's definition ([Indices and their aliases](#indices-and-aliases)).
- **Existing indices are unaffected by template changes:** A template applies only to newly created concrete indices. To change `number_of_shards` on an existing snapshot index, delete `<name>--1` and raise its snapshot generation ([Rebuild](#rebuild)); `number_of_replicas`, `refresh_interval`, and `index.mapping.total_fields.limit` can also be updated live via `PUT /<alias>/_settings`.

## Event search

The event search sink writes each commit as one document of `[<prefix>_]wow_events__<context>__<aggregate>`: the `events` model's record, its system fields, and its events as the nested array `events`, each with its name, revision and body, one stored at an older revision upgraded to its current one. A document's id is the commit's identity, tenant, aggregate id and version, so a commit written again adds no document and leaves its events as they are: only its access attributes may move, to a later version's. The body fields are mapped from the Manifest's event schemas; a field two events declare with different types is left unmapped. A field the index maps as a value that a later revision of its event makes an object, or the reverse, keeps its mapping: no query can filter, sort or group by its new form, while every other field is queried as before. The index refuses the commits of the new shape, and they park. No retry cures that, only a new generation of the sink over an emptied index ([Rebuild](#rebuild)). A body's [`@Sensitive`](../guide/queries#where-masking-stops) values are indexed unmasked: the `events` queries mask what they return, and whoever reads the index directly reads the raw values, so the index's privileges are the boundary.

An aggregate whose `query.events.store` names the Elasticsearch store has its `events` queries served from that index: an event condition is a nested query, an `expand("events")` aggregation a nested aggregation, and a query that names no aggregate searches the index instead of scanning the log. The index shows what the sink has written, a commit becoming searchable once the sink has written it and the index refreshed, one second by default.

The sink keeps each document's access attributes as the aggregate's are now: a commit that changes them has the sink stamp them over the aggregate's earlier documents, and the access walk stamps the index with the log ([Rebuild and Replay](./replay#access-attributes)). A stamp reads each document whole by its id, in real time, as a command's load reads a snapshot, and writes it back, at most 200 at a time: it reaches every document whose write has returned, also one no refresh has made searchable yet. A document holds the attributes of the latest version, also when its commit is read again or a stamp was cut short: the sink looks at the document before a commit, and at the commit's own if it was there already, and where they leave open whether the earlier ones hold them too, it reads the history and stamps those that do not. At the default `refresh: none` it asks for no refresh, so neither the sink nor a walk adds refreshes to an index under write load, and a search sees a stamp within the refresh interval, as it sees any write. A version the index does not hold is passed over as not written yet. Elasticsearch refuses a read by id through an alias of several indices, so the events alias holds one ([Indices and their aliases](#indices-and-aliases)).

The sink's account needs, on the events indices, `index` (or `write`) for its writes and its stamps (`create_doc` takes the writes and refuses the stamps), and `read` for the stream before a commit, the document of a commit written again and the documents it stamps. It must see each document whole, so its role on the events indices uses no field-level or document-level security: a stamp writes back what it read. Under `ddl: validate` or `auto` it also needs `view_index_metadata` and the cluster privilege `monitor`, to read the pair and its mapping and to wait for its primary; under `auto` also `manage`, to create the pair with its alias (`create_index` alone is refused). At the default `refresh: none` its writes and stamps need no `maintenance`; at `immediate` each of them refreshes the index, which needs it.

One check refreshes the events index whatever `refresh` says. As the node starts, and before the sink's first write if that could not tell, the sink compares the newest commit of the index with the log, and refuses an index that holds a commit the log does not, as after the log was restored from an earlier backup. The refresh needs `maintenance` (or `manage`). Without it the check still runs, over what was last refreshed, and can miss a commit written just before: grant it to the sink's account.

**A refused index is asked for again after a pause.** An events index the sink cannot prepare (missing, not as declared, or refused to its account with `403`) fails the sink's writes whole. The sink asks Elasticsearch for it again after 1 second, then after twice as long each time, at most 30 seconds. An unavailable cluster has no such pause: every retry asks it again. What becomes of the aggregates depends on whether the sink has prepared its index since the node started:

- **Not yet**: the sink's partitions wait, paused, and park no aggregate, however long it takes. They go on by themselves within a minute of the index being mended.
- **Already**: the refusal is a recoverable failure ([How a failure is classified](../guide/failures#how-a-failure-is-classified)). Each write is retried within `wow.subscription.retry.*`, several failing aggregates pause their partition until `wow.subscription.systemic.max-inferred-pause` (1 minute by default) has passed, and the aggregates that still fail after that are parked. Mending the index does not write what a parked aggregate holds back: its next automatic retry does, or one by hand ([Parked aggregates](./replay#parked-aggregates)). Under `ddl: none` a missing index counts as prepared, since only a write finds it missing. A `403` that a write itself meets once the index is prepared ends the same way, though every retry asks Elasticsearch again.
- **Missing under a sink checkpoint above 0**: the index was removed, which pauses the partition whenever it is found and parks no aggregate ([Indices and their aliases](#indices-and-aliases)).

Each sink runs as a subscription named `wow.elasticsearch-sink.<aggregate>`, so it resumes from its checkpoint; a new generation of it, `wow.elasticsearch-sink@<n>.<aggregate>` once the store's `sink.generation` is raised to n, starts from the beginning of the log ([Rebuild](#rebuild)). The host starts the sinks by itself, with that one setting of the store's: for each Elasticsearch store that an aggregate's `query.events.store` names, it writes exactly those aggregates' streams into that store, whether or not the service publishes them.

**The index grows** by one document per commit, and Wow removes none. Under `ddl: auto`, Wow declares no `number_of_shards`, so Elasticsearch creates `<name>--1` with a single primary shard by default, and with no retention or automatic rollover: the events alias holds one index ([Indices and their aliases](#indices-and-aliases)), so an ILM rollover policy cannot be attached to it, and every commit for that aggregate lands in that single primary shard unless sized up front. Because a concrete index's primary shard count cannot be changed in place, plan shard sizing before high-volume event indices grow large — either pre-create `<name>--1` and its write alias `<name>` with the desired `number_of_shards` (under `ddl: validate`), or apply an Elasticsearch index template matching `[<prefix>_]wow_events__*` before `ddl: auto` creates it (`number_of_shards` is outside Wow's layout check). An operator may trim old commits by `commit_time`, the commit's time in epoch milliseconds: `POST /<alias>/_delete_by_query` with a `range` query on `commit_time`. A trimmed commit leaves the `events` queries the index serves; the log keeps it, and a stamp of the access attributes passes over a document the index no longer holds. A new generation of the sink writes every commit again, the trimmed ones included ([Rebuild](#rebuild)).

## As an aggregate's only snapshot store {#only-snapshot-store}

An aggregate type's own snapshot store may be the Elasticsearch store, its log staying on MongoDB or PostgreSQL. Its state is then stored once, in the index its snapshot queries read:

<!-- sample: fragment -->

```yaml
wow:
  stores:
    main: { type: mongo }
    search: { type: elasticsearch }
  log:
    store: main
  aggregates:
    "[shop.order]":
      snapshot:
        store: search
```

- **Commands load from it by id.** A command loads its state from the index with a real-time get and reads the log's tail from the log's store. The state reads (`GET …/state`) read the index the same way. A write that returned is read back by id at once, whatever `refresh` is.
- **Its default wait ends at Elasticsearch.** `snapshot` ends once the index holds the commit. The type's queries read the same index, so `queryable` is the same wait. With the default `refresh: none`, a search sees the commit within the index's refresh interval after that. A page that submits a command and then reloads a list can miss it, while a read by id cannot: a product created and then listed at once can be missing from the list while its state read by id already has it.
- **`refresh: wait-for` closes that gap for every command of the store's types.** Every write then returns once a search sees it, so every command that waits by default answers up to a refresh interval later. The store's subscription is capped at four writes in flight a refresh interval, as for a copy ([above](#reading-your-own-write)). Beyond the cap, it falls behind, and a command that misses the state cache replays a longer tail of the log. Keep the default `refresh: none` on high-write stores: enabling `refresh: wait-for` under sustained write load amplifies index refreshes and segment merges. Internal metadata (`wow_snapshot_table`) and stale-mark (`markStale`) writes never refresh, and background rebuild rewrites do not wait for a refresh under `refresh: wait-for`. Cross-aggregate snapshot batches use Elasticsearch's multi-index `_bulk` endpoint, which requires the default `rest.action.multi.allow_explicit_index: true` setting.
- **An outage takes the node out of service.** A type's own snapshot store is on the commands' path, whatever its type. Once it has kept failing for `wow.health.stores.down-after`, the node is not ready. A command that still reaches the node commits, its load replaying the log, but its default wait times out (`504 wow.wait.timeout`, the result committed). A load waits at most `wow.snapshot.load-timeout` (2 seconds by default) for its snapshot: a store that does not answer at all, paused or behind a lost connection, costs each command that long and a replay, and the command gives its slot of the node's bound back then. Once three loads in a row have failed or timed out, or the store's health probe has failed, its loads are skipped: a command replays the log at once, without calling the store, until a load or the probe (every `wow.node.sample-interval`, 10 seconds) answers again. The node's health reads the probe alone, as before. The load's request runs on in the client until the server answers or the client's own response timeout ends it ([A server that stops answering](#a-server-that-stops-answering)). A state read answers `503 wow.storage.unavailable`. Each load that fails is counted in `wow.store.fallbacks` (`snapshot-load`, reason `failed`, `timed-out` for one given up at the timeout, or `skipped`), and only the first is logged as a warning, with one more when the loads are skipped and an `INFO` line when they resume. The store's subscription pauses, and it catches up once Elasticsearch is back. A type whose commands must not depend on Elasticsearch keeps its snapshots on the log's database with a copy on Elasticsearch, whose outage only stops search ([Choose the Stores](./choosing-storage#elasticsearch-is-never-the-log)).

- **A state the index refuses parks its aggregate.** The state is mapped without dynamic fields, so a new field or a value of another type is kept unindexed. A document the index still refuses parks the aggregate at once in the store's subscription, as every store does with a snapshot it can never take ([Parked aggregates](./replay#parked-aggregates)). For Elasticsearch, that is an object where the mapping holds a value or the reverse, more than 10,000 objects in its fields mapped as `nested`, where each schedule the aggregate keeps counts as one (Elasticsearch's default `index.mapping.nested_objects.limit`; an operator may raise that setting on the index, as it lies outside Wow's layout check), or more access attributes than the index's field limit leaves room for ([above](#field-limit)); for MongoDB, a state beyond its 16 MiB document limit or one BSON cannot hold; for PostgreSQL, a value it refuses as data. Since Elasticsearch is the aggregate's only snapshot store, the aggregate then has no newer snapshot:
  - its commands still commit, and their default waits end failed (`wow.subscription.parked`);
  - a command that misses the state cache replays its log from the last snapshot written, else from the start;
  - its state reads answer that snapshot, else the log replayed, and the lists show that snapshot or nothing.

  Fix the state or the mapping, then retry the parked entries.
- **A PostgreSQL log loses its fast paths.** Only when a type's log, snapshots and checkpoints are on one PostgreSQL store does a command read the snapshot with the log's tail in one round trip. Only then do the snapshot subscription's writes commit without waiting for their own WAL flush, since the checkpoints saved after them cover them. The round trip is lost for the split type alone, the writes without a wait for every type of the context, also when only a query copy is on Elasticsearch ([the covered snapshots](./postgresql#covered-snapshots)). A MongoDB log has neither, so it loses nothing.
## Store combinations

Each aggregate type picks its stores: its log on PostgreSQL or MongoDB, its snapshots there or on Elasticsearch (`wow.log.store`, `wow.snapshot.store`, and the aggregate's `log.store` and `snapshot.store`), a copy of its snapshots and its events search on Elasticsearch, as the sample above sets them. Two consequences:

- **Commands and state reads stay on the aggregate's own store.** A command loads its state from the aggregate's snapshot store and the log after it, and the state reads (`GET …/state`) read that store by id, so neither waits for Elasticsearch's refresh. Each snapshot store is written by a subscription of its own from the log, whether it keeps a type's own snapshots or a copy: `wow.snapshot` for the default snapshot store (`wow.snapshot.store`, else the log's store) and `wow.snapshot:<store>` for each other. It keeps the highest version it was given (except when a stale-marked ahead snapshot is retracted to match a restored log), so the copy only lags and can be rebuilt. The host refuses Elasticsearch only as a log store, naming the key.
- **Events queries follow the sink.** An aggregate's `events` queries read Elasticsearch once its `query.events.store` names the store, so they see what the sink has written: a commit is searchable shortly after it commits, not at once. Its snapshots may stay on the log's store; the two settings are independent.

## Rebuild

Both copies come from the log. A snapshot index is rewritten by rebuilding the aggregates' snapshots ([Rebuild and Replay](./replay)). A deleted one is a table removed under its record, which no rebuild writes: raising its generation (`snapshot.generation`, or `query.snapshot.generation` for a query copy) makes it again and fills it from the beginning of the log ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)); under `ddl: none` you make it, [in this order](./replay#fill-it-again-under-ddl-none). An events index is filled again by a new generation of its sink, which starts from the beginning of the log:

1. Wait until `wow.access.walk.pending` reads `1` for none of the aggregates the sink writes. When that cannot wait, stop every node and start them all in step 4 instead of rolling them; if a node of an older access schema ran beside the walk, raise the access revision with it ([Access attributes](./replay#access-attributes)).
2. Empty the index: delete its concrete index, `<name>--1`, since Elasticsearch deletes no index through an alias. A replay over documents that are kept can read each aggregate's history again at every write.
3. Set `wow.stores.<name>.sink.generation` to one more than the highest generation that ever ran (the default is 1, so the first raise is 2). For aggregates written by this store's sink, rename every `wow.subscriptions.[…wow.elasticsearch-sink.<aggregate>]` or `wow.subscriptions.[…wow.elasticsearch-sink@<old>.<aggregate>]` key to the new generation's name (`wow.elasticsearch-sink@<new>.<aggregate>`): one left under the old name refuses the start.
4. Roll the nodes.

The sink then runs as new subscriptions, `wow.elasticsearch-sink@<n>.<aggregate>`, one for every aggregate that store's sink writes, and writes each from the beginning of the log; under `ddl: auto` the sink creates the pair again at start before saving any checkpoint, while under `ddl: validate` you must create the replacement `<name>--1` index and its write alias `<name>` before rolling the nodes (the new generation starts at checkpoint 0, so startup refuses a missing events index). Only raise the generation: a lower one resumes that generation's checkpoints, and what was deleted is not written again. While the nodes roll, the old generation and the new one both write; that is harmless, since a commit's document has one id. The old generation's checkpoints stay, and so do the entries it parked: each node warns of them at its first start under the old name, and `GET /wow/ops/subscriptions` lists them as `orphans` ([Rename and rewind](./ops-console#rename-and-rewind)). Those parked entries belong to a destination that was emptied: skip them in the ops console. A lowered generation shows the higher one as an orphan the same way, which is why the generation is only raised. Neither copy needs a backup of its own ([Backup and Recovery](./backup)).

An in-place rebuild finds the snapshots of another claim epoch or marked stale with a search, which sees a write only once a refresh made it searchable. So each of its scans from the first snapshot refreshes the snapshot index before it reads, whatever `refresh` says: the writes it must see may be another node's, at another `refresh` (a rolling upgrade that sets `wait-for` with the new claim). It lists every write that returned before it, and the scan's later pages read at least what that refresh made searchable. That is one refresh of the index per scan from the first while a table is being rebuilt (and once when a startup snapshot audit scans `committedAfter` from the first page): at the start of a run that has no cursor and when restarting a clean scan to seal the table. The refresh needs the index privilege `maintenance` (or `manage`) on the snapshot indices, as a batch write (`_bulk`) at `wait-for` or `immediate` already does: grant it to the store's account. Refused, a rebuild or audit run fails naming the index and the privilege, and the table stays rebuilding (or `unknown` while auditing) until it is granted.

## From 9.x

The 9.x Elasticsearch event store is not a migration source: `migrate-data` reads a 9.x MongoDB event store only, so move the streams to MongoDB within 9.x first ([Migrate the Data](../migrate/data)). 9.x indices are not read either. Give Wow 10 its own `index-prefix` or cluster: once the log is migrated, the snapshots are written from it, and the event search sink, started from the beginning, fills the events index.
