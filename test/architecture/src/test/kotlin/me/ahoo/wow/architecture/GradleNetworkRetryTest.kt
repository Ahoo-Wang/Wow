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

package me.ahoo.wow.architecture

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The build's retry of a repository's 408 or 429 (#8509): `gradle.properties` raises Gradle's own retry through two
 * system properties whose names are Gradle's internal ones, read by its `NetworkOperationBackOffAndRetry`. A Gradle
 * upgrade that renamed them would leave the build with the default retry and no error, so this holds the names to the
 * Gradle that runs the build: its distribution's class must still name both. A distribution can hold the class more than
 * once (Gradle 9.9 also ships a stub without the names in `lib/api`), so every copy is read and one must name both,
 * whatever order the directory walk meets them in (#8691).
 */
class GradleNetworkRetryTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
    private val gradleHome: File =
        File(requireNotNull(System.getProperty(GRADLE_HOME)) { "System property $GRADLE_HOME is not set." })

    @Test
    fun `gradle properties should raise the retry of a repository's transient answers`() {
        val properties = Properties().apply { File(repositoryRoot, "gradle.properties").reader().use(::load) }
        properties.getProperty("systemProp.$MAX_ATTEMPTS")?.toIntOrNull().assert()
            .describedAs("systemProp.$MAX_ATTEMPTS").isNotNull().isGreaterThan(DEFAULT_MAX_ATTEMPTS)
        properties.getProperty("systemProp.$INITIAL_BACKOFF")?.toIntOrNull().assert()
            .describedAs("systemProp.$INITIAL_BACKOFF").isNotNull().isGreaterThan(DEFAULT_INITIAL_BACKOFF)
    }

    @Test
    fun `the Gradle that runs the build should still read the retry's properties`() {
        val jars = File(gradleHome, "lib").walkTopDown().filter { it.isFile && it.extension == "jar" }.toList()
        assertSomeCopyReads(retryCopies(jars), "in $gradleHome")
    }

    @Test
    fun `a stub without the names should not decide the check, whichever copy the walk meets first`(
        @TempDir dir: File
    ) {
        val stub = jar(File(dir, "api/gradle-public-api-legacy.jar"), "stub")
        val real = jar(
            File(dir, "plugins/gradle-dependency-management.jar"),
            "reads $MAX_ATTEMPTS and $INITIAL_BACKOFF"
        )
        val other = jar(File(dir, "gradle-core.jar"), null)
        for (order in listOf(listOf(stub, other, real), listOf(real, other, stub))) {
            val copies = retryCopies(order)
            copies.keys.assert().describedAs("the copies read").containsExactlyInAnyOrder(stub, real)
            assertSomeCopyReads(copies, "read in $order")
        }
        // With no copy naming both, the check fails and names every jar it read.
        assertThrows<AssertionError> { assertSomeCopyReads(retryCopies(listOf(stub, other)), "in the stub") }
            .message.assert().contains(stub.path)
    }

    /** Fails, naming every copy read, unless one of [copies] names both properties. */
    private fun assertSomeCopyReads(copies: Map<File, String>, where: String) {
        copies.assert().describedAs("$RETRY_CLASS $where").isNotEmpty()
        copies.values.any(::readsBoth).assert()
            .describedAs("a copy of $RETRY_CLASS naming $MAX_ATTEMPTS and $INITIAL_BACKOFF, among ${copies.keys}")
            .isTrue()
    }

    private fun readsBoth(retryClass: String): Boolean =
        retryClass.contains(MAX_ATTEMPTS) && retryClass.contains(INITIAL_BACKOFF)

    /**
     * Every copy of the retry's class in [jars], by its jar, as Latin-1 text (its constant pool's names among them).
     */
    private fun retryCopies(jars: List<File>): Map<File, String> = jars.mapNotNull { jar ->
        ZipFile(jar).use { zip ->
            zip.getEntry(RETRY_CLASS)?.let { entry -> zip.getInputStream(entry).use { it.readBytes() } }
        }?.let { jar to it.toString(Charsets.ISO_8859_1) }
    }.toMap()

    /** A jar at [file] holding the retry's class with [content], or another class when [content] is null. */
    private fun jar(file: File, content: String?): File {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(if (content == null) "org/gradle/Other.class" else RETRY_CLASS))
            zip.write((content ?: "other").toByteArray(Charsets.ISO_8859_1))
            zip.closeEntry()
        }
        return file
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val GRADLE_HOME = "wow-test.gradle.home"
        const val MAX_ATTEMPTS = "org.gradle.internal.network.retry.max.attempts"
        const val INITIAL_BACKOFF = "org.gradle.internal.network.retry.initial.backOff"
        const val RETRY_CLASS =
            "org/gradle/api/internal/artifacts/repositories/transport/NetworkOperationBackOffAndRetry.class"

        // Gradle's own defaults (NetworkOperationBackOffAndRetry): 3 attempts, from 1000 ms.
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val DEFAULT_INITIAL_BACKOFF = 1000
    }
}
