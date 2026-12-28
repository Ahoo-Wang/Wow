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

package me.ahoo.wow.architecture

/**
 * Finds the uses of a constant by the very object or class that declares it: `ObjA.DUP` is no use of `ObjB.DUP`, in
 * their own file or in another. A companion's member belongs to the class that holds the companion.
 *
 * @param text the text of a source that uses are looked for in, as long as [MainSource.code]; what does not count as a
 *   use is blank in it.
 */
internal class MemberUses(private val text: (MainSource) -> String = MainSource::templated) {
    private val texts = HashMap<String, String>()

    /** Whether the member [name], declared at [offset] of [source], is used in [source] or in one of [scope]. */
    fun isUsed(source: MainSource, offset: Int, name: String, scope: List<MainSource>): Boolean {
        val owner = source.ownersAt(offset).first()
        return isUsedInside(source, owner, name) ||
            scope.any { it.path != source.path && name in it.identifiers && isUsedFrom(it, source.pkg, owner, name) }
    }

    private fun isUsedInside(source: MainSource, owner: String?, name: String): Boolean {
        val declaring = declaringOwners(source, name)
        return usesOf(source, name).any { use ->
            if (use.qualifier != null) return@any use.qualifier == owner?.substringAfterLast('.')
            // A bare name is the innermost one declared around it, or the only one there is (a subclass's inherited one).
            val nearest = source.ownersAt(use.offset).filter { it in declaring }
            if (nearest.isEmpty()) declaring.size == 1 else nearest.first() == owner
        }
    }

    private fun isUsedFrom(other: MainSource, pkg: String, owner: String?, name: String): Boolean {
        val shadowing = declaringOwners(other, name)
        val uses = usesOf(other, name)
        val bare = uses.any { use -> use.qualifier == null && other.ownersAt(use.offset).none { it in shadowing } }
        if (owner == null) return bare && sees(other, pkg, name)
        val importsMember = listOf("$pkg.$owner", "$pkg.$owner.Companion").any {
            "$it.$name" in other.imports || "$it.*" in other.imports
        }
        if (bare && importsMember) return true
        val ownerName = owner.substringAfterLast('.')
        val seesOwner = sees(other, pkg, owner)
        if (seesOwner && uses.any { it.qualifier == ownerName }) return true
        return (bare && seesOwner && extends(other, ownerName)) || "$pkg.$owner.$name" in textOf(other)
    }

    /** Whether [other] is in [pkg], or imports all of it, [declared] itself or the outermost type that holds it. */
    private fun sees(other: MainSource, pkg: String, declared: String): Boolean =
        other.pkg == pkg || "$pkg.*" in other.imports ||
            listOf(declared, declared.substringBefore('.')).any { "$pkg.$it" in other.imports }

    /** Whether a type of [other] names [ownerName] in its header, and so may inherit its companion's members. */
    private fun extends(other: MainSource, ownerName: String): Boolean {
        val word = Regex("""\b${Regex.escape(ownerName)}\b""")
        return other.types.any { word.containsMatchIn(other.code.substring(it.header)) }
    }

    /** The types of [source] that declare a member [name], null for the top level. */
    private fun declaringOwners(source: MainSource, name: String): Set<String?> =
        Regex("""\bva[lr]\s+${Regex.escape(name)}\b""").findAll(source.code)
            .mapTo(HashSet()) { source.ownersAt(it.range.first).first() }

    /** A place a name is used, and the name before its dot; null for a bare one. */
    private class Use(val offset: Int, val qualifier: String?)

    private fun usesOf(source: MainSource, name: String): List<Use> {
        val code = textOf(source)
        return Regex("""(?:\b(\w+)\s*\.\s*(?:Companion\s*\.\s*)?)?\b${Regex.escape(name)}\b""").findAll(code)
            .filterNot {
                val start = it.range.first
                DECLARATION_END.containsMatchIn(code.substring(maxOf(0, start - WINDOW), start))
            }
            .map { Use(it.range.last, it.groupValues[1].takeUnless { qualifier -> qualifier in OWN_QUALIFIERS }) }
            .toList()
    }

    private fun textOf(source: MainSource): String = texts.getOrPut(source.path) { text(source) }

    private companion object {
        private const val WINDOW = 16

        /** None, or one that names no other type: such a name is resolved as a bare one. */
        private val OWN_QUALIFIERS = setOf("", "Companion", "this")
        private val DECLARATION_END = Regex("""\bva[lr]\s+$""")
    }
}
