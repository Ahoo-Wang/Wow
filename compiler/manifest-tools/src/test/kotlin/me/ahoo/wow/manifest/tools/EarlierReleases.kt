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
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.EventTombstones
import me.ahoo.wow.manifest.tools.compat.StoredCommands
import java.io.File

/**
 * The gate over the releases of a service before #10338, which let an event lose a field that no class gives up: its
 * committed baselines record such fields, and what the gate holds of a name that comes back it holds of those. Each
 * answer is the gate's, but for the refusal of the lost fields alone, which [EventReadsTest] and [HistoryRows] hold.
 */
internal object EarlierReleases {
    /** Records as the gate does; a build it refuses for its lost fields alone, as a Wow before did. */
    fun record(
        current: File,
        baseline: File,
        allowBreaking: Boolean,
        report: File,
        owner: String,
        discardHistory: Boolean = false,
    ) = butLostFields {
        ManifestTools.recordBaseline(current, baseline, allowBreaking, report, owner, discardHistory = discardHistory)
    } ?: run {
        val existing = Baseline.read(baseline)
        val built = ManifestJson.read(current)
        val base = Baseline.of(built, Baseline.majorOf(built.service?.version) ?: existing.line)
        base.copy(
            eventTombstones = EventTombstones.next(existing, base.manifest),
            storedCommands = StoredCommands.next(existing, base.manifest, emptyList(), base.generatorRevision),
        ).write(baseline)
        report.writeText("")
    }

    fun check(baseline: File, current: File, report: File, owner: String): Int =
        butLostFields { ManifestTools.checkCompatibility(baseline, current, report, owner) } ?: 0

    private fun <T> butLostFields(gate: () -> T): T? = try {
        gate()
    } catch (refused: IllegalStateException) {
        val message = refused.message.orEmpty()
        if ("to what its stored events read at their revision" !in message) throw refused
        if (OneSubtypeFixtures.UNREADABLE in message || "within its compatibility line" in message) throw refused
        val told = message.lines().filter { it.startsWith("  - ") }
        told.assert().allMatch { "neither reads nor names as given up" in it }
        null
    }
}
