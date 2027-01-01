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

import me.ahoo.wow.manifest.tools.model.KotlinArguments
import me.ahoo.wow.manifest.tools.model.KotlinHolder
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's refusal of a container whose nested `null` its class allows and Wow's JSON refuses to read back. The Kotlin
 * module refuses a `null` element of a constructor's parameter by the type of its first level alone (`List<List<T?>>`
 * holds a `List<T?>`, never null), and Jackson gives the property's one answer to every container nested in it. A
 * parameter typed by its class's type parameter (`Page<T>(val items: List<T>)`) is asked before `T` is known, so
 * `Page<String?>` is refused at its first level. Such a value is written, and then fails its replay, its snapshot's load
 * or its request.
 *
 * A property is refused only where its reader does refuse ([Node.Property.refusesNullContent]): a `List<String?>` reads
 * its nulls back, and so does a `var` of the class's body, which the Kotlin module does not ask about. One read by a
 * deserializer or a converter of its own is not asked. A declared schema excuses none: it does not change the reader.
 *
 * States, events, commands and the requests of service routes are asked; a route's response is never read by the node.
 */
internal object NullContents {
    /**
     * How deep the containers of one property are followed: a value class may hold a list of itself, and no property
     * nests as many.
     */
    private const val DEEPEST = 16

    /** Fails on each such property of [statesAndEvents], and of [received], the commands and the route requests. */
    fun refuse(
        statesAndEvents: Collection<Class<*>>,
        received: Collection<Class<*>>,
        models: WrittenModels,
    ) {
        val stored = statesAndEvents.distinct().map { it to models.of(it, StateJson.mapper, StateJson.mapper) }
        val sent = received.distinct().map { it to models.of(it, StateJson.mapper, WowJson.mapper) }
        val found = (stored + sent).flatMap { (root, model) ->
            Walk(model).also { it.walk(root.name) }.found
        }.distinct()
        check(found.isEmpty()) { problem(found) }
    }

    private fun problem(found: List<String>): String =
        "Containers that may hold a null Wow's JSON does not read back: ${found.joinToString("; ")}. Jackson refuses a " +
            "null at every level of a constructor parameter's container when its first level takes none, and where that " +
            "level is a type parameter, so a value holding one is written and then fails its replay, its snapshot's " +
            "load or its request. Make the nested type non-null, hold each inner container in a class of its own " +
            "(List<Row> of Row(val cells: List<String?>)), or give the property a deserializer of its own " +
            "(@JsonDeserialize(using = …)). No schema override lets it through."

    private class Walk(model: WrittenModel) : PayloadWalk(model) {
        val found = mutableListOf<String>()

        override fun enters(node: Node, path: String, property: Node.Property?): Boolean =
            node !is Node.Declared || WrappedValues.isReadBack(node, property)

        override fun entersObject(owner: Node.Object, path: String): Boolean = owner.readsProperties

        override fun entersProperty(owner: Node.Object, property: Node.Property, path: String): Boolean {
            if (property.read == null || isReadByItsOwn(property)) return false
            if (property.refusesNullContent) {
                val type = KotlinHolder(owner.type.rawClass, owner.kotlinType).typeOf(property.members)
                nullIn(type, depth = 0)?.let { content ->
                    found += "$path (${owner.type.rawClass.name}#${property.internalName}: $type holds $content)"
                }
            }
            return true
        }

        override fun walkExtra(owner: Node.Object, path: String) {
            if (!owner.anySetterReadWhole) {
                owner.anySetterValue?.let { walkNode(model.laterAt(it), "$path{}", null) }
            }
        }

        /** Whether a deserializer or a converter of the property's own reads it: one only read has no other node. */
        private fun isReadByItsOwn(property: Node.Property): Boolean {
            if (property.readWhole) return true
            val node = property.node as? Node.Declared ?: return false
            return !property.written && node.written == null && node.ref == null
        }

        /**
         * The first type that takes null of what a container or reference [kotlin] contains at any level, asked of the
         * Kotlin reader type directly so a custom writer with the default reader is still checked.
         */
        private fun nullIn(kotlin: KType?, depth: Int): KType? {
            if (kotlin == null || depth > DEEPEST) return null
            val raw = (kotlin.classifier as? KClass<*>)?.javaObjectType ?: return null
            if (raw.isAnnotationPresent(JvmInline::class.java)) {
                val held = KotlinArguments.reflected {
                    raw.kotlin.primaryConstructor?.parameters?.singleOrNull()?.type
                        ?.let { KotlinArguments.resolved(it, KotlinArguments.bindingsOf(raw.kotlin, kotlin)) }
                }
                return nullIn(held, depth + 1)
            }
            val content = contentOf(raw, kotlin) ?: return null
            return if (KotlinMembers.takesNull(content)) content else nullIn(content, depth + 1)
        }

        private fun contentOf(raw: Class<*>, kotlin: KType): KType? = when {
            raw.isArray || Collection::class.java.isAssignableFrom(raw) ||
                Map::class.java.isAssignableFrom(raw) ||
                Optional::class.java.isAssignableFrom(raw) ||
                AtomicReference::class.java.isAssignableFrom(raw) ->
                KotlinArguments.contentOf(StateJson.mapper.constructType(raw), kotlin)
            else -> null
        }
    }
}
