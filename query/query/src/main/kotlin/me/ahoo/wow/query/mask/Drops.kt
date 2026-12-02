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

package me.ahoo.wow.query.mask

import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Where a masker's walk ([DeclaredOnly]) tells what it leaves out of [subject] (`the state of shop.order`), which the
 * walk asks once for each path of its schema (#7827): a WARN line naming the path (`card.number`, `cards[]`, `byKey{}`)
 * and no value, for a value of another JSON kind than its schema admits, read or published, and, of a [writer], for
 * the properties a closed object holds that its schema does not declare. Either says the schema does not describe what
 * is stored there: Wow's JSON writes the value otherwise than the generated schema says, or a node of another version
 * wrote it. [within], the property every path of a payload's compile starts with (`state`), is left out of the path.
 *
 * No count goes with it: a line a path is told by once cannot count records, and a count per record is a metric's.
 */
internal class Drops(private val subject: String, val writer: Boolean, private val within: String? = null) {
    fun kind(path: String) = log.warn {
        "Masks leave out of $subject the value at ${shown(path)}: it is of a JSON kind its schema does not admit, " +
            "so it is answered by no read and published by no writer. The schema does not describe what is stored there."
    }

    fun undeclared(path: String) = log.warn {
        "Masks leave out of $subject, as it is published, properties of the object at ${shown(path)} that its schema " +
            "does not declare. The schema does not describe what is stored there."
    }

    /** [path] within the payload: `card.number`; the root's when it is the payload's own. */
    private fun shown(path: String): String {
        val local = within?.let { path.removePrefix(it).removePrefix(".") } ?: path
        return if (local.isEmpty()) "its root" else "[$local]"
    }

    private companion object {
        private val log = KotlinLogging.logger(Drops::class.java.name)
    }
}
