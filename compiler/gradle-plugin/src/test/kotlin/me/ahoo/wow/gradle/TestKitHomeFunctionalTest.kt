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

package me.ahoo.wow.gradle

import me.ahoo.test.asserts.assert
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The TestKit and Tooling API builds of this module's tests run in Gradle user homes of their own:
 * - TestKit daemons do not watch the file system, so a script edit a moment before the next build cannot race a
 *   watcher event and reuse a stale configuration cache entry (#6718).
 * - Both fixture homes inherit the outer Gradle user home's `init.d` scripts (excluding `gradle-actions.*`), so
 *   offline builds find artifacts cached through any repository mirror the outer build applied (#8793).
 */
class TestKitHomeFunctionalTest {
    @Test
    fun `the TestKit builds should not watch the file system, in a Gradle user home of this module's own`(
        @TempDir root: File,
    ) {
        System.getProperty("org.gradle.testkit.dir").assert().endsWith("testkit-home")
        File(root, "settings.gradle.kts").writeText("rootProject.name = \"home\"")
        GradleRunner.create().withProjectDir(root).withArguments("help", "--offline", "--info").build().output.assert()
            .contains("Watching the file system is configured to be disabled")
    }

    @Test
    fun `the fixture homes should inherit the outer Gradle user home's init scripts, excluding gradle-actions`() {
        val outerInitD = File(requireNotNull(System.getProperty("wow-test.gradle.userHome")), "init.d")
        val expected = outerInitD.listFiles().orEmpty()
            .filter { it.isFile && (it.name.endsWith(".gradle") || it.name.endsWith(".gradle.kts")) }
            .filterNot { it.name.startsWith("gradle-actions.") }
            .associate { it.name to it.readText() }
        val homes = listOf(
            File(requireNotNull(System.getProperty("org.gradle.testkit.dir"))),
            File(requireNotNull(System.getProperty("wow-test.tooling.home"))),
        )
        homes.forEach { home ->
            val initDir = File(home, "init.d")
            if (expected.isEmpty()) {
                initDir.exists().assert().describedAs(initDir.path).isFalse()
            } else {
                val copied = initDir.listFiles().orEmpty()
                    .filter(File::isFile)
                    .associate { it.name to it.readText() }
                copied.assert().describedAs(initDir.path).isEqualTo(expected)
            }
        }
    }
}
