---
title: Manifest Compatibility Rules
description: Exhaustive catalog of additive, breaking, and unreadable Manifest changes enforced by checkWowManifest, baseline workflows, rolling-upgrade rules, numeric widths, and given-up/lost field names.
outline: deep
---

# Manifest Compatibility Rules

This reference is the canonical specification for `checkWowManifest` and `updateWowManifestBaseline`. Every service commits its merged Manifest as `manifest/baseline.json` so builds catch client-breaking changes and unreadable event history before merge.

For the day-to-day guide, see [The Manifest and Compatibility](../guide/manifest) and [Evolve Events](../guide/event-evolution).

## Baseline metadata and generator revisions

`manifest/baseline.json` records two compatibility headers (not the service's patch/minor version):

- **`line`:** the major version of the service's compatibility line (e.g. `10`).
- **`generatorRevision`:** the schema-generator revision (currently `3`) that produced the baseline.

When a Wow upgrade bumps `generatorRevision`, `checkWowManifest` reports the mismatch first and directs you to run `updateWowManifestBaseline` instead of raising false breaking changes. Updating across revisions still compares named structures (contexts, aggregates, commands, events, revisions, aliases, schedules, subscriptions) under the normal flags while accepting `$defs` schema-format changes. The schemas of a baseline of revision `1` or `2` are compared as well, so an update to revision `3` still refuses a real break and keeps the names the baseline guards.

Revision `3` changes how schemas are spelled, not what they say, so an unchanged model updates with no breaking or unreadable change:
- Each class, enum, and polymorphic type is one definition, however often it is used; a type of one subtype is an `anyOf` of one, and a one-value enum is an `enum` of one.
- A union names where its type id is (`x-wow-type-id`), and a subtype that holds its type id as a property of its own (`EXISTING_PROPERTY`) has the `const` on that property instead of in an `allOf` part.
- An unwrapped member's properties stand among its holder's, its `@JsonAlias` names listed under the names it is written by.

Revision `2` added Jackson-reader metadata (`x-wow-json-alias`, `x-wow-given-up`, `x-wow-json-reader`), which a baseline of revision `1` lacks:
- Existing `@JsonAlias` names are accepted with a one-time warning; if the current build is *adding* a new alias, raise the event's `@Revision` instead.
- Revision 1 does not distinguish `@JsonAnySetter` (open reader) from `@JsonAppend` (write-only extra fields); raise the event's `@Revision` if converting the former into the latter.
- Earlier baselines that wrote `type: "string"` for numeric, boolean, or nullable `@JsonValue` enums are accepted as the JSON type of their serialized constants with no format imposed.

### Reports and baseline drift

- `build/wow/manifest-compatibility.txt` lists every change, including additive ones.
- `build/wow/manifest-baseline.txt` records any `-Pwow.manifest.allowBreaking` or `-Pwow.manifest.discardHistory` override used during `updateWowManifestBaseline`.
- A missing baseline, or any structural difference from what the current build would write (even a reworded service description or reordered entries), fails `check` under `Baseline differences` until `updateWowManifestBaseline` records it.
- **Framework text is exempt:** changes solely to `description`/`retry`/`retryAfter` of `wow.*` error codes or `title`/`description`/`examples`/`$comment` inside `wow.*` schemas pass `check` (listed under `Framework text`). Framework error status, presence, order, and structural keywords (`readOnly`, `writeOnly`, `default`, `deprecated`) are still compared.

## Classification: Additive vs. Breaking vs. Unreadable

| Kind | What triggers it | Enforcement in `check` |
| --- | --- | --- |
| **Additive** | New context, aggregate, command, event, or service route; new optional field (on commands: nullable with default `null` only); new computed (`readOnly`) property; command validation constraint loosened or number widened; state/event validation constraint tightened; command renamed with `@Alias` (note: old HTTP route removal is breaking); `requires` marker removed; existing standalone saga handlers merged into a brand-new shared subscription | Fails until `updateWowManifestBaseline` records it |
| **Breaking** | Context, aggregate, command, subscription, or job command removed; new required field; command field added with non-null default; changed first `@Alias` on a domain command (decided or mounted); field removed, retyped, or narrowed; command constraint tightened; state/event field removed, retyped, widened, or made required (at any revision); state/event constraint loosened; command `@AggregateId` moved or removed (`idProperty`); state field renamed (even with `@QueryAlias`); event renamed (even with `@Alias`); `@Sensitive` or `writeOnly` added/changed on a published-stream event at the same revision; earliest revision upgraded on a published event's class raised; aggregate ownership or `@Access` attribute removed/renamed/retyped/multiplicity-changed; service route path variable renamed or swapped; closed object turned open (on responses/states/events) or open turned closed (on commands/requests/events/states); `requires` marker added; saga handler moved into an *existing* shared subscription or removed from one | Fails within the compatibility line; requires next major version (or `-Pwow.manifest.allowBreaking`) |
| **Unreadable** | Event removed without listing its names in `@AggregateRoot(retiredEvents)`; `@Alias` removed or retired name un-retired; event `@Revision` lowered; event field retyped, narrowed, made required, or added required at the same revision; enum constant removed or string class changed (e.g. `OffsetDateTime` → `LocalDateTime`) at the same revision (including map keys); stored event field stopped being read at the same revision without `@JsonIgnoreProperties` give-up or `@JsonAlias` rename; event field added at the same revision to a non-plain Jackson class; scheduled (or formerly scheduled) command removed, narrowed, its alias dropped, or a stored field it stopped reading without that give-up or rename; given-up (`x-wow-given-up`) or `lostNames` field name reused at any type; aggregate or context removed or renamed | Fails on **every** version and major line; only `-Pwow.manifest.discardHistory` overrides when history is intentionally abandoned, and never for a change to what a stored event, or a command that timers hold, reads |

### Polarity reversal: commands vs. states and events

- **Commands and route inputs** are written by clients: loosening a constraint or widening a numeric type accepts everything existing clients send (**additive**); tightening or narrowing refuses existing clients (**breaking**).
- **States, events, and route responses** are read by clients (state reads, state traces, snapshot/event queries, published streams): tightening a constraint is **additive**, loosening is **breaking**. Removing, retyping, or making a field required breaks readers at *any* event or state revision (upgrades keep the service's own log readable, not downstream contracts).
- **Ignored metadata:** `checkWowManifest` never compares command `mounted`/`transformsTo`, subscription `job`/`start`/`retry`/`schedules`, or error code retry advice (`retry`/`retryAfter`).

### Version lines and override flags

- While the service's major version equals `baseline.json`'s `line`, `checkWowManifest` fails breaking changes and `updateWowManifestBaseline` refuses to write them.
- Once the major version exceeds `line` (including first-major pre-releases such as `11.0.0-beta.1`), `updateWowManifestBaseline` records breaks and advances `line`.
- `-Pwow.manifest.allowBreaking` records breaking changes within the same line. It **never** allows unreadable changes.
- `-Pwow.manifest.discardHistory` records unreadable changes on any version (when no store holds that history or stores are dropped). It **never** allows breaking changes within the line, nor a change to what a stored event reads at its revision, or a command that timers hold: that takes a give-up, a rename, a new revision or a new command.
- Replacing a corrupted/unreadable baseline requires both flags.

## Command rollout rules

Because a command body is re-serialized on forwards, command topics, peer relays, and intakes, an older node during a rolling upgrade rejects unknown non-null properties (`wow.command.malformed`, `unknown-property`):

- **Safe (`val priority: Int? = null`):** nullable with default `null` — omitted/null travels safely to older nodes (**additive**), including beside a `@JsonUnwrapped` member ([JSON Values](./json-values)). Removing an unwrapped member still breaks like removing its fields.
- **Breaking (`val priority: Int = 0` or required):** older nodes reject it during rollout. Roll out in two releases: add nullable (`Int? = null`) first, then add a default in a later release (or wait for the next major). Note: `Int? = 0` shares the same schema as `Int? = null` so the checker cannot distinguish them, though older nodes still reject it.
- **Java library types in commands:** a newly added reference defaulting to `null` is additive; an initialized/defaulted reference or `required = true` creator parameter is breaking; a new primitive is breaking (required in record/`@JsonCreator`, non-null default `0` in setter). Wrap third-party Java types in a Kotlin class of your own.

## Event evolution, renames, and travelling upgrades

### Giving up or renaming an event field at the same revision

At an unchanged `@Revision`, Wow's JSON silently drops unknown fields, so dropping or renaming a stored field in place is **unreadable**. Two explicit annotations are allowed at the same revision (on the event or any nested value type):

- **Give up:** `@JsonIgnoreProperties("note")` on the class (add `allowGetters = true` if kept as a computed getter). `ignoreUnknown = true` names no field and does not qualify. Once given up, the name cannot be reused at that revision. (The name is given up for the stored events and the timers that hold it alone: a command sharing the value class still rejects callers sending it, as `unknown-property`.)
- **Rename:** `@JsonAlias("note")` on one new property of the exact same type in a plain Jackson class (annotate any legacy getter of the former name `@get:JsonIgnore`, except on a Java record or a class with `@JsonAnySetter`, where an ignored property must be dropped instead). Once set, an alias cannot be dropped, moved, reversed, or chained at that revision.

The build rejects events and commands (scheduled or not) where Jackson, or one version of it, would skip or overwrite a name the Manifest says is read: `@JsonIncludeProperties` omitting a former name or any name of an `@JsonUnwrapped` member, `@JsonIncludeProperties` on a map (property or class) or `@JsonAnySetter` class, a `@JsonIgnore` getter shadowing a former name on a record, a property ignored beside `@JsonAnySetter` without listing it in `@JsonIgnoreProperties`, or a former name that the class also writes and does not read. Turning a map/open object into a closed class, or turning an `@JsonAnySetter` property into a computed property without giving it up, requires a new `@Revision`. The build also refuses an event or decided command whose `@JsonAnySetter` reads entries as anything other than `JsonNode` or `Any?`, which `additionalProperties: true` does not describe ([Schema and Serialization](./schema-and-serialization#commands-and-events)).

### Adding fields during rolling upgrades

During a rolling upgrade, an older node reading a newer node's event drops unknown fields and marks its snapshot stale with ` without <Event>:<class>.<field>` (or ` without *` past 128) in `schemaFingerprint` ([Wire Protocols](./protocols#snapshot)). Newer nodes ignore that snapshot and rewrite it in the background (while queries return `Wow-Freshness: rebuilding` until rewritten). Because older nodes cannot detect fields silently reinterpreted by non-plain readers, adding a field at the same revision is **unreadable** on any class with:

- `@JsonUnwrapped`, `@JsonIncludeProperties`, `@JsonAnySetter`, `@JsonAppend`, or property-level `@JsonIgnoreProperties`;
- a custom deserializer, converter, or builder;
- a pre-existing computed, `@JsonIgnore`, or `READ_ONLY` property of that name.

Also raise `@Revision` when adding a new enum constant or subtype that an older node would coerce via `@JsonEnumDefaultValue` or `defaultImpl`.

### Renaming commands, events, and state fields

- **State field rename:** **breaking** even with `@QueryAlias` (the alias maps query inputs to the canonical path, so raise `@AggregateRoot(stateRevision)` or stored snapshots keep the old name and queries by either name miss them; snapshots and published streams emit the new name).
- **Event rename:** **breaking** even with `@Alias` (`@Alias` keeps the service's own log readable, but published streams, event queries, and state traces emit the new name). Ship the new contract to consumers first and rename in the next major — or keep the wire name with `@Name("OldName")`.
- **Command rename:** keeping `@Alias` preserves wire compatibility (**additive**), but old HTTP route paths disappear (**breaking**).

### Travelling upgrades on published streams

For an aggregate that publishes a stream, the compiler writes `META-INF/wow/event-upgrades/<context>/<module>.json` recording the earliest revision reachable via `@Upgrade` functions declared on the event class's companion object (in the `*-api` module). `baseline.json` records this under `eventUpgrades`:

- Raising that earliest revision (e.g. bumping `@Revision` while leaving `@Upgrade` in the domain module, or removing an `@Upgrade` from the event class) is **breaking**, because typed JVM consumers on the new API would permanently park older published records.
- Raising an event's `@Revision` on a published stream still prints a note that Manifest-generated consumers (TypeScript / generated JVM clients) read only the latest revision in 10.0.
- Adding a `@Sensitive` or `writeOnly` field (or removing `writeOnly`) on a published event at an unchanged revision is **breaking** because older nodes during rollout would publish raw values or strip fields unexpectedly — raise `@Revision` with an `@Upgrade` instead.

## Computed properties, write-only fields, and open schemas

- **Computed properties (`readOnly`):** always written by Wow, ignored on input. Adding one is **additive** on commands, value types, and states (snapshots written before it lack it until rewritten — `checkWowManifest` names the `stateRevision` to bump). Turning a computed property into a required field or removing it is **breaking**.
- **Non-null state fields:** a non-null constructor parameter *with a default* added to a state is **additive** (bump `stateRevision` so old snapshots are rewritten for queries); a class-body `var` or parameter without a default is required in the schema and therefore **breaking** at any `stateRevision`.
- **State shape fingerprint (`state.fingerprint`) at an unchanged `stateRevision`:** not part of the wire contract, and not refused; however, when snapshots are enabled on both sides, `stateRevision` stays unchanged, `state.fingerprint` moves (for example, adding a nullable field with a `null` default, adding an enum constant, or renaming a custom-serialized type), and no field-level change already names a revision, `checkWowManifest` records an **additive** notice at `snapshot.stateRevision` and both `checkWowManifest` and `updateWowManifestBaseline` warn that untouched snapshots keep the earlier shape and report `Wow-Freshness: behind` until rewritten, naming `@AggregateRoot(stateRevision = n + 1)`. One bump per release is enough when batching multiple PRs.
- **Write-only properties (`writeOnly`):** adding `writeOnly` to a state/event (via `schemaOverrides`) is **breaking** (equivalent to removing the field from readers); removing it is **additive** (except on published events at the same revision — breaking). Changes beneath a property that is `writeOnly` on both sides are not compared.
- **Open vs. closed object schemas (`additionalProperties`):** an object schema naming its class or properties without `additionalProperties` is closed; maps and free objects (`{"type":"object"}`) are open. Turning an open class (`@JsonAnyGetter`, `@JsonAppend`) closed breaks commands, route requests, events, and states; turning a closed class open breaks readers of responses, states, and events. A state, an event, or a command is open only under a declared schema ([Shapes only a service route may hold](./schema-and-serialization#shapes-only-a-service-route-may-hold)); moving its entries into a `Map` property, as its flattened members into nested objects, is a change of its fields and compared as one.

## Numeric widths, ranges, and unions

A number's width and representation are part of its type:

- **Commands:** narrowing (`Long` → `Int`, `Double` → `Float`, `Int` → `Short`, `Int` → `UInt`) is **breaking**; widening (`Int` → `Long`) is **additive**.
- **States and events:** both widening and narrowing are **breaking** (generated readers cannot hold a wider range; stored records cannot narrow).
- **Incompatible families (breaking on every side):** `Double`/`Float` ↔ `BigDecimal` (non-finite strings vs exact decimals), `Long`/`BigInteger` → `Double` (precision loss past 2⁵³), `integer` (no format) ↔ `number` (no format).
- **Signed/unsigned & narrow integers:** `Short`, `Byte`, and `Year` use `int32` + `x-wow-class`; Kotlin unsigned types use the narrowest signed format + bounds (`UByte`/`UShort` `int32`, `UInt` `int64`, `ULong` `bigint`, `minimum: 0`, `maximum`). `Int` → `UInt` breaks commands (rejects `-1`); `UInt` → `Long` breaks states/events. `Number` is `decimal`. `number` with and without `format: double` are identical. Legacy baselines that wrote `type: "string"` for numeric, boolean, or nullable `@JsonValue` enums are compared as the JSON type of their serialized constants with no format imposed.
- **`oneOf` vs. `anyOf`:** adding or widening a `oneOf` branch that overlaps an existing JSON type breaks commands (inputs could match two branches). Adding a discriminated `oneOf` branch whose required discriminator carries a disjoint `const`/`enum` is **additive**. `anyOf` has no exclusivity rule.

## Jobs, service routes, and subscription command references

- **Command routes and schedule jobs:** `wow.schedule.EnableJob`, `RescheduleJob`, and `DisableJob` are compared like aggregate commands. Aggregate and job command routes take no path variable or `{id}` alone; Manifest merge refuses any other variable or pattern segment.
- **Service routes:** path variables may take any valid parameter name and match by position (renaming or swapping variables is **breaking**); query/header parameters match by name. Parameter and body schemas follow input polarity.
- **Subscription command lists (`derives`, `calls`, receipts):** compared by wire name (`<context>.<aggregate>.<Command>` or `wow.*`), not JVM class/package. Peer commands renamed with `@Alias` are resolved via peer contracts on the classpath and require only a baseline update.

## Unreadable history, `lostNames`, and `storedCommands`

Unreadable changes corrupt loading of already-stored logs or timers, so no major version bump makes them readable:

- **Aggregate / context names:** have no alias because they form the storage key; removing or renaming them is **unreadable** (preserve storage names with `@Name` / `@BoundedContext(name)`). At runtime, a renamed aggregate loads as empty without failing; a node warns at start naming every aggregate type its log stores record and the service's model does not know, and keeps them in node health (`unmodelledLogTypes`).
- **Scheduled commands (`storedCommands`):** timers store command bodies without revisions or `@Upgrade`. Removing a scheduled command, dropping an `@Alias`, or narrowing its body is **unreadable**. What it reads is fixed as well, by the rule of a stored event and for good: a field its class no longer reads is given up by name (`@JsonIgnoreProperties("note")`, with `allowGetters = true` when it is computed now) or taken over by one new property of the same type (`@JsonAlias("note")`), and every other change to what a stored name reads needs a new command for the new shape. No flag records it otherwise. A field added to a command currently scheduled by this service's Manifest is not refused by this rule, and the build prints one rollout notice in its report and on the console (finish the rollout before anything schedules it with the new value). Even after a command leaves `schedules`, `baseline.json` keeps an empty entry (`{}`) for it in `storedCommands` so in-flight timers remain readable, and holds it to all of this as a formerly scheduled command for as long as it exists; the way out is a new command for the new shape, and the old one removed with `-Pwow.manifest.discardHistory` once no timer holds it.
- **Given-up names (`x-wow-given-up`) and `lostNames`:** each event or scheduled command class names the fields it gives up (`@JsonIgnoreProperties`), which the Manifest carries in `$defs` under `x-wow-given-up` and `baseline.json` keeps. A name given up is not used again at all — not even at its former type — at that event revision, or for as long as a scheduled command exists; raising the event's `@Revision` + `@Upgrade` clears it. Three cases that no class names are kept in `baseline.json` under `lostNames`: a removed computed (`readOnly`) property, the type id of a polymorphic type turned into a plain class, and the fields of a subtype removed whole; none of them may return under that name (even at its former type) without raising the event revision or replacing the scheduled command. Like `x-wow-given-up`, `lostNames` is keyed per JVM class, so every event or timer-held command sharing that class shares the guard until each raises its `@Revision`.
- **Polymorphic types and legacy baselines:** fields of a removed `@JsonTypeInfo` subtype are kept under `lostNames.subtypes` keyed by base class (or `<nearest enclosing class>#<path>`, such as `shop.ItemAdded#payment`, for a property-level `@JsonSubTypes` union) and type id — including when a union narrows to one surviving subtype carrying its type id — so adding or changing a sibling subtype does not collide with them while the removed subtype cannot reclaim them if restored. When a polymorphic type becomes a plain class, its subtype fields and type id carry onto the plain class; when a plain class gains subtypes, its `lostNames` and any dropped stored names follow the matching subtype (or every subtype if none matches). Unmatched `lostNames` entries are refused instead of silently dropped. Adding a new subtype is readable for logs, though still **breaking** for event readers within a line. A baseline carrying legacy `eventTombstones` or `storedCommands` field shapes (`fields` / `$defs`) is refused by both `checkWowManifest` and `updateWowManifestBaseline`, listing every recorded field with step-by-step migration instructions.
