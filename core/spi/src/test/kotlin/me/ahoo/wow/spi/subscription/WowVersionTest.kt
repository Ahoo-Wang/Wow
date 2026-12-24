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

package me.ahoo.wow.spi.subscription

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/**
 * [WowVersion.CURRENT] reads Wow's own version resource, never the jar manifest's `Implementation-Version`: in an
 * application flattened into a single jar, the manifest carries the application's version, which would make a version
 * compatibility check refuse ordinary releases of that application (#10495).
 */
class WowVersionTest {
    @Test
    fun `CURRENT reads Wow's own version resource rather than a flattened jar's Implementation-Version`(
        @TempDir dir: Path,
    ) {
        val jar = flattenedJar(
            dir.resolve("app-with-resource.jar"),
            manifestVersion = "3.4.1",
            resourceVersion = "10.2.0-rc.1",
        )
        loadCurrentFrom(jar).assert().isEqualTo("10.2.0-rc.1")
    }

    @Test
    fun `CURRENT is null rather than the application's Implementation-Version when the resource is absent`(
        @TempDir dir: Path,
    ) {
        val jar = flattenedJar(
            dir.resolve("app-without-resource.jar"),
            manifestVersion = "3.4.1",
            resourceVersion = null,
        )
        loadCurrentFrom(jar).assert().isNull()
    }

    @Test
    fun `CURRENT is present in the module's own build`() {
        WowVersion.CURRENT.assert().isNotNull()
        WowVersion.CURRENT!!.isNotBlank().assert().isTrue()
    }

    @Test
    fun `versionIn returns null when the resource is absent, lacks version, or has a blank version`() {
        WowVersion.versionIn(null).assert().isNull()
        WowVersion.versionIn("other=1\n".byteInputStream()).assert().isNull()
        WowVersion.versionIn("version=   \n".byteInputStream()).assert().isNull()
    }

    private fun flattenedJar(path: Path, manifestVersion: String, resourceVersion: String?): Path {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.IMPLEMENTATION_VERSION] = manifestVersion
        }
        val classPath = WowVersion::class.java.name.replace('.', '/') + ".class"
        val classBytes = checkNotNull(WowVersion::class.java.classLoader.getResourceAsStream(classPath)).use {
            it.readAllBytes()
        }
        JarOutputStream(path.toFile().outputStream(), manifest).use { out ->
            out.putNextEntry(JarEntry(classPath))
            out.write(classBytes)
            out.closeEntry()
            if (resourceVersion != null) {
                out.putNextEntry(JarEntry("META-INF/wow/version.properties"))
                out.write("version=$resourceVersion\n".toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
        return path
    }

    private fun loadCurrentFrom(jar: Path): String? {
        // Parent is the platform class loader, so WowVersion is loaded from the temporary jar alone; only kotlin stdlib
        // delegates to the test loader.
        val testLoader = WowVersion::class.java.classLoader
        val isolated = object : URLClassLoader(arrayOf(jar.toUri().toURL()), getPlatformClassLoader()) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == WowVersion::class.java.name) {
                    findLoadedClass(name) ?: findClass(name).also { if (resolve) resolveClass(it) }
                } else {
                    try {
                        super.loadClass(name, resolve)
                    } catch (_: ClassNotFoundException) {
                        testLoader.loadClass(name)
                    }
                }
        }
        return isolated.use { loader ->
            val cls = loader.loadClass(WowVersion::class.java.name)
            val instance = cls.getField("INSTANCE").get(null)
            cls.getMethod("getCURRENT").invoke(instance) as String?
        }
    }
}
