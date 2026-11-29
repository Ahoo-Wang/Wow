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
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** A walk of an exception's causes ends ([CauseWalkRules]). */
class CauseWalkRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `the main sources should walk no cause chain unbounded`() {
        CauseWalkRules.unbounded(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `an unbounded walk of causes should be caught, a bounded one, another walk and a comment not`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/Walks.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                class Walks {
                    // generateSequence(failure) { it.cause } in a comment
                    fun a(failure: Throwable) = generateSequence(failure) { it.cause }.any { it is Error }
                    fun b(failure: Throwable) = generateSequence<Throwable>(failure) {
                        it.cause.takeIf { cause -> cause !== it }
                    }.firstOrNull()
                    fun c(failure: Throwable) = generateSequence(failure) { it.cause }.take(8).any { it is Error }
                    fun d(failure: Throwable) = generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
                        .take(16)
                        .any { it is Error }
                    fun e() = generateSequence(1) { it + 1 }.first { it > 3 }
                }
                """.trimIndent(),
            )
        }
        CauseWalkRules.unbounded(root, listOf(project)).assert().containsExactly(
            "sample/src/main/kotlin/me/ahoo/wow/sample/Walks.kt:3",
            "sample/src/main/kotlin/me/ahoo/wow/sample/Walks.kt:4",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
