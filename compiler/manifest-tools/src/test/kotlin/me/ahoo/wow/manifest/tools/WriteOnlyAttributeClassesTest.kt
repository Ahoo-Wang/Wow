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
import me.ahoo.wow.manifest.tools.AccessFragments.UNMATCHED
import me.ahoo.wow.manifest.tools.AccessFragments.named
import me.ahoo.wow.spi.json.WowJson
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotationMap
import tools.jackson.databind.introspect.TypeResolutionContext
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
 * Overrides with a narrower type: the JVM holds a bridge of the erased signature beside each, with no annotation; an
 * overload of `title`; and named setters, so that Wow's JSON reads each property and, its getter ignored, writes none.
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
 * `no-compatibility`), and a member beside its bridge, in either order the JVM lists them.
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
        val refusal = accessRefusal(shelved.name to listOf("region", "label", "zone"), classLoader = loader)
        refusal.assert().contains(
            REFUSED,
            named(shelved, "region", "property region"),
            named(shelved, "label", "property label"),
        ).doesNotContain("attribute zone")
    }

    @Test
    fun `a class Kotlin reflection cannot read is refused, naming it, not passed`(@TempDir directory: File) {
        val library = jarOf(compile(LIBRARY).outputDirectory, File(directory, "library.jar"))
        val state = compile(BOXED, classpath = library)
        // The state's class without the library's: the class loads, and the type of one of its members does not.
        val loader = URLClassLoader(arrayOf(state.outputDirectory.toURI().toURL()), loader())
        val boxed = loader.loadClass("shop.Boxed")
        assertThrownBy<IllegalStateException> {
            WriteOnlyAttributes.require(accessFragment(boxed.name to listOf("zone")).contexts.single().aggregates) {
                loader.loadClass(it)
            }
        }.hasMessageContaining(UNMATCHED).hasMessageContaining("${boxed.name} cannot be read by Kotlin reflection")
    }

    @ParameterizedTest(name = "-jvm-default={0}")
    @ValueSource(strings = ["", "enable", "disable", "no-compatibility"])
    fun `an interface's attribute is read whatever -jvm-default built its module`(mode: String) {
        val options = listOfNotNull(mode.ifEmpty { null }?.let { "-jvm-default=$it" })
        val compiled = compile(LIBRARY, SHELVED, options = options)
        val loader = URLClassLoader(arrayOf(compiled.outputDirectory.toURI().toURL()), loader())
        val shelved = loader.loadClass("shop.Shelved")
        // Jackson holds the interface's getter, its default method's, in each mode, and its ignoral with it.
        accessRefusal(shelved.name to listOf("region", "label", "zone"), classLoader = loader).assert().contains(
            named(shelved, "region", "property region"),
            named(shelved, "label", "property label"),
        ).doesNotContain("attribute zone")
    }

    @Test
    fun `a member is read over its bridge, whose annotations Kotlin does not copy`() {
        val refusal = accessRefusal(AttrCovariant::class.java, "code", "title")
        refusal.assert().contains(
            named(AttrCovariant::class.java, "code", "property code"),
            named(AttrCovariant::class.java, "title", "function title"),
        )
    }

    @Test
    fun `the member Jackson holds is found over its bridge in either order the JVM lists them`() {
        val context = TypeResolutionContext.Empty(WowJson.mapper.typeFactory)
        listOf("getCode", "title").forEach { name ->
            // The member, its bridge, and for `title` an overload, which Jackson holds too.
            val methods = AttrCovariant::class.java.declaredMethods.filter { it.name == name }
            methods.count { it.parameterCount == 0 }.assert().describedAs(name).isEqualTo(2)
            val own = methods.single { !it.isBridge && it.parameterCount == 0 }
            val annotated = methods.map { AnnotatedMethod(context, it, AnnotationMap(), null) }
            listOf(annotated, annotated.reversed()).forEach { order ->
                WriteOnlyAttributes.annotatedAmong(order, own)!!.annotated.assert().describedAs(name).isEqualTo(own)
                WriteOnlyAttributes.annotatedAmong(order, methods.single { it.isBridge })!!.annotated.assert()
                    .describedAs(name).isEqualTo(own)
            }
        }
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
