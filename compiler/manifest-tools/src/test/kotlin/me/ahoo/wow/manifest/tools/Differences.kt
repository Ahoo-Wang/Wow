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

import java.lang.reflect.Modifier
import java.util.Optional

/**
 * Where a value read back is another one than was written, by class and content through every field, so that a map in a
 * list of cards is told, which neither a class's own `equals` nor its JSON tells ([between]).
 */
internal object Differences {
    /** The first path below [path] at which [written] and [read] differ, and how; null when they do not. */
    @Suppress("CyclomaticComplexMethod")
    fun between(written: Any?, read: Any?, path: String = ""): String? = when {
        written == null || read == null -> "$path: $written, read as $read".takeIf { written !== read }
        written is Array<*> && read is Array<*> -> between(written.asList(), read.asList(), path)
        written is Collection<*> && read is Collection<*> ->
            if (written.size != read.size) {
                "$path: ${written.size} elements, read as ${read.size}"
            } else {
                written.zip(read).firstNotNullOfOrNull { (one, other) -> between(one, other, "$path[]") }
            }

        written is Map<*, *> && read is Map<*, *> ->
            if (written.keys != read.keys) {
                "$path: the keys ${written.keys}, read as ${read.keys}"
            } else {
                written.keys.firstNotNullOfOrNull { between(written[it], read[it], "$path{$it}") }
            }

        written is Optional<*> && read is Optional<*> -> between(written.orElse(null), read.orElse(null), "$path?")
        written.javaClass != read.javaClass -> "$path: a ${written.javaClass.name}, read as a ${read.javaClass.name}"
        written is Enum<*> || written.javaClass.name.startsWith("java.") ->
            "$path: $written, read as $read".takeIf { written != read }

        else -> generateSequence<Class<*>>(written.javaClass) { it.superclass }
            .takeWhile { !it.name.startsWith("java.") }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !Modifier.isStatic(it.modifiers) }
            .firstNotNullOfOrNull { field ->
                field.isAccessible = true
                between(field.get(written), field.get(read), "$path.${field.name}")
            }
    }
}
