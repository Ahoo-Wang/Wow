---
title: Evolve Events
description: Change an event without rewriting the log, with revisions and upgrade functions; rename commands and events, retire events, and change the state's structure.
outline: deep
---

# Evolve Events

The log is never rewritten, so an event written today will be read for as long as the aggregate lives. When an event's shape must change, its class says which revision it is now, and a small function upgrades each older record when it is read. This page shows the changes that need nothing, the ones that need a revision, and how to rename or retire an event. [Deciding and Evolving](../concepts/programming-model#events-change-over-time) explains the model.

## Changes that need nothing

Adding an optional field with a default is not a new revision: an older record without the field is read with the default. Neither is a change that only adds to what a reader may ignore. A field added to a class that Jackson does not read plainly does need one ([What an older node does with a new field](#what-an-older-node-does-with-a-new-field)).

But for a `@Sensitive` value added to an event of an aggregate that publishes a stream: during a rolling upgrade a node of the older code publishes the newer nodes' events too, and sends the value raw, since its schema marks nothing there to mask. So `checkWowManifest` fails such a value added at the same revision, wherever it sits: a marked property, one inside an added object, an array's items or a map's values, a new alternative of a polymorphic type, or a type the event refers to that gained it. Raise the event's revision with its upgrade: an older node does not publish an event of a revision it does not know, it retries and parks the aggregate until a newer node owns it. Recording the break in the baseline instead accepts that the older nodes may publish the value raw until the last of them stops.

Everything else (removing, renaming or retyping a field, a field whose meaning changes, a required field) needs a new revision; for a field removed or renamed, an annotation may do instead.

### A field given up or renamed {#a-field-given-up-or-renamed}

What an event reads is fixed at its revision. Wow's JSON leaves out a name the class does not have, so a field removed or renamed in place would lose its value in every state replayed from the log, without a word. `checkWowManifest` refuses that on every version, and no flag records it; the fields a baseline already lists as removed (`eventTombstones`) are refused as well. At one revision, a stored name may stop being read in two ways only, in the event and in every class it holds:

- **Given up**: `@JsonIgnoreProperties("note")` on the class that had the field. For a field that is now computed, write `@JsonIgnoreProperties(value = ["note"], allowGetters = true)`; without `allowGetters` the property is no longer written. `ignoreUnknown = true` names no field, so it gives none up.
- **Renamed**: `@JsonAlias("note")` on the one new property of the same type that takes the value over, in a class that Jackson reads plainly (see below). A getter kept under the former name for your own callers is marked `@get:JsonIgnore`.

Either is said once on a value type for every event that holds it, and stays for as long as the event is at that revision: a name given up is not used again, and an alias is neither dropped nor moved. Every other change around an alias is refused too: one put on a name that is stored beside it, given up or computed, or the former name used again. The build does not ask whether the stored records would still read, so it also refuses a few changes after which they would, such as a rename turned back, or a second one. The way out is always a new revision with its upgrade.

The build stops at an event with a name that the Manifest says is read and that Jackson, or one version of it, passes over:

- a former name that an `@JsonIncludeProperties` list leaves out, on the class or on the property that holds it: name it there too;
- such a list on a map or on a class with an any-setter (`@JsonAnySetter`), which then gets no name but those of the list: drop the list;
- a former name that a record also has as a property it ignores, such as a `getNote()` under `@JsonIgnore`: drop that property.

An object that took any name, such as a map, and now holds only its properties needs a new revision: nothing tells the names it held. So does a class with an any-setter that now computes a property, unless it gives the name up: the any-setter no longer gets it. A reader of your own is taken at its word: whether it still reads what was stored is for your tests to show.

A name is given up for the stored events alone. Where a command holds the class too, a caller who still sends the name is refused, as for any property the class does not have (`unknown-property`).

### What an older node does with a new field {#what-an-older-node-does-with-a-new-field}

During a rolling upgrade, an older node that takes an aggregate over reads a newer node's event without the new field and computes the state by its own code. The snapshot it writes says which field was left out ([Snapshot](../reference/protocols#snapshot)), and a newer node does not go on from it: commands and `GET .../state` compute the state from the log there.

**The stored snapshot is corrected by itself**, with no further commit and the same `stateRevision`. The older node marks such a snapshot stale as it writes it, in the type's own store and in a query copy alike. A newer node rewrites it from the log in its next maintenance rounds (one every 5 seconds), or sooner, in the background, once it loads the aggregate past its cache. Until then the type's lists, counts and aggregations read the older node's state and answer `Wow-Rebuilding: true`; a [CoCache](./extensions/cocache) `getAll` that loaded it then serves it for ten seconds more at most.

**A node that does not know the field leaves the snapshot to one that does.** It cannot correct it, and neither its background rebuild nor the rewrite after a load puts its own state over the one a newer node wrote of the same version. A rebuild you request there, and the access walk, do write over it; the newer node then corrects it again. When the state gained a field as well, it does not go on from the newer node's snapshot either: each of its loads past the cache replays the log, after a full rollback until the aggregate's next commit. After a full rollback the type also keeps answering `Wow-Rebuilding: true` as long as an older node's snapshot without the field is left. The older nodes try again, after a minute at first and every 15 minutes in the end, until a newer node runs again, or until a release gives the field up by name in `@JsonIgnoreProperties` ([A field given up or renamed](#a-field-given-up-or-renamed)). The same goes for an imported event with a field that no class reads: give it up by name.

**What the older node published stays** until the aggregate's next commit, and nothing writes it again by itself if the aggregate commits no more: the ClickHouse current-state row, the record on the state topic, and whatever other services or your own projections built from them, because the sink's checkpoint has already passed the commit. To refill ClickHouse from the log, raise the sink's generation ([Rebuild the warehouse](../operate/clickhouse#rebuild-the-warehouse)). Where that window is not acceptable, raise the event's revision with an upgrade that returns the record unchanged: an older node then stops at the event instead of computing and publishing state without the field, and commands on that aggregate fail there until a newer node owns it.

Because the published `schemaFingerprint` carries the same ` without ` suffix (`<fingerprint> without <Event>:<class>.<field>, ...`, or ` without *` for more than 128; [Snapshot](../reference/protocols#snapshot)), one query on the ClickHouse current-state table lists every row with omitted fields after a rollout (including any imported rows that omitted fields; the same suffix appears on `state.schemaFingerprint` on the state topic):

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

A node logs one `WARN` for each field it leaves out, naming the event, the class and the field. There are two ways out: finish the upgrade; or, when no release is to read the field any more, name it on the class with `@JsonIgnoreProperties("field")`. `@JsonIgnoreProperties(ignoreUnknown = true)` names no field, so it changes nothing here.

It holds the other way round. Where a newer release dropped a field from an event's class, its snapshots name that field, and an older node, which still reads it, computes the state from the log. If the log holds an event the older node does not know by then, the read fails, and so do the commands on that aggregate there. So when you drop a field, raise the revision, or name the field in `@JsonIgnoreProperties`. For a new event type, let every node read it before one commits it; a raised revision writes `n + 1` as soon as it reads it, so until the rollout ends an older node that meets it fails that aggregate's commands and its subscriptions park it ([Upgrade a Deployment](../operate/upgrades#your-code-events)).

Only a field is told. An older node also reads some values otherwise without a word, so a change that relies on one of these raises the revision too:

- a new enum constant or subtype that an older class reads as its default (`@JsonEnumDefaultValue`, `defaultImpl`), though a newer node does not go on from the older node's snapshot where the state itself holds that enum or polymorphic type, whose shape then differs;
- a new field of a class that Jackson does not read plainly: one that has a member under `@JsonUnwrapped`, lists the fields it reads (`@JsonIncludeProperties`), takes any field (`@JsonAnySetter`), or is read by a reader, a converter or a builder of its own, on the class or on the property that holds it;
- a field the older class has a property for that it does not read: a computed one, or one under `@JsonIgnore` or `@JsonProperty(access = READ_ONLY)`.

`checkWowManifest` refuses a field added in either way at the same revision, all but one under `@JsonIgnore`, which the Manifest does not show. It asks no more of the class than the list above, and takes a class with `@JsonAppend`, or one held by a property that names fields in `@JsonIgnoreProperties`, as read otherwise too, so it also refuses some fields that an older node would notice.

Nor is a field told that an upgrade leaves over in a record of an earlier revision, such as the old name of a renamed one. The records are there already, so a new revision of the event does not help: a release that reads such a field again [raises the state's revision](#change-the-state-s-structure), which has the snapshots computed again.

## Raise the revision

An event's class carries its current revision with `@Revision(n)`; an event without it is at revision 1. The view store's `ViewCreated` gained the view's `kind` in revision 2:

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

## Upgrade the older records

For each older revision there is one upgrade function, annotated `@Upgrade(event = X::class, from = n)`, that turns the stored JSON of revision `n` into revision `n + 1`. A record of revision 1 of an event now at revision 3 goes through the upgrade from 1, then the one from 2:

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

- An upgrade function is top-level, or a member of an `object` or a companion object; not private.
- It is written on the event's class, in its companion object as here, or anywhere in the aggregate's module. On the class it is in the event's api module, so it travels with the event to every module that depends on that module, and it is public. One chain may take its upgrades from both places; one revision has one upgrade.
- It takes and returns a Jackson 3 `JsonNode` or `ObjectNode` (`tools.jackson.databind`): it works on the record, not on the class, which no longer matches it.
- It is pure: no I/O, no services, and it does not suspend. It may fail, as the view's does for a record it cannot read; the read then fails and names the record.
- An event at revision `n` needs exactly one upgrade from each revision 1 to `n - 1`. A gap or a duplicate fails the compilation.

Records are upgraded wherever the log is read: when an aggregate is loaded, and when a subscription reads its events, so a handler only ever sees the current class. A published stream carries each record at the revision of the node that published it: during a rollout, a node of the earlier code publishes the earlier revision.

### An upgrade that travels {#an-upgrade-that-travels}

An upgrade written on the event's class is in its api module, and a typed handler in another service that depends on that module reads an earlier revision of the published stream through it ([Publish and Consume Streams](./published-streams#events-the-subscriber-has-no-class-for)). There it upgrades the record as it was published, not as it is stored, so three more rules hold:

- **It reads no masked value.** A `@Sensitive` value is already its mask in the published record, and a write-only value is left out. The upgrade must not derive a value from them, nor fail when they are missing: the producer upgrades the stored record and masks the result, the consumer upgrades the masked record, and the two must agree. Check it in the producer's tests with `expectUpgradesReadPublishedRecords(record)`, which runs the event's upgrades on a record of an earlier revision both ways, masked by the event's schema, and fails where they differ.
- **It is public, and part of the api.** Changing what it does changes how the consumers read the earlier records, once they take the new api.
- **It is pure**, as every upgrade. One that throws parks the aggregate in the consumer's subscription; the reason names the event's class and the revision, not the values.

A value newly marked `@Sensitive` was published raw in the records of the earlier revision; an upgrade does not mask it, since the consumers could read those records already.

To make an upgrade already written in the domain module travel, move it into the event's companion object: writing it in both places is two upgrades of one revision, a compile error. Release the api with it before raising a revision again ([Upgrade a Service](../operate/upgrades#move-an-upgrade-to-the-event-s-class)).

For an aggregate that publishes a stream, `checkWowManifest` holds the earliest revision a typed consumer reads of an event whose class is in its api module from rising within the line: a revision raised with its upgrade left in the domain module, or an upgrade taken off the class, fails ([The compatibility check](./manifest#the-compatibility-check)). An event whose upgrades are all in the domain module passes as it is, and its next revision passes with the upgrade to it written on the class.

## Rename a command or an event

A command or an event is stored and routed by its name, the class's simple name unless `@Name` gives another; it is a name by the [rule of every name](./aggregates) (`[A-Za-z][A-Za-z0-9_-]*`), which the compiler holds it to. A model written by hand with the kernel DSL names it the same way, and a name it gives that disagrees with the class's `@Name`, or whose last part breaks that rule, fails when the model is built, so the log never holds a name the Manifest does not. To rename the class and keep reading what was written under the old name, list the old name with `@Alias("OldName")`, on a mounted command (`@MountedCommand`) as on any other. A value without a dot is a former name in the same aggregate; a value with dots is a full type name, `context.aggregate.Name`, for a class that moved from another aggregate.

The alias is the service's own: it keeps the service's log readable, and its readers outside the service do not see it. A renamed command keeps its senders: one on the earlier contract sends the old name, which the service reads as the command. For derived request ids, sagas also use a command's **first** `@Alias` (or its current name when it has none): across chained renames, always append newer former names at the end — never reorder, prepend, or remove the first alias — so redelivered commits keep deriving the same request ids (`checkWowManifest` fails if the first alias changes, and `updateWowManifestBaseline` warns when recording the change). Its routes follow the new name, so a client of an old route breaks, and `checkWowManifest` reports each old route removed. A renamed event breaks its readers, with `@Alias` or without. The published stream and the events query carry the event under its new name, which a reader on the earlier contract does not know. A subscriber of the stream stops receiving the event, and a client of the events query reads it, its history included, under a name it does not know. So `checkWowManifest` fails the rename within the line ([The compatibility check](./manifest#the-compatibility-check)). Each consumer takes the new contract first, and the rename ships in the service's next major. To rename the class alone, keep the event's name with `@Name("OldName")`.

## Retire an event

An event the aggregate no longer has is retired: delete its class and its sourcing function, and list its stored name in `@AggregateRoot(retiredEvents = [...])`. Its records are skipped when the aggregate is loaded, though their streams still count as versions, and subscriptions pass over them while keeping each remaining event's original position in the stored commit for derived request ids and `invocationKey` on own-context logs. A record under a name that is neither an event's nor retired still fails to read.

Retire an event in a release **after** the one whose code last produced it: first deploy a release that stops producing the event while keeping its class and sourcing function, then retire it in a later release once no node of the earlier release is left. Retiring an event in the same release that stops producing it loses it during a rolling upgrade without any error or log: while an earlier node can still commit the event, a new node owning the sink's partition leaves the retired event out of the published stream (so consumers on the earlier contract with a typed handler never receive it), and new nodes skip the event when loading the aggregate so their state disagrees with what the earlier node decided. The Manifest compatibility check cannot catch this at build time because the Manifest does not record which commands produce an event ([Upgrade a Deployment](../operate/upgrades#your-code-events)).

## Change the state's structure

Snapshots hold the state as it was serialized. When the stored snapshots no longer read as the state, or no longer hold what the state now derives (a sourcing function whose meaning changed, a field renamed or retyped, a new field the history must compute), raise `@AggregateRoot(stateRevision = n)`. The service then rebuilds the stored snapshots from the log, in place and in the background.

An optional field added to the state needs no new revision for the service to run, but a stored snapshot stays as it is until its aggregate commits again, or until a load of it misses the cache. Such a load, or a read of its history, replays the log from version 1, for a nullable field too, and has that one snapshot written again in the background, so the next one goes on from it. A state read is [bounded](./reading-state#replaying-is-bounded), so the first read of a long history may be refused: for a type with long histories, raise the revision too. An aggregate nobody loads keeps its old snapshot. A query copy in a store of its own is written along with the type's own snapshot, so a copy that alone is old waits for the next commit or a rebuild. A query takes the field as null in the snapshots not written again yet. That is right for a nullable field nobody has set. It is wrong for one that is never null (`val urgent: Boolean = false`) and for a computed property: a query `urgent = false` leaves out every aggregate whose snapshot lacks the field. The report of `checkWowManifest` names each of these with the state revision that has the snapshots written again, and `updateWowManifestBaseline` warns of it when it records the change. A never-null field declared in the class body (`var urgent: Boolean = false`) or by a constructor parameter without a default is not optional but required: the report names the revision for it too, and takes the change as [breaking](./manifest#the-compatibility-check) whatever the revision. Neither task can tell a nullable field that should hold a value there, one with another default (`val level: Int? = 0`) or one the history must compute: raise the revision for it yourself.

## Peers see it too

The api module's events and the aggregate's state are part of the context's contract: peers read them from the published stream. The Manifest's compatibility check compares each build with the committed baseline and fails a change that breaks a reader, such as a removed or retyped field, whatever the revisions say, until the service's next major version. A change that leaves the service's own log unreadable, an event removed without being retired, an alias removed, or a shape changed or a field lost in place at the same revision, it fails on every version: no major reads that history again. [The Manifest](../concepts/contract#compatibility) explains the check.

## Test it

`givenRecords` in `aggregateSpec` commits records as the log holds them, so a test can load an aggregate from a record of an older revision, through its upgrades, or from a retired event's record, and check the state it ends in: [Test Domain Code](./testing).
