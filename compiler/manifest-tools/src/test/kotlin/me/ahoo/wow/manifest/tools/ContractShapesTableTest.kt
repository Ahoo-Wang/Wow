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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.symbol.AnnotationKind
import me.ahoo.wow.compiler.model.symbol.JacksonAnnotationKinds
import me.ahoo.wow.compiler.model.symbol.JacksonLeafTypes
import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.module.kotlin.KotlinModule
import java.io.File
import java.util.jar.JarFile

/**
 * The compiler's table of annotations ([JacksonAnnotationKinds]) holds every annotation Wow's JSON mappers honour, as
 * the build's jars hold them: every annotation class of the packages Jackson 3 reads, and every other annotation class
 * the code of `jackson-databind` and `jackson-module-kotlin` names. An upgrade that adds one fails here first; until it
 * has a row, a Jackson one is a leaf to the compiler, of an unknown shape. A row of either side names a class that
 * exists, a class's kind is one a class can have, and each side's rows produce every shape it can see.
 */
class ContractShapesTableTest {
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

    /** The annotation classes outside Jackson's packages that the code of the jar holding [type] names. */
    private fun annotationsNamedBy(type: Class<*>): Set<String> = ConstantPools.namedBy(type).classes.filter { name ->
        JacksonAnnotationKinds.JACKSON_PACKAGES.none { name.startsWith("$it.") } &&
            runCatching { Class.forName(name, false, type.classLoader).isAnnotation }.getOrDefault(false)
    }.toSet()

    /**
     * The rows of annotations only a later Jackson minor Wow supports has: the Jackson springdoc lifts an application to
     * (`testOnSpringdocJackson`, which runs this test on it and finds them there), absent from Boot's.
     */
    private val laterMinors = setOf("com.fasterxml.jackson.annotation.JsonApplyView").filterNot { name ->
        runCatching { Class.forName(name) }.isSuccess
    }.toSet()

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
        val here = JacksonAnnotationKinds.TABLE.keys - laterMinors
        here.filter { name ->
            JacksonAnnotationKinds.JACKSON_PACKAGES.any { name.startsWith("$it.") }
        }.assert().allSatisfy { name -> jackson.assert().describedAs("$name, a class of the jars").contains(name) }
        here.forEach { name -> Class.forName(name) }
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
        JacksonAnnotationKinds.TABLE.forEach { (name, row) ->
            row.onClass.assert().describedAs(name)
                .isIn(AnnotationKind.READ, AnnotationKind.NEUTRAL, AnnotationKind.LEAF)
            row.why.assert().describedAs(name).isNotBlank()
        }
    }

    @Test
    fun `a Jackson annotation without a row is a leaf of an unknown shape, and another annotation is none of Jackson's`() {
        val later = JacksonAnnotationKinds.kindsOf("com.fasterxml.jackson.annotation.JsonLater")
        listOf(later?.onClass, later?.onMember).assert().containsExactly(AnnotationKind.LEAF, AnnotationKind.LEAF)
        later?.shapes.assert().isEqualTo(setOf(Shape.UNKNOWN))
        JacksonAnnotationKinds.kindsOf("tools.jackson.databind.annotation.JsonLater")?.onClass.assert()
            .isEqualTo(AnnotationKind.LEAF)
        JacksonAnnotationKinds.kindsOf("sample.Audited").assert().isNull()
        JacksonAnnotationKinds.kindsOf("com.fasterxml.jackson.annotation.JsonValue")?.onMember.assert()
            .isEqualTo(AnnotationKind.LEAF)
    }

    @Test
    fun `every class a type or a serializer row names exists`() {
        val names = JacksonLeafTypes.LEAF_SUPERTYPES.keys.filterNot { it.startsWith("kotlin.") } +
            JacksonLeafTypes.WOW_WRITTEN.keys + WrittenShapes.SERIALIZERS.keys + WrittenShapes.ANNOTATIONS.keys
        // A nested class by its binary name: java.util.Map.Entry is java.util.Map$Entry.
        names.map { if (it.endsWith(".Entry")) it.substringBeforeLast('.') + "\$Entry" else it }
            .assert().allSatisfy { name ->
                runCatching { Class.forName(name) }.isSuccess.assert().describedAs(name).isTrue()
            }
    }

    /**
     * The shapes no row of the compiler's produces: a bean is what it reads of a declaration with no row.
     */
    private val compilerUnproduced = setOf(Shape.BEAN)

    @Test
    fun `each side's rows produce every shape but the unknown one, and those a side reads without a row`() {
        val compiled = JacksonAnnotationKinds.TABLE.values.flatMap { it.shapes } +
            JacksonLeafTypes.LEAF_SUPERTYPES.values + JacksonLeafTypes.WOW_WRITTEN.values
        val written = WrittenShapes.SERIALIZERS.values + WrittenShapes.ANNOTATIONS.values.flatten()
        (Shape.entries - Shape.UNKNOWN - compiled.toSet()).assert().describedAs("the compiler's")
            .containsExactlyInAnyOrderElementsOf(compilerUnproduced)
        (Shape.entries - Shape.UNKNOWN - written.toSet()).assert().describedAs("the Manifest tools'")
            .containsExactlyInAnyOrderElementsOf(WrittenShapes.UNCLASSED)
    }
}
