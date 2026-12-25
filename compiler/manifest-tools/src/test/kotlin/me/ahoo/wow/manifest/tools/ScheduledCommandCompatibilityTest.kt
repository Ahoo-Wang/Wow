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
import me.ahoo.wow.manifest.tools.compat.StoredCommand
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File

/**
 * Scheduled commands persisted in `wow.schedule.ScheduleSet`, snapshot schedules and timer rows (#8482): removing a
 * command the baseline schedules, dropping one of its aliases, or narrowing its stored body schema leaves pending
 * timers unreadable ([ChangeKind.UNREADABLE]), refused on every line and version. So does a field its class no longer
 * reads and does not name (#10338), which no flag records either; [ScheduledCommandReadsTest] holds that rule on classes.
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

    /**
     * [scheduledBaseline] with `AddItem`'s `note` gone, and [added] beside what is left, its class [reading] so
     * (`x-wow-given-up`, `x-wow-json-alias`).
     */
    private fun withoutNote(vararg added: Pair<String, Any?>, reading: Map<String, Any?> = emptyMap()): Manifest =
        scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to STRING,
                "quantity" to int64,
                "kind" to enumAB,
                "at" to offsetTime,
                "label" to STRING,
                *added,
                required = listOf("productId"),
            ) + (CLASS_KEYWORD to "shop.AddItem") + reading,
        )

    private fun Manifest.unscheduled(): Manifest = cart { it.copyWith(schedules = null) }

    /** How timers come to hold `AddItem`'s body: the release scheduled it, an earlier one did, or this one stops. */
    enum class Held(internal val words: String) {
        SCHEDULED("pending timers holding shop.cart.AddItem"),
        ONCE_SCHEDULED("timers stored while it was scheduled, which may still be pending, holding shop.cart.AddItem"),
        LEAVING_SCHEDULES("pending timers holding shop.cart.AddItem"),
    }

    private fun Held.baseline(line: Int = 10, generatorRevision: Int = SchemaIntrospector.REVISION): Baseline =
        if (this == Held.ONCE_SCHEDULED) {
            val entry = mapOf("shop.cart.AddItem" to StoredCommand())
            Baseline.of(scheduledBaseline.unscheduled(), line, generatorRevision, storedCommands = entry)
        } else {
            Baseline.of(scheduledBaseline, line, generatorRevision)
        }

    private fun Held.built(manifest: Manifest): Manifest =
        if (this == Held.SCHEDULED) manifest else manifest.unscheduled()

    private fun Held.compare(manifest: Manifest): CompatibilityReport = baseline().let {
        ManifestCompatibility.compare(
            it.manifest,
            built(manifest),
            emptyList(),
            "baseline",
            "current",
            storedCommands = it.storedCommands,
        )
    }

    /** A timer's body is read with what its class lacks dropped, and no upgrade: its value is lost without a word. */
    @ParameterizedTest
    @EnumSource(Held::class)
    fun `a field a stored command's class no longer reads should be UNREADABLE, removed or renamed in place`(
        held: Held,
    ) {
        listOf(withoutNote(), withoutNote("remark" to nullableString)).forEach { manifest ->
            val report = held.compare(manifest)
            report.breaking.map { it.path }.assert().contains("$cmdPath.schema.note")
            report.unreadable.map { it.path }.assert().containsExactly("$cmdPath.schema.note")
            report.unreadable.single().let { change ->
                change.pinned.assert().isTrue()
                // The two ways to name it, and a new command: a command has no revision to raise.
                change.description.assert()
                    .contains("'note'", held.words, "\"note\" in @JsonIgnoreProperties", "@JsonAlias")
                    .containsIgnoringCase("new command")
                    .doesNotContain("@Revision", "@Upgrade")
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Held::class)
    fun `a field a stored command's class names should not be UNREADABLE, given up or renamed whole`(held: Held) {
        listOf(
            withoutNote(reading = GIVEN_UP),
            withoutNote("note" to INTEGER + ("readOnly" to true), reading = GIVEN_UP),
            withoutNote("remark" to nullableString, reading = RENAMED),
        ).forEach { held.compare(it).unreadable.assert().describedAs("$held").isEmpty() }
    }

    @Test
    fun `a field a command no timer holds no longer reads should break its callers alone`() {
        val never = scheduledBaseline.unscheduled()
        ManifestCompatibility.compare(never, withoutNote().unscheduled()).let { report ->
            report.unreadable.assert().isEmpty()
            report.breaking.map { it.path }.assert().containsExactly("$cmdPath.schema.note")
        }
    }

    /** #10339's question, not this rule's: a node of the release before may drop the field of a timer it reads. */
    @Test
    fun `adding an optional field or tightening a constraint on a scheduled command should not be UNREADABLE`() {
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
        // One field retyped, the others kept: a field lost is what no flag records (below).
        val broken = scheduledBaseline.def(
            "shop.AddItem",
            schema(
                "productId" to INTEGER,
                "quantity" to int64,
                "kind" to enumAB,
                "note" to nullableString,
                "at" to offsetTime,
                "label" to STRING,
                required = listOf("productId"),
            ),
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

    /** One build over a baseline: the check's end of the gate and the record's, with both flags. */
    private inner class Gate(directory: File) {
        private val file = File(directory, "manifest/baseline.json")
        private val current = File(directory, "build/manifest.json")
        private val report = File(directory, "build/report.txt")

        fun given(baseline: Baseline, built: Manifest, version: String = "11.0.0") {
            baseline.write(file)
            ManifestJson.write(built.copyWith(service = ServiceInfo("shop-service", version)), current)
        }

        fun check() = ManifestTools.checkCompatibility(file, current, report, owner)

        fun record() = ManifestTools.recordBaseline(
            current,
            file,
            allowBreaking = true,
            report,
            owner,
            discardHistory = true,
        )

        fun recorded(): Baseline = Baseline.read(file)

        /** Neither end lets the build pass, each naming [path]; the baseline stays as it was. */
        fun shouldRefuse(path: String, vararg ends: () -> Unit = arrayOf({ check() }, { record() })) {
            val before = recorded()
            ends.forEach { end ->
                assertThrows<IllegalStateException> { end() }.message.assert()
                    .contains("which no version and no flag allows", "  - $path: ")
                    .doesNotContain("discardHistory")
            }
            recorded().assert().isEqualTo(before)
        }
    }

    @ParameterizedTest
    @EnumSource(Held::class)
    fun `no version and no flag should let a stored command lose a field`(held: Held, @TempDir directory: File) {
        val gate = Gate(directory)
        listOf("10.1.0", "10.0.0-SNAPSHOT", "11.0.0", "11.0.0-SNAPSHOT").forEach { version ->
            gate.given(held.baseline(), held.built(withoutNote()), version)
            gate.shouldRefuse("$cmdPath.schema.note")
        }
    }

    @ParameterizedTest
    @EnumSource(Held::class)
    fun `a stored command that names the field it lost should be recorded, and pass from then on`(
        held: Held,
        @TempDir directory: File,
    ) {
        val gate = Gate(directory)
        listOf(
            withoutNote(reading = GIVEN_UP),
            withoutNote("remark" to nullableString, reading = RENAMED),
        ).forEach { manifest ->
            gate.given(held.baseline(), held.built(manifest))
            repeat(2) {
                gate.record()
                gate.check().assert().isZero()
            }
        }
    }

    /** An earlier Wow let a scheduled command lose a field and kept it in the baseline: the timers hold it all the same. */
    @ParameterizedTest
    @EnumSource(Held::class, names = ["SCHEDULED", "ONCE_SCHEDULED"])
    fun `a field the baseline records as lost should be refused until its class names it`(
        held: Held,
        @TempDir directory: File,
    ) {
        fun recorded(manifest: Manifest) = Baseline.of(
            held.built(manifest),
            11,
            storedCommands = mapOf("shop.cart.AddItem" to StoredCommand(mapOf("note" to nullableString))),
        )
        val gate = Gate(directory)
        gate.given(recorded(withoutNote()), held.built(withoutNote()))
        gate.shouldRefuse("$cmdPath.schema.note")

        gate.given(recorded(withoutNote()), held.built(withoutNote(reading = GIVEN_UP)))
        gate.record()
        gate.check().assert().isZero()
    }

    /** What the update records passes from then on: it refuses at once what the next build, unchanged, would be refused for. */
    @Test
    fun `the update should refuse a value held again that lost a field of its own while timers held it`(
        @TempDir directory: File,
    ) {
        val pair = mapOf("type" to listOf("object", "null"), "properties" to mapOf("sku" to STRING))
        val lost = StoredCommand(mapOf("pair" to pair, "pair.extra" to STRING))
        val gate = Gate(directory)
        gate.given(
            Baseline.of(scheduledBaseline, 11, storedCommands = mapOf("shop.cart.AddItem" to lost)),
            scheduledBaseline.def("shop.AddItem", withPair(pair)),
        )
        gate.shouldRefuse("$cmdPath.schema.pair.extra", { gate.record() })
    }

    private fun withPair(pair: Map<String, Any?>) = schema(
        "productId" to STRING,
        "quantity" to int64,
        "kind" to enumAB,
        "note" to nullableString,
        "at" to offsetTime,
        "label" to STRING,
        "pair" to pair,
        required = listOf("productId"),
    ) + (CLASS_KEYWORD to "shop.AddItem")

    /** A baseline of generator revision 1 does not say how a class is read, but which fields it had. */
    @ParameterizedTest
    @EnumSource(Held::class)
    fun `a field lost over a baseline of the generator before should be refused, an unchanged class recorded`(
        held: Held,
        @TempDir directory: File,
    ) {
        val gate = Gate(directory)
        gate.given(held.baseline(generatorRevision = 1), held.built(scheduledBaseline))
        gate.record()
        gate.check().assert().isZero()

        gate.given(held.baseline(generatorRevision = 1), held.built(withoutNote()))
        gate.shouldRefuse("$cmdPath.schema.note", { gate.record() })
    }

    private companion object {
        /** As a class says it: `@JsonIgnoreProperties("note")`, and `@JsonAlias("note")` on `remark`. */
        val GIVEN_UP = mapOf("x-wow-given-up" to listOf("note"))
        val RENAMED = mapOf("x-wow-json-alias" to mapOf("remark" to listOf("note")))
    }
}
