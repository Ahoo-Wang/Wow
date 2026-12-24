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
 * An optional field an event or a command gains where a node of the release before cannot tell that it leaves it out
 * (#10399).
 *
 * During a rolling upgrade such a node computes the aggregate's state without an event's field its class does not know.
 * It names the field in the snapshot, so that a newer node does not go on from it. A command with such a field it
 * refuses. Both it knows only from Jackson, which tells nothing of a field it passes over in an object whose class
 * - lists the properties it reads ([ListedProperties]);
 * - takes any field, by an any-setter. The schema says only that the class writes more than its properties, so one that
 *   writes more without such a setter is asked for the same;
 * - has an unwrapped member and is read through its constructor. The schema does not say how a class is read, so one
 *   read through its setters is asked for the same; or
 * - has the field already, as a read-only property: it writes a computed one, and reads none.
 *
 * What the schema does not say is not seen, and the guide tells the author of it: a getter the older class ignores
 * (`@JsonIgnore`), a command's class that ignores what it does not know (`ignoreUnknown`, which an event's reader does
 * not take), and what a class whose schema the module declares does beside it.
 */
internal object UnheardFields {
    const val LISTED = "optional field added to a class that lists the ones it reads (@JsonIncludeProperties)"
    const val OPEN = "optional field added to a class that takes any (@JsonAnySetter)"
    const val UNWRAPPED = "optional field added beside a @JsonUnwrapped member"
    const val COMPUTED = "read-only property, a computed one, made a field"

    private val ALL = setOf(LISTED, OPEN, UNWRAPPED, COMPUTED)

    /** What is said of an optional field added to an object of [old], the older node's schema, unheard; null when heard. */
    fun inObject(old: Map<String, Any?>, defs: Map<String, Any?>, source: String, path: String): String? {
        val parts = SchemaShapes.parts(old, defs)
        return when {
            parts.any(ListedProperties::isIn) -> LISTED
            parts.any { (it[SchemaShapes.ADDITIONAL_PROPERTIES] ?: false) != false } -> OPEN
            SchemaShapes.hasUnwrappedMember(old, defs, source = source, path = path) -> UNWRAPPED
            else -> null
        }
    }

    /** [change], an additive one of the event [current] at its baseline's revision: breaking for such a field. */
    fun refused(change: ManifestChange, current: EventManifest): ManifestChange {
        if (change.description !in ALL) return change
        return change.copy(
            kind = ChangeKind.BREAKING,
            description = "${change.description}, at revision ${current.revision}: during a rolling upgrade a node of " +
                "the older code computes the aggregate's state without it, and Jackson does not tell the node that it " +
                "left the field out, so nothing keeps the newer nodes from going on from that state. Raise the event's " +
                "@Revision, with an @Upgrade from revision ${current.revision} that returns the record as it is: an " +
                "older node then stops at the event",
        )
    }

    /**
     * What an optional field a command gains [unheard] breaks during a rollout, a command having no revision to raise:
     * beside an unwrapped member the older node refuses even a `null` (#7793), anywhere else it takes any value.
     */
    fun rollout(unheard: String): String = if (unheard == UNWRAPPED) {
        "field added beside a @JsonUnwrapped member: a node of the earlier release whose class is read through its " +
            "constructor refuses even an unknown null there (wow.command.malformed) until every node runs this " +
            "release; wait for the next major, drop @JsonUnwrapped in an earlier release, or record the break with " +
            "-Pwow.manifest.allowBreaking if the class is not read through its constructor"
    } else {
        "$unheard: until every node runs this release, one of the earlier release takes a command that holds a value " +
            "there and decides it without the value, refusing nothing; wait for the next major, " +
            (if (unheard == LISTED) "drop the list in an earlier release, " else "") +
            "or record the break with -Pwow.manifest.allowBreaking and send no value there until the rollout is over"
    }
}
