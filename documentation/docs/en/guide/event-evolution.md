---
title: Evolve Events
description: Evolve event-sourced models safely for years without rewriting the log — quick decision table, @Revision + @Upgrade upcasting, renaming, retiring events, and state revisions.
outline: deep
---

# Evolve Events

Because Wow never rewrites committed facts, an event written today remains readable for the entire life of the aggregate. Instead of risky big-bang data migrations, Wow combines **compile-time Manifest checks (`checkWowManifest`)**, **in-place `@JsonAlias` / `@JsonIgnoreProperties` evolution**, and **pure `@Revision` + `@Upgrade` upcasters** so services evolve across rolling upgrades without downtime.

## Which evolution change do I need?

| Change you want to make | What to do | New `@Revision`? |
| --- | --- | --- |
| Add an optional non-sensitive field with a default | Add the property directly (plain Jackson class) | No |
| Add a `@Sensitive` field to an aggregate that publishes a stream | Raise `@Revision` + `@Upgrade` so older rolling-upgrade nodes never publish it unmasked | Yes |
| Rename a field (same type, plain Jackson class) | Add `@JsonAlias("oldName")` on the new property (or raise `@Revision`) | Optional |
| Stop reading an obsolete field | Add `@JsonIgnoreProperties("oldField")` on the class (or raise `@Revision`) | Optional |
| Change a field's type, make it required, or change its meaning | Raise `@Revision(n)` + add `@Upgrade(event = ..., from = n - 1)` | Yes |
| Rename a Kotlin class without changing the wire/stored event name | Keep `@Name("OldName")` on the class | No |
| Rename a command or event wire name | Add `@Alias("OldName")` (event renames break stream readers — ship in next major) | No |
| Permanently stop using an event type | Stop producing in release N; delete class + add to `@AggregateRoot(retiredEvents = [...])` in release N+1 | No |
| Change snapshot state structure or sourcing logic | Raise `@AggregateRoot(stateRevision = n)` (background rebuild from the log) | State revision only |

For the exhaustive catalog of additive, breaking, and unreadable Manifest changes checked in CI, see [Compatibility Rules](../reference/compatibility-rules).

## Changes that need nothing {#changes-that-need-nothing}

Adding an optional field with a default on a plain Jackson class needs no revision: older records deserialize with the default.

Two exceptions require a new `@Revision`:
1. **Adding a `@Sensitive` value on a publishing aggregate:** During a rolling upgrade, an older node lacks the new masking marker and would publish the value raw; `checkWowManifest` therefore requires a new revision so older nodes stop instead of publishing unmasked data.
2. **Adding fields to non-plain Jackson classes** (`@JsonUnwrapped`, `@JsonIncludeProperties`, `@JsonAnySetter`, custom readers/converters, or properties previously `@JsonIgnore` / `READ_ONLY`).

An event that still holds an `@JsonUnwrapped` member, an open object, or an `Optional` no longer builds ([why, and what to write instead](../reference/schema-and-serialization#shapes-only-a-service-route-may-hold)): raise its `@Revision` with an `@Upgrade` that moves the value where the plain form has it.

### A field given up or renamed {#a-field-given-up-or-renamed}

Deleting or renaming a stored field in place would silently drop historical data on replay, so `checkWowManifest` refuses it unconditionally. To stay on the same revision, declare the transition explicitly:

- **Give up a field:** `@JsonIgnoreProperties("note")` on the class (use `allowGetters = true` if the property is now computed). `ignoreUnknown = true` names no field and does not qualify.
- **Rename a field (same type, plain class):** `@JsonAlias("note")` on the new property (if you keep a legacy getter of the former name, annotate it `@get:JsonIgnore`—except on a Java record or a class with `@JsonAnySetter`, where an ignored property shadows that name and must be dropped instead).

Once declared, a given-up name stays retired and an alias stays fixed for that revision; further changes use a new `@Revision` + `@Upgrade`. For the full Jackson introspection, given-up, and lost-name rules, see [Schema and Serialization](../reference/schema-and-serialization) and [Compatibility Rules](../reference/compatibility-rules).

A command that an aggregate or a saga schedules follows the same two ways, since timers store its body, but it has no revision: what is declared stays for as long as the command exists, and the way out of every other change is a new command for the new shape ([The Manifest and Compatibility](./manifest#the-compatibility-check)).

The build also stops at an event or a command with a name that the Manifest says is read and that Jackson, or one version of it, passes over ([Compatibility Rules](../reference/compatibility-rules#giving-up-or-renaming-an-event-field-at-the-same-revision)).

### What an older node does with a new field {#what-an-older-node-does-with-a-new-field}

During a rolling upgrade, an older node reading a newer node's event skips the unknown field, logs one `WARN`, and marks its written snapshot stale with a ` without <Event>:<class>.<field>` suffix on `schemaFingerprint` ([Snapshot](../reference/protocols#snapshot)).

- **Self-healing snapshots:** Newer nodes ignore older-node snapshots with omitted fields, compute state from the log on load, and automatically rewrite stale snapshots in the background every 5 seconds (while queries flag `Wow-Freshness: rebuilding`).
- **Published streams & ClickHouse:** What an older node already published stays until the next commit; to locate any affected rows in ClickHouse after a rollout (or trigger a full refill via sink generation bump, [Rebuild the warehouse](../operate/clickhouse#rebuild-the-warehouse)), query `schema_fingerprint`:

```sql
SELECT tenant_id, aggregate_id, version, schema_fingerprint
FROM shop__order__state FINAL
WHERE schema_fingerprint LIKE '% without %'
-- To narrow to one field (still keeping overflowed `without *` rows):
-- AND (
--   has(splitByString(', ', substring(schema_fingerprint, position(schema_fingerprint, ' without ') + 9)),
--       'OrderPlaced:com.shop.OrderPlaced.discount')
--   OR endsWith(schema_fingerprint, ' without *')
-- )
```

If even that rolling-upgrade window is unacceptable, raise `@Revision` with a pass-through `@Upgrade` so older nodes refuse the newer event until they upgrade ([Upgrade a Deployment](../operate/upgrades#your-code-events)).

## Raise the revision {#raise-the-revision}

Annotate the event with `@Revision(n)` (unannotated events are revision `1`). Here, `ViewCreated` gained `kind` in revision `2`:

<!-- sample: platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/view/ViewEvents.kt#view-created -->

```kotlin
/** Revision 2 records the [kind]; a 9.x record (revision 1) has none, and is read with its config's `kind`. */
@Summary("A view was saved")
@Revision(2)
data class ViewCreated(
    val definitionId: String,
    val title: String,
    val kind: ViewKind,
    val audience: ViewAudience,
    val appId: String,
    val config: Map<String, Any?>,
) {
    companion object {
        /** Reads a 9.x record as revision 2, with its config's `kind` ([withConfigKind]). */
        @Upgrade(event = ViewCreated::class, from = 1)
        @JvmStatic
        fun fromRevision1(node: ObjectNode): ObjectNode = withConfigKind(node)
    }
}
```

::: warning Raising a revision removes body-field conditions from the events query
Raising `@Revision` stays additive in `checkWowManifest`, because it is often the only safe way to evolve stored facts. However, once an event is past revision `1`, none of the body fields it declares can be filtered, sorted, grouped, or aggregated in the [events query](./event-queries#one-row-per-commit)—and neither can the same body fields on any other event of the same aggregate, since the store compares raw stored bodies rather than upcast ones. On the first raise from revision `1`, `checkWowManifest` (and `updateWowManifestBaseline`) warns with the exact body fields that lose events-query conditions and the other events that share them. When clients or saved views need conditions or analytics on those fields, query a [projection](./projections) or a [dataset](./datasets) instead.
:::

## Upgrade the older records {#upgrade-the-older-records}

Provide one pure `@Upgrade(event = X::class, from = n)` function for every step from `1` to `n - 1` (gaps or duplicates fail compilation). Records upgrade step-by-step on read — both when loading aggregates and when dispatching subscriptions — so handlers only ever see the current Kotlin class:

<!-- sample: platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/view/ViewEvents.kt#view-saved -->

```kotlin
/** Revision 2 records the [kind]; a 9.x record (revision 1) has none, and is read with its config's `kind`. */
@Summary("A view's config was overwritten")
@Revision(2)
data class ViewSaved(val kind: ViewKind, val config: Map<String, Any?>) {
    companion object {
        /** Reads a 9.x record as revision 2, with its config's `kind` ([withConfigKind]). */
        @Upgrade(event = ViewSaved::class, from = 1)
        @JvmStatic
        fun fromRevision1(node: ObjectNode): ObjectNode = withConfigKind(node)
    }
}

/**
 * A 9.x record of a view, with the `kind` 9.x did not record: it defined it as the config's own `kind` (its
 * [ViewKind]). A 9.x config without a kind, or with one that is no [ViewKind], fails the read: the view is not guessed
 * into a kind, and the read names the view.
 */
internal fun withConfigKind(node: ObjectNode): ObjectNode {
    val named = node.get("config")?.get("kind")
    val kind = requireNotNull(ViewKind.of(named?.takeIf { it.isString }?.stringValue())) {
        "A 9.x view's config has no kind among ${ViewKind.entries.filter { it != ViewKind.UNKNOWN }.map { it.value }}: " +
            "$named."
    }
    return node.put("kind", kind.value)
}
```

- **Pure & non-suspending:** Takes and returns a Jackson 3 `JsonNode` or `ObjectNode` (`tools.jackson.databind`) with no I/O or services.
- **Placement:** Put it in the event's `companion object` (travels with the `*-api` jar to all peer consumers) or in the domain module (local to the owning service).

### An upgrade that travels {#an-upgrade-that-travels}

Upgrades placed on the event class in `*-api` also run inside peer services reading earlier revisions from a published stream ([Publish and Consume Streams](./published-streams#events-the-subscriber-has-no-class-for)). Because published records are already masked:

- **Never depend on `@Sensitive` or write-only values:** Verify with `expectUpgradesReadPublishedRecords(record)` in `aggregateSpec` that upgrading stored JSON then masking produces the exact same result as masking then upgrading.
- **Keep it public and stable:** Moving an existing domain-only upgrade into the event's `companion object` requires releasing the updated `*-api` before raising the next revision ([Upgrade a Service](../operate/upgrades#move-an-upgrade-to-the-event-s-class)).

## Rename a command or an event {#rename-a-command-or-an-event}

Commands and events are stored and routed by simple class name (or `@Name`).

- **Refactor the Kotlin class name only:** Keep `@Name("OldName")` — zero wire or storage impact.
- **Change the wire/stored name:** Add `@Alias("OldName")` (or `@Alias("other-ctx.agg.OldName")` when moving across aggregates) so historical logs remain readable. For derived request IDs, sagas and service-route retries also use a command's **first** `@Alias` (or its current name if it has none): across chained renames, always append newer former names at the end — never reorder, prepend, or remove the first alias (`checkWowManifest` fails if the first alias changes, and `updateWowManifestBaseline` warns when recording it). Because renaming an event changes what appears on published streams and event queries (and renaming a command changes its HTTP route), `checkWowManifest` treats wire renames as breaking until the next major version ([Compatibility Rules](../reference/compatibility-rules)).

## Retire an event {#retire-an-event}

Delete the obsolete event class and sourcing function, and list its stored name in `@AggregateRoot(retiredEvents = [...])`. Replays skip retired records while preserving stream version numbers — and subscriptions skip them while keeping each remaining event's original position in the stored commit for derived request IDs and `invocationKey`. Another context's subscriptions get that position from the published record's [`index`](../reference/protocols#state-event).

::: warning Always retire across two releases
Deploy release **N** that stops *producing* the event while keeping its class and sourcing function; only delete the class and add `retiredEvents` in release **N+1** after all older nodes are gone. Retiring in the same release risks dropping events committed by older nodes during a rolling upgrade ([Upgrade a Deployment](../operate/upgrades#your-code-events)).
:::

## Change the state's structure {#change-the-state-s-structure}

Whenever stored snapshots no longer match your state or sourcing logic (renamed/retyped fields, changed derivations, or new non-null / computed fields that queries filter on), bump `@AggregateRoot(stateRevision = n)`. Wow automatically rebuilds stored snapshots from the log in the background.

Adding a truly nullable field with a `null` default keeps old snapshots readable (unrewritten snapshots read as `null`; cache misses replay from the log within the [replay bound](./reading-state#replaying-is-bounded)), **but snapshot queries still report `Wow-Freshness: behind`** (checked at startup and hourly) until every older-shape snapshot (carrying an earlier `schema_fingerprint`, stripped of any ` without ` suffix) is rewritten — raise `@AggregateRoot(stateRevision)` (and refresh the Manifest baseline) to rebuild them upfront and restore `current` as soon as the rebuild settles; one bump per release is enough when several pull requests change the state shape. On **Elasticsearch**, the automatic mapping rewrite under `ddl: auto` keeps `_source` unchanged and does not update `schema_fingerprint`, so untouched snapshots still report `behind` after the rewrite ends cleanly ([A field mapped later](../operate/elasticsearch#field-mapped-later)). For non-null defaults, computed properties, renamed state fields, and types narrowed from `null`, `checkWowManifest` (and `updateWowManifestBaseline` warnings) tells you the exact `stateRevision` to bump so queries never miss old snapshots; when none of those applies but the state's JSON shape fingerprint still moved at an unchanged revision (such as adding a nullable field), it warns of the `Wow-Freshness: behind` effect and names the next `stateRevision` without refusing the baseline update.

## Test it

Use `givenRecords(...)` and `expectUpgradesReadPublishedRecords(record)` in `aggregateSpec` to verify upgrades and retired events directly against historical JSON payloads ([Test Domain Code](./testing)).
