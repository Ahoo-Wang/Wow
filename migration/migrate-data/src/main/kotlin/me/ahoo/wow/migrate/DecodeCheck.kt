/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.migrate

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.UnreadField
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.EventRecord
import tools.jackson.core.JacksonException
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One 9.x event the V10 model does not read: its 9.x [type], in [stream], as the V10 [event] it is imported as, and
 * the [reason] the model gives. A stream the import could not take, as it does not convert, has no [type] or [event].
 */
internal data class DecodeFailure(
    val type: NineXEventType?,
    val stream: String,
    val event: String?,
    val reason: String,
) {
    fun render(): String = if (type == null) {
        "PROBLEM $stream does not convert: $reason"
    } else {
        "PROBLEM decode: the 9.x event $type of $stream, read as $event: $reason"
    }
}

/**
 * The fields that no class of the V10 model reads of the events of one 9.x type, each as its class's full name and its own
 * (`shop.Item.gift`), sorted: the first [MAX_NAMES], and whether there are more, as of a class that has the keys of a map
 * as its fields.
 *
 * Separates current-revision domain events ([hasCurrent]), older-revision `@Upgrade` leftovers ([hasUpgraded]), and
 * direct mappings to Wow's own lifecycle events ([hasLifecycle]) so each reports its true runtime consequence and remedy.
 */
internal class UnreadFields(private val hasAccess: Boolean = false) {
    private val current = BoundedNames()
    private val upgraded = BoundedNames()
    private val lifecycle = BoundedNames()
    private var lifecycleEvent: String? = null

    val hasCurrent: Boolean get() = current.isNotEmpty()
    val hasUpgraded: Boolean get() = upgraded.isNotEmpty()
    val hasLifecycle: Boolean get() = lifecycle.isNotEmpty()

    /** These with [fields] from [recordName] ([isUpgraded] when older than its model revision); single-threaded per key. */
    fun plus(fields: Set<UnreadField>, recordName: String, isUpgraded: Boolean): UnreadFields = apply {
        fields.forEach { field ->
            val name = "${field.owner.name}.${field.name}"
            when {
                field.owner in Lifecycle.EVENTS.values -> {
                    lifecycle.add(name)
                    if (lifecycleEvent == null) lifecycleEvent = recordName
                }
                isUpgraded -> upgraded.add(name)
                else -> current.add(name)
            }
        }
    }

    /** One `PROBLEM decode:` line per non-empty category; the names a class has to say something of, never a value. */
    fun render(type: NineXEventType): String = buildList {
        val accessClause = if (hasAccess) " and withhold @Access attribute derivation" else ""
        if (current.isNotEmpty()) {
            add(
                "PROBLEM decode: no class of the V10 model reads these fields of the 9.x event $type: " +
                    "${current.render()}. The import stores them whole, but unread fields leave snapshot tables " +
                    "rebuilding (Wow-Freshness: rebuilding)$accessClause until resolved. Before the import, give " +
                    "each a property that reads it, or name it in @JsonIgnoreProperties on its class.",
            )
        }
        if (upgraded.isNotEmpty()) {
            add(
                "PROBLEM decode: no class of the V10 model reads these fields left over by @Upgrade for the 9.x " +
                    "event $type: ${upgraded.render()}. The import stores them whole, and although snapshots count " +
                    "as complete, every read silently drops their values. Before the import, remove each in " +
                    "@Upgrade, give its class a property that reads it, or name it in @JsonIgnoreProperties on its class.",
            )
        }
        if (lifecycle.isNotEmpty()) {
            val target = lifecycleEvent ?: Lifecycle.AGGREGATE_DELETED
            add(
                "PROBLEM decode: Wow's lifecycle event $target reads none of these fields of the 9.x event $type: " +
                    "${lifecycle.render()}. The import stores them whole, but unread fields leave snapshot tables " +
                    "rebuilding (Wow-Freshness: rebuilding)$accessClause until resolved. Because $target is Wow's " +
                    "own lifecycle class, map the 9.x event to a V10 domain event class (reading the fields or naming " +
                    "them in @JsonIgnoreProperties) composed with ${lifecycleSnippet(target)}, and remove any extra " +
                    "entries from lifecycle.fields.",
            )
        }
    }.joinToString("\n")

    private class BoundedNames {
        private val names = TreeSet<String>()
        private var more = false

        fun isNotEmpty(): Boolean = names.isNotEmpty()

        fun add(name: String) {
            names += name
            if (names.size > MAX_NAMES) {
                names.pollLast()
                more = true
            }
        }

        fun render(): String = "${names.joinToString()}${if (more) " and more" else ""}"
    }

    private companion object {
        const val MAX_NAMES = 128

        fun lifecycleSnippet(target: String): String {
            val required = LifecycleMapping.REQUIRED[target].orEmpty()
            return if (required.isEmpty()) {
                """"lifecycle": { "to": "$target" }"""
            } else {
                val fields = required.sorted().joinToString { """"<9.x field>": "$it"""" }
                """"lifecycle": { "to": "$target", "fields": { $fields } }"""
            }
        }
    }
}

/**
 * The decoding of the events of one 9.x [aggregate] ([DecodeCheck]): the [streams] and [events] it read, how many
 * events of each 9.x type [failed], and the fields of each that are [unread], with the [unconverted] streams; not
 * [decoded] when it converted them alone.
 */
internal data class DecodeReport(
    val aggregate: NineXAggregate,
    val streams: Long,
    val events: Long,
    val failed: Map<NineXEventType, Long>,
    val unconverted: Long,
    val decoded: Boolean = true,
    val unread: Map<NineXEventType, UnreadFields> = emptyMap(),
) {
    /** Whether every stream converts and every event reads, each of its fields by a class or given up by name. */
    val passed: Boolean get() = failed.isEmpty() && unconverted == 0L && unread.isEmpty()

    fun render(): String = if (decoded) {
        renderDecoded()
    } else {
        "$aggregate converted: $streams streams, " +
            if (passed) "every one converts" else "$unconverted do not convert"
    }

    private fun renderDecoded(): String = buildString {
        append("$aggregate decoded: $streams streams, $events events")
        if (passed) {
            append(", every one read")
        } else {
            append(", ${failed.values.sum()} events do not read")
            failed.entries.sortedBy { it.key.toString() }.forEach { (type, count) -> append("; $type: $count") }
            if (unconverted > 0) {
                append("; $unconverted streams do not convert")
            }
            if (unread.isNotEmpty()) {
                append("; ${unread.size} event types hold unread fields")
            }
        }
        unread.entries.sortedBy { it.key.toString() }.forEach { (type, fields) -> append("\n${fields.render(type)}") }
    }
}

/**
 * Reads every 9.x event of an aggregate the map imports as its V10 model reads it (`check --decode`): each stream
 * converted as the import converts it ([StreamConverter.converted]), then each of its V10 records decoded by the
 * aggregate's model, through its upgrades, as the service decodes it when it loads the aggregate
 * ([EventCodec.unreadFields]). It writes nothing.
 *
 * Without [models] it converts alone: what `check`, and `import` before an aggregate's first stream, ask of the streams.
 * No query of MongoDB's finds what the conversion refuses, such as a text at any depth of a payload that PostgreSQL does
 * not keep ([MigrationPlan.keepsNul]), so the check reads them all.
 *
 * Every event that does not read is [report]ed as it is found, by its 9.x type, its stream and the model's reason, as
 * is a stream that does not convert, or the store holds without a field the import needs or with one that is no text,
 * and the walk goes on, so one pass lists all of them: the models' Kotlin module refuses some shapes 9.x events
 * stored, such as a null element of a list of non-null strings, and each type that fails needs an `@Upgrade` that
 * cleans its old shape.
 *
 * The fields of the events that read which no class of the model does ([UnreadFields]) are listed by 9.x type once all are
 * read, what an upgrade leaves over among them, and fail the check too: the import stores the payload whole, while
 * current-revision unread fields leave snapshot tables rebuilding (and withhold `@Access` derivation when declared),
 * `@Upgrade` leftovers are silently dropped on read while snapshots count as complete, and extra fields mapped directly
 * to a `wow.lifecycle.*` event require mapping to a V10 domain event composed with `lifecycle`. A field its class
 * names in `@JsonIgnoreProperties` is not listed. Two kinds are missed, as Jackson tells of neither: a value 9.x stored of a
 * property the V10 class computes, and a field beside an `@JsonUnwrapped` member of a class read through its constructor.
 *
 * Instances are walked as the import walks them, in [ImportOptions.readParallelism] ranges of ids and
 * [ImportOptions.concurrency] at a time; an instance the map excludes ([MigrationPlan.excludes]) is passed over. It records no position: once [running] says the stop signal came, it stops
 * after its page ([stopIfAsked]), and the next check reads them from the first.
 */
internal class DecodeCheck(
    private val source: NineXEventSource,
    private val plan: MigrationPlan,
    private val models: MigrationModels?,
    private val options: ImportOptions = ImportOptions(),
    private val report: (DecodeFailure) -> Unit = {},
    private val codec: EventCodec = EventCodec(),
    private val running: () -> Boolean = { true },
) {
    private val converter = StreamConverter(plan)

    /** Decodes every event of [aggregate]'s instances, reporting each that does not read. */
    suspend fun check(aggregate: NineXAggregate): DecodeReport {
        val model = models?.of(plan.of(aggregate))
        val stats = Stats()
        val permits = Semaphore(options.concurrency)
        val bounds = blocking { source.idBoundaries(aggregate, options.readParallelism) }
        coroutineScope {
            IdRange.split(bounds).forEach { launch { checkRange(aggregate, model, it, permits, stats) } }
        }
        return DecodeReport(
            aggregate,
            stats.streams.get(),
            stats.events.get(),
            stats.failed.toMap(),
            stats.unconverted.get(),
            decoded = model != null,
            unread = stats.unread.toMap(),
        )
    }

    /** Decodes the instances of [range], a page at a time; [permits] bound them with every other range's. */
    private suspend fun checkRange(
        aggregate: NineXAggregate,
        model: AggregateModel<Any>?,
        range: IdRange,
        permits: Semaphore,
        stats: Stats,
    ) {
        var after: NineXAggregateId? = null
        while (true) {
            val page = blocking { source.page(aggregate, range, after, options) }
            if (page.isEmpty()) {
                return
            }
            coroutineScope {
                page.filterNot { plan.excludes(aggregate, it.id.id) }
                    .map { async { permits.withPermit { decodeInstance(aggregate, model, it, stats) } } }
                    .awaitAll()
            }
            after = page.last().id
            stopIfAsked(running) {
                "$aggregate's 9.x streams checked up to $after (each range up to its own page): a check records " +
                    "nothing, so the next one, and the next import that has not begun, checks them again from the first"
            }
        }
    }

    /** Decodes [instance] as its page read it, then the rest of its streams when the page read it in part. */
    private suspend fun decodeInstance(
        aggregate: NineXAggregate,
        model: AggregateModel<Any>?,
        instance: NineXInstance,
        stats: Stats,
    ) {
        instance.streams.forEach { decodeStream(model, it, stats) }
        if (!instance.complete) {
            decodeInstance(aggregate, model, instance.id, (instance.streams.lastOrNull()?.version ?: 0) + 1, stats)
        }
    }

    private suspend fun decodeInstance(
        aggregate: NineXAggregate,
        model: AggregateModel<Any>?,
        id: NineXAggregateId,
        fromVersion: Int,
        stats: Stats,
    ) {
        var next = fromVersion
        while (true) {
            val batch = try {
                blocking { source.streams(aggregate, id, next, options.streamBatch) }
            } catch (unreadable: MigrationException) {
                // A stream that does not parse: the instance's later ones are not read.
                stats.unconverted.incrementAndGet()
                report(DecodeFailure(null, "the 9.x streams of $aggregate/$id from v$next", null, reasonOf(unreadable)))
                return
            }
            if (batch.isEmpty()) {
                return
            }
            batch.forEach { decodeStream(model, it, stats) }
            next = batch.last().version + 1
        }
    }

    private fun decodeStream(model: AggregateModel<Any>?, stream: NineXStream, stats: Stats) {
        stats.streams.incrementAndGet()
        val events = try {
            converter.converted(stream).second
        } catch (unconverted: MigrationException) {
            stats.unconverted.incrementAndGet()
            val subject = converter.subjectOf(stream)
            report(DecodeFailure(null, subject, null, reasonOf(unconverted).removePrefix("$subject: ")))
            return
        }
        stats.events.addAndGet(events.size.toLong())
        if (model == null) {
            return
        }
        events.forEach { (event, records) ->
            val type = NineXEventType(event.name, event.revision)
            val unreadable = records.mapNotNull { record ->
                failureOf(model, type, record, stats)?.let { record to it }
            }
            if (unreadable.isNotEmpty()) {
                stats.failed.merge(type, 1, Long::plus)
            }
            unreadable.forEach { (record, failure) ->
                val readAs = "${record.name} revision ${record.revision}"
                report(DecodeFailure(type, converter.subjectOf(stream), readAs, reasonOf(failure)))
            }
        }
    }

    /**
     * What [model] throws reading [record], an upgrade that refuses it among them, as the kernel catches it; null when it
     * reads, and [stats] then has the fields of the 9.x [type] that it reads into no class.
     */
    private fun failureOf(
        model: AggregateModel<Any>,
        type: NineXEventType,
        record: EventRecord,
        stats: Stats,
    ): RuntimeException? = try {
        val unread = codec.unreadFields(model, record)
        if (unread.isNotEmpty()) {
            val isUpgraded = model.findEventType(record.name)?.let { record.revision < it.revision } == true
            val hasAccess = model.accessAttributes.isNotEmpty()
            stats.unread.compute(type) { _, held ->
                (held ?: UnreadFields(hasAccess)).plus(unread, record.name, isUpgraded)
            }
        }
        null
    } catch (@Suppress("TooGenericExceptionCaught") unreadable: RuntimeException) {
        unreadable
    }

    private class Stats {
        val streams = AtomicLong()
        val events = AtomicLong()
        val unconverted = AtomicLong()
        val failed = ConcurrentHashMap<NineXEventType, Long>()
        val unread = ConcurrentHashMap<NineXEventType, UnreadFields>()
    }
}

/**
 * Why [failure] happened, on one line: when Jackson failed to decode a document (directly or as a cause), described
 * through [FailureReasons] (path and expected type, never a value from the event); otherwise its message's first line,
 * or the failure's class when it has no message.
 */
internal fun reasonOf(failure: Throwable): String {
    if (failure is UnreadableEventException) {
        return checkNotNull(failure.message)
    }
    if (causesOf(failure).any { it is JacksonException }) {
        return FailureReasons.DEFAULT.reasonOf(failure)
    }
    return failure.message?.lineSequence()?.first() ?: failure.javaClass.name
}
