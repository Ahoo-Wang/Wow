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

package me.ahoo.wow.manifest.tools.generate

import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.Requiredness
import me.ahoo.wow.manifest.tools.schema.WriteOnlyMarks

/**
 * When Wow's JSON holds a property: whether a body may leave it out or give it as null, and whether it is only written
 * to a reader or only read from a writer, as Wow's JSON reads and writes the class of the property in [models].
 */
internal class Presence(
    models: WrittenModels,
    private val marks: WriteOnlyMarks = WriteOnlyMarks(),
) {
    private val requiredness = Requiredness(models)

    /** Whether a body may not leave the property [member] is out. */
    fun isRequired(member: DescribedMember): Boolean = requiredness.required(member)

    /** Whether the property [member] is, which the JVM holds as [held], takes null. */
    fun takesNull(member: DescribedMember, held: Class<*>): Boolean = requiredness.takesNull(member, held)

    /** Whether Wow's JSON writes the property [member] is and reads nothing back into it. */
    fun isReadOnly(member: DescribedMember): Boolean =
        member.field?.let { marks.readOnly(member.described, it.name) } ?: requiredness.readOnly(member)

    /**
     * Whether Wow's JSON reads the property [member] is and writes none of it; also notes untaken `WRITE_ONLY` marks
     * in [marks] for both field-backed and computed properties.
     */
    fun isWriteOnly(member: DescribedMember, internalName: String = member.name): Boolean =
        if (member.field != null) {
            marks.writeOnly(member)
        } else {
            marks.noteComputed(member.described, internalName)
            false
        }
}
