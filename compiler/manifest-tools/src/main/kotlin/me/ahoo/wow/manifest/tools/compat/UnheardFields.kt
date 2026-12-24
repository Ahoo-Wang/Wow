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
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.schema.ListedProperties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes

/**
 * An optional field an event gains where a node of the release before cannot tell that it leaves it out (#10399).
 *
 * During a rolling upgrade such a node computes the aggregate's state without a field its class does not know. It names
 * the field in the snapshot, so that a newer node does not go on from it, but only knows what Jackson tells it, and
 * Jackson tells nothing of a field it passes over in an object whose class
 * - has an unwrapped member and is read through its constructor. The schema does not say how a class is read, so one
 *   read through its setters is asked for the same; or
 * - lists the properties it reads ([ListedProperties]).
 *
 * It is told of every other field, which needs nothing.
 */
internal object UnheardFields {
    const val UNWRAPPED = "optional field added beside a @JsonUnwrapped member"
    const val LISTED = "optional field added to a class that lists the ones it reads (@JsonIncludeProperties)"

    /** What is said of an optional field added to an object of [old], the older node's schema, unheard; null when heard. */
    fun inObject(old: Map<String, Any?>, defs: Map<String, Any?>, source: String, path: String): String? = when {
        SchemaShapes.hasUnwrappedMember(old, defs, source = source, path = path) -> UNWRAPPED
        ListedProperties.isIn(old, defs) -> LISTED
        else -> null
    }

    /** [change], an additive one of the event [current] at its baseline's revision: breaking for such a field. */
    fun refused(change: ManifestChange, current: EventManifest): ManifestChange {
        if (change.description != UNWRAPPED && change.description != LISTED) return change
        return change.copy(
            kind = ChangeKind.BREAKING,
            description = "${change.description}, at revision ${current.revision}: during a rolling upgrade a node of " +
                "the older code computes the aggregate's state without it, and Jackson does not tell the node that it " +
                "left the field out, so nothing keeps the newer nodes from going on from that state. Raise the event's " +
                "@Revision, with an @Upgrade from revision ${current.revision} that returns the record as it is: an " +
                "older node then stops at the event",
        )
    }
}
