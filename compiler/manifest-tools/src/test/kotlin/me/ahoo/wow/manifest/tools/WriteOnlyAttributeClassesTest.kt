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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.tools.AccessFragments.REFUSED
import me.ahoo.wow.manifest.tools.AccessFragments.UNCHECKED
import me.ahoo.wow.manifest.tools.AccessFragments.named
import me.ahoo.wow.manifest.tools.schema.WriteOnlyAttributes
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

interface AttrCoded {
    @Access
    @get:JsonIgnore
    val code: CharSequence

    @Access
    @JsonIgnore
    @JsonProperty("title")
    fun title(): CharSequence
}

/**
 * Overrides with a narrower type: the JVM holds a bridge of the erased signature beside each, with no annotation, which
 * Jackson holds no member of; an overload of `title`; and named setters, so that Wow's JSON reads each property and,
 * its getter ignored, writes none.
 */
class AttrCovariant : AttrCoded {
    override val code: String get() = "c"

    override fun title(): String = "t"

    fun title(prefix: String): String = prefix

    @Suppress("UnusedParameter")
    @JsonProperty("code")
    fun setCode(value: String) = Unit

    @Suppress("UnusedParameter")
    @JsonProperty("title")
    fun setTitle(value: String) = Unit
}

/**
 * Where the classes the generation reads an access attribute's member from come from (#7849): a supertype from a
 * library's jar, a module built with each of Kotlin's `-jvm-default` modes (this module's tests are built with Wow's
 * `no-compatibility`), a member beside its bridge, and a class Kotlin reflection cannot read. The check is asked
 * directly ([attributeRefusal]): the generation refuses each of these states first, for a value Wow's JSON writes under
 * no name it reads it by (#9143), as one row holds.
 */
@OptIn(ExperimentalCompilerApi::class)
class WriteOnlyAttributeClassesTest {
    @Test
    fun `a supertype from a library's jar is read as the class the state extends`(@TempDir directory: File) {
        val library = compile(LIBRARY)
        val jar = jarOf(library.outputDirectory, File(directory, "library.jar"))
        val state = compile(SHELVED, classpath = jar)
        val loader = URLClassLoader(arrayOf(jar.toURI().toURL(), state.outputDirectory.toURI().toURL()), loader())
        val shelved = loader.loadClass("shop.Shelved")
        val refusal = attributeRefusal(shelved.name to listOf("region", "label", "zone"), classLoader = loader)
        refusal.assert().contains(
            REFUSED,
            named(shelved, "property region", "region"),
            named(shelved, "property label", "label"),
        ).doesNotContain("property zone")
    }

    @Test
    fun `a listed state Kotlin reflection cannot read stops the generation, naming it`(@TempDir directory: File) {
        val library = jarOf(compile(LIBRARY).outputDirectory, File(directory, "library.jar"))
        val state = compile(BOXED, classpath = library)
        // The state's class without the library's: the class loads, and the type of one of its members does not.
        val loader = URLClassLoader(arrayOf(state.outputDirectory.toURI().toURL()), loader())
        val boxed = loader.loadClass("shop.Boxed")
        assertThrownBy<IllegalStateException> {
            WriteOnlyAttributes.require(accessFragment(boxed.name to listOf("zone")).contexts.single().aggregates) {
                loader.loadClass(it)
            }
        }.hasMessageContaining(UNCHECKED).hasMessageContaining("${boxed.name}, which Kotlin reflection cannot read")
    }

    @ParameterizedTest(name = "-jvm-default={0}")
    @ValueSource(strings = ["", "enable", "disable", "no-compatibility"])
    fun `an interface's attribute is read whatever -jvm-default built its module`(mode: String) {
        val options = listOfNotNull(mode.ifEmpty { null }?.let { "-jvm-default=$it" })
        val compiled = compile(LIBRARY, SHELVED, options = options)
        val loader = URLClassLoader(arrayOf(compiled.outputDirectory.toURI().toURL()), loader())
        val shelved = loader.loadClass("shop.Shelved")
        // Jackson holds the interface's getter, its default method's, in each mode, and its ignoral with it.
        attributeRefusal(shelved.name to listOf("region", "label", "zone"), classLoader = loader).assert().contains(
            named(shelved, "property region", "region"),
            named(shelved, "property label", "label"),
        ).doesNotContain("property zone")
    }

    @Test
    fun `the generation refuses such a state first, for a value Wow's JSON writes under no name it reads`() {
        accessRefusal(AttrCovariant::class.java, "code", "title").assert()
            .contains(AccessFragments.unwritten(AttrCovariant::class.java.name, "code"))
    }

    @Test
    fun `a member is read over its bridge, whose annotations Kotlin does not copy`() {
        val refusal = attributeRefusal(AttrCovariant::class.java.name to listOf("code", "title"))
        refusal.assert().contains(
            named(AttrCovariant::class.java, "property code", "code"),
            named(AttrCovariant::class.java, "function title", "title"),
        )
    }

    private fun loader(): ClassLoader = javaClass.classLoader

    private fun compile(vararg sources: String, classpath: File? = null, options: List<String> = emptyList()) =
        KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = sources.mapIndexed { index, source -> SourceFile.kotlin("Sources$index.kt", source) }
            classpaths = listOfNotNull(classpath)
            kotlincArguments = options
            jvmTarget = "21"
        }.compile().also {
            it.exitCode.assert().withFailMessage { it.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        }

    private fun jarOf(classes: File, jar: File): File {
        JarOutputStream(jar.outputStream()).use { out ->
            classes.walkTopDown().filter { it.isFile }.forEach { file ->
                out.putNextEntry(ZipEntry(file.relativeTo(classes).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return jar
    }

    private companion object {
        /**
         * A library's supertypes: an attribute of a field marked write-only, of an ignored default getter, and a plain
         * one.
         */
        val LIBRARY = """
            package lib

            import com.fasterxml.jackson.annotation.JsonIgnore
            import com.fasterxml.jackson.annotation.JsonProperty
            import me.ahoo.wow.api.annotation.Access

            abstract class Shelf {
                @Access @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) var region: String = ""
                @Access open val zone: String = "z"
            }

            interface Labelled {
                @Access @get:JsonIgnore val label: String get() = "l"
            }
        """.trimIndent() + "\n"

        /** A state holding a library's class, which a class loader without the library cannot resolve. */
        val BOXED = """
            package shop

            import me.ahoo.wow.api.annotation.Access

            class Boxed {
                @Access val zone: String = "z"
                val shelf: lib.Shelf? = null
            }
        """.trimIndent() + "\n"

        /**
         * The state of the library's supertypes, which overrides `zone` without `@Access` and names a setter of `label`,
         * whose getter the library ignores: Wow's JSON reads it and writes none of it.
         */
        val SHELVED = """
            package shop

            class Shelved : lib.Shelf(), lib.Labelled {
                override val zone: String = "y"

                @com.fasterxml.jackson.annotation.JsonProperty("label")
                fun setLabel(value: String) = Unit
            }
        """.trimIndent() + "\n"
    }
}
