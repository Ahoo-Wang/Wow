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

import me.ahoo.wow.manifest.tools.model.attempt
import tools.jackson.databind.JavaType
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.EnumMap
import java.util.EnumSet
import java.util.LinkedList
import java.util.PriorityQueue
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.LinkedBlockingDeque

/** Empty-container construction helpers for [StateSnapshotProbe]. */
internal object ProbeContainers {
    fun newEmptyContainer(type: JavaType): Any? {
        val raw = type.rawClass
        if (raw == EnumMap::class.java) {
            val keyClass = type.keyType.rawClass
            if (!keyClass.isEnum) return null
            return newEnumMap<Nothing>(keyClass)
        }
        if (EnumSet::class.java.isAssignableFrom(raw)) {
            val elemClass = type.contentType.rawClass
            if (!elemClass.isEnum) return null
            return newEnumSet<Nothing>(elemClass)
        }
        return newEmptyContainer(raw)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <E : Enum<E>> newEnumMap(keyClass: Class<*>): EnumMap<E, Any?> = EnumMap(keyClass as Class<E>)

    @Suppress("UNCHECKED_CAST")
    private fun <E : Enum<E>> newEnumSet(elemClass: Class<*>): EnumSet<E> = EnumSet.noneOf(elemClass as Class<E>)

    fun newEmptyContainer(type: Class<*>): Any? {
        val isCollection = Collection::class.java.isAssignableFrom(type)
        val isMap = Map::class.java.isAssignableFrom(type)
        val isIterable = Iterable::class.java.isAssignableFrom(type)
        if (!isCollection && !isMap && !isIterable) return null
        if (!type.isInterface && !Modifier.isAbstract(type.modifiers)) {
            attempt { type.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }
                ?.takeIf(type::isInstance)
                ?.let { return it }
        }
        val fallbacks: List<() -> Any> = when {
            isMap -> listOf(
                { LinkedHashMap<Any?, Any?>() },
                { TreeMap<Any?, Any?>() },
                { ConcurrentHashMap<Any?, Any?>() },
                { ConcurrentSkipListMap<Any?, Any?>() }
            )
            else -> listOf(
                { ArrayList<Any?>() },
                { LinkedHashSet<Any?>() },
                { TreeSet<Any?>() },
                { ArrayDeque<Any?>() },
                { LinkedList<Any?>() },
                { PriorityQueue<Any?>() },
                { LinkedBlockingDeque<Any?>() }
            )
        }
        return fallbacks.firstNotNullOfOrNull { create -> create().takeIf(type::isInstance) }
    }

    /** Runs a container probe operation, returning null when the container itself rejects the key or element. */
    fun <T> tryMutate(block: () -> T): T? = try {
        block()
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: ClassCastException) {
        null
    } catch (_: NullPointerException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}
