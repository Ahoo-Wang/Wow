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
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/**
 * The build's retry of a repository's 408 or 429 (#8509): `gradle.properties` raises Gradle's own retry through two
 * system properties whose names are Gradle's internal ones, read by its `NetworkOperationBackOffAndRetry`. A Gradle
 * upgrade that renamed them would leave the build with the default retry and no error, so this holds the names to the
 * Gradle that runs the build: its distribution's class must still name both.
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
        val retry = retryClass()
        retry.assert().describedAs("$RETRY_CLASS in $gradleHome").isNotNull()
        retry!!.assert().describedAs(RETRY_CLASS).contains(MAX_ATTEMPTS, INITIAL_BACKOFF)
    }

    /** The bytes of the retry's class, as Latin-1 text (its constant pool's names among them); null when none. */
    private fun retryClass(): String? = File(gradleHome, "lib").walkTopDown()
        .filter { it.isFile && it.extension == "jar" }
        .firstNotNullOfOrNull { jar ->
            ZipFile(jar).use { zip ->
                zip.getEntry(RETRY_CLASS)?.let { entry -> zip.getInputStream(entry).use { it.readBytes() } }
            }
        }
        ?.toString(Charsets.ISO_8859_1)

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
