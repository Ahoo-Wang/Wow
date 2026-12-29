---
title: Unique Keys Across Aggregates
description: Keep a value unique across aggregates, such as a user name or a brand name, by reserving it from a decision and releasing it when it changes.
outline: deep
---

# Unique Keys Across Aggregates

Enforcing a unique email, username, or brand name across aggregates normally pulls you into distributed locks, extra lookup tables, or race-prone check-then-act queries. Wow gives you **tenant-scoped atomic key reservations** directly inside your decide function—committed alongside the aggregate's events, released automatically on rejection or failure, and stored only as SHA-256 digests so personal data never lands in an append-only log.

Because an aggregate decides alone, it cannot see whether another aggregate already uses a value. Reserving the key bridges that gap: one aggregate holds it at a time, and any competing command is rejected cleanly. This page uses eShop's brand names as a working example.

## Reserve a key

`DecideScope.reserve(namespace, key)` reserves `key` in `namespace` for the deciding aggregate, and returns `false` when another aggregate holds it. A brand reserves its name as it takes it:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#take -->

```kotlin
/** Takes [name] for this brand, or rejects the command when another brand holds it. */
private suspend fun take(name: String, scope: DecideScope) {
    if (!scope.reserve(CatalogNames.BRAND_NAMES, CatalogNames.key(name))) {
        reject(Rejections.NAME_TAKEN, "Another brand is named \"${name.trim()}\".")
    }
}
```

- **The namespace** names what is unique within the aggregate's type: `brand-name`. It needs no context or aggregate in front, since the scope below already holds them. It is a stored name, kept with every key reserved in it: a key reserved under an old name stays held under that name and is invisible to reservations under a new one, so choose it once and keep it in a constant.
- **The key** is the value, normalized the way uniqueness is meant: the catalog trims and lowercases a name, so "Contoso" and " contoso " are one name. An empty key is refused, and so is one that is no well-formed text (half of a surrogate pair): the command fails.
- **The scope** of uniqueness is the aggregate's type and tenant: another tenant may hold the same key, and so may an aggregate of another type, so a brand and a category may share a name. `reserve(namespace, key, ReservationTenancy.SYSTEM)` makes a key unique across the type's tenants.
- `reserve` is a `suspend` function.

## What happens to a reservation

1. `reserve` records the key as **pending** for this aggregate: a hold with an id of its own and an expiry.
2. The decision's events are appended with the keys it reserved and the id of its hold, unless the decision is a rejection. From then on the key is the aggregate's, whatever expires, and the built-in `wow.reservation` subscription, which reads the log, **confirms** the reservation shortly after.
3. When the events are surely not appended (the decision rejects, the version conflicts and the command is decided again, or deciding fails), this attempt **gives its reservation up**. When the outcome is unknown it keeps the hold, since the events may be in the log. A process that dies first leaves it to expire.

- **Expired reservations do not free the key blindly.** The attempt behind an expired reservation may have committed with confirmation still pending, or its append may have returned an unknown outcome. When another aggregate asks for the key, Wow checks that attempt's request in the log first: if it committed with the key and its aggregate has not released it since, the key is confirmed for the original holder and refused to the caller. Only an attempt that never committed—or committed after [releasing the key again](#release-a-key)—lets the key go.
- **Stalled in-flight attempts are safely voided.** If an earlier attempt outlives the 30-second reservation TTL with a stalled append, the newcomer voids that attempt's request in the log before taking the key. The stalled append then hits the void, commits nothing, and answers `wow.command.request-voided` (409). Retrying with the same request id returns the same answer—send a new request id instead (see [Retry and Idempotency](../reference/retry-and-idempotency)). A retry is not voided by its own earlier attempt when the two appends meet at one request key (`EventLog.sharesRequestKey`): at most one of them commits, so they hold the key together, and a retried creation takes it over at once after a crash. On PostgreSQL any two aggregates of one type and tenant meet; on MongoDB they must also lie in one partition of the log, as the ids Wow chooses for one request do. When the two target different request keys, such as two ids the caller chose in different partitions on MongoDB, both could commit, so the second cannot join: it is refused the key until the first expires, then voids the first and takes the key — give each command its own request id. Voids are never deleted and remain invisible to Wow reads and queries ([PostgreSQL](../operate/postgresql), [MongoDB](../operate/mongodb)).
- **Already-held keys stay held.** Re-deciding a command never drops a key the aggregate already owns. If a decision reserves a key the aggregate already holds without releasing it, Wow holds it again for its own commit so a late release from an earlier rename can never free it. That costs three reservation-store calls before commit (vs. one for a free key) plus a read and write by the subscription after commit, so only call `reserve` when the value actually changes.
- **Lost keys are never silently reclaimed.** A commit never takes back a key it finds gone (such as one whose row was changed by hand), because someone may have been told the key is free. The built-in subscription parks the aggregate instead for an operator to decide ([Troubleshooting](../operate/troubleshooting#a-commit-lost-its-reserved-key)).

## Release a key

A value that changes releases its old key. `DecideScope.release(namespace, key)` releases a key the aggregate holds once the events are appended: the release commits with them, and nothing is released when they are not. A rename reserves the new key and releases the old one in one decision:

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#rename -->

```kotlin
suspend fun onCommand(command: RenameBrand, scope: DecideScope): BrandRenamed? {
    if (command.name.trim() == state.name) return null
    take(command.name, scope)
    // A new spelling of the same name keeps its key.
    if (CatalogNames.key(command.name) != CatalogNames.key(state.name)) {
        scope.release(CatalogNames.BRAND_NAMES, CatalogNames.key(state.name))
    }
    return BrandRenamed(command.name.trim())
}
```

The two may be one key: here a new spelling of the same name. The brand compares them, though nothing is lost even when a decision does not. When one decision both reserves and releases a key:

- a key the aggregate held before the decision stays held, whichever of the two is called first;
- a key the decision itself reserved first and released after is given up, as if it had never been reserved. A decision that takes several keys and finds the last one taken can release the earlier ones and still commit an event.

## A deleted aggregate and its keys {#a-deleted-aggregate-and-its-keys}

Deleting an aggregate releases none of its keys, by design. The built-in `DeleteAggregate` changes the aggregate's metadata and nothing else, so an aggregate the built-in `RestoreAggregate` brings back still holds its keys, and no other aggregate took them while it was deleted.

An aggregate whose key should be free while it is deleted gives the key up in a delete command of its own, and takes it back in a restore command of its own. The restore is declared `@OnCommand(onDeleted = true)`, so that a deleted aggregate takes it:

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/ReleasedKeyRestoreSpecTest.kt#article -->

```kotlin
@CreateAggregate
data class PublishArticle(@AggregateId val id: String, val slug: String)

data class RemoveArticle(@AggregateId val id: String)

data class RestoreArticle(@AggregateId val id: String)

data class ArticlePublished(val slug: String)

class ArticleState {
    var slug: String = ""
        private set

    fun onSourcing(event: ArticlePublished) {
        slug = event.slug
    }
}

/**
 * Its own delete and restore are its only ones: the built-in `DeleteAggregate` releases no key, and the built-in
 * `RestoreAggregate` passes through no code of the aggregate, so it would bring the article back without its slug.
 */
@AggregateRoot(lifecycle = [TransferOwner::class, TransferSpace::class])
class Article(private val state: ArticleState) {
    suspend fun onCommand(command: PublishArticle, scope: DecideScope): ArticlePublished {
        take(command.slug, scope)
        return ArticlePublished(command.slug)
    }

    /** Deletes the article and gives its slug up, so that another article may take it. */
    @Suppress("UnusedParameter") // The command names its aggregate alone: its type is what the function handles.
    suspend fun onCommand(command: RemoveArticle, scope: DecideScope): AggregateDeleted {
        scope.release(SLUGS, state.slug)
        return AggregateDeleted()
    }

    /** Restores the article with its slug, or rejects the command when another article took it meanwhile. */
    @OnCommand(onDeleted = true)
    @Suppress("UnusedParameter") // The command names its aggregate alone: its type is what the function handles.
    suspend fun onCommand(command: RestoreArticle, scope: DecideScope): AggregateRestored {
        take(state.slug, scope)
        return AggregateRestored()
    }

    private suspend fun take(slug: String, scope: DecideScope) {
        if (!scope.reserve(SLUGS, slug)) {
            scope.reject(SLUG_TAKEN, "Another article's slug is \"$slug\".")
        }
    }

    companion object {
        const val SLUGS = "article-slugs"
        const val SLUG_TAKEN = "slug-taken"
    }
}
```

- **The delete** releases the slug with the commit of its `AggregateDeleted`, so another article may take the slug once the delete has committed.
- **The restore** reserves the slug again. When the slug is free, it commits `AggregateRestored` with the reservation. When another article took the slug meanwhile, `reserve` answers false and the restore is rejected: that article keeps the slug, and this one stays deleted.
- **A restore of an article that is not deleted** changes nothing: the kernel leaves out an `AggregateRestored` on an aggregate that is not deleted, and a decision left with no event is unchanged ([Aggregates](./aggregates)).
- **No built-in `RestoreAggregate`.** The built-in restore passes through no code of the aggregate, so it would bring the article back without reserving its slug, while another article may hold it, and two live articles would show the same slug. `@AggregateRoot(lifecycle = [...])` lists the built-in lifecycle commands an aggregate takes; the article lists neither `RestoreAggregate` nor `DeleteAggregate`, so its own commands are the only way to delete and restore it.
- **The kernel holds it.** A decision that deletes its aggregate and releases a key, of an aggregate that still takes the built-in `RestoreAggregate`, fails with `wow.command.undeclared-event` and commits nothing: "docs.article handles the built-in RestoreAggregate, which restores it without running its code, so its decision of RemoveArticle may not produce AggregateDeleted while it releases keys of article-slugs: restored, the aggregate would not hold them. Leave RestoreAggregate out of @AggregateRoot(lifecycle) and restore it by a command of its own, @OnCommand(onDeleted = true), that reserves them again; it committed nothing." The aggregate's own specification of its delete command finds it.

The specification, the slug free and the slug taken:

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/ReleasedKeyRestoreSpecTest.kt#restore-spec -->

```kotlin
aggregateSpec(model, id = "article-1") {
    givenCommands(PublishArticle("article-1", "hello-wow"))
    whenCommand(RemoveArticle("article-1")) { expectDeleted() }
    holds(Article.SLUGS, "hello-wow").assert().isFalse()
    fork("the slug is free") {
        whenCommand(RestoreArticle("article-1")) { expectEvents(AggregateRestored()) }
        holds(Article.SLUGS, "hello-wow").assert().isTrue()
        // Restoring an article that is not deleted changes nothing.
        whenCommand(RestoreArticle("article-1")) { expectUnchanged() }
    }
    fork("another article took the slug") {
        givenReservation(Article.SLUGS, "hello-wow")
        whenCommand(RestoreArticle("article-1")) { expectRejected(Article.SLUG_TAKEN) }
    }
}
```

## Move a key to another aggregate {#move-a-key-to-another-aggregate}

A reservation belongs to the aggregate that is deciding, and it commits with that aggregate's events. `reserve` and `release` act for the deciding aggregate alone: a decision releases only a key its aggregate holds, and no decision takes over a key another aggregate holds. **Within one aggregate**, changing the key is one decision: reserve the new key and release the old one, as the rename above does. **Between aggregates**, pick the pattern by what may happen while the holder changes:

| What the change must give | The pattern |
| --- | --- |
| The change may lose to a concurrent request, and for a while no aggregate holds the key | [The handover through a saga](#handover-through-a-saga): the key stays a reservation of the aggregates themselves |
| The key has a holder at every moment, and no other aggregate can take it in between | [The key held as an aggregate of its own](#key-held-as-an-aggregate), a slot: one commit of the slot changes the holder |

Why the holder cannot hand its reservation to another aggregate in its own decision: the key would then be held by an aggregate that never committed for it, so a release of the receiver's, replayed late from its log, could free it, and a receiver that does not exist, is deleted or refuses could never give it back. Making that sound needs the receiver's own commit too, which is the handover again with a new store operation, while the slot already changes the holder in one commit.

### The handover through a saga {#handover-through-a-saga}

The aggregate that wants the key records its request; the saga has the holder give the key up, in a command of the holder whose decision releases it; once that has committed, a command of the requester reserves it. Between the release and the claim another aggregate may take the key, so the claim can be refused, and the saga then withdraws the requester's request. The handover costs commands and events of its own, and the switch is eventually consistent: for a while no aggregate holds the key.

The names `RequestDefault`, `GiveUpDefault`, `ClaimDefault` and `WithdrawDefault` are the example's own commands, "at most one default template per tenant"; the annotations and calls are Wow's:

```mermaid
sequenceDiagram
    participant X as Template X (wants the key)
    participant S as Saga
    participant Y as Template Y (holds the key)
    X->>X: decide function: RequestDefault, no reserve yet
    X-->>S: @OnEvent DefaultRequested
    S->>Y: derived command GiveUpDefault
    Y->>Y: decide function: scope.release(namespace, key)
    Y-->>S: @OnEvent DefaultGivenUp (the key is free once it commits)
    S->>X: derived command ClaimDefault
    alt scope.reserve(namespace, key) is true
        X->>X: DefaultClaimed
    else another aggregate took the key meanwhile
        X-->>S: @OnRejected of ClaimDefault
        S->>X: derived command WithdrawDefault
    end
```

Each arrow out of an aggregate is a commit: its events are the saga's input, and a derived command is decided by its own target, once ([Write a Saga](./sagas)). While the handover runs the key is held by Y until Y's release commits, then by no one until X's claim commits: for that time there is no default, and any other aggregate of the type may take the key, which is why the claim can be refused. When it is, Y has already given the key up, and the key belongs to the aggregate that took it: the saga withdraws X's request and leaves the choice of a new default to a new command. A reader that must see the switch done waits for the claim's commit, not for the first command's.

### The key held as an aggregate of its own {#key-held-as-an-aggregate}

When the key must never be free, make it an aggregate: a **slot** whose id is the key and whose state names the holder. Changing the holder is then one command of the slot, decided on its state and committed once, so there is no moment without a holder and no other aggregate can take the key in between. No reservation is involved: an aggregate's id is unique within its type and tenant, so there is one slot per key. Two choices sent at once are ordered by the slot's version: the later one is decided again on the holder the first set, and replaces it.

For "at most one default template per tenant and kind", the slot's id is the kind (`invoice`), its tenant the templates' tenant, and `ChooseDefaultTemplate` is the one command that changes the holder:

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#slot -->

```kotlin
/** Makes [templateId] the default template of its [kind]: the command goes to the slot whose id is the kind. */
@AllowCreate
data class ChooseDefaultTemplate(@AggregateId val kind: String, val templateId: String)

/** [templateId] is the default template of the slot's kind, in place of [previous] (null when there was none). */
data class DefaultTemplateChosen(val templateId: String, val previous: String?)

class DefaultTemplateState {
    /** The default template of the kind: the truth a query reads. */
    var templateId: String? = null
        private set

    fun onSourcing(event: DefaultTemplateChosen) {
        templateId = event.templateId
    }
}

/** One per tenant and kind: its id is the kind, and its tenant the templates'. */
@AggregateRoot(ownership = Ownership.TENANT)
class DefaultTemplate(private val state: DefaultTemplateState) {
    fun onCommand(command: ChooseDefaultTemplate): DefaultTemplateChosen? =
        if (command.templateId == state.templateId) {
            null
        } else {
            DefaultTemplateChosen(command.templateId, previous = state.templateId)
        }
}
```

The templates follow the slot through a saga: the new default is marked, and the one it replaced unmarked, by commands of their own.

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#saga -->

```kotlin
/** A command of the template aggregate: whether the template is its kind's default, as its own state shows it. */
data class MarkDefault(val isDefault: Boolean)

/** Lets the new default and the one it replaced follow the slot. */
@Saga
class DefaultTemplateSaga {
    @OnEvent
    fun onDefaultTemplateChosen(
        event: StateTypedEvent<DefaultTemplateState, DefaultTemplateChosen>,
    ): List<CommandRequest<MarkDefault>> {
        val tenantId = event.ref.tenantId
        return listOfNotNull(
            MarkDefault(true).toCommandRequest(to = TEMPLATE.ref(tenantId, event.event.templateId)),
            event.event.previous?.let { MarkDefault(false).toCommandRequest(to = TEMPLATE.ref(tenantId, it)) },
        )
    }

    companion object {
        /**
         * The templates' aggregate type. In a service the api's contract names it for the command's class, and
         * `toCommandRequest(templateId)` is enough.
         */
        val TEMPLATE = AggregateType("docs", "template")
    }
}
```

- **The truth is the slot's state.** A query reads a kind's default from the slot, by the kind as its id ([Reading State](./reading-state)), not from the templates' marks, which follow a little later. A command meant for "the default template" reads the slot first.
- **The slot does not see the templates**, as no aggregate sees another: check that the template exists before choosing it, and let the template's own rejection of `MarkDefault` say when it no longer does.
- **The key is an aggregate id**, so it follows the [rules of an aggregate id](../reference/http#aggregate-ids): a key that may hold `/`, `;` or `\`, or run past 256 characters or 512 bytes in UTF-8 (170 characters of Chinese), is encoded or hashed into the id. An id is stored and logged as its text, unlike a reserved key, so a personal value is always hashed into it.

Both are tested as any aggregate and saga are ([Test Domain Code](./testing)):

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#slot-spec -->

```kotlin
aggregateSpec(slot, id = "invoice") {
    given(DefaultTemplateChosen("template-1", previous = null))
    whenCommand(ChooseDefaultTemplate("invoice", "template-2")) {
        expectEvents(DefaultTemplateChosen("template-2", previous = "template-1"))
        expectState { templateId.assert().isEqualTo("template-2") }
    }
    // Choosing the default again changes nothing.
    whenCommand(ChooseDefaultTemplate("invoice", "template-2")) { expectUnchanged() }
}
```

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#saga-spec -->

```kotlin
sagaSpec(sagaBindings) {
    givenAggregate(slot, "invoice", DefaultTemplateChosen("template-1", previous = null))
    whenEvent(DefaultTemplateChosen("template-2", previous = "template-1")) {
        expectCommands(
            DefaultTemplateSaga.TEMPLATE.ref(DEFAULT_TENANT, "template-2") to MarkDefault(true),
            DefaultTemplateSaga.TEMPLATE.ref(DEFAULT_TENANT, "template-1") to MarkDefault(false),
        )
    }
}
```

## A key unique across aggregate types

A key is unique among the aggregates of one type. When a value must be unique across types, such as an email address that users and organizations share, model the uniqueness as an aggregate of its own, as [the slot above](#key-held-as-an-aggregate) is: an aggregate whose id is the key (or one that holds the keys) is claimed by the others through its commands, and its own decisions say who holds each key.

Never make a personal value, such as that email address, the id itself: hash it, and use the hash as the id. Unlike a [reserved key](#what-is-stored-of-a-key), an aggregate id is written as its text in every entry of the log, which is never erased, and in snapshots, URLs and log lines. The same goes for an aggregate that holds the keys: whatever its events say of a key stays in the log.

## Where reservations are kept

An aggregate type's reservations are kept with its log, in the store `wow.aggregates.[<context>.<aggregate>].log.store` names (or the default log store), in a table or collection of their own per type: `wow_reservation__<context>__<aggregate>`. A reservation is therefore as durable as the commit it belongs to. They replace 9.x's `PrepareKey`; migrate-data imports what 9.x confirmed ([Migrate the Data](../migrate/data)).

### What is stored of a key {#what-is-stored-of-a-key}

A key is often an email address or a user name, and the log is never erased. So Wow never stores the text of a key you give `reserve` or `release`. The log's entries and the reservations hold its **digest**: the SHA-256, as 64 lower-case hex digits, of the UTF-8 text

```text
<context>.<aggregate>
<tenant, empty for a key unique across tenants>
<namespace>
<key>
```

its four lines joined by one newline, none at the end. The digest is taken where the decision names the key, so nothing a store, a log line or an answer of the framework holds tells it. What your own events, rejections and logs say of it is yours to decide ([Personal data in events](../operate/security#personal-data-in-events)).

To find who holds a key, compute its digest and look for it in the type's table or collection, `key_digest` in both databases. The key as the decision gave it is what counts, normalized. For the user `alice@example.com` of the tenant `(0)`:

```bash
printf '%s\n%s\n%s\n%s' 'shop.user' '(0)' 'user.email' 'alice@example.com' | shasum -a 256
```

- **A digest is pseudonymous, not anonymous.** Nobody can read a key from the table any more, but whoever can read the store and guesses a value can confirm it. It is still personal data in law: protect the store as before.
- **One value gives different digests** in two tenants, namespaces, aggregate types or services, so digests do not tie a person's keys together across them.
- **There is no secret in it.** A secret salt that was lost would lose the uniqueness of every key, and it could never be changed.

## Test it

`aggregateSpec` runs reservations against an in-memory store. `givenReservation` reserves a key for another aggregate first, so a test can check that the command is rejected when the key is taken, and `holds(namespace, key)` says whether the aggregate under test holds a key: [Test Domain Code](./testing).
