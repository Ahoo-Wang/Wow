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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import tools.jackson.core.JacksonException
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File

/** A baseline [file] that could not be parsed or decoded as a Manifest baseline. */
internal class UnreadableBaselineException(
    val file: File,
    val reason: String,
    cause: Throwable? = null,
) : IllegalStateException(
    "${file.name} cannot be read as a Manifest baseline: $reason. Expected a valid Manifest baseline JSON object.",
    cause,
)

/**
 * A service's committed Manifest baseline: its Manifest without its version, which moves with every release, the
 * compatibility [line] it was recorded on (the major version of the service then, which moves once per major), and the
 * [generatorRevision] of the schema generator ([SchemaIntrospector.REVISION]) that produced it (#8551).
 *
 * Within its line the contract only grows: a breaking change needs the service's next major version
 * ([allowsBreaking]). A pre-release of a major's first version (`11.0.0-alpha.1`, Wow's own `10.0.0-beta.2`) keeps the
 * line open: until that major's first release nothing is promised, so it may break. The line is the contract's alone:
 * no version makes the service's own stored history readable again, so a change that leaves it unreadable
 * ([ChangeKind.UNREADABLE]) is refused on every line, whatever the version (#8431).
 */
internal data class Baseline(
    val manifest: Manifest,
    val line: Int?,
    val generatorRevision: Int = SchemaIntrospector.REVISION,
    val lostNames: LostNames = LostNames.EMPTY,
    val storedCommands: Set<String> = emptySet(),
    val eventUpgrades: Map<String, Int> = emptyMap(),
    val legacy: LegacyRemovedFields? = null,
) {
    init {
        require(generatorRevision >= 1) { "A schema generator revision starts at 1, got $generatorRevision." }
    }

    /**
     * Whether its schemas (including `x-wow-given-up` in `$defs`) are compared with this generator's: its own, or those
     * of one that only says less. When false, [LostNames] and [storedCommands] are carried forward without diffing
     * schemas across generator revisions.
     */
    val isCompared: Boolean
        get() = generatorRevision in SchemaIntrospector.COMPARED_SINCE..SchemaIntrospector.REVISION

    companion object {
        /** The baseline's property of its line, beside the Manifest's own. */
        const val LINE = "line"

        /** The baseline's property of the schema-generator revision that produced it, beside [LINE]. */
        const val GENERATOR_REVISION = "generatorRevision"

        /**
         * The baseline's stored names no class in `$defs` names in `x-wow-given-up`: removed computed properties, type
         * ids of types that became plain classes, and fields of subtypes removed whole (#10491).
         */
        const val LOST_NAMES = "lostNames"

        /**
         * The baseline's commands that left `schedules` whose bodies pending timers may still hold (#8943,
         * #10491): written only when one has an entry.
         */
        const val STORED_COMMANDS = "storedCommands"

        /**
         * The baseline's earliest revision a typed consumer reads of each event whose class carries its `@Upgrade`
         * functions, below the event's revision ([EventUpgrades], #7644): written only when one has an entry.
         */
        const val EVENT_UPGRADES = "eventUpgrades"

        /** Legacy removed-field member refused with migration instructions (#10491). */
        internal const val LEGACY_EVENT_TOMBSTONES = "eventTombstones"

        private val mapper = jacksonObjectMapper()
        private val OPEN = Regex("""\d+\.0\.0-.+""")

        fun read(file: File): Baseline {
            val content = file.readText()
            if (content.isBlank()) unreadable(file, "the file is empty")
            val parsed = try {
                mapper.readValue(content, Any::class.java)
            } catch (failure: JacksonException) {
                unreadable(file, "invalid JSON (${failure.originalMessage})", failure)
            }
            val tree = parsed as? Map<*, *>
                ?: unreadable(file, "expected a JSON object, got ${SchemaShapes.jsonTypeName(parsed)}")
            val line = when (val raw = tree[LINE]) {
                null -> null
                is Int -> raw
                is Long -> raw.toInt()
                else -> unreadable(file, "at $LINE: expected an integer, got ${SchemaShapes.jsonTypeName(raw)}")
            }
            val generatorRevision = readGeneratorRevision(file, tree[GENERATOR_REVISION])
            val lostNames = if (LOST_NAMES in tree) LostNames.read(file, tree[LOST_NAMES]) else LostNames.EMPTY
            val storedCommands = StoredCommands.read(file, tree[STORED_COMMANDS])
            val eventUpgrades = EventUpgrades.read(file, tree[EVENT_UPGRADES])
            val legacy = LegacyRemovedFields.read(file, tree)
            val manifest = try {
                ManifestTree.readRecorded(tree, ManifestTree.ReadMode.Strict)
            } catch (failure: IllegalArgumentException) {
                unreadable(file, failure.message ?: "invalid Manifest structure", failure)
            } catch (failure: IllegalStateException) {
                unreadable(file, failure.message ?: "invalid Manifest structure", failure)
            }
            return Baseline(manifest, line, generatorRevision, lostNames, storedCommands, eventUpgrades, legacy)
        }

        private fun readGeneratorRevision(file: File, raw: Any?): Int = when (raw) {
            null -> unreadable(file, "missing $GENERATOR_REVISION: expected a positive integer")
            is Int -> raw.takeIf { it >= 1 }
                ?: unreadable(file, "at $GENERATOR_REVISION: expected a positive integer, got $raw")
            is Long -> raw.takeIf { it in 1L..Int.MAX_VALUE }?.toInt()
                ?: unreadable(file, "at $GENERATOR_REVISION: expected a positive integer, got $raw")
            else -> unreadable(
                file,
                "at $GENERATOR_REVISION: expected a positive integer, got ${SchemaShapes.jsonTypeName(raw)}",
            )
        }

        private fun unreadable(file: File, reason: String, cause: Throwable? = null): Nothing =
            throw UnreadableBaselineException(file, reason, cause)

        /** [manifest] as a baseline records it: without its service's version. */
        fun of(
            manifest: Manifest,
            line: Int?,
            generatorRevision: Int = SchemaIntrospector.REVISION,
            lostNames: LostNames = LostNames.EMPTY,
            storedCommands: Set<String> = emptySet(),
        ): Baseline = Baseline(
            manifest.copyWith(service = manifest.service?.copyWith(version = null)),
            line,
            generatorRevision,
            lostNames,
            storedCommands,
        )

        /** The major version of [version] (`10` of `10.1.0`), null for none or one that is no number. */
        fun majorOf(version: String?): Int? = version?.substringBefore('.')?.toIntOrNull()

        /** Whether [version] is a pre-release of a major's first version, which keeps the line open. */
        fun opens(version: String?): Boolean = version != null && OPEN.matches(version)

        /**
         * Whether a service at [version] may break the contract of the [line]: it is of a later major, or a pre-release
         * of a major's first version. The contract only: never what leaves its stored history unreadable.
         */
        fun allowsBreaking(line: Int?, version: String?): Boolean {
            if (opens(version)) return true
            val major = majorOf(version) ?: return false
            return line != null && major > line
        }
    }

    /** The JSON tree [write] writes: the Manifest's, with [LINE] and [GENERATOR_REVISION] after its format. */
    fun tree(): Map<String, Any?> {
        val tree = LinkedHashMap<String, Any?>()
        ManifestTree.write(manifest).forEach { (key, value) ->
            tree[key] = value
            if (key == "format") {
                if (line != null) tree[LINE] = line
                tree[GENERATOR_REVISION] = generatorRevision
            }
        }
        if (!lostNames.isEmpty()) {
            tree[LOST_NAMES] = LostNames.write(lostNames)
        }
        if (storedCommands.isNotEmpty()) {
            tree[STORED_COMMANDS] = StoredCommands.write(storedCommands)
        }
        if (eventUpgrades.isNotEmpty()) {
            tree[EVENT_UPGRADES] = EventUpgrades.write(eventUpgrades)
        }
        return tree
    }

    fun write(file: File) {
        file.parentFile.mkdirs()
        file.writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(tree()) + "\n")
    }
}
