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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.PlanState
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.StoredCommand
import me.ahoo.wow.manifest.tools.compat.TIMERS_LEAVE_OUT
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Adding a field to a command the current build schedules warns in the report and on the console to finish the rollout
 * before anything schedules it with the new value, without failing an otherwise additive change (#10339).
 */
class ScheduledFieldAddedTest {
    private val owner = "project ':shop-server'"
    private val cmdPath = "$CART.commands[AddItem]"
    private val nullableString = mapOf("type" to listOf("string", "null"))
    private val money = mapOf("\$ref" to "#/\$defs/shop.Money")

    data class PlainBefore(val id: String)

    data class PlainAfter(val id: String, val note: String? = null)

    data class DefaultedAfter(val id: String, val priority: Int = 0)

    data class ComputedAfter(val id: String) {
        @Suppress("unused")
        val label: String get() = id
    }

    data class AliasBefore(val id: String, val note: String? = null)

    data class AliasAfter(
        val id: String,
        @param:JsonAlias("note") val memo: String? = null,
    )

    data class Inner(val sku: String)

    data class UnwrappedBefore(@field:JsonUnwrapped val inner: Inner)

    data class UnwrappedAfter(@field:JsonUnwrapped val inner: Inner, val note: String? = null)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(CardBefore::class, name = "card"),
        JsonSubTypes.Type(CashBefore::class, name = "cash"),
    )
    sealed interface TenderBefore

    data class CardBefore(val last4: String) : TenderBefore

    data class CashBefore(val currency: String) : TenderBefore

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(CardAfter::class, name = "card"),
        JsonSubTypes.Type(CashAfter::class, name = "cash"),
    )
    sealed interface TenderAfter

    data class CardAfter(val last4: String, val note: String? = null) : TenderAfter

    data class CashAfter(val currency: String) : TenderAfter

    data class PayBefore(val tender: TenderBefore)

    data class PayAfter(val tender: TenderAfter)

    private fun built(commandClass: Class<*>, scheduled: Boolean = true): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(
            Manifest(
                service = ServiceInfo("shop", "1.0.0"),
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                "cart",
                                state = StateManifest(Manifest.schemaRef(PlanState::class.java.name)),
                                commands = listOf(
                                    CommandManifest("AddItem", schema = Manifest.schemaRef(commandClass.name)),
                                ),
                                schedules = if (scheduled) listOf("shop.cart.AddItem") else null,
                            ),
                        ),
                    ),
                ),
            ),
        )

    private fun nested(vararg top: Pair<String, Any?>, moneyFields: Map<String, Any?> = emptyMap()): Manifest = BASELINE
        .cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
        .def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "total" to money,
                "parts" to mapOf("type" to "array", "items" to money),
                "byName" to mapOf("type" to "object", "additionalProperties" to money),
                "paid" to mapOf("anyOf" to listOf(money, STRING)),
                *top,
                required = listOf("productId"),
            ),
        )
        .def("shop.Money", schema("amount" to INTEGER, *moneyFields.toList().toTypedArray()))

    private fun notice(path: String): String = "ADDITIVE $cmdPath.schema.$path: optional field added; $TIMERS_LEAVE_OUT"

    @Test
    fun `a nullable field added to a scheduled command reports one additive notice at any depth`() {
        val direct = ManifestCompatibility.compare(built(PlainBefore::class.java), built(PlainAfter::class.java))
        direct.failed.assert().isFalse()
        direct.changes.map { it.toString() }.assert().containsExactly(notice("note"))

        val deep = ManifestCompatibility.compare(nested(), nested(moneyFields = mapOf("currency" to nullableString)))
        deep.failed.assert().isFalse()
        deep.changes.map { it.toString() }.assert().containsExactly(
            notice("total.currency"),
            notice("parts[].currency"),
            notice("byName{}.currency"),
            notice("paid.anyOf[0].currency"),
        )

        val unionSubtype = ManifestCompatibility.compare(built(PayBefore::class.java), built(PayAfter::class.java))
        unionSubtype.failed.assert().isFalse()
        unionSubtype.changes.map { it.toString() }.assert().containsExactly(notice("tender.anyOf[0].note"))
    }

    @Test
    fun `newly scheduled in current warns, while unscheduled, left-schedules, mounted, and context commands do not`() {
        // Newly scheduled in current (already in baseline, not scheduled before): older node still drops the field.
        val newlyScheduled = ManifestCompatibility.compare(
            built(PlainBefore::class.java, scheduled = false),
            built(PlainAfter::class.java, scheduled = true),
        )
        newlyScheduled.failed.assert().isFalse()
        newlyScheduled.changes.map { it.toString() }.assert().containsExactly(notice("note"))

        // Unscheduled command: plain additive, no rollout notice.
        val unscheduled = ManifestCompatibility.compare(
            built(PlainBefore::class.java, scheduled = false),
            built(PlainAfter::class.java, scheduled = false),
        )
        unscheduled.changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $cmdPath.schema.note: optional field added")

        // Left schedules (present in baseline schedules or storedCommands only, not scheduled in current): no notice.
        val leftSchedules = ManifestCompatibility.compare(
            built(PlainBefore::class.java, scheduled = true),
            built(PlainAfter::class.java, scheduled = false),
            emptyList(),
            "baseline",
            "current",
            storedCommands = mapOf("shop.cart.AddItem" to StoredCommand()),
        )
        leftSchedules.changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $cmdPath.schema.note: optional field added")

        // Mounted command: no notice.
        val mountedBefore = built(PlainBefore::class.java, scheduled = true).addItem { it.copyWith(mounted = true) }
        val mountedAfter = built(PlainAfter::class.java, scheduled = true).addItem { it.copyWith(mounted = true) }
        ManifestCompatibility.compare(mountedBefore, mountedAfter).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $cmdPath.schema.note: optional field added")

        // Context command (scope == null): no notice.
        val ctxBefore = BASELINE
            .context { it.copyWith(commands = listOf(CommandManifest("Run", schema = "#/\$defs/shop.Run"))) }
            .def("shop.Run", schema("id" to STRING, required = listOf("id")))
        val ctxAfter = ctxBefore.def(
            "shop.Run",
            schema("id" to STRING, "note" to nullableString, required = listOf("id"))
        )
        ManifestCompatibility.compare(ctxBefore, ctxAfter).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].commands[Run].schema.note: optional field added")
    }

    @Test
    fun `computed properties, added union subtypes, and added enum values carry no notice`() {
        val computed = ManifestCompatibility.compare(built(PlainBefore::class.java), built(ComputedAfter::class.java))
        computed.changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $cmdPath.schema.label: optional field added")

        val extraSubtype = ManifestCompatibility.compare(
            nested(),
            nested().def(
                "shop.AddItem",
                schema(
                    "productId" to STRING,
                    "total" to money,
                    "parts" to mapOf("type" to "array", "items" to money),
                    "byName" to mapOf("type" to "object", "additionalProperties" to money),
                    "paid" to mapOf("anyOf" to listOf(money, STRING, INTEGER)),
                    required = listOf("productId"),
                ),
            ),
        )
        extraSubtype.changes.none { TIMERS_LEAVE_OUT in it.description }.assert().isTrue()

        val enumBefore = BASELINE
            .cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
            .def("shop.AddItem", schema("kind" to mapOf("type" to "string", "enum" to listOf("A"))))
        val enumAfter = enumBefore.def(
            "shop.AddItem",
            schema("kind" to mapOf("type" to "string", "enum" to listOf("A", "B"))),
        )
        ManifestCompatibility.compare(enumBefore, enumAfter).changes.none { TIMERS_LEAVE_OUT in it.description }
            .assert().isTrue()
    }

    @Test
    fun `non-null defaulted, unwrapped, required, renamed-with-alias, and broken-subtype additions keep their notice`() {
        // Non-null defaulted optional field: still BREAKING, with notice.
        val defaulted = ManifestCompatibility.compare(nested(), nested("priority" to INTEGER))
        defaulted.breaking.single().description.assert().contains("default that is not null", TIMERS_LEAVE_OUT)

        // Beside @JsonUnwrapped: now ADDITIVE for command rollouts (#10484), still carrying the timer notice.
        val unwrapped = ManifestCompatibility.compare(
            built(UnwrappedBefore::class.java),
            built(UnwrappedAfter::class.java),
        )
        unwrapped.breaking.assert().isEmpty()
        unwrapped.additive.single().description.assert().contains("optional field added", TIMERS_LEAVE_OUT)

        // Required field: BREAKING with notice (plus UNREADABLE from stored comparison, no duplicate notice).
        val required = ManifestCompatibility.compare(
            nested(),
            nested().def(
                "shop.AddItem",
                schema(
                    "productId" to STRING,
                    "total" to money,
                    "parts" to mapOf("type" to "array", "items" to money),
                    "byName" to mapOf("type" to "object", "additionalProperties" to money),
                    "paid" to mapOf("anyOf" to listOf(money, STRING)),
                    "ticketId" to STRING,
                    required = listOf("productId", "ticketId"),
                ),
            ),
        )
        required.breaking.single { it.path == "$cmdPath.schema.ticketId" }.description.assert()
            .contains("required field added", TIMERS_LEAVE_OUT)
        required.changes.count { TIMERS_LEAVE_OUT in it.description }.assert().isEqualTo(1)

        // Renamed with @JsonAlias: new name carries notice (earlier node does not know memo).
        val aliased = ManifestCompatibility.compare(built(AliasBefore::class.java), built(AliasAfter::class.java))
        aliased.changes.filter { TIMERS_LEAVE_OUT in it.description }.map { it.path }.assert()
            .containsExactly("$cmdPath.schema.memo")

        // Union subtype that loses one field and gains another (plus a defaulted one): broken alternative still warns.
        val brokenSubtype = ManifestCompatibility.compare(
            nested(),
            nested(moneyFields = mapOf("currency" to nullableString, "scale" to INTEGER))
                .def(
                    "shop.Money",
                    schema("currency" to nullableString, "scale" to INTEGER),
                ),
        )
        brokenSubtype.changes.filter {
            it.path.startsWith("$cmdPath.schema.paid.anyOf[0]") && TIMERS_LEAVE_OUT in it.description
        }
            .map { it.path }
            .assert().containsExactly("$cmdPath.schema.paid.anyOf[0].currency", "$cmdPath.schema.paid.anyOf[0].scale")
    }

    @Test
    fun `re-adding a storedCommands field warns only when its shape stays readable`() {
        val before = built(PlainBefore::class.java, scheduled = true)
        val after = built(PlainAfter::class.java, scheduled = true)

        val readable = ManifestCompatibility.compare(
            before,
            after,
            emptyList(),
            "baseline",
            "current",
            storedCommands = mapOf("shop.cart.AddItem" to StoredCommand(fields = mapOf("note" to nullableString))),
        )
        readable.changes.filter { TIMERS_LEAVE_OUT in it.description }.map { it.path }.assert()
            .containsExactly("$cmdPath.schema.note")

        val incompatible = ManifestCompatibility.compare(
            before,
            after,
            emptyList(),
            "baseline",
            "current",
            storedCommands = mapOf("shop.cart.AddItem" to StoredCommand(fields = mapOf("note" to INTEGER))),
        )
        incompatible.unreadable.map { it.path }.assert().containsExactly("$cmdPath.schema.note")
        incompatible.changes.none { TIMERS_LEAVE_OUT in it.description }.assert().isTrue()
    }

    @Test
    fun `gate and recordBaseline print the rollout notice to report and console without failing recordBaseline`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val checkReport = File(directory, "build/check.txt")
        val recordReport = File(directory, "build/record.txt")
        val warnings = mutableListOf<String>()

        Baseline.of(built(PlainBefore::class.java), 1).write(baseline)
        ManifestJson.write(built(PlainAfter::class.java), current)

        val expected = "$cmdPath.schema.note: optional field added; $TIMERS_LEAVE_OUT"
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, current, checkReport, owner)
        }.message.assert().contains("Warnings:\n  - $expected")
        checkReport.readText().assert().contains("ADDITIVE $expected")

        // Also appears under Warnings: when check fails on a breaking change on another command.
        val breakingBaseline = File(directory, "manifest/breaking-baseline.json")
        val breakingCurrent = File(directory, "build/breaking-manifest.json")
        ManifestJson.write(built(PlainAfter::class.java), breakingCurrent)
        Baseline.of(
            built(PlainBefore::class.java).copyWith(
                contexts = built(PlainBefore::class.java).contexts.map { ctx ->
                    ctx.copyWith(
                        aggregates = ctx.aggregates.map { agg ->
                            agg.copyWith(
                                commands = agg.commands + CommandManifest("Extra", schema = "#/\$defs/shop.Extra"),
                            )
                        },
                    )
                },
            ).def("shop.Extra", schema("id" to STRING, required = listOf("id"))),
            1,
        ).write(breakingBaseline)
        assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(breakingBaseline, breakingCurrent, checkReport, owner)
        }.message.assert().contains("command removed", "Warnings:\n  - $expected")

        // A breaking scheduled field already listed under breaking is not duplicated under Warnings:.
        val breakingFieldCurrent = File(directory, "build/breaking-field-manifest.json")
        ManifestJson.write(built(DefaultedAfter::class.java), breakingFieldCurrent)
        val breakingFieldMessage = assertThrows<IllegalStateException> {
            ManifestTools.checkCompatibility(baseline, breakingFieldCurrent, checkReport, owner)
        }.message!!
        breakingFieldMessage.assert().contains(TIMERS_LEAVE_OUT).doesNotContain("Warnings:")

        ManifestTools.recordBaseline(current, baseline, false, recordReport, owner, warn = { warnings += it })
        warnings.assert().containsExactly(expected)
        recordReport.readText().assert().contains("ADDITIVE $expected")
        ManifestTools.checkCompatibility(baseline, current, checkReport, owner).assert().isZero()
    }

    @Test
    fun `renaming a scheduled command with an alias while adding a field still warns via current schedules`() {
        val renamedAfter = built(PlainAfter::class.java).copyWith(
            contexts = built(PlainAfter::class.java).contexts.map { ctx ->
                ctx.copyWith(
                    aggregates = ctx.aggregates.map { agg ->
                        agg.copyWith(
                            commands = agg.commands.map {
                                it.copyWith(name = "PutItem", aliases = listOf("AddItem"))
                            },
                            schedules = listOf("shop.cart.PutItem"),
                        )
                    },
                )
            },
        )
        val renamed = ManifestCompatibility.compare(built(PlainBefore::class.java), renamedAfter)
        renamed.changes.filter { TIMERS_LEAVE_OUT in it.description }.map { it.path }.assert()
            .containsExactly("$CART.commands[PutItem].schema.note")
    }
}
