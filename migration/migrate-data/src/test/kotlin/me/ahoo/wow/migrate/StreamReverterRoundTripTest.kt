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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.random.Random

/**
 * [StreamReverter] against the conversion it reads backwards, [StreamConverter]: a stream goes back only as one that
 * converts into it again, and each stream the conversion writes goes back.
 */
internal class StreamReverterRoundTripTest : TagsMigrationFixtures() {
    private val base = streams.last()

    private fun converter(plan: MigrationPlan) = StreamConverter(plan) { NineXExample.IMPORTED_AT }

    /** Reverts by [plan] for a 9.x store that holds the events named in [revisions] at those of each. */
    private fun reverter(plan: MigrationPlan, revisions: Map<String, List<String>> = emptyMap()) =
        StreamReverter(plan) { _, name -> revisions[name].orEmpty() }

    /** [stream] as the 9.x store gives it back once the export wrote it. */
    private fun stored(stream: NineXStream): NineXStream =
        stream.copy(events = stream.events.map { it.copy(body = NineXBson.toNode(NineXBson.bsonOf(it.body))) })

    private fun objectOf(fields: Map<String, String>): String =
        fields.entries.joinToString(",", "{", "}") { (name, value) -> "\"$name\":$value" }

    /** Every way to rename some of [from] one to one to [free]. */
    private fun renames(from: List<String>, free: List<String>): List<Map<String, String>> {
        if (from.isEmpty()) {
            return listOf(emptyMap())
        }
        val rest = from.drop(1)
        return renames(rest, free) +
            free.flatMap { to -> renames(rest, free - to).map { it + (from.first() to to) } }
    }

    @Test
    fun `an event goes back exactly when the conversion writes it, by every one to one rename of four fields`() {
        val names = listOf("a", "b", "c", "d")
        val payloads = names.fold(listOf(emptySet<String>())) { sets, name -> sets + sets.map { it + name } }
        val renames = renames(names, names)
        renames.size.assert().isEqualTo(209)
        var accepted = 0
        var refused = 0
        renames.forEach { fields ->
            val plan = MigrationPlan(
                map { copy(events = events.map { if (it.from == PAID) it.copy(fields = fields) else it }) },
                manifest,
            )
            val converter = converter(plan)
            val reverter = reverter(plan)
            val written = payloads.map { payload ->
                NineXEvent("e-1", PAID, NineXStream.DEFAULT_REVISION, json(objectOf(payload.associateWith { "1" })))
            }.filter { converter.takes(it) }.map { event ->
                payloadOf(converter, base.copy(events = listOf(event))).propertyNames().toSet()
            }.toSet()
            payloads.forEach { payload ->
                val body = objectOf(payload.associateWith { "\"$it-value\"" })
                val paid = EventRecord("example.order.OrderPaid", 1, body)
                val record = converter.convert(base).copyWith(events = listOf(paid))
                val problems = reverter.problemsOf(record)
                problems.isEmpty().assert().describedAs("$body by $fields: $problems").isEqualTo(payload in written)
                if (problems.isEmpty()) {
                    accepted++
                    converter.convert(
                        reverter.revert(record)
                    ).copyWith(appendId = record.appendId).assert().describedAs("$body by $fields").isEqualTo(record)
                } else {
                    refused++
                }
            }
        }
        accepted.assert().isGreaterThan(renames.size)
        refused.assert().isGreaterThan(renames.size)
    }

    @Test
    fun `every stream the conversion writes should go back and convert into the same stream`() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val plan = MigrationPlan(randomMap(random, ambiguous = false), manifest)
            val converter = converter(plan)
            val events = (1..random.nextInt(1, 5)).map { position ->
                generateSequence { nineXEvent(random, position) }.first { converter.takes(it) }
            }
            val record = converter.convert(base.copy(events = events))
            // The 9.x store holds the stream it was imported from, among others.
            val held = randomRevisions(random).mapValues { (name, revisions) ->
                revisions + events.filter { it.name == name }.map { it.revision }
            }
            val reverter = reverter(plan, held)
            reverter.problemsOf(record).assert().describedAs("seed $seed").isEmpty()
            converter.convert(stored(reverter.revert(record))).copyWith(appendId = record.appendId)
                .assert().describedAs("seed $seed").isEqualTo(record)
        }
    }

    @Test
    fun `a stream V10 wrote should go back only as one that converts into it`() {
        var accepted = 0
        val refused = HashMap<String, Int>()
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val plan = MigrationPlan(randomMap(random, ambiguous = true), manifest)
            val converter = converter(plan)
            val reverter = reverter(plan, randomRevisions(random))
            val events = (1..random.nextInt(1, 4)).flatMap { v10Events(random, plan.of(order)) }
            val record = converter.convert(base).copyWith(events = events)
            val problems = reverter.problemsOf(record)
            REFUSALS.filter { refusal -> problems.any { refusal in it } }.forEach { refused.merge(it, 1, Int::plus) }
            if (problems.isEmpty()) {
                accepted++
                val back = converter.convert(stored(reverter.revert(record))).events
                back.map { Triple(it.name, it.revision, json(it.body)) }.assert().describedAs("seed $seed")
                    .isEqualTo(events.map { Triple(it.name, it.revision, json(it.body)) })
            }
        }
        // Neither every stream nor none, and some for each reason: the seeds are fixed, so this holds on every run or
        // on none.
        accepted.assert().isBetween(SEEDS / 20, SEEDS * 19 / 20)
        refused.keys.assert().isEqualTo(REFUSALS.toSet())
    }

    /** Every pair of [values] under [names], a null one left out, each as a JSON object. */
    private fun pairsOf(names: Pair<String, String>, values: List<String?>): List<String> = values.flatMap { first ->
        values.map { second ->
            val fields = listOf(names.first to first, names.second to second)
            objectOf(fields.mapNotNull { (name, value) -> value?.let { name to it } }.toMap())
        }
    }

    /** No list, and those of none, one and two of [values], the two the same or not. */
    private fun lists(values: List<String>): List<String?> =
        listOf(null, "[]") + values.map { "[$it]" } + values.flatMap { a -> values.map { "[$a,$it]" } }

    @Test
    fun `the access attributes of a tags event go back exactly when the conversion writes them`() {
        val plan = MigrationPlan(map(), manifest)
        val converter = converter(plan)
        val reverter = reverter(plan)
        // Of texts, as 9.x's tags hold them, then of any JSON, as V10 may.
        val texts = listOf("\"a\"", "\"b\"", "\"\"")
        val scalars = texts + listOf("null", "1", "true", "{}")
        val written = pairsOf("region" to "team", lists(texts)).map { tags ->
            NineXEvent("e-1", MapDrafter.TAGS_EVENT, NineXStream.DEFAULT_REVISION, json("""{"tags":$tags}"""))
        }.filter { converter.takes(it) }.map { payloadOf(converter, base.copy(events = listOf(it))) }.toSet()
        val template = converter.convert(base)
        var accepted = 0
        pairsOf("region" to "teams", scalars + lists(scalars)).forEach { body ->
            val record = template.copyWith(events = listOf(EventRecord("example.order.OrderTagged", 1, body)))
            val problems = reverter.problemsOf(record)
            problems.isEmpty().assert().describedAs("$body: $problems").isEqualTo(json(body) in written)
            if (problems.isEmpty()) {
                accepted++
                val back = converter.convert(stored(reverter.revert(record))).events.single()
                json(back.body).assert().describedAs(body).isEqualTo(json(body))
            }
        }
        // A region of none or one text, by teams of none, one, or two that differ.
        accepted.assert().isEqualTo(written.size).isEqualTo(4 * (1 + 3 + 6))
    }

    private fun StreamConverter.takes(event: NineXEvent): Boolean = try {
        convert(base.copy(events = listOf(event)))
        true
    } catch (refused: MigrationException) {
        false
    }

    /**
     * The example's map with its tags event, every event but the first two renaming fields at random, one composing a
     * deletion and one a transfer to the owner its field [OWNER] names. [ambiguous] allows renames that cannot be read
     * back unambiguously (renaming the tags event's `tags` field, or renaming another field onto an unrenamed [OWNER]
     * that `lifecycle.fields` still reads from 9.x). Some map one of their [REVISIONS] apart, to an event of its own or,
     * when [ambiguous], maybe to the same one with other renames.
     */
    private fun randomMap(random: Random, ambiguous: Boolean): MigrationMap = map {
        val renamed = randomlyRenamed(random, ambiguous)
        val apart = randomlyRenamed(random, ambiguous).filter { it.from in EVENTS && random.nextBoolean() }.map {
            val same = ambiguous && random.nextBoolean()
            it.copy(fromRevision = REVISIONS.random(random), to = if (same) it.to else "${it.to}Apart")
        }
        copy(events = renamed + apart)
    }

    private fun AggregateMapping.randomlyRenamed(random: Random, ambiguous: Boolean): List<EventMapping> =
        events.map { mapping ->
            val fields = FIELDS.shuffled(random).take(random.nextInt(FIELDS.size + 1))
                .zip(FIELDS.shuffled(random)).toMap()
            when (mapping.from) {
                PAID -> mapping.copy(fields = fields)
                SHIPPED -> mapping.copy(fields = fields, lifecycle = LifecycleMapping(Lifecycle.AGGREGATE_DELETED))
                RECEIVED -> mapping.copy(
                    fields = if (ambiguous || OWNER in fields) fields else fields.filterValues { it != OWNER },
                    lifecycle = LifecycleMapping(Lifecycle.OWNER_TRANSFERRED, mapOf(OWNER to "ownerId")),
                )
                MapDrafter.TAGS_EVENT -> mapping.copy(fields = if (ambiguous) fields else fields - TAGS)
                else -> mapping
            }
        }

    /** The revisions a 9.x store holds each of [EVENTS] at: any of [REVISIONS], or none. */
    private fun randomRevisions(random: Random): Map<String, List<String>> =
        EVENTS.associateWith { REVISIONS.filter { random.nextInt(3) == 0 } }

    private fun nineXEvent(random: Random, position: Int): NineXEvent {
        val name = EVENTS.random(random)
        val fields = randomFields(random) + when (name) {
            RECEIVED -> mapOf(OWNER to "\"customer-${random.nextInt(9)}\"")
            MapDrafter.TAGS_EVENT -> mapOf(
                TAGS to objectOf(
                    mapOf("region" to """["east"]""", "team" to """["b","a"]""").filterKeys { random.nextBoolean() },
                ),
            )
            else -> emptyMap()
        }
        return NineXEvent("e-$position", name, REVISIONS.random(random), json(objectOf(fields)))
    }

    /**
     * The access attributes of an event V10 may write as the tags event, as JSON: mostly as the conversion writes them,
     * else one left out, one of another type, or a list that holds a value twice or a null.
     */
    private fun randomAttributes(random: Random): Map<String, String> {
        val regions = List(4) { listOf("null", "\"east\"") }.flatten() + listOf(null, "7", """["east"]""")
        val teams = List(4) { listOf("[]", """["b","a"]""") }.flatten() +
            listOf(null, "null", "\"a\"", """["a","a"]""", """["a",null]""", "[7]", """{"a":1}""")
        return listOf("region" to regions, "teams" to teams)
            .mapNotNull { (name, values) -> values.random(random)?.let { name to it } }.toMap()
    }

    /** An event V10 may write by [aggregate]'s map, mostly with the lifecycle event its mapping composes with it. */
    private fun v10Events(random: Random, aggregate: AggregatePlan): List<EventRecord> {
        val name = EVENTS.random(random)
        val mapping = aggregate.mapping.events.filter { it.from == name }.random(random)
        val owner = "\"customer-${random.nextInt(9)}\""
        val fields = randomFields(random) + when (mapping.from) {
            RECEIVED -> mapOf((mapping.fields[OWNER] ?: OWNER) to owner)
            MapDrafter.TAGS_EVENT -> randomAttributes(random)
            else -> emptyMap()
        }
        val body = if (mapping.tags && random.nextInt(10) == 0) "[1]" else objectOf(fields)
        val event = EventRecord(aggregate.fullName(mapping.to!!), mapping.toRevision, body)
        val composed = mapping.lifecycle?.takeIf { random.nextInt(10) > 0 }?.let { lifecycle ->
            EventRecord(lifecycle.to, 1, if (lifecycle.fields.isEmpty()) "{}" else objectOf(mapOf("ownerId" to owner)))
        }
        return listOfNotNull(event, composed)
    }

    /** Some of [FIELDS], in any order, each with a value as JSON. */
    private fun randomFields(random: Random): Map<String, String> =
        FIELDS.shuffled(random).take(random.nextInt(FIELDS.size)).associateWith {
            when (random.nextInt(7)) {
                0 -> "${random.nextInt(-100, 100)}"
                1 -> "${Int.MAX_VALUE + random.nextLong(1, 1_000_000)}"
                2 -> BigDecimal.valueOf(random.nextLong(-1_000_000, 1_000_000), random.nextInt(1, 6)).toPlainString()
                3 -> "\"text-${random.nextInt(100)}\""
                4 -> "null"
                5 -> "[true,\"x\",0.10]"
                else -> """{"a":${random.nextInt(10)},"tags":1.50}"""
            }
        }

    private companion object {
        const val PAID = "order_paid"
        const val SHIPPED = "order_shipped"
        const val RECEIVED = "order_received"
        val EVENTS = listOf(PAID, SHIPPED, RECEIVED, MapDrafter.TAGS_EVENT)

        /** The revisions 9.x wrote them at, its default among them. */
        val REVISIONS = listOf(NineXStream.DEFAULT_REVISION, "0.0.2", "0.0.10")

        /** Every reason an event is refused for, but its decimals, which none here has. */
        val REFUSALS = listOf(
            "has no 9.x event in the map",
            "has no 9.x revision of",
            "has a non-object payload",
            "does not hold the access attribute region",
            "does not hold the access attribute teams",
            " is its field ",
            "where the event's tags go",
            "right after it",
        )

        /** The field a transfer's new owner comes from. */
        const val OWNER = "a"

        /** Few names, so that renames chain, swap and collide, the tags' own among them. */
        val FIELDS = listOf(OWNER, "b", "c", TAGS)

        /** Each case is of a fixed seed, which a failure names. */
        const val SEEDS = 500
    }
}
