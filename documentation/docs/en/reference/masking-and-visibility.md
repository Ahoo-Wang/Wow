---
title: Masking, Visibility, and Access Attribute Rules
description: Authoritative rules for @Sensitive masking levels, write-only properties, closed-object trimming, @Access compiler and Manifest checks, and dataset/AI visibility boundaries.
outline: deep
---

# Masking, Visibility, and Access Attribute Rules

This reference defines the exact contract for how Wow enforces `@Sensitive` masking, `writeOnly` stripping, schema-bounded read/publish trimming, and `@Access` attribute validation across snapshot queries, state reads, event queries, published streams, datasets, CoCache, and AI tools.

For task-oriented guides, see [Query Snapshots](../guide/queries), [Ownership and Access](../guide/ownership), [Publish and Consume Streams](../guide/published-streams), and [Publish Datasets](../guide/datasets).

## `@Sensitive` levels and comparison rules {#sensitive-levels-and-comparison-rules}

`@Sensitive` marks string fields that Wow masks in every read and published stream:

| Level | Masked on reads & streams | Filter / sort / group | Raw access |
| --- | --- | --- | --- |
| `DISPLAY` | Yes (keeps configured prefix/suffix) | Disabled by default; `wow.query.sensitivity.display-comparable: true` opts into filtering and sorting | Explicitly via `trusted().revealed()`, `context.queries.revealed()`, or `@AggregateRoot(revealsDisplay = true)` (unless `wow.query.sensitivity.display-shared: false`) |
| `CONFIDENTIAL` | Yes (purely confidential arrays/maps fold to `[]` / `{}`; mixed containers mask confidential leaves) | Never | Never via queries or streams; raw value exists only in the decide function's in-memory state and a subscription's `StateEvent` |

- **Unknown future 10.x levels:** any unknown sensitivity level encountered in another service's catalog row is treated as `CONFIDENTIAL` (fail-closed). In a node's own Manifest fragment (`x-wow-sensitive`), an unknown level fails build and startup; in a peer contract or fetched Manifest, it warns on read so later 10.x peers remain readable, and a scheduled command carrying such a schema answers `null`.
- **Secrets a service must read back:** do not store an API key or credential in a `@Sensitive(CONFIDENTIAL)` state field if the service needs to read it back via queries. Store a lookup reference in the state (backed by configuration or a secrets manager) or store ciphertext in a non-`@Sensitive` field.
- **No model-wide search:** any query model containing a non-comparable sensitive field or a `writeOnly` field rejects model-wide `search` (`model-search-unsupported`) because store-level text indexes could leak stored values.

### Revealing `DISPLAY` values raw

- `NodeQueryApi.trusted().revealed()` and `context.queries.revealed()` (pinned to the commit's tenant) return `DISPLAY` values raw across snapshot queries, datasets, historical state reads, and traces, bypassing custom `MaskStrategy`s. They combine freely with `unbounded()` and `trusted()`.
- `CONFIDENTIAL` values, caller-scoped `of(caller)` queries, and policy/cache-loader subqueries are never revealed. Never forward `revealed()` results directly to end users.
- **Peers:** `revealed()` sends `Wow-Reveal` on the peer's internal port; if the peer disables `wow.query.sensitivity.display-shared`, it answers `403` rather than silently masking. User-mode peer calls always refuse `Wow-Reveal`.
- **Audit:** every revealing read audits `revealedFields` separately from masked fields (`state.<path>`, `events.body.<path>`, and `events.body.command.<path>` for scheduled commands).
- **Published streams (`@AggregateRoot(revealsDisplay = true)`):** declared by the owning aggregate (carried in the Manifest's `published` section; turning it off later is a breaking change; refused at build time if the aggregate has no `DISPLAY` fields or is unpublished). Unlike a revealing read, every topic reader (including external consumers) receives raw `DISPLAY` values for the topic's retention, with no per-read audit; `wow.query.sensitivity.display-shared: false` still masks them.

## Where masking stops

`@Sensitive` governs reads and published streams — it is **not** encryption at rest. The following places hold values as written:

| Boundary | What it holds | Access boundary |
| --- | --- | --- |
| Event log and snapshot stores | Events and states as written | Store grants |
| ClickHouse sink tables | Raw states/events (queries and datasets mask results) | Database grants |
| Elasticsearch event sink index | Raw events (`events` queries mask results) | Index privileges |
| Custom `SinkProvider` sinks | Raw `StateEventRecord`s (including `@Sensitive` and `writeOnly`) | Destination ACLs (third-party sinks must mask themselves) |
| Command topics, peer calls, and timer store | Full command bodies (schedules omit `writeOnly` values) | Topic ACL/retention, internal port boundary, store grants |
| `migrate-data compare` report | Differing 9.x and V10 field values | Report access |
| Dataset with `"lineage": "none"` | Raw table columns except fields explicitly declared `sensitive` | Author's assertion |
| Node logs | Application exceptions with their messages; store, client and codec failures by reason, class names and stack traces, without their messages ([Failures and Retries](../guide/failures)) | Log access |
| Pre-`10.0.0-beta.16` failure ledger / webhooks / ops events | Historical parked reasons that may quote raw failure messages | Store/webhook/ops access |

Application-authored outputs — `@ServiceRoute` custom return values not read via `call.queries`, command `putResult` values, rejection messages, and Bean Validation messages (including `${validatedValue}`) — are returned as written and are not masked automatically.

## Schema-walking, closed-object trimming, and unknown payloads

### Supported schema keywords

Masking and trimming walk only these JSON Schema keywords: `#/$defs/<key>` `$ref`, `properties`, `additionalProperties`, `items`, `prefixItems`, `allOf`, `anyOf`, and `oneOf`.

- Keywords outside Wow's closed schema dialect (`patternProperties`, `if`/`then`, `contentSchema`, `$dynamicRef`, `$recursiveRef`, non-`#/$defs/` `$ref`, non-array `allOf`, unknown custom keywords) are refused at **every** build door (declared `schemaOverrides`, completed fragments, build merges) and at node startup across all payloads, scheduled commands included ([Declaring `schemaOverrides`](./schema-and-serialization#declaring-schemaoverrides)). Any `@Sensitive` field beneath an in-dialect keyword that masking does not walk (`propertyNames`, or `properties`/`items` excluded by `type`) is refused at build time and node startup (for states and events), fails non-startup Manifest reads with `500 wow.query.failed`, and answers `null` for scheduled commands.
- A schema with no `type` is treated as every kind its keywords imply; a schema with no structure (or `x-wow-class` alone, e.g. `Any` / `JsonNode`) admits any JSON value.

### Closed-object and mismatched-kind trimming

Reads (state reads, snapshot queries, event queries, traces), published streams, and CoCache views emit **only** what the node's own schema describes:

- **Undeclared properties** on a closed object (an object schema with `x-wow-class` or `properties` and no `additionalProperties`, or `additionalProperties: false`) are omitted. Map entries and free objects (`{"type":"object"}`) keep their keys, validated against their value schema.
- **Mismatched JSON kinds** (e.g. string where schema expects object): omitted on object/map properties, replaced with `null` inside arrays (preserving length/indices), or answered `null` at payload root. Non-finite float strings (`"NaN"`, `"Infinity"`, `"-Infinity"`) are admitted for `number`. JSON `null` is admitted everywhere. Where a mask or a non-empty container containing `writeOnly` sits at or below a mismatched kind, the read fails with `wow.query.failed`.
- **Logging:** a node logs one `WARN` per schema/path when dropping mismatched kinds, and one `WARN` when published records or cached states drop undeclared names (read-side undeclared names during rolling upgrades are silent).
- **Unknown events and scheduled commands:** an event unknown to the node's Manifest or at a newer revision (during rolling upgrades), or a scheduled command lacking a schema (including `wow.schedule.SetSchedule`, `wow.lifecycle.*`), has its `body` or `command` answered as `null` in event queries. Traces refuse unreadable commits; published-stream sinks retry and park the aggregate.
- **Rolling-upgrade note:** closed-object trimming protects against newly added `@Sensitive` fields only if the older node's schema did not already declare that field. Adding `@Sensitive` to an *existing* field is a breaking change because older nodes continue serving/publishing it raw until upgraded.

## Write-only (`writeOnly`) properties {#write-only-writeonly-properties}

A `writeOnly` property is accepted on input (commands) and never returned by reads or published streams.

- **Allowed on commands only:** states and events cannot declare write-only properties in Kotlin/Java classes (see [Schema and Serialization](./schema-and-serialization)); a state/event schema carries `writeOnly` only via `schemaOverrides`.
- **Build-time annotation checks:** generating the Manifest fails if Jackson retains a conflicting `WRITE_ONLY` mark on a written property (e.g. `WRITE_ONLY` field under `READ_WRITE`/`READ_ONLY` getter, `WRITE_ONLY` setter under `READ_WRITE` getter, `WRITE_ONLY` parameter beside `READ_WRITE` field, or superclass `WRITE_ONLY` parameter/redeclared field). Marks Jackson drops before introspection (e.g. bundle overridden by a later `@JsonProperty`, overridden getter with plain `@JsonProperty`, primary constructor param with secondary `@JsonCreator`) are not seen. On a property whose type is a Kotlin `value class`, never put Jackson annotations on `@param:` alone (Kotlin generates two constructors and Jackson skips the `@param:` copy) — the build refuses `@param:`-only Jackson marks there.
- **Removal at read time and the union rule:** nodes strip `writeOnly` properties by name only when no **union** (≥ 2 non-null alternatives: sealed subtypes, multi-position tuples, multi-kind schemas) lies above the property. A `writeOnly` property below a union, on a non-property (payload root, list item, map value, tuple item, partial union branch), below an unwalkable/non-query-path key, or inside a recursive type is refused on states and events at build and startup. Commands may contain `writeOnly` below a union (e.g. sealed payment method with card `cvv`), but any scheduled command holding a `writeOnly` below a union or an uncompilable schema answers its `command` as `null` in reads, event queries, and transport sinks.
- **Queries, views, and ClickHouse:** a `writeOnly` property is never a query field (in `events`, any event marking a name `writeOnly` removes that field across all events of the aggregate), never appears in `<State>View` or `<Context>Contract`, and is recorded as `confidential` in ClickHouse's `wow_catalog` (flat columns masked; non-string flat columns and documents containing it refused).
- **Scheduled commands:** scheduling a command that holds a non-null `writeOnly` value fails immediately (decide misuse / `wow.command.invalid` on `SetSchedule`) because schedules omit `writeOnly` values when stored. Pass a reference instead, or drop `writeOnly` and use `@Sensitive`.

## Recursive types, `@JsonAnyGetter`, sensitive value types, and inheritance {#recursive-types-jsonanygetter-sensitive-value-types-and-inheritance}

- **Recursive types:** cannot hold any `@Sensitive` field (no finite path can mask below a cycle) — flatten the tree into a list/map by ID or move the sensitive value outside the recursion.
- **`@JsonAnyGetter` maps:** cannot hold `@Sensitive` values (even `writeOnly`), references (`Optional`/`AtomicReference`), unschemed value types/custom serializers, abstract/interface/sealed values without `@JsonTypeInfo`, or `toString()`-serialized keys.
- **Sensitive value types:** a Kotlin `value class` or `@JsonValue` class written as a single string may carry `@Sensitive` on the class (or a meta-annotation) or its backing property/`@JsonValue` member, propagating to all properties, collections, map values, references, and generic type arguments (`Page<PhoneNumber>`). Refused at build time: non-string sensitive value types (`@Sensitive value class Pin(val value: Int)`), `List<Map<String, Sensitive>>`, sealed subtypes masking one path differently, sensitive map keys (`Map<PhoneNumber, Long>`), conflicting class/member sensitivity declarations, `@Sensitive` on non-serialized members, and unbounded generic value classes holding sensitive or application types (`Wrapper<PhoneNumber>`, `Wrapper<Card>`).
- **Annotation inheritance:** properties inherit `@Sensitive` and all `@Query*` annotations from overridden interface getters and superclass properties at any depth. `@Sensitive` cannot be removed or loosened (`CONFIDENTIAL` → `DISPLAY` fails the build); other `@Query*` annotations fail the build only if two supertypes declare conflicting values without a local override.

## `@Access` attribute validation rules {#access-attribute-validation-rules}

Access attributes (`@Access`) are stamped onto every commit, snapshot, and published record as `access.<name>` and are always readable and comparable:

- **Allowed targets:** non-private, non-extension, pure (non-`suspend`, non-`@Blocking`) state properties (stored or computed) or zero-argument methods, including inherited ones.
- **Allowed types:** `String`, `Int`, `Long`, `Boolean`, enum (JSON name), or a `value class` wrapping one — nullable for single-valued, or a non-null `List`/`Set`/`Collection` of non-null elements for multi-valued. Decimals, maps, arrays, and nested collections are refused. Every string value (including `owner`, `space`, enum names, and collection elements) is bounded to **2,048 UTF-8 bytes** (exceeding commits fail before append).
- **Naming:** `@Access("name")` or member name; lower camelCase (`[a-z][A-Za-z0-9]*`), max 40 chars, case-insensitively unique within the aggregate, never `owner` or `space`.
- **Never `@Sensitive`:** the compiler refuses `@Access` on any `@Sensitive` member, overridden `@Sensitive` member, getter joined to a `@Sensitive` field, or member of a `@Sensitive` value type.
- **Never write-only:** enforced at two stages:
  1. **Compiler (KSP):** refuses `@Access` with `@JsonProperty(access = WRITE_ONLY)` (directly, via bundle, overridden, or joined field, including on value-class/synthetic methods).
  2. **Gradle (`generateWowManifestFragment`):** refuses `@Access` on any member Jackson does not both read and write under its names (e.g. ignored getter + named setter, `@JsonCreator` `WRITE_ONLY` param, `@JsonIgnoreProperties(allowSetters = true)`, or names written only via `@JsonAnyGetter`). A non-write-only `@JsonIgnore` member or non-property method (`fun orgPath()`) is allowed.
- **Derived attributes:** neither check sees a custom method that copies a sensitive or write-only field under another name — derive `@Access` only from non-sensitive, readable state fields.

## Dataset and AI-tool visibility alignment

- **Datasets (`lineage`):** by default (`"lineage": "source"`), ClickHouse sink tables inherit `@Sensitive` and `writeOnly` protections automatically from the service's Manifest via `wow_catalog`. Dataset declarations may only tighten masks (loosening fails startup). `identity` and `eventTime` columns can never be sensitive; document columns containing protected fields (`state`, `state_numbers`, `events`, `body` — noting that `_events`/`_state_events` always hold scheduled commands) are refused. Tables outside the sink require `"lineage": "none"` (refused on sink tables with protected columns). Datasets over aggregates with an `AccessPolicy` must bind `scope.access` to that aggregate's `aggregate_id`.
- **AI tools (`@ahoo-wang/wow-ai-tools`):** inspect the same Manifest sensitivity metadata (`isWithheldField`) so masked/withheld fields are enforced identically across REST, TypeScript clients, View Engine, datasets, and AI agents.
