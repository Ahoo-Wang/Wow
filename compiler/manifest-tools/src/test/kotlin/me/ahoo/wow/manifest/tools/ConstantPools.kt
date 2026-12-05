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

import java.io.DataInputStream
import java.io.File
import java.util.jar.JarFile

/**
 * What the code of a jar or a class directory names, read from its class files' constant pools: the classes
 * (`CONSTANT_Class`: an `instanceof`, a class literal handed to `getAnnotation`, a call's owner) and the string
 * constants (`CONSTANT_String`: a qualified name the code matches as text, as the compiler matches an annotation's).
 *
 * It cannot see a name the code builds at run time from parts that are not one constant, a class reached only through
 * another (a bundle's annotations, a serializer a module registers), or an annotation a class itself carries, which
 * appears only as a descriptor. A pass says that every name these constants hold has a row, no more.
 */
internal object ConstantPools {
    /** The classes and the string constants of one class file or of many. */
    data class Names(val classes: Set<String>, val strings: Set<String>) {
        operator fun plus(other: Names) = Names(classes + other.classes, strings + other.strings)
    }

    /** What the code where [type]'s class file is names: a jar, or a directory of classes. */
    fun namedBy(type: Class<*>): Names {
        val location = File(type.protectionDomain.codeSource.location.toURI())
        val empty = Names(emptySet(), emptySet())
        if (location.isDirectory) {
            return location.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .map { file ->
                    file.inputStream().use {
                        namesOf(
                            DataInputStream(it.buffered())
                        )
                    }
                }.fold(empty, Names::plus)
        }
        return JarFile(location).use { jar ->
            jar.entries().asSequence().filter { it.name.endsWith(".class") }
                .map { entry -> jar.getInputStream(entry).use { namesOf(DataInputStream(it.buffered())) } }
                .fold(empty, Names::plus)
        }
    }

    /** What a class file's constant pool names: its `CONSTANT_Class` entries by qualified name, and its strings. */
    fun namesOf(input: DataInputStream): Names {
        input.readInt()
        input.readInt()
        val count = input.readUnsignedShort()
        val texts = HashMap<Int, String>()
        val classes = ArrayList<Int>()
        val strings = ArrayList<Int>()
        var index = 1
        while (index < count) {
            when (val tag = input.readUnsignedByte()) {
                UTF8 -> texts[index] = input.readUTF()
                CLASS -> classes += input.readUnsignedShort()
                STRING -> strings += input.readUnsignedShort()
                in TWO_BYTES -> input.skipNBytes(2)
                METHOD_HANDLE -> input.skipNBytes(3)
                in FOUR_BYTES -> input.skipNBytes(4)
                in EIGHT_BYTES -> {
                    input.skipNBytes(8)
                    index++
                }
                else -> error("constant pool tag $tag")
            }
            index++
        }
        return Names(
            classes.mapNotNull { texts[it] }.filterNot { it.startsWith("[") }.map { it.replace('/', '.') }.toSet(),
            strings.mapNotNull { texts[it] }.toSet(),
        )
    }

    private const val UTF8 = 1
    private const val CLASS = 7
    private const val STRING = 8
    private const val METHOD_HANDLE = 15
    private val TWO_BYTES = setOf(16, 19, 20)
    private val FOUR_BYTES = setOf(3, 4, 9, 10, 11, 12, 17, 18)

    /** `CONSTANT_Long` and `CONSTANT_Double`, which take two slots of the pool. */
    private val EIGHT_BYTES = setOf(5, 6)
}
