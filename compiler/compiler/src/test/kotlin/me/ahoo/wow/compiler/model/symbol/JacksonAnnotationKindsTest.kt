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

package me.ahoo.wow.compiler.model.symbol

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.module.kotlin.KotlinModule
import java.io.DataInputStream
import java.io.File
import java.util.jar.JarFile

/**
 * The one table of what each annotation does to a query path ([JacksonAnnotationKinds]) holds every annotation Wow's
 * JSON mappers honour, as the build's jars hold them: every annotation class of the packages Jackson 3 reads, and every
 * other annotation class the code of `jackson-databind` and `jackson-module-kotlin` names. An upgrade that adds one
 * fails here first; until it has a row, a Jackson one is a leaf to the compiler. A row names a class that exists, and a
 * class's kind is one a class can have.
 */
class JacksonAnnotationKindsTest {
    /** The annotation classes of [packageName] in the jar that holds [type], by qualified name. */
    private fun annotationsOf(type: Class<*>, packageName: String): Set<String> {
        val jar = File(type.protectionDomain.codeSource.location.toURI())
        val directory = packageName.replace('.', '/') + "/"
        return JarFile(jar).use { file ->
            file.entries().asSequence().map { it.name }
                .filter { it.startsWith(directory) && it.endsWith(".class") && '/' !in it.removePrefix(directory) }
                .map { it.removeSuffix(".class").replace('/', '.') }
                .filter { '$' !in it && Class.forName(it, false, type.classLoader).isAnnotation }
                .toSet()
        }
    }

    private val jackson = annotationsOf(JsonProperty::class.java, "com.fasterxml.jackson.annotation") +
        annotationsOf(JsonSerialize::class.java, "tools.jackson.databind.annotation")

    /**
     * The annotation classes outside Jackson's packages that the code of the jar holding [type] names, by qualified
     * name: the classes of its class files' constant pools (an `instanceof`, a class literal handed to
     * `getAnnotation`), not the annotations its own classes carry, which a constant pool holds as descriptors only.
     */
    private fun annotationsNamedBy(type: Class<*>): Set<String> {
        val jar = File(type.protectionDomain.codeSource.location.toURI())
        return JarFile(jar).use { file ->
            file.entries().asSequence().filter { it.name.endsWith(".class") }.flatMap { entry ->
                file.getInputStream(entry).use { classesOf(DataInputStream(it.buffered())) }
            }.toSet()
        }.filter { name ->
            JacksonAnnotationKinds.JACKSON_PACKAGES.none { name.startsWith("$it.") } &&
                runCatching { Class.forName(name, false, type.classLoader).isAnnotation }.getOrDefault(false)
        }.toSet()
    }

    /** The classes a class file's constant pool names (its `CONSTANT_Class` entries), by qualified name. */
    private fun classesOf(input: DataInputStream): List<String> {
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

    /** The annotations the mappers' code names, which Jackson takes for no mark of a class or a member. */
    private val metaAnnotations = setOf(
        // Jackson skips the JDK's meta-annotations as it collects a class's annotations.
        "java.lang.annotation.Documented",
        "java.lang.annotation.Inherited",
        "java.lang.annotation.Retention",
        "java.lang.annotation.Target",
    )

    @Test
    fun `every annotation class of Jackson's packages has a row, and every row is of a class`() {
        jackson.assert().isNotEmpty().allSatisfy { name ->
            JacksonAnnotationKinds.TABLE.keys.assert().describedAs("a row of $name").contains(name)
        }
        JacksonAnnotationKinds.TABLE.keys.filter { name ->
            JacksonAnnotationKinds.JACKSON_PACKAGES.any { name.startsWith("$it.") }
        }.assert().allSatisfy { name -> jackson.assert().describedAs("$name, a class of the jars").contains(name) }
        JacksonAnnotationKinds.TABLE.keys.forEach { name -> Class.forName(name) }
    }

    @Test
    fun `every other annotation the mappers' code names has a row, as the Kotlin annotations of a JVM member do`() {
        val named = annotationsNamedBy(ObjectMapper::class.java) + annotationsNamedBy(KotlinModule::class.java)
        // Found in 3.1: databind's JavaBeans helper and the Kotlin module.
        named.assert().contains(
            "java.beans.ConstructorProperties",
            "java.beans.Transient",
            "kotlin.Metadata",
            "kotlin.jvm.JvmInline",
        )
        (named - metaAnnotations).assert().allSatisfy { name ->
            JacksonAnnotationKinds.TABLE.keys.assert().describedAs("a row of $name").contains(name)
        }
        // No mapper reads these as annotations: they change the JVM members Jackson collects.
        listOf("kotlin.jvm.JvmField", "kotlin.jvm.JvmName", "kotlin.jvm.JvmSynthetic", "kotlin.jvm.Transient")
            .assert().allSatisfy { name ->
                JacksonAnnotationKinds.TABLE.keys.assert().describedAs("a row of $name").contains(name)
            }
    }

    @Test
    fun `a class's kind is read, neutral or a leaf, and every row says why`() {
        JacksonAnnotationKinds.TABLE.forEach { (name, kinds) ->
            kinds.onClass.assert().describedAs(name)
                .isIn(AnnotationKind.READ, AnnotationKind.NEUTRAL, AnnotationKind.LEAF)
            kinds.why.assert().describedAs(name).isNotBlank()
        }
    }

    @Test
    fun `a Jackson annotation without a row is a leaf, and another annotation is none of Jackson's`() {
        val later = JacksonAnnotationKinds.kindsOf("com.fasterxml.jackson.annotation.JsonLater")
        listOf(later?.onClass, later?.onMember).assert().containsExactly(AnnotationKind.LEAF, AnnotationKind.LEAF)
        JacksonAnnotationKinds.kindsOf("tools.jackson.databind.annotation.JsonLater")?.onClass.assert()
            .isEqualTo(AnnotationKind.LEAF)
        JacksonAnnotationKinds.kindsOf("sample.Audited").assert().isNull()
        JacksonAnnotationKinds.kindsOf("com.fasterxml.jackson.annotation.JsonValue")?.onMember.assert()
            .isEqualTo(AnnotationKind.LEAF)
    }

    private companion object {
        const val UTF8 = 1
        const val CLASS = 7
        const val METHOD_HANDLE = 15
        val TWO_BYTES = setOf(8, 16, 19, 20)
        val FOUR_BYTES = setOf(3, 4, 9, 10, 11, 12, 17, 18)
        val EIGHT_BYTES = setOf(5, 6)
    }
}
