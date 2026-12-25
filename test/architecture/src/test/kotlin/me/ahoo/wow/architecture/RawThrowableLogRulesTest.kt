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

/** Per-file counts of raw-throwable logger calls may only shrink ([RawThrowableLogRules]). */
class RawThrowableLogRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `main sources should not add or increase raw-throwable logger calls`() {
        RawThrowableLogRules.violations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `raw-throwable logger calls should be counted accurately and fail on growth while allowing shrinkage`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        val klogFile = "sample/src/main/kotlin/me/ahoo/wow/sample/KLogSample.kt"
        File(root, klogFile).apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.sample
                class KLogSample {
                    // logger.error(e) { "ignored comment" }
                    fun bad(e: Throwable) {
                        logger.warn(e) { "raw lambda" }
                        logger.debug(e, msg)
                        logger.atError {
                            message = "raw fluent"
                            cause = e
                        }
                    }
                    fun good(e: Throwable) {
                        logger.warn(e.redacted()) { "redacted lambda" }
                        logger.warn(null) { "null throwable" }
                        logger.warn { "no throwable" }
                        logger.atError {
                            message = "redacted fluent"
                            cause = e.redacted()
                        }
                    }
                }
                """.trimIndent(),
            )
        }
        val slf4jFile = "sample/src/main/kotlin/me/ahoo/wow/sample/Slf4jSample.kt"
        File(root, slf4jFile).apply {
            writeText(
                """
                package me.ahoo.wow.sample
                import org.slf4j.LoggerFactory
                class Slf4jSample {
                    private val log = LoggerFactory.getLogger(Slf4jSample::class.java)
                    fun calls(id: String, e: Throwable) {
                        log.error("Failed for {}.", id, e)
                        log.error("Failed for {}.", id, e.redacted())
                        log.warn("No throwable for {}.", id)
                    }
                }
                """.trimIndent(),
            )
        }

        val counted = RawThrowableLogRules.counts(root, listOf(project))
        counted.assert().isEqualTo(mapOf(klogFile to 3, slf4jFile to 1))

        // Growing above ceiling or adding an unlisted file is caught.
        RawThrowableLogRules.violations(root, listOf(project), mapOf(klogFile to 2)).assert().containsExactly(
            "$klogFile: 3 raw-throwable log call(s), max allowed is 2",
            "$slf4jFile: 1 raw-throwable log call(s), max allowed is 0",
        )
        // Shrinking below ceiling passes.
        RawThrowableLogRules.violations(root, listOf(project), mapOf(klogFile to 5, slf4jFile to 2)).assert().isEmpty()
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
