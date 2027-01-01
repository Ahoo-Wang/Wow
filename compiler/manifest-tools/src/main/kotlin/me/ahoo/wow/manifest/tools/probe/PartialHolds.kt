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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * What a property that is written and read back still loses: the values its `@JsonInclude` leaves out, and the nulls
 * its `@JsonSetter` skips or replaces. The state's check ([UnheldStateMembers]) and the event's ([UnheldEventMembers])
 * ask the same.
 *
 * What a filter of the domain's leaves out (`CUSTOM`) is not theirs to ask: no rule says which values that is, and it
 * is asked of every member, not the assignable ones alone ([CustomInclusionProbe]).
 */
internal object PartialHolds {
    private val UNSUPPRESSED = setOf(Node.Suppressed.NEVER, Node.Suppressed.CUSTOM)

    /** Whether [property] is written or read for some values only, which the round-trip probe checks. */
    fun isPartiallyHeld(property: Node.Property): Boolean =
        property.suppressed !in UNSUPPRESSED || property.contentSuppressed !in UNSUPPRESSED ||
            property.nullHandling != Node.NullHandling.SET || property.contentNullHandling != Node.NullHandling.SET

    /**
     * Checks whether a held or bridged member loses values omitted by `@JsonInclude` (value or content) or
     * skipped/replaced by `@JsonSetter(nulls / contentNulls = SKIP / AS_EMPTY)` when round-tripped through
     * [StateJson.mapper] (#9212, #9291, #9320, #10175).
     */
    fun whyLost(
        slot: StateRoundTripProbe.Slot?,
        properties: List<Node.Property>,
        bridged: Boolean,
    ): Why? {
        if (slot == null) return null
        val suppressedModes = properties.asSequence()
            .map { it.suppressed }
            .filter { it !in UNSUPPRESSED }
            .distinct()
        if (suppressedModes.any { StateRoundTripProbe.losesSuppressed(slot, it) }) {
            return Why.PARTIAL_INCLUDE
        }
        val contentSuppressedModes = properties.asSequence()
            .map { it.contentSuppressed }
            .filter { it !in UNSUPPRESSED }
            .distinct()
        if (contentSuppressedModes.any {
                StateRoundTripProbe.losesContentSuppressed(slot, it, fallbackWhenUninstantiable = !bridged)
            }
        ) {
            return Why.PARTIAL_INCLUDE
        }
        val nullModes = properties.asSequence()
            .map { it.nullHandling }
            .filter { it != Node.NullHandling.SET }
            .distinct()
        if (nullModes.any { StateRoundTripProbe.losesNull(slot, it, fallbackWhenUninstantiable = !bridged) }) {
            return Why.NULLS_HANDLING
        }
        val contentNullModes = properties.asSequence()
            .map { it.contentNullHandling }
            .filter { it != Node.NullHandling.SET }
            .distinct()
        if (contentNullModes.any {
                StateRoundTripProbe.losesContentNull(slot, it, fallbackWhenUninstantiable = !bridged)
            }
        ) {
            return Why.NULLS_HANDLING
        }
        return null
    }
}
