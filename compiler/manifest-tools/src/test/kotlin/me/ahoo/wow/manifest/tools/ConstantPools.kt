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
 * The classes the code of a jar or a class directory names: the `CONSTANT_Class` entries of its class files' constant
 * pools (an `instanceof`, a class literal handed to `getAnnotation`, a call's owner), by qualified name. The
 * annotations a class itself carries appear only as descriptors, so they are not found this way.
 */
internal object ConstantPools {
    /** The classes named by the code where [type]'s class file is: a jar, or a directory of classes. */
    fun namedBy(type: Class<*>): Set<String> {
        val location = File(type.protectionDomain.codeSource.location.toURI())
        if (location.isDirectory) {
            return location.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .flatMap { file -> file.inputStream().use { classesOf(DataInputStream(it.buffered())) } }.toSet()
        }
        return JarFile(location).use { jar ->
            jar.entries().asSequence().filter { it.name.endsWith(".class") }
                .flatMap { entry -> jar.getInputStream(entry).use { classesOf(DataInputStream(it.buffered())) } }
                .toSet()
        }
    }

    /** The classes a class file's constant pool names (its `CONSTANT_Class` entries), by qualified name. */
    fun classesOf(input: DataInputStream): List<String> {
        input.readInt()
        input.readInt()
        val count = input.readUnsignedShort()
        val texts = HashMap<Int, String>()
        val classes = ArrayList<Int>()
        var index = 1
        while (index < count) {
            when (val tag = input.readUnsignedByte()) {
                UTF8 -> texts[index] = input.readUTF()
                CLASS -> classes += input.readUnsignedShort()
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
        return classes.mapNotNull { texts[it] }.filterNot { it.startsWith("[") }.map { it.replace('/', '.') }
    }

    private const val UTF8 = 1
    private const val CLASS = 7
    private const val METHOD_HANDLE = 15
    private val TWO_BYTES = setOf(8, 16, 19, 20)
    private val FOUR_BYTES = setOf(3, 4, 9, 10, 11, 12, 17, 18)

    /** `CONSTANT_Long` and `CONSTANT_Double`, which take two slots of the pool. */
    private val EIGHT_BYTES = setOf(5, 6)
}
