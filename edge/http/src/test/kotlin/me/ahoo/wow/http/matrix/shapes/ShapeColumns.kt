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

package me.ahoo.wow.http.matrix.shapes

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.dsl.filter
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.http.matrix.shapes.Shapes.TYPE
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.ManifestCompatibility
import me.ahoo.wow.manifest.tools.ManifestJson
import me.ahoo.wow.manifest.tools.ManifestTools
import me.ahoo.wow.query.engine.CommittedStates
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/** What [column] answers for [case]: the column's own entry, on what the columns before it gave. */
fun answerOf(case: ShapeCase, column: ShapeColumn): ShapeAnswer = when (column) {
    ShapeColumn.BUILD -> refusing { built(case) }
    ShapeColumn.COMPATIBILITY_GATE -> refusing { compatibilityOf(case) }
    ShapeColumn.START -> refusing { if (started(case) == null) ShapeAnswer.NotStarted else ShapeAnswer.Accepted }
    ShapeColumn.TYPESCRIPT_GENERATOR -> refusing { typeScriptFixtureOf(case) }
    else -> {
        val manifest = tryStarted(case)
        if (manifest == null) ShapeAnswer.NotStarted else refusing { ShapeNode(manifest, case).read(column) }
    }
}

private fun tryStarted(case: ShapeCase): Manifest? = try {
    started(case)
} catch (_: Exception) {
    null
}

/**
 * The Manifest compatibility gate (`ManifestCompatibility.compare`): compares [case]'s baseline against its current
 * Manifest when [ShapeCase.baseline] is set, otherwise asserts self-compatibility with zero reported changes.
 */
private fun compatibilityOf(case: ShapeCase): ShapeAnswer {
    val current = tryStarted(case) ?: return ShapeAnswer.NotStarted
    val baseline = case.baseline?.let { startedOn(completed(it)) } ?: current
    val report = ManifestCompatibility.compare(baseline, current)
    return when {
        report.failed -> ShapeAnswer.Refused(ShapePhrases.of(report.render()))
        case.baseline == null && report.changes.isNotEmpty() -> ShapeAnswer.Refused(report.render())
        else -> ShapeAnswer.Accepted
    }
}

/**
 * Verifies [case]'s started Manifest matches the committed entry in `typescript/wow-generator/test/fixtures/shape-matrix.json`
 * that `wow-generator`'s `shapeMatrix.test.ts` generates and type-checks.
 */
private fun typeScriptFixtureOf(case: ShapeCase): ShapeAnswer {
    val current = tryStarted(case) ?: return ShapeAnswer.NotStarted
    val actual = WowJson.mapper.valueToTree<JsonNode>(ManifestTree.write(current))
    val expected = ShapeTypeScriptFixture.entryOf(case.key)
        ?: return ShapeAnswer.Refused(
            "missing ${case.key} in ${ShapeTypeScriptFixture.PATH}: run with -Dwow-test.snapshot.update=true",
        )
    if (expected != actual) {
        return ShapeAnswer.Refused(
            "${case.key} drifted from ${ShapeTypeScriptFixture.PATH}: run with -Dwow-test.snapshot.update=true",
        )
    }
    return ShapeAnswer.Accepted
}

/** [read]'s answer, or the refusal its exception says ([ShapePhrases]), its causes' messages included. */
private fun refusing(read: () -> ShapeAnswer): ShapeAnswer = try {
    read()
} catch (refused: Exception) {
    val messages = generateSequence<Throwable>(refused) { it.cause }.joinToString(" | ") { "${it.message}" }
    ShapeAnswer.Refused(ShapePhrases.of(messages))
}

/** The build: the fragment completed from the classes (when the row declares any), then the class path merged. */
private fun built(case: ShapeCase): ShapeAnswer {
    val fragment = case.declaration?.let(::completed) ?: checkNotNull(case.fragment)
    val entry = classPathOf(fragment)
    ManifestTools.merge(
        classpath = listOf(entry),
        owners = emptyMap(),
        serviceName = null,
        defaultServiceName = SERVICE,
        serviceVersion = null,
        output = Files.createTempFile("shape-merged", ".json").toFile(),
    )
    return ShapeAnswer.Accepted
}

/** The fragment the build completes from [declaration]'s classes (`ManifestTools.completeFragment`). */
internal fun completed(declaration: Declaration): Manifest {
    val input = Files.createTempFile("shape-fragment", ".json").toFile()
    val output = Files.createTempFile("shape-completed", ".json").toFile()
    ManifestJson.write(compilerFragment(declaration), input)
    ManifestTools.completeFragment(input, output, declaration.overrides)
    return ManifestJson.read(output)
}

/** The fragment the compiler writes for [declaration]: its members, each naming its class's schema, no `$defs`. */
private fun compilerFragment(declaration: Declaration): Manifest {
    val fragment = fragmentOf(state = declaration.state.name, event = declaration.event.name, defs = emptyMap())
    val command = declaration.command ?: return fragment
    val name = declaration.commandName ?: command.simpleName
    val routes = if (declaration.commandName != null) {
        listOf(RouteManifest("POST", "/${Shapes.CONTEXT}/${Shapes.AGGREGATE}/{id}/${name.lowercase()}"))
    } else {
        emptyList()
    }
    return fragment.copyWith(
        contexts = fragment.contexts.map { context ->
            context.copyWith(
                aggregates = context.aggregates.map {
                    it.copyWith(
                        commands = listOf(
                            CommandManifest(
                                name,
                                schema = Manifest.schemaRef(command.name),
                                routes = routes,
                                occurredAtProperty = declaration.occurredAt,
                            ),
                        ),
                    )
                },
            )
        },
    )
}

/** A fragment of the one aggregate, its [state] and its event named by their `$defs` keys, holding [defs]. */
fun fragmentOf(state: String, event: String, defs: Map<String, Any?>): Manifest = Manifest(
    contexts = listOf(
        ContextManifest(
            Shapes.CONTEXT,
            aggregates = listOf(
                AggregateManifest(
                    Shapes.AGGREGATE,
                    state = StateManifest(Manifest.schemaRef(state)),
                    events = listOf(EventManifest(Shapes.EVENT, schema = Manifest.schemaRef(event))),
                    queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT), QueryManifest(QueryRoutes.EVENTS)),
                ),
            ),
        ),
    ),
    defs = defs,
)

/**
 * The node's start: `ManifestLoader` over the fragment its class path holds, the row's own when it has one (one the
 * build did not write), else the one the build completed; null when there is none, the build having refused the
 * declaration and no other fragment holding it.
 */
internal fun started(case: ShapeCase): Manifest? {
    val fragment = case.fragment ?: try {
        completed(checkNotNull(case.declaration))
    } catch (_: IllegalStateException) {
        return null
    }
    return startedOn(fragment)
}

/** The node's start, `ManifestLoader` over [fragment], the one its class path holds. */
internal fun startedOn(fragment: Manifest): Manifest {
    val loader = URLClassLoader(arrayOf(classPathOf(fragment).toURI().toURL()), ShapeCase::class.java.classLoader)
    return ManifestLoader(loader).load(ServiceInfo(SERVICE), listOf(PROVIDER))
}

/** A class path entry holding [fragment] where the node and the merge look for it. */
private fun classPathOf(fragment: Manifest): File {
    val entry = Files.createTempDirectory("shape-entry")
    val file = entry.resolve(PROVIDER.fragment).toFile()
    file.parentFile.mkdirs()
    ManifestJson.write(fragment, file)
    return entry.toFile()
}

private const val SERVICE = "shape-service"

/** The binding of the row's fragment, as a module's generated provider names it. */
internal val PROVIDER = object : ModelProvider {
    override val binding: Int = ModelProvider.BINDING
    override val context: String = Shapes.CONTEXT
    override val fragment: String = "META-INF/wow/manifest/${Shapes.CONTEXT}.json"

    override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
}

/**
 * A node that started on [manifest], its stores holding [case]'s stored payloads: the snapshot of the aggregate
 * (version 1) and the one commit of its event. Its reads are the in-process ones, as a caller that may act across
 * scopes in the aggregate's tenant, every query admitted.
 */
private class ShapeNode(manifest: Manifest, private val case: ShapeCase) {
    private val ref = TYPE.ref(Shapes.TENANT, Shapes.ID)
    private val state: JsonNode = tree(case.stored.state)
    private val event: JsonNode = tree(case.stored.event)
    private val masks = PayloadMasks(manifest)

    /** The event's name in the log, and as its masks name it: the aggregate's own, or the schedule's. */
    private val eventRecord = if (case.stored.schedule) Schedules.SCHEDULE_SET else "${Shapes.CONTEXT}.${Shapes.AGGREGATE}.${Shapes.EVENT}"
    private val eventName = if (case.stored.schedule) Schedules.SCHEDULE_SET else Shapes.EVENT
    private val engine = QueryEngine.Builder(manifest)
        .snapshots(
            InMemoryQueryStorage().also {
                it.save(SnapshotRecord(ref, 1, "shape", case.stored.state, firstEventTime = 1, lastEventTime = 1))
            },
        )
        .events(
            InMemoryEventQueryStorage({
                listOf(
                    EventStreamRecord(
                        ref = ref,
                        version = 1,
                        commandId = "c-1",
                        requestId = "r-1",
                        commandType = "${Shapes.CONTEXT}.${Shapes.AGGREGATE}.Note",
                        commitTime = 1,
                        events = listOf(EventRecord(eventRecord, 1, case.stored.event)),
                        scope = Scope.NONE,
                    ),
                )
            }),
        )
        .masks(masks)
        .policies(listOf(QueryPolicy { _, _ -> MatchAllFilter }))
        .build()
    private val api = InProcessQueryApi(
        engine,
        ReadModels.NONE,
        latest = CommittedStates { committed ->
            Snapshot(committed, 1, Scope.NONE, emptyMap(), false, null, 1, 1, state.deepCopy())
        },
    )
    private val caller = Caller.of(tenantId = Shapes.TENANT, subject = "reader", crossScope = true)

    fun read(column: ShapeColumn): ShapeAnswer = when (column) {
        ShapeColumn.STATE_READ -> readOf(STATE to checkNotNull(runBlocking { queries().state(ref) }).state)
        ShapeColumn.EVENT_READ -> readOf(EVENT to events().single()["events"][0]["body"])
        ShapeColumn.QUERY -> {
            val found = snapshots(pathsFilter())
            if (found.isEmpty()) {
                ShapeAnswer.Refused("no record matches ${case.paths.keys}")
            } else {
                readOf(STATE to found.single()["state"])
            }
        }

        ShapeColumn.PUBLISHED_STREAM -> {
            // The state's mask as the node's sinks take it when it assembles them, an event's at its first record.
            val stateMask = masks.stateMaskOf(TYPE, revealsDisplay = false)
            val eventMask = masks.eventMaskOf(TYPE, eventName, revealsDisplay = false)
            readOf(
                STATE to (stateMask?.invoke(state.deepCopy()) ?: state),
                EVENT to (eventMask?.invoke(event.deepCopy()) ?: event),
            )
        }

        else -> error("$column reads nothing")
    }

    private fun queries() = api.of(caller).snapshots(TYPE)

    /** Each of the row's query paths equal to its stored value; every record when the row names none. */
    private fun pathsFilter(): FilterExpression = if (case.paths.isEmpty()) {
        MatchAllFilter
    } else {
        filter { case.paths.forEach { (path, value) -> path eq value } }
    }

    private fun snapshots(filter: FilterExpression): List<ObjectNode> =
        runBlocking { queries().dynamic(ObjectNode::class.java).list(ListQuery(filter)).toList() }

    private fun events(): List<ObjectNode> = runBlocking {
        api.of(caller).events(TYPE).dynamic(ObjectNode::class.java).list(ListQuery(MatchAllFilter)).toList()
    }

    /**
     * [payloads] read against the row's leaves: each leaf masked, raw or absent; the plain value kept; and no raw
     * value of the row's anywhere in the bytes but at a leaf read raw.
     */
    private fun readOf(vararg payloads: Pair<String, JsonNode>): ShapeAnswer.Read {
        val leaves = linkedMapOf<String, Leaf>()
        var plainKept = true
        var leaked = false
        payloads.forEach { (payload, read) ->
            val plain = if (payload == EVENT) case.stored.eventPlain else "/note"
            plainKept = plainKept && read.at(plain).let { it.isString && it.asString() == Shapes.PLAIN }
            val rest = read.deepCopy()
            case.stored.leaves.forEach { (pointer, raw) ->
                val leaf = leafOf(read.at(pointer), raw)
                leaves["$payload#$pointer"] = leaf
                if (leaf == Leaf.RAW) removeAt(rest, pointer)
            }
            leaked = leaked || case.stored.leaves.values.any { raw -> raw in rest.toString() }
        }
        return ShapeAnswer.Read(leaves, plainKept, leaked)
    }

    private companion object {
        const val STATE = "state"
        const val EVENT = "event"

        fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

        fun leafOf(node: JsonNode, raw: String): Leaf = when {
            node.isMissingNode || node.isNull -> Leaf.ABSENT
            node.isString && node.asString() == raw -> Leaf.RAW
            else -> Leaf.MASKED
        }

        /** [tree] without the value at [pointer], so a raw value read raw there is not counted as leaked. */
        fun removeAt(tree: JsonNode, pointer: String) {
            val parent = tree.at(pointer.substringBeforeLast('/').ifEmpty { "" })
            val name = pointer.substringAfterLast('/')
            (parent as? ObjectNode)?.remove(name)
        }
    }
}

/**
 * Committed cross-stack fixture (`typescript/wow-generator/test/fixtures/shape-matrix.json`) linking the JVM shape
 * matrix's started Manifests to `wow-generator`'s TypeScript compilation tests without reading `.kt` paths from TS.
 */
internal object ShapeTypeScriptFixture {
    val PATH: Path = Path.of("..", "..", "typescript", "wow-generator", "test", "fixtures", "shape-matrix.json")
    val UPDATE: Boolean = System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)

    private val loaded: Map<String, JsonNode> by lazy { readEntries() }

    fun entryOf(key: String): JsonNode? = loaded[key]

    fun expectedTree(rows: List<ShapeCase>): JsonNode {
        val entries = linkedMapOf<String, Any?>()
        rows.forEach { row ->
            val manifest = tryStarted(row) ?: return@forEach
            entries[row.key] = ManifestTree.write(manifest)
        }
        return WowJson.mapper.valueToTree(entries)
    }

    fun expectedText(rows: List<ShapeCase>): String =
        ManifestJson.pretty(WowJson.mapper.treeToValue(expectedTree(rows), Map::class.java)) + "\n"

    fun existingTree(): JsonNode? {
        val file = PATH.toFile()
        if (!file.isFile) return null
        return WowJson.mapper.readTree(file)
    }

    private fun readEntries(): Map<String, JsonNode> {
        val tree = existingTree() ?: return emptyMap()
        if (!tree.isObject) return emptyMap()
        val entries = linkedMapOf<String, JsonNode>()
        tree.properties().forEach { (key, value) -> entries[key] = value }
        return entries
    }
}
