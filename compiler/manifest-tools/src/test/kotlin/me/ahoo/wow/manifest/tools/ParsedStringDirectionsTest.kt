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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.net.URI
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * A string's parsed class ([WireTypes.parsedOf]) compared in every direction (#9834): what is read (a command's body,
 * a route's request, a stored record) must take what the old class took, and what is written (a state, an event to
 * its readers, a route's response) must be what the old readers' class takes.
 */
class ParsedStringDirectionsTest {
    private companion object {
        const val ADD = "shop.AddItem"
        const val STATE = "shop.CartState"
        const val EVENT = "shop.ItemAdded"
        const val ZONE = "java.time.ZoneId"
        const val OFFSET = "java.time.ZoneOffset"
        const val LOCAL = "java.time.LocalDateTime"
    }

    private fun text(type: String? = null, format: String? = null): Map<String, Any?> =
        listOfNotNull("type" to "string", type?.let { CLASS_KEYWORD to it }, format?.let { "format" to it }).toMap()

    /** [BASELINE] whose route `summary` takes ([input]) or answers a required `value` of [value]. */
    private fun routed(value: Map<String, Any?>, input: Boolean): Manifest {
        val shape = mapOf("type" to "object", "properties" to mapOf("value" to value), "required" to listOf("value"))
        val route = ServiceRouteManifest(
            name = "summary",
            route = RouteManifest("POST", "/shop/summaries"),
            request = shape.takeIf { input },
            response = shape.takeUnless { input },
        )
        return BASELINE.context { it.copyWith(routes = listOf(route)) }
    }

    /** [BASELINE] whose `AddItem` body's `productId` and cart state's `at` are [value]. */
    private fun defined(value: Map<String, Any?>): Manifest = BASELINE.copyWith(
        defs = BASELINE.defs +
            (ADD to (schema("productId" to value, required = listOf("productId")) + (CLASS_KEYWORD to ADD))) +
            (STATE to (schema("at" to value, required = listOf("at")) + (CLASS_KEYWORD to STATE))),
    )

    /** [BASELINE] whose `ItemAdded` event's `productId` is [value]. */
    private fun evented(value: Map<String, Any?>): Manifest = BASELINE.copyWith(
        defs = BASELINE.defs +
            (EVENT to (schema("productId" to value, required = listOf("productId")) + (CLASS_KEYWORD to EVENT))),
    )

    private fun breaking(before: Manifest, after: Manifest): List<String> =
        ManifestCompatibility.compare(before, after).breaking.map { it.toString() }

    @Test
    fun `a request or a command body read into a class that does not take what was sent is breaking`() {
        breaking(
            routed(text("java.time.OffsetDateTime", "date-time"), true),
            routed(text("java.time.LocalDateTime"), true),
        ).assert().anySatisfy { it.assert().contains("read as java.time.LocalDateTime, where java.time.") }
        breaking(routed(text(), true), routed(text("java.util.Currency"), true)).assert()
            .anySatisfy { it.assert().contains("read as java.util.Currency, where a string was sent") }
        breaking(defined(text()), defined(text("java.time.ZoneId"))).assert()
            .anySatisfy { it.assert().contains("productId", "read as java.time.ZoneId, where a string was sent") }
    }

    @Test
    fun `a response or a state written from another class than its readers read is breaking`() {
        breaking(routed(text("java.time.LocalDateTime"), false), routed(text(), false)).assert().anySatisfy {
            it.assert().contains("written from a string, where its readers read java.time.LocalDateTime")
        }
        breaking(defined(text("java.time.LocalDateTime")), defined(text())).assert().anySatisfy {
            it.assert().contains("state", "written from a string, where its readers read java.time.LocalDateTime")
        }
    }

    @Test
    fun `a class that takes any text, and the same class, are no break`() {
        // The same parsed class with its format changed is the format rule's, not this one's.
        listOf(true, false).forEach { input ->
            ManifestCompatibility.compare(routed(text(LOCAL), input), routed(text(LOCAL, "date-time"), input)).changes
                .map { it.toString() }.assert().noneSatisfy { it.assert().contains("read as", "written from") }
        }
        breaking(routed(text("java.time.LocalDateTime"), true), routed(text(), true)).assert().isEmpty()
        breaking(routed(text(), false), routed(text("java.time.LocalDateTime"), false)).assert().isEmpty()
        breaking(routed(text("java.util.Locale"), true), routed(text("java.util.Locale"), true)).assert().isEmpty()
    }

    @Test
    fun `an event's readers, a nullable field and a character are held too`() {
        breaking(evented(text(LOCAL)), evented(text())).assert().anySatisfy {
            it.assert().contains("events[ItemAdded]", "written from a string, where its readers read $LOCAL")
        }
        val nullable = { type: String? -> text(type) + ("type" to listOf("string", "null")) }
        breaking(routed(nullable(LOCAL), false), routed(nullable(null), false)).assert()
            .anySatisfy { it.assert().contains("where its readers read $LOCAL") }
        breaking(routed(text(), true), routed(text("java.lang.Character"), true)).assert()
            .anySatisfy { it.assert().contains("read as java.lang.Character, where a string was sent") }
    }

    @Test
    fun `a class that reads what the other writes is no break, the other way it is`() {
        breaking(routed(text(OFFSET), true), routed(text(ZONE), true)).assert().isEmpty()
        breaking(routed(text(ZONE), true), routed(text(OFFSET), true)).assert()
            .anySatisfy { it.assert().contains("read as $OFFSET, where $ZONE was sent") }
        breaking(routed(text(ZONE), false), routed(text(OFFSET), false)).assert().isEmpty()
        breaking(routed(text(OFFSET), false), routed(text(ZONE), false)).assert()
            .anySatisfy { it.assert().contains("written from $ZONE, where its readers read $OFFSET") }
    }

    @Test
    fun `an enumeration's constants decide, not its class, and a format is the format rule's`() {
        val days = listOf("MONDAY", "TUESDAY")
        breaking(
            routed(text("com.example.Day") + ("enum" to days), true),
            routed(text("java.time.DayOfWeek") + ("enum" to days), true),
        ).assert().isEmpty()
        breaking(
            routed(text("java.time.DayOfWeek") + ("enum" to days), false),
            routed(text("com.example.Day") + ("enum" to days), false),
        ).assert().isEmpty()
        breaking(routed(text(), true), routed(text("java.time.OffsetDateTime", "date-time"), true)).assert()
            .noneSatisfy { it.assert().contains("read as") }
        breaking(routed(text("java.time.OffsetDateTime", "date-time"), false), routed(text(), false)).assert()
            .noneSatisfy { it.assert().contains("written from") }
    }

    @Test
    fun `listed constants read by a class that does not take each of them stay refused`() {
        val ccy = text("com.example.Ccy") + ("enum" to listOf("USD", "EUR", "RMB"))
        breaking(routed(ccy, true), routed(text("java.util.Currency"), true)).assert()
            .anySatisfy { it.assert().contains("read as java.util.Currency, where a string was sent") }
        ManifestCompatibility.compare(evented(ccy), evented(text("java.util.Currency"))).unreadable.assert()
            .anySatisfy { it.toString().assert().contains("read as java.util.Currency, where a string was written") }
        breaking(routed(text(ZONE), false), routed(text("com.example.Region") + ("enum" to listOf("ASIA")), false))
            .assert().anySatisfy { it.assert().contains("written from a string, where its readers read $ZONE") }
    }

    @Test
    fun `same-format string classes that do not read each other break inputs, outputs and stored events`() {
        val localTime = text("java.time.LocalTime", "time")
        val offsetTime = text(format = "time")
        val duration = text(format = "duration")
        val period = text("java.time.Period", "duration")
        val uri = text(format = "uri")
        val url = text("java.net.URL", "uri")
        listOf(
            Triple(localTime, offsetTime, "java.time.LocalTime" to "java.time.OffsetTime"),
            Triple(offsetTime, localTime, "java.time.OffsetTime" to "java.time.LocalTime"),
            Triple(duration, period, "java.time.Duration" to "java.time.Period"),
            Triple(period, duration, "java.time.Period" to "java.time.Duration"),
            Triple(uri, url, "java.net.URI" to "java.net.URL"),
            Triple(url, uri, "java.net.URL" to "java.net.URI"),
        ).forEach { (old, new, names) ->
            val (oldName, newName) = names
            breaking(routed(old, true), routed(new, true)).assert()
                .anySatisfy { it.assert().contains("read as $newName, where $oldName was sent") }
            breaking(routed(old, false), routed(new, false)).assert()
                .anySatisfy { it.assert().contains("written from $newName, where its readers read $oldName") }
            ManifestCompatibility.compare(evented(old), evented(new)).unreadable.assert()
                .anySatisfy { it.toString().assert().contains("read as $newName, where $oldName was written") }
        }
    }

    @Test
    fun `list and set uniqueness breaks inputs and stored events one way and outputs the other`() {
        val list = mapOf("type" to "array", "items" to text())
        val falseUnique = list + ("uniqueItems" to false)
        val set = list + ("uniqueItems" to true)
        breaking(routed(list, true), routed(set, true)).assert()
            .anySatisfy { it.assert().contains("uniqueItems true imposed") }
        breaking(routed(set, true), routed(list, true)).assert().isEmpty()
        breaking(routed(list, false), routed(set, false)).assert().isEmpty()
        breaking(routed(set, false), routed(list, false)).assert()
            .anySatisfy { it.assert().contains("uniqueItems true lifted") }
        ManifestCompatibility.compare(evented(list), evented(set)).unreadable.assert()
            .anySatisfy { it.toString().assert().contains("uniqueItems true imposed") }
        ManifestCompatibility.compare(evented(set), evented(list)).unreadable.assert().isEmpty()
        ManifestCompatibility.compare(routed(list, true), routed(falseUnique, true)).changes.assert().isEmpty()
        ManifestCompatibility.compare(routed(falseUnique, true), routed(list, true)).changes.assert().isEmpty()
    }

    /** A platform value class, a holder event class and representative values its JSON writer produces. */
    private class Values(val type: Class<*>, val holder: Class<*>, vararg val samples: Any)

    data class HeldInstant(val v: Instant)
    data class HeldOffsetDateTime(val v: OffsetDateTime)
    data class HeldZonedDateTime(val v: ZonedDateTime)
    data class HeldDate(val v: Date)
    data class HeldCalendar(val v: Calendar)
    data class HeldLocalTime(val v: LocalTime)
    data class HeldOffsetTime(val v: OffsetTime)
    data class HeldDuration(val v: Duration)
    data class HeldKotlinDuration(val v: kotlin.time.Duration)
    data class HeldPeriod(val v: Period)
    data class HeldUri(val v: URI)
    data class HeldUrl(val v: URL)
    data class HeldZoneId(val v: ZoneId)
    data class HeldZoneOffset(val v: ZoneOffset)

    private fun canonical(value: Any?): Any? = when (value) {
        is OffsetDateTime -> value.toInstant()
        is ZonedDateTime -> value.toInstant()
        is Date -> value.toInstant()
        is Calendar -> value.toInstant()
        is kotlin.time.Duration -> value.toJavaDuration()
        else -> value
    }

    private fun readsValue(written: Values, reader: Values): Boolean = written.samples.all { sample ->
        val text = WowJson.mapper.writeValueAsString(sample)
        runCatching { canonical(WowJson.mapper.readValue(text, reader.type)) == canonical(sample) }.getOrDefault(false)
    }

    private fun valueGroups(): List<List<Values>> {
        val whole = Instant.parse("2026-01-01T00:00:00Z")
        val nano = Instant.parse("2026-01-01T00:00:01.123456789Z")
        val east = ZoneOffset.ofHours(8)
        fun cal(moment: Instant): Calendar = GregorianCalendar.from(moment.atZone(ZoneOffset.UTC))
        return listOf(
            listOf(
                Values(Instant::class.java, HeldInstant::class.java, whole, nano),
                Values(
                    OffsetDateTime::class.java,
                    HeldOffsetDateTime::class.java,
                    whole.atOffset(east),
                    nano.atOffset(east),
                ),
                Values(ZonedDateTime::class.java, HeldZonedDateTime::class.java, whole.atZone(east), nano.atZone(east)),
                Values(Date::class.java, HeldDate::class.java, Date.from(whole), Date.from(nano)),
                Values(Calendar::class.java, HeldCalendar::class.java, cal(whole), cal(nano)),
            ),
            listOf(
                Values(LocalTime::class.java, HeldLocalTime::class.java, LocalTime.of(9, 0)),
                Values(OffsetTime::class.java, HeldOffsetTime::class.java, OffsetTime.of(9, 0, 0, 0, east)),
            ),
            listOf(
                Values(
                    Duration::class.java,
                    HeldDuration::class.java,
                    Duration.ofHours(1),
                    Duration.ofDays(365L * 200).plusNanos(1),
                ),
                Values(
                    kotlin.time.Duration::class.java,
                    HeldKotlinDuration::class.java,
                    1.hours,
                    1.seconds + 1.nanoseconds,
                    kotlin.time.Duration.INFINITE,
                ),
                Values(Period::class.java, HeldPeriod::class.java, Period.of(1, 2, 3)),
            ),
            listOf(
                Values(URI::class.java, HeldUri::class.java, URI("/relative"), URI("https://example.com/a%20b")),
                Values(
                    URL::class.java,
                    HeldUrl::class.java,
                    URI("https://example.com/a").toURL(),
                    @Suppress("DEPRECATION") URL("https", "example.com", "/a b"),
                ),
            ),
            listOf(
                Values(ZoneId::class.java, HeldZoneId::class.java, ZoneId.of("Asia/Shanghai")),
                Values(ZoneOffset::class.java, HeldZoneOffset::class.java, east),
            ),
        )
    }

    @TestFactory
    fun `a string value's class changed is refused just where Wow's JSON does not read every written value`():
        List<DynamicTest> {
        val introspector = SchemaIntrospector(javaClass.classLoader)
        return valueGroups().flatMap { group ->
            group.flatMap { written ->
                group.filter { it !== written }.map { reader ->
                    dynamicTest("${written.type.name} to ${reader.type.name}") {
                        val before = introspector.complete(eventFragment(written.holder))
                        val after = introspector.complete(eventFragment(reader.holder))
                        val report = ManifestCompatibility.compare(before, after)
                        report.unreadable.isNotEmpty().assert()
                            .describedAs(report.changes.toString())
                            .isEqualTo(!readsValue(written, reader))
                    }
                }
            }
        }
    }
}
