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
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.DELETE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Scheduled commands persisted in `wow.schedule.ScheduleSet`, snapshot schedules and timer rows (#8482): removing a
 * command the baseline schedules, dropping one of its aliases, or narrowing its stored body schema leaves pending
 * timers unreadable ([ChangeKind.UNREADABLE]), refused on every line and version.
 */
class ScheduledCommandCompatibilityTest {
    private val owner = "project ':shop-server'"
    private val cmdPath = "$CART.commands[AddItem]"
    private val int32 = mapOf("type" to "integer", "format" to "int32")
    private val int64 = mapOf("type" to "integer", "format" to "int64")
    private val nullableString = mapOf("type" to listOf("string", "null"))
    private val enumAB = mapOf("type" to "string", "enum" to listOf("A", "B"))
    private val enumA = mapOf("type" to "string", "enum" to listOf("A"))
    private val offsetTime =
        mapOf("type" to "string", "format" to "date-time", "x-wow-class" to "java.time.OffsetDateTime")
    private val localTime = mapOf("type" to "string", "x-wow-class" to "java.time.LocalDateTime")

    private val scheduledBaseline: Manifest = BASELINE
        .addItem { it.copyWith(aliases = listOf("PutItem")) }
        .cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
        .def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int64,
                "kind" to enumAB,
                "note" to nullableString,
                "at" to offsetTime,
                "label" to STRING,
                required = listOf("productId"),
            ) + (CLASS_KEYWORD to "shop.AddItem"),
        )

    @Test
    fun `removing a scheduled command or renaming it without a matching alias should be UNREADABLE`() {
        // Removed outright (even if current also stops scheduling it).
        val removed = scheduledBaseline.cart {
            it.copyWith(
                commands = it.commands.filter { c -> c.system },
                schedules = null
            )
        }
        val removedReport = ManifestCompatibility.compare(scheduledBaseline, removed)
        removedReport.unreadable.map { it.path }.assert().containsExactly(cmdPath)
        removedReport.unreadable.single().description.assert()
            .contains("scheduled command removed", "shop.cart.AddItem", "@Alias(\"AddItem\")")
        removedReport.breaking.map { it.path }.assert().contains(cmdPath)

        // Renamed with another aggregate's full name as alias -> does NOT resolve stored shop.cart.AddItem.
        val wrongAlias = scheduledBaseline.addItem {
            it.copyWith(name = "InsertItem", aliases = listOf("PutItem", "billing.cart.AddItem"))
        }
        ManifestCompatibility.compare(scheduledBaseline, wrongAlias).unreadable.map { it.path }.assert()
            .containsExactly(cmdPath)

        // Renamed keeping simple or full @Alias -> pending timers still resolve it; NOT unreadable!
        val keptSimple = scheduledBaseline.addItem {
            it.copyWith(name = "InsertItem", aliases = listOf("PutItem", "AddItem"))
        }
        ManifestCompatibility.compare(scheduledBaseline, keptSimple).unreadable.assert().isEmpty()

        val keptFull = scheduledBaseline.addItem {
            it.copyWith(name = "InsertItem", aliases = listOf("PutItem", "shop.cart.AddItem"))
        }
        ManifestCompatibility.compare(scheduledBaseline, keptFull).unreadable.assert().isEmpty()
    }

    @Test
    fun `removing an alias of a scheduled command should be UNREADABLE`() {
        val droppedAlias = scheduledBaseline.addItem { it.copyWith(aliases = emptyList()) }
        val report = ManifestCompatibility.compare(scheduledBaseline, droppedAlias)
        report.unreadable.map { it.path }.assert().containsExactly("$cmdPath.aliases")
        report.unreadable.single().description.assert()
            .contains("scheduled command alias PutItem removed", "@Alias(\"PutItem\")")
        report.breaking.map { it.path }.assert().contains("$cmdPath.aliases")
    }

    @Test
    fun `narrowing a scheduled command body should be UNREADABLE`() {
        val addedRequired = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int64,
                "kind" to enumAB,
                "note" to nullableString,
                "at" to offsetTime,
                "label" to STRING,
                "sku" to STRING,
                required = listOf("productId", "sku"),
            ),
        )
        ManifestCompatibility.compare(scheduledBaseline, addedRequired).let { report ->
            report.unreadable.map { it.path }.assert().containsExactly("$cmdPath.schema.sku")
            report.unreadable.single().description.assert()
                .contains("required field added", "shop.cart.AddItem", "Keep the field optional or give it a default")
            report.breaking.map { it.path }.assert().contains("$cmdPath.schema.sku")
        }

        val narrowed = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int32,
                "kind" to enumA,
                "note" to STRING,
                "at" to localTime,
                "label" to mapOf("type" to "string", "x-wow-class" to "java.time.ZoneId"),
                required = listOf("productId", "quantity"),
            ),
        )
        ManifestCompatibility.compare(scheduledBaseline, narrowed).unreadable.map { it.path }.assert()
            .containsExactlyInAnyOrder(
                "$cmdPath.schema.quantity",
                "$cmdPath.schema.quantity",
                "$cmdPath.schema.kind",
                "$cmdPath.schema.note",
                "$cmdPath.schema.at",
                "$cmdPath.schema.label",
            )
    }

    @Test
    fun `turning a scheduled command's list into a set or retyping a same-format string should be UNREADABLE`() {
        val listOfStrings = mapOf("type" to "array", "items" to STRING)
        val setOfStrings = listOfStrings + ("uniqueItems" to true)
        val before = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "tags" to listOfStrings,
                "opensAt" to mapOf("type" to "string", "format" to "time", "x-wow-class" to "java.time.LocalTime"),
                "span" to mapOf("type" to "string", "format" to "duration"),
                "link" to mapOf("type" to "string", "format" to "uri"),
                required = listOf("productId"),
            ) + (CLASS_KEYWORD to "shop.AddItem"),
        )
        val after = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "tags" to setOfStrings,
                "opensAt" to mapOf("type" to "string", "format" to "time"),
                "span" to mapOf("type" to "string", "format" to "duration", "x-wow-class" to "java.time.Period"),
                "link" to mapOf("type" to "string", "format" to "uri", "x-wow-class" to "java.net.URL"),
                required = listOf("productId"),
            ) + (CLASS_KEYWORD to "shop.AddItem"),
        )
        ManifestCompatibility.compare(before, after).unreadable.map { it.path }.assert().containsExactlyInAnyOrder(
            "$cmdPath.schema.tags",
            "$cmdPath.schema.opensAt",
            "$cmdPath.schema.span",
            "$cmdPath.schema.link",
        )
        // Set turned back into a List: stored timers never repeated an item, so still readable.
        val setToList = before.def(
            "shop.AddItem",
            schema("productId" to STRING, "tags" to listOfStrings, required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.AddItem"),
        )
        val setBaseline = before.def(
            "shop.AddItem",
            schema("productId" to STRING, "tags" to setOfStrings, required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.AddItem"),
        )
        ManifestCompatibility.compare(setBaseline, setToList).unreadable.assert().isEmpty()
    }

    @Test
    @Suppress("LongMethod")
    fun `removing a field, adding an optional field or tightening a constraint on a scheduled command should not be UNREADABLE`() {
        val fieldRemoved = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int64,
                "kind" to enumAB,
                "at" to offsetTime,
                "label" to STRING,
                required = listOf("productId"),
            ),
        )
        ManifestCompatibility.compare(scheduledBaseline, fieldRemoved).let { report ->
            report.unreadable.assert().isEmpty()
            report.breaking.map { it.path }.assert().containsExactly("$cmdPath.schema.note")
        }

        val optionalNonNull = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int64,
                "kind" to enumAB,
                "note" to nullableString,
                "at" to offsetTime,
                "label" to STRING,
                "priority" to int32,
                required = listOf("productId"),
            ),
        )
        ManifestCompatibility.compare(scheduledBaseline, optionalNonNull).let { report ->
            report.unreadable.assert().isEmpty()
            report.breaking.map { it.path }.assert().containsExactly("$cmdPath.schema.priority")
        }

        val optionalNullable = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int64,
                "kind" to enumAB,
                "note" to nullableString,
                "at" to offsetTime,
                "label" to STRING,
                "memo" to nullableString,
                required = listOf("productId"),
            ),
        )
        ManifestCompatibility.compare(scheduledBaseline, optionalNullable).let { report ->
            report.failed.assert().isFalse()
            report.additive.map { it.path }.assert().containsExactly("$cmdPath.schema.memo")
        }

        val bounded = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to (STRING + ("maxLength" to 10)),
                "quantity" to int64,
                "kind" to enumAB,
                "note" to nullableString,
                "at" to offsetTime,
                "label" to STRING,
                required = listOf("productId"),
            ),
        )
        ManifestCompatibility.compare(scheduledBaseline, bounded).let { report ->
            report.unreadable.assert().isEmpty()
            report.breaking.map { it.path }.assert().containsExactly("$cmdPath.schema.productId")
        }
    }

    @Test
    fun `commands scheduled by a saga, an @OnSchedule job or a cross-context saga should be guarded`() {
        val jobScheduled = BASELINE.context { ctx ->
            ctx.copyWith(
                subscriptions = ctx.subscriptions + SubscriptionManifest(
                    name = "ExpirySaga.onSchedule",
                    kind = SubscriptionKind.SAGA,
                    source = SubscriptionSource(context = "shop", aggregates = listOf("schedule")),
                    function = FunctionManifest(FunctionKind.SAGA, "shop", "ExpirySaga", "onSchedule"),
                    schedules = listOf("shop.cart.AddItem"),
                    job = JobManifest("expire-carts", "0 0 3 * * *"),
                ),
            )
        }
        ManifestCompatibility.compare(
            jobScheduled,
            jobScheduled.cart { it.copyWith(commands = it.commands - ADD_ITEM) },
        ).unreadable.map { it.path }.assert().containsExactly(cmdPath)

        val crossContext = BASELINE.copyWith(
            contexts = BASELINE.contexts + ContextManifest(
                name = "billing",
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "RetrySaga.onFailed",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(context = "billing"),
                        function = FunctionManifest(FunctionKind.SAGA, "billing", "RetrySaga", "onFailed"),
                        schedules = listOf("shop.cart.AddItem"),
                    ),
                ),
            ),
        )
        ManifestCompatibility.compare(
            crossContext,
            crossContext.def("shop.AddItem", schema("productId" to INTEGER, required = listOf("productId"))),
        ).unreadable.map { it.path }.assert().containsExactly("$cmdPath.schema.productId")
    }

    @Test
    @Suppress("LongMethod")
    fun `scheduled schema refs, system commands, peers, mounted commands and newly scheduled commands should follow rules`() {
        val bySchemaRef = BASELINE.cart { it.copyWith(schedules = listOf(Manifest.schemaRef("shop.AddItem"))) }
        ManifestCompatibility.compare(
            bySchemaRef,
            bySchemaRef.cart { it.copyWith(commands = it.commands - ADD_ITEM) },
        ).unreadable.map { it.path }.assert().containsExactly(cmdPath)

        val noClassDef = BASELINE
            .def("shop.AddItem", schema("productId" to STRING, required = listOf("productId")))
            .cart { it.copyWith(schedules = listOf(Manifest.schemaRef("shop.AddItem"))) }
        ManifestCompatibility.compare(
            noClassDef,
            noClassDef.cart { it.copyWith(commands = it.commands - ADD_ITEM) },
        ).unreadable.map { it.path }.assert().containsExactly(cmdPath)

        val systemScheduled = BASELINE.cart { it.copyWith(schedules = listOf(DELETE)) }
        ManifestCompatibility.compare(
            systemScheduled,
            systemScheduled.cart { it.copyWith(commands = it.domainCommands) },
        ).unreadable.map { it.path }.assert().containsExactly("$CART.commands[$DELETE]")

        val mounted = BASELINE.cart {
            it.copyWith(
                commands = it.commands + CommandManifest(
                    name = "MountAdd",
                    schema = Manifest.schemaRef("shop.AddItem"),
                    mounted = true,
                ),
                schedules = listOf("shop.cart.MountAdd"),
            )
        }
        ManifestCompatibility.compare(
            mounted,
            mounted.cart { it.copyWith(commands = it.commands.filterNot { c -> c.mounted }) },
        ).unreadable.assert().isEmpty()

        val newlyScheduled = BASELINE.cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
            .def("shop.AddItem", schema("productId" to INTEGER, required = listOf("productId")))
        ManifestCompatibility.compare(BASELINE, newlyScheduled).unreadable.assert().isEmpty()

        val peer = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(Manifest.schemaRef("shop.CartState")),
                            commands = listOf(ADD_ITEM),
                        ),
                    ),
                ),
            ),
            defs = BASELINE.defs,
        )
        val refOnlyInPeer = BASELINE
            .def("shop.RefOnly", mapOf("type" to "object", CLASS_KEYWORD to "shop.AddItem"))
            .cart { it.copyWith(schedules = listOf(Manifest.schemaRef("shop.RefOnly"))) }
        ManifestCompatibility.compare(
            refOnlyInPeer,
            refOnlyInPeer.cart { it.copyWith(commands = it.commands - ADD_ITEM) },
            peers = listOf(peer),
        ).unreadable.map { it.path }.assert().containsExactly(cmdPath)
    }

    data class Close(val reason: String)

    class ClosedState(val id: String)

    /**
     * What the generator writes of a command each of the aggregates [taking] it takes and the cart schedules: a
     * definition of each, and the schedule naming its class, which has no one name on the wire.
     */
    private fun sharedCommand(vararg taking: String): Manifest {
        val byClass = Manifest.schemaRef(Close::class.java.name)
        fun aggregate(name: String) = AggregateManifest(
            name = name,
            state = StateManifest(Manifest.schemaRef(ClosedState::class.java.name)),
            commands = if (name in taking) listOf(CommandManifest("Close", schema = byClass)) else emptyList(),
            schedules = if (name == "cart") listOf(byClass) else null,
        )
        val context = ContextManifest("shop", aggregates = listOf(aggregate("cart"), aggregate("order")))
        return SchemaIntrospector(javaClass.classLoader)
            .complete(Manifest(service = ServiceInfo("shop-service", "10.0.0"), contexts = listOf(context)))
    }

    @Test
    fun `a scheduled command several aggregates take should be guarded on each`() {
        val baseline = sharedCommand("cart", "order")
        val ofCart = "contexts[shop].aggregates[cart].commands[Close]"
        val ofOrder = "contexts[shop].aggregates[order].commands[Close]"
        ManifestCompatibility.compare(baseline, sharedCommand("cart")).unreadable.map { it.path }.assert()
            .containsExactly(ofOrder)

        val required = schema("reason" to STRING, "by" to STRING, required = listOf("reason", "by")) +
            (CLASS_KEYWORD to Close::class.java.name)
        val narrowed = baseline.def("shop.cart.Close", required).def("shop.order.Close", required)
        ManifestCompatibility.compare(baseline, narrowed).unreadable.map { it.path }.assert()
            .containsExactly("$ofCart.schema.by", "$ofOrder.schema.by")
    }

    @Test
    fun `a baseline that keys a scheduled command several aggregates take otherwise records no entry for it`(
        @TempDir directory: File,
    ) {
        val current = sharedCommand("cart", "order")
        // One definition for both, as a release candidate recorded it: the command never left the schedules.
        val one = Manifest.schemaRef("shop.Close")
        val hoisted = current.cart { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands.map { it.copyWith(schema = one) },
                schedules = aggregate.schedules?.map { one },
            )
        }.copyWith(defs = current.defs + ("shop.Close" to current.defs.getValue("shop.cart.Close")))
        val baseline = File(directory, "manifest/baseline.json")
        val built = File(directory, "build/manifest.json")
        val report = File(directory, "build/report.txt")
        Baseline.of(hoisted, 10).write(baseline)
        ManifestJson.write(current, built)
        ManifestTools.recordBaseline(built, baseline, allowBreaking = false, report, owner)
        Baseline.read(baseline).storedCommands.assert().isEmpty()
        ManifestTools.checkCompatibility(baseline, built, report, owner).assert().isZero()
    }

    @Test
    fun `the baseline gate should refuse scheduled command breaks on every version until discardHistory`(
        @TempDir directory: File,
    ) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        Baseline.of(scheduledBaseline, 10).write(baseline)
        val broken = scheduledBaseline.def(
            "shop.AddItem",
            schema("productId" to INTEGER, required = listOf("productId")),
        )

        listOf("10.1.0", "10.0.0-SNAPSHOT", "11.0.0", "11.0.0-SNAPSHOT").forEach { version ->
            ManifestJson.write(broken.copyWith(service = ServiceInfo("shop-service", version)), current)
            assertThrows<IllegalStateException> {
                ManifestTools.checkCompatibility(baseline, current, report, owner)
            }.message.assert().describedAs("gate at $version").contains(
                "leave the service's own stored history unreadable, which no version allows",
                "$cmdPath.schema.productId",
                "pending timers holding shop.cart.AddItem",
            )
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, owner)
            }.message.assert().contains("leave the service's own stored history unreadable")
        }

        // On major 11, -Pwow.manifest.discardHistory records it.
        ManifestJson.write(broken.copyWith(service = ServiceInfo("shop-service", "11.0.0")), current)
        ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = false,
            recordReport,
            owner,
            discardHistory = true
        )
        ManifestTools.checkCompatibility(baseline, current, report, owner).assert().isZero()
    }
}
