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
import me.ahoo.wow.manifest.tools.schema.WireTypes
import org.junit.jupiter.api.Test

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
}
