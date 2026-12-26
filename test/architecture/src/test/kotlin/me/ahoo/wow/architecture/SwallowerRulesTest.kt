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

/** What fails in the runtime's background is told by more than the log ([SwallowerRules]). */
class SwallowerRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `no function of the runtime should swallow a failure quietly but those listed`() {
        SwallowerRules.quietFunctions(repositoryRoot).assert().isEmpty()
        SwallowerRules.stale(SwallowerRules.QUIETLY, SwallowerRules.quietFunctions(repositoryRoot, listedToo = true))
            .assert().describedAs("Listed functions no longer in the runtime").isEmpty()
    }

    @Test
    fun `each loop of the runtime should report its rounds, or be listed`() {
        SwallowerRules.silentLoops(repositoryRoot).assert().isEmpty()
        SwallowerRules.stale(SwallowerRules.SILENT_LOOPS, SwallowerRules.silentLoops(repositoryRoot, listedToo = true))
            .assert().describedAs("Listed loops that report now, or are gone").isEmpty()
    }

    @Test
    fun `each function that swallows the failure of a lambda should be listed`() {
        SwallowerRules.swallowers(repositoryRoot).assert().isEmpty()
        SwallowerRules.stale(SwallowerRules.SWALLOWERS, SwallowerRules.swallowers(repositoryRoot, listedToo = true))
            .assert().describedAs("Listed functions that swallow no more, or are gone").isEmpty()
    }

    @Test
    fun `a new quiet helper should be caught, its name in a comment or a literal not`(@TempDir root: File) {
        val path = root.source(
            "New.kt",
            """
            class New {
                // fun quietly(block: () -> Unit)
                val named = "fun saveQuietly()"
                private suspend fun <T> quietly(action: String, block: suspend () -> T): T? = null
                suspend fun Store.saveQuietly() = Unit
                fun quietlyNamed() = Unit
            }
            """,
        )
        SwallowerRules.quietFunctions(root).map { it.toString() }.assert()
            .containsExactly("$path:4: quietly", "$path:5: saveQuietly")
    }

    @Test
    fun `a loop that reports no round should be caught, one that does not`(@TempDir root: File) {
        val path = root.source(
            "New.kt",
            """
            class New {
                fun start(scope: CoroutineScope) {
                    scope.launchLoop("told") {
                        reportRound("read the store") { read() }
                        delay(interval)
                    }
                    scope.launchLoop("silent of ${'$'}name", onDemand = true) {
                        // reportRound("read the store") { read() }
                        read()
                    }
                    scope.launchWorker(NAME) { drain() }
                    scope.launchWorker(loop, round)
                }
                internal fun CoroutineScope.launchWorker(loop: String, round: suspend () -> Boolean): Job = launch {}
            }
            """,
        )
        SwallowerRules.silentLoops(root).map { it.toString() }.assert()
            .containsExactly("$path:7: silent of \$name", "$path:11: NAME", "$path:12: loop")
    }

    @Test
    fun `a loop run by every should report in every's own definition`(@TempDir root: File) {
        root.source("Told.kt", everyWith("reportRound(action, block)"))
        val silent = root.source("Silent.kt", everyWith("block()"))
        SwallowerRules.silentLoops(root).map { it.toString() }.assert()
            .containsExactly("$silent:2: interval", "$silent:4: action")
    }

    /** A file whose loop runs through an `every` whose rounds are [round]. */
    private fun everyWith(round: String): String =
        """
        class New {
            fun start(scope: CoroutineScope) = scope.every(interval, "read") { read() }
            private fun CoroutineScope.every(interval: Duration, action: String, block: suspend () -> Unit) =
                launchLoop(action) {
                    delay(interval)
                    $round
                }
            private suspend fun other() = reportRound("elsewhere") { read() }
        }
        """

    @Test
    fun `a function that swallows its lambda's failure should be caught, one that throws or takes none not`(
        @TempDir root: File,
    ) {
        val path = root.source(
            "New.kt",
            """
            private suspend fun <T> swallowed(action: String, block: suspend () -> T): T? = try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // It does not throw.
                failure: Exception,
            ) {
                logger.warn(failure) { "Failed to throw." }
                null
            }
            fun kept(block: () -> Unit) {
                try { block() } catch (failure: Throwable) {
                    Fatals.fatalIn(failure)?.let { throw it }
                    last = failure
                }
            }
            fun thrown(block: () -> Unit) {
                try { block() } catch (failure: Exception) { throw Refused(failure) }
            }
            fun narrow(block: () -> Unit) {
                try { block() } catch (refused: Refused) { last = refused }
            }
            fun own() {
                try { read() } catch (failure: Exception) { last = failure }
            }
            fun runCaught(block: () -> Unit) {
                runCatching { block() }.getOrNull()
            }
            fun ownRunCaught() {
                runCatching { read() }.getOrNull()
            }
            suspend fun isolated(notice: String) {
                isolatedFailure { send(notice) }
            }
            """,
        )
        SwallowerRules.swallowers(root).map { it.toString() }.assert()
            .containsExactly("$path:5: swallowed", "$path:13: kept", "$path:28: runCaught", "$path:34: isolated")
    }

    @Test
    fun `a listed entry nothing matches should be stale`(@TempDir root: File) {
        val path = root.source("New.kt", "fun saveQuietly() = Unit")
        val listed = mapOf((path to "saveQuietly") to "still there", (path to "gone") to "removed since")
        SwallowerRules.stale(listed, SwallowerRules.quietFunctions(root)).assert().containsExactly(path to "gone")
        SwallowerRules.stale(SwallowerRules.SWALLOWERS, SwallowerRules.swallowers(root)).assert()
            .isEqualTo(SwallowerRules.SWALLOWERS.keys)
    }

    /** Writes [text] as the runtime's source [name] under this root; its repository-relative path. */
    private fun File.source(name: String, text: String): String {
        val path = "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/$name"
        File(this, path).apply {
            parentFile.mkdirs()
            writeText(text.trimIndent())
        }
        return path
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
