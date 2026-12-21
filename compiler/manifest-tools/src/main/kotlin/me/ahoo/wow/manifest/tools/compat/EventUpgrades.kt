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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import tools.jackson.core.JacksonException
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * The earliest revision a typed consumer on the JVM with the service's api reads of each of its events, keyed
 * `context.aggregate.Event`, as [baseline] recorded it ([Baseline.EVENT_UPGRADES]) and as the build's class path
 * lists it now ([current], [EventUpgrades.onClasspath]): the start of the run of `@Upgrade` functions the event's class
 * carries that ends at its revision (#7644). An event the baseline has no entry for was read at its revision alone.
 * The class path lists every event whose class the service takes from a dependency, its api module; one it does not
 * list has its class compiled in the service, which no consumer of another context takes ([judges]).
 */
internal class EventFloors(private val baseline: Map<String, Int>, private val current: Map<String, Int>) {
    /** Whether a consumer of another context may take the class of the event [key]: its api module lists it. */
    fun judges(key: String): Boolean = key in current

    fun baselineOf(key: String, event: EventManifest): Int = floorOf(baseline, key, event)

    fun currentOf(key: String, event: EventManifest): Int = floorOf(current, key, event)

    private fun floorOf(floors: Map<String, Int>, key: String, event: EventManifest): Int =
        floors[key]?.coerceAtMost(event.revision) ?: event.revision
}

/** Reads the floors a module's compiler writes ([Manifest.EVENT_UPGRADES_DIRECTORY]) and the baseline's record of them. */
internal object EventUpgrades {
    private val mapper = jacksonObjectMapper()

    /** Decodes [raw], the baseline's `eventUpgrades`, or empty when absent: each a revision of 1 or more. */
    fun read(file: File, raw: Any?): Map<String, Int> {
        if (raw == null) return emptyMap()
        val at = Baseline.EVENT_UPGRADES
        val entries = raw as? Map<*, *> ?: throw UnreadableBaselineException(
            file,
            "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
        )
        return entries.entries.associate { (key, value) ->
            val floor = floorOf(value) ?: throw UnreadableBaselineException(
                file,
                "at $at.$key: expected a revision of 1 or more, got ${SchemaShapes.jsonTypeName(value)} $value",
            )
            key.toString() to floor
        }
    }

    /** Encodes [floors] as the baseline's `eventUpgrades`, sorted by key. */
    fun write(floors: Map<String, Int>): Map<String, Any?> = floors.toSortedMap()

    /** The floors of [manifest]'s events in [found], those below the event's revision: what a baseline records. */
    fun of(manifest: Manifest, found: Map<String, Int>): Map<String, Int> =
        manifest.contexts.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                aggregate.events.mapNotNull { event ->
                    val key = "${context.name}.${aggregate.name}.${event.name}"
                    found[key]?.takeIf { it < event.revision }?.let { key to it }
                }
            }
        }.toMap(sortedMapOf())

    /**
     * The floors the modules on [classpath], directories or jars, list ([Manifest.EVENT_UPGRADES_DIRECTORY]), the first
     * one found of a key kept. A list that is not a JSON object of revisions fails, naming where it was found.
     */
    fun onClasspath(classpath: List<File>): Map<String, Int> {
        val floors = linkedMapOf<String, Int>()
        classpath.forEach { entry ->
            resources(entry) { source, input -> parse(source, input).forEach(floors::putIfAbsent) }
        }
        return floors
    }

    private fun resources(entry: File, each: (String, InputStream) -> Unit) {
        val directory = Manifest.EVENT_UPGRADES_DIRECTORY
        when {
            entry.isDirectory -> File(entry, directory).walkTopDown()
                .filter { it.isFile && it.name.endsWith(JSON) }
                .sortedBy { it.invariantSeparatorsPath }
                .forEach { file -> file.inputStream().use { each(file.path, it) } }

            entry.isFile && entry.name.endsWith(".jar") -> ZipFile(entry).use { jar ->
                jar.entries().asSequence()
                    .filter { !it.isDirectory && it.name.startsWith("$directory/") && it.name.endsWith(JSON) }
                    .sortedBy { it.name }
                    .forEach { resource ->
                        jar.getInputStream(resource).use { each("${entry.path}!/${resource.name}", it) }
                    }
            }
        }
    }

    private fun parse(source: String, input: InputStream): Map<String, Int> {
        val tree = try {
            mapper.readValue(input, Any::class.java)
        } catch (failure: JacksonException) {
            throw IllegalStateException(
                "$source cannot be read as event upgrade floors: ${failure.originalMessage}",
                failure,
            )
        }
        val entries = tree as? Map<*, *>
            ?: error("$source cannot be read as event upgrade floors: expected a JSON object of revisions.")
        return entries.entries.associate { (key, value) ->
            val floor = floorOf(value)
                ?: error("$source cannot be read as event upgrade floors: at $key, expected a revision of 1 or more.")
            key.toString() to floor
        }
    }

    private fun floorOf(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.takeIf { it <= Int.MAX_VALUE }?.toInt()
        else -> null
    }?.takeIf { it >= 1 }

    private const val JSON = ".json"
}

/**
 * The earliest revision a typed consumer reads of an event of a published stream ([topics]) raised from the
 * [baseline]'s: breaking (#7644). A consumer on the JVM with the service's api reads a record published at an earlier
 * revision through the `@Upgrade` functions the event's class carries; one moved back to the domain module, or never
 * written there, leaves the records it read unread, and the consumer parks them for good. A service that does not
 * publish the aggregate has no such consumer, and neither has an event whose class the service compiles. Without
 * [Changes.floors] (the public comparison, which reads no class path), nothing is judged.
 */
internal fun Changes.floorRaised(
    path: String,
    scope: String,
    baseline: EventManifest,
    current: EventManifest,
    topics: List<String>,
) {
    val floors = floors ?: return
    if (topics.isEmpty() || !floors.judges("$scope.${current.name}")) return
    val was = floors.baselineOf("$scope.${baseline.name}", baseline)
    val now = floors.currentOf("$scope.${current.name}", current)
    if (now <= was) return
    val from = if (now - 1 == was) "revision $was" else "revisions $was to ${now - 1}"
    breaking(
        "$path.upgrades",
        "the earliest revision a typed consumer on the JVM reads of the event ${current.name}, which the published " +
            "stream ${topics.joinToString(", ")} carries, raised from $was to $now: a consumer that takes this api " +
            "parks its records published at $from for good, as nothing on the event's class upgrades them. Write " +
            "the @Upgrade functions of ${current.name} from $from in the companion object of " +
            "${schemaClassName(current.schema, schemas.currentDefs)?.replace('$', '.') ?: "the event's class"} " +
            "(a static method of a Java class), in its api module, not in the domain module",
    )
}

/**
 * [description], a raised revision's, with what a consumer reads of the event of a published stream ([topics]) since
 * (#7644): a typed one on the JVM from its floor on, one generated from the Manifest its current revision alone.
 */
internal fun Changes.raisedText(
    description: String,
    scope: String,
    current: EventManifest,
    topics: List<String>,
): String {
    val floors = floors ?: return description
    if (topics.isEmpty()) return description
    val generated = "A consumer generated from the Manifest reads revision ${current.revision} alone"
    val key = "$scope.${current.name}"
    if (!floors.judges(key)) return "$description. $generated"
    return "$description. A typed consumer on the JVM with this api reads its records from revision " +
        "${floors.currentOf(key, current)} on. $generated"
}
