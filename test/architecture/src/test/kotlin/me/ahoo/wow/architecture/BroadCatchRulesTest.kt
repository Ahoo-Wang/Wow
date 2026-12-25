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

/** Every broad `catch (…: Throwable)` and untyped `onErrorResume` guards fatal JVM errors ([BroadCatchRules]). */
class BroadCatchRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `main sources should have no unguarded broad catch or untyped onErrorResume outside the allowlist`() {
        BroadCatchRules.unlistedCatches(repositoryRoot).assert().isEmpty()
        BroadCatchRules.unlistedOnErrorResume(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `every allowlisted broad catch and onErrorResume should still exist in the repository`() {
        val foundCatches = BroadCatchRules.unlistedCatches(repositoryRoot, listedToo = true)
            .map { it.substringBefore(":") to it.substringAfterLast(": ") }
            .toSet()
        (BroadCatchRules.ALLOWED_CATCHES.keys - foundCatches).assert()
            .describedAs("Stale ALLOWED_CATCHES entries no longer matching any broad catch")
            .isEmpty()

        val foundOnErrorResume = BroadCatchRules.unlistedOnErrorResume(repositoryRoot, listedToo = true)
            .map { it.substringBefore(":") to it.substringAfterLast(": ") }
            .toSet()
        (BroadCatchRules.ALLOWED_ON_ERROR_RESUME.keys - foundOnErrorResume).assert()
            .describedAs("Stale ALLOWED_ON_ERROR_RESUME entries no longer matching any untyped onErrorResume")
            .isEmpty()
    }

    @Test
    fun `broad catches and untyped onErrorResume should be caught unless guarded`(@TempDir root: File) {
        val project = WowProject("sample", "sample")
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.sample

                class Catches {
                    // catch (e: Throwable) { } in comment and "onErrorResume { }" in string
                    fun badSwallow() = try { work() } catch (e: Throwable) { log(e) }
                    fun badWrap() = try { work() } catch (e: Throwable) { throw RuntimeException(e) }
                    fun badNonRethrowingVme() = try {
                        work()
                    } catch (e: VirtualMachineError) {
                        log(e)
                    } catch (_: Throwable) {
                        null
                    }
                    fun goodRethrow() = try { work() } catch (e: Throwable) { log(e); throw e }
                    fun goodFatals() = try { work() } catch (e: Throwable) { Fatals.fatalIn(e)?.let { throw it }; null }
                    fun goodNodeFatals() = try { work() } catch (e: Throwable) { if (NodeFatals.isFatal(e)) throw e }
                    fun goodVme() = try { work() } catch (e: VirtualMachineError) { throw e } catch (_: Throwable) { null }
                    fun badResume() = mono().onErrorResume { fallback() }
                    fun goodTypedResume() = mono().onErrorResume(IllegalStateException::class.java) { fallback() }
                    fun goodFatalResume() = mono().onErrorResume { Fatals.fatalIn(it)?.let { f -> err(f) } ?: fallback() }
                }
                """.trimIndent(),
            )
        }
        BroadCatchRules.unlistedCatches(root, listOf(project)).assert().containsExactly(
            "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt:5: badSwallow",
            "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt:6: badWrap",
            "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt:11: badNonRethrowingVme",
        )
        BroadCatchRules.unlistedOnErrorResume(root, listOf(project)).assert().containsExactly(
            "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt:18: badResume",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
