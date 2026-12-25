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
    fun `main sources should match the exact allowlist for broad catches and untyped onErrorResume`() {
        BroadCatchRules.catchViolations(repositoryRoot).assert().isEmpty()
        BroadCatchRules.onErrorResumeViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `broad catches should reject bypasses and accept real guards`(@TempDir root: File) {
        val project = WowProject("sample", "sample")
        val file = "sample/src/main/kotlin/me/ahoo/wow/sample/Catches.kt"
        File(root, file).apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.sample

                class Catches {
                    // catch (e: Throwable) { } in comment and "onErrorResume { }" in string
                    fun badSwallow() = try { work() } catch (e: Throwable) { log(e) }
                    fun badWrap() = try { work() } catch (e: Throwable) { throw RuntimeException(e) }
                    fun badWrappedCall() = try { work() } catch (e: Throwable) { throw e.wrapped() }
                    fun badConditionalRethrow() = try { work() } catch (e: Throwable) { if (e is IllegalStateException) throw e; null }
                    fun badMultilineIfRethrow() = try { work() } catch (e: Throwable) {
                        if (e is IllegalStateException)
                            throw e
                        null
                    }
                    fun badEarlyReturnBeforeThrow(): Any? = try { work() } catch (e: Throwable) {
                        if (closing) return null
                        throw e
                    }
                    fun badUntiedFatalCheck() = try { work() } catch (e: Throwable) { if (Fatals.isFatal(e)) log(e); throw RuntimeException(e) }
                    fun badConjoinedFatalCheck() = try { work() } catch (e: Throwable) { if (flag && Fatals.isFatal(e)) throw e; null }
                    fun badIncidentalFatals() = try { work() } catch (e: Throwable) { val ignored = NodeFatals.NONE; null }
                    fun badQualifiedAndBacktick() = try { work() } catch (`e`: java.lang.Throwable) { log(`e`) }
                    fun badNonRethrowingVme() = try { work() } catch (e: VirtualMachineError) { log(e) } catch (_: Throwable) { null }
                    fun goodRethrow() = try { work() } catch (e: Throwable) { log(e); throw e }
                    fun goodDisjunctFatal() = try { work() } catch (e: Throwable) { if (!written || Fatals.isFatal(e)) throw e; null }
                    fun goodFatals() = try { work() } catch (e: Throwable) { Fatals.fatalIn(e)?.let { throw it }; null }
                    fun goodNodeFatals() = try { work() } catch (e: Throwable) { if (NodeFatals.isFatal(e)) throw e }
                    fun goodMultiClauseVme() = try { work() } catch (e: VirtualMachineError) { throw e } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                }
                """.trimIndent(),
            )
        }
        BroadCatchRules.catchViolations(root, listOf(project), emptyMap()).assert().containsExactly(
            "$file (badConditionalRethrow): 1 broad catch(es), expected 0",
            "$file (badConjoinedFatalCheck): 1 broad catch(es), expected 0",
            "$file (badEarlyReturnBeforeThrow): 1 broad catch(es), expected 0",
            "$file (badIncidentalFatals): 1 broad catch(es), expected 0",
            "$file (badMultilineIfRethrow): 1 broad catch(es), expected 0",
            "$file (badNonRethrowingVme): 1 broad catch(es), expected 0",
            "$file (badQualifiedAndBacktick): 1 broad catch(es), expected 0",
            "$file (badSwallow): 1 broad catch(es), expected 0",
            "$file (badUntiedFatalCheck): 1 broad catch(es), expected 0",
            "$file (badWrap): 1 broad catch(es), expected 0",
            "$file (badWrappedCall): 1 broad catch(es), expected 0",
        )
    }

    @Test
    fun `broad catches should reject stale allowlist entries`(@TempDir root: File) {
        val project = WowProject("sample", "sample")
        val file = "sample/src/main/kotlin/me/ahoo/wow/sample/Stale.kt"
        File(root, file).apply {
            parentFile.mkdirs()
            writeText("package me.ahoo.wow.sample\nfun badSwallow() = try { work() } catch (e: Throwable) { log(e) }\n")
        }
        BroadCatchRules.catchViolations(
            root,
            listOf(project),
            mapOf(
                (file to "badSwallow") to BroadCatchRules.AllowedSite(2, "stale higher count"),
                (file to "missingFn") to BroadCatchRules.AllowedSite(1, "stale missing fn"),
            ),
        ).assert().containsExactly(
            "$file (badSwallow): 1 broad catch(es), expected 2",
            "$file (missingFn): 0 broad catch(es), stale allowlist expects 1",
        )
    }

    @Test
    fun `untyped or fatal-typed onErrorResume should be caught while non-fatal typed or guarded ones pass`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        val file = "sample/src/main/kotlin/me/ahoo/wow/sample/Resumes.kt"
        File(root, file).apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.sample

                class Resumes {
                    fun badResume() = mono().onErrorResume { fallback() }
                    fun badClassSubstring() = mono().onErrorResume({ e -> log(e.javaClass.name); fallback() })
                    fun badClassRef() = mono().onErrorResume(FallbackClass::recover)
                    fun badThrowableClass() = mono().onErrorResume(Throwable::class.java) { fallback() }
                    fun badErrorClass() = mono().onErrorResume(Error::class.java) { fallback() }
                    fun badVmeClass() = mono().onErrorResume(VirtualMachineError::class.java) { fallback() }
                    fun badOomClass() = mono().onErrorResume(OutOfMemoryError::class.java) { fallback() }
                    fun badUntiedFatalResume() = mono().onErrorResume { e -> if (Fatals.isFatal(e)) log(e); Mono.empty() }
                    fun goodTypedResume() = mono().onErrorResume(IllegalStateException::class.java) { fallback() }
                    fun goodFatalResume() = mono().onErrorResume { Fatals.fatalIn(it)?.let { f -> Mono.error(f) } ?: fallback() }
                }
                """.trimIndent(),
            )
        }
        BroadCatchRules.onErrorResumeViolations(root, listOf(project), emptyMap()).assert().containsExactly(
            "$file (badClassRef): 1 onErrorResume(es), expected 0",
            "$file (badClassSubstring): 1 onErrorResume(es), expected 0",
            "$file (badErrorClass): 1 onErrorResume(es), expected 0",
            "$file (badOomClass): 1 onErrorResume(es), expected 0",
            "$file (badResume): 1 onErrorResume(es), expected 0",
            "$file (badThrowableClass): 1 onErrorResume(es), expected 0",
            "$file (badUntiedFatalResume): 1 onErrorResume(es), expected 0",
            "$file (badVmeClass): 1 onErrorResume(es), expected 0",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
