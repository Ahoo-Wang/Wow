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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.compat.Baseline
import java.io.File

/**
 * A release's build whose classes name each field a stored event may hold and they no longer read, as the gate asks
 * (#10338): what the tests of a removed field's name go on from. [LostEventFieldsTest] and [HistoryRows] hold what
 * happens to a class that names none.
 */
internal object NamedLosses {
    /** Writes [manifest] as the build's Manifest [current], its objects giving up what the baseline beside it had. */
    fun write(manifest: Manifest, current: File) {
        val baseline = File(current.parentFile.parentFile, "manifest/baseline.json")
        ManifestJson.write(if (baseline.isFile) named(manifest, Baseline.read(baseline)) else manifest, current)
    }

    private fun named(manifest: Manifest, recorded: Baseline): Manifest {
        val names = ManifestCompatibility
            .compare(recorded.manifest, manifest, emptyList(), "baseline", "current", recorded.eventTombstones)
            .unreadable.filter { it.lostField }.map { it.path.substringAfterLast('.') }.distinct()
        if (names.isEmpty()) return manifest
        return manifest.copyWith(defs = manifest.defs.mapValues { (_, schema) -> givingUp(schema, names) })
    }

    private fun givingUp(schema: Any?, names: List<String>, part: Boolean = false): Any? = when {
        schema is List<*> -> schema.map { givingUp(it, names, part) }
        // A part that holds a subtype's type id alone is the writer's, no class's.
        schema !is Map<*, *> || part && isTypeId(schema) -> schema
        else -> {
            val inner = schema.mapValues { (keyword, value) -> givingUp(value, names, keyword == "allOf") }
            if (schema["properties"] is Map<*, *>) inner + ("x-wow-given-up" to names) else inner
        }
    }

    private fun isTypeId(part: Map<*, *>): Boolean =
        ((part["properties"] as? Map<*, *>)?.values?.singleOrNull() as? Map<*, *>)?.keys == setOf("const")
}
