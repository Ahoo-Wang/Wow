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
import tools.jackson.databind.annotation.JsonSerialize
import java.io.File
import java.util.jar.JarFile

/**
 * The one table of what each Jackson annotation does to a query path ([JacksonAnnotationKinds]) holds every annotation
 * class of the packages Jackson 3 reads, as the build's jars hold them: an upgrade that adds one fails here first, and
 * until it has a row the compiler takes it for a leaf. A row names a class that exists, and a class's kind is one a
 * class can have.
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
}
