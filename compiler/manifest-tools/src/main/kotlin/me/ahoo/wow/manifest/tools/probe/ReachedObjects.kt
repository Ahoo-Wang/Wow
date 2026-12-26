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

import me.ahoo.wow.manifest.tools.model.WrittenModel
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Every object a value of a model's root holds, each once: those of [WrittenModel.objects], in their order, then those
 * that are written in the place of another value ([WrappedValues]) or as an any-getter's entries, which the model
 * leaves out of its own (#11158).
 */
internal object ReachedObjects {
    /** Every object of [model] that is written, whatever reads it. */
    fun writtenIn(model: WrittenModel): List<Node.Object> = Walk(model, readBack = false).reached

    /**
     * The objects of [model] that Wow's JSON reads by their own classes, as far as a wrapper decides: what one reads as
     * another value, or whole, is left out ([WrappedValues.isReadBack]).
     */
    fun readBackIn(model: WrittenModel): List<Node.Object> = Walk(model, readBack = true).reached

    private class Walk(private val model: WrittenModel, private val readBack: Boolean) {
        val reached = mutableListOf<Node.Object>()
        private val seen = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()

        init {
            model.objects.forEach(::reach)
            walk(model.root, null)
            // The list grows as each object's own values are walked.
            var next = 0
            while (next < reached.size) {
                val owner = reached[next++]
                owner.properties.forEach { walk(it.node, it) }
                val entry = if (readBack) {
                    WrappedValues.readBackEntryOf(model, owner)
                } else {
                    owner.anyGetterValue?.let { WrappedValues.entryOf(model, it) }
                }
                entry?.let { walk(it, null) }
            }
        }

        private fun reach(owner: Node.Object) {
            if (seen.add(owner)) reached += owner
        }

        private fun walk(node: Node, property: Node.Property?) {
            when (node) {
                is Node.Bean -> reach(model.objectOf(node))
                is Node.Object -> reach(node)
                is Node.Array -> walk(node.element, property)
                is Node.Map -> walk(node.value, property)
                is Node.Reference -> walk(node.content, property)
                is Node.Union -> node.branches.forEach { walk(it.node, property) }
                is Node.Declared -> if (wrapped.enter(node) && (!readBack || WrappedValues.isReadBack(node, property))) {
                    WrappedValues.insideOf(model, node)?.let { walk(it, null) }
                }
                is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }
    }
}
