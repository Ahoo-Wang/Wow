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

/** Exact per-file ratchet of raw-throwable logger calls ([RawThrowableLogRules]). */
class RawThrowableLogRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `main sources should match the exact raw-throwable logger baseline`() {
        RawThrowableLogRules.violations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `raw-throwable logger calls should handle strings, chars, System Logger, setCause, and KSP`(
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
                            message = "unexpected '}' and '\"'"
                            cause = e
                        }
                        logger.log(System.Logger.Level.DEBUG, "failed '\"'", e)
                        logger.atWarn().setCause(e).log("fluent")
                    }
                    fun good(e: Throwable) {
                        logger.warn(e.redacted()) { "redacted lambda" }
                        logger.warn(null) { "null throwable" }
                        logger.warn { "no throwable" }
                        logger.atError {
                            message = "redacted '}' fluent"
                            cause = e.redacted()
                        }
                        logger.atWarn().setCause(e.redacted()).log("fluent redacted")
                    }
                }
                """.trimIndent(),
            )
        }
        RawThrowableLogRules.counts(root, listOf(project)).assert().isEqualTo(mapOf(klogFile to 5))
    }

    @Test
    fun `raw-throwable logger rules should exempt only real KSP logger imports`(@TempDir root: File) {
        val project = WowProject("sample", "sample")
        val dir = File(root, "sample/src/main/kotlin/me/ahoo/wow/sample").apply { mkdirs() }
        val kspFile = "sample/src/main/kotlin/me/ahoo/wow/sample/KspSample.kt"
        File(root, kspFile).writeText(
            """
            package me.ahoo.wow.sample
            import com.google.devtools.ksp.processing.KSPLogger
            class KspSample(private val logger: KSPLogger) {
                fun diagnose(symbol: Any) { logger.error("diagnostic", symbol) }
            }
            """.trimIndent(),
        )
        val commentedKspFile = "sample/src/main/kotlin/me/ahoo/wow/sample/CommentedKspSample.kt"
        File(dir, "CommentedKspSample.kt").writeText(
            """
            package me.ahoo.wow.sample
            // import com.google.devtools.ksp.processing.KSPLogger
            class CommentedKspSample {
                fun bad(e: Throwable) { logger.error(e) { "not a KSP logger" } }
            }
            """.trimIndent(),
        )
        RawThrowableLogRules.counts(root, listOf(project)).assert().isEqualTo(mapOf(commentedKspFile to 1))
    }

    @Test
    fun `raw-throwable logger rules should count SLF4J calls and enforce an exact baseline ratchet`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        val slf4jFile = "sample/src/main/kotlin/me/ahoo/wow/sample/Slf4jSample.kt"
        File(root, slf4jFile).apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.sample
                import org.slf4j.LoggerFactory
                class Slf4jSample {
                    private val log = LoggerFactory.getLogger(Slf4jSample::class.java)
                    fun calls(id: String, e: Throwable) {
                        log.error("Failed for {}.", id, e)
                        log.warn("Bare placeholder {}", e)
                        log.error("Failed for '\"' {}.", id, e.redacted())
                        log.warn("No throwable for {}.", id)
                    }
                }
                """.trimIndent(),
            )
        }
        RawThrowableLogRules.violations(root, listOf(project), mapOf(slf4jFile to 2)).assert().isEmpty()
        RawThrowableLogRules.violations(root, listOf(project), mapOf(slf4jFile to 1, "sample/Removed.kt" to 1))
            .assert().containsExactly(
                "sample/Removed.kt: 0 raw-throwable log call(s), remove stale baseline entry (1)",
                "$slf4jFile: 2 raw-throwable log call(s), max allowed is 1",
            )
        RawThrowableLogRules.violations(root, listOf(project), mapOf(slf4jFile to 3)).assert().containsExactly(
            "$slf4jFile: 2 raw-throwable log call(s), tighten baseline from 3",
        )
    }

    private fun assertRaw(expected: Int, body: String) {
        val source = "package me.ahoo.wow.sample\nclass Sample {\nfun log(e: Throwable, f: Throwable) {\n$body\n}\n}\n"
        RawThrowableLogRules.countInSource(source).assert().describedAs(source).isEqualTo(expected)
    }

    /** Checks each form of a logger call that is given [logged]; the fluent `cause` is followed by another statement. */
    private fun assertLogged(expected: Int, logged: String) {
        assertRaw(expected, "logger.warn($logged) { \"failed\" }")
        assertRaw(expected, "logger.log(System.Logger.Level.WARN, \"failed\", $logged)")
        assertRaw(expected, "logger.atWarn().setCause($logged).log(\"failed\")")
        assertRaw(expected, "logger.atWarn {\ncause = $logged\nmessage = \"failed\"\n}")
    }

    @Test
    fun `only null and a redacted() that is the whole of what is logged should be exempt`() {
        listOf("e.redacted()", "e?.redacted()", "holder.cause.redacted()", "holder?.cause?.redacted()", "null")
            .forEach { assertLogged(0, it) }
        listOf(
            "e",
            "e ?: f.redacted()",
            "if (verbose) e else e.redacted()",
            "if (verbose) e\nelse e.redacted()",
            "when { verbose -> e; else -> e.redacted() }",
            "e to f.redacted()",
            "e.redacted().cause",
            "wrap(e).redacted()",
            // Whether it redacts depends on the backend's FailureDescriber (#11735).
            "FailureReasons.DEFAULT.forLog(e)",
            "e?.let(FailureReasons.DEFAULT::forLog)",
        ).forEach { assertLogged(1, it) }
    }

    @Test
    fun `a throwable that fills the last SLF4J placeholder should be raw unless it is wholly redacted`() {
        fun assertPlaceholder(expected: Int, arg: String) =
            assertRaw(expected, "val log = org.slf4j.LoggerFactory.getLogger(\"a\")\nlog.warn(\"Failed {}\", $arg)")
        listOf("e", "if (verbose) e else e.redacted()", "e ?: f.redacted()").forEach { assertPlaceholder(1, it) }
        listOf("e.redacted()", "id").forEach { assertPlaceholder(0, it) }
    }

    @Test
    fun `a fluent cause should be read to the end of its expression`() {
        assertRaw(0, "logger.atError {\ncause = e.redacted()\nif (cause == null) return@atError\n}")
        assertRaw(0, "logger.atError { cause =\n    e.redacted() }")
        assertRaw(1, "logger.atError {\ncause = e.redacted()\n.let { e }\n}")
        assertRaw(1, "logger.atError {\ncause = e.redacted()\n\n    // Or not.\n    .let { e }\n}")
        assertRaw(1, "logger.atError {\ncause = f.redacted(); cause = e\n}")
    }

    @Test
    fun `quotes, brackets and slashes in a string template should hide no throwable`() {
        val fields = """${'$'}{fields.joinToString(", ", postfix = "}")}"""
        assertRaw(1, """logger.atError { message = "fields={$fields}"; cause = e }""")
        assertRaw(0, """logger.atError { message = "fields={$fields}"; cause = e.redacted() }""")
        assertRaw(1, """logger.log(Level.WARN, "at ${'$'}{link("https://wow", ")")}", e)""")
        assertRaw(0, """logger.warn { "logger.warn(e) { }" }""")
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
