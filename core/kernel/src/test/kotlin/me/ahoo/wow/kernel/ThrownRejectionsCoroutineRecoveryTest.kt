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

package me.ahoo.wow.kernel

import com.example.catalog.api.sku.CreateSku
import com.example.catalog.domain.common.hold.Holds
import com.example.catalog.domain.sku.SkuState
import com.thirdparty.lib.ExternalLibraryGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.resumeWithException

/**
 * Verifies that `kotlinx.coroutines` stack-trace recovery (`_COROUTINE._BOUNDARY`) unwraps to the original
 * throw-site frame rather than failing on `_COROUTINE._BOUNDARY` or skipping to the outer KSP model frame (#8850).
 */
class ThrownRejectionsCoroutineRecoveryTest {
    private val boundaryFrame = StackTraceElement("_COROUTINE._BOUNDARY", "_", "CoroutineDebugging.kt", 42)
    private val outerModelFrame = StackTraceElement(
        "com.example.catalog.domain.sku.SkuModelKt\$skuModel\$2\$1",
        "invokeSuspend",
        "SkuModel.kt",
        35,
    )
    private val domainGuardFrame = StackTraceElement(
        "com.example.catalog.domain.common.hold.Holds",
        "requireHoldable",
        "Holds.kt",
        21,
    )
    private val jdkUuidFrame = StackTraceElement(
        "java.util.UUID",
        "fromString",
        "UUID.java",
        215,
    )

    private suspend fun throwOnDefaultDispatcher(block: () -> Nothing): Nothing = coroutineScope {
        async(Dispatchers.Default) {
            block()
        }.await()
    }

    private suspend fun resumeFromCallbackThread(createException: () -> Throwable): Nothing =
        suspendCancellableCoroutine { continuation ->
            CompletableFuture.runAsync {
                continuation.resumeWithException(createException())
            }
        }

    private fun buildSuspendingModel(): AggregateModel<SkuState> = aggregate<SkuState>("catalog", "sku-async") {
        initial { SkuState(it.id) }
        decideSuspending<CreateSku>(Creation.ALLOWED) { _, body ->
            when (body.case) {
                "domain-async" -> throwOnDefaultDispatcher {
                    Holds.requireHoldable(0)
                    throw AssertionError("unreachable")
                }

                "domain-resumed" -> resumeFromCallbackThread {
                    runCatching { Holds.requireHoldable(0) }.exceptionOrNull()!!
                }

                "jdk-async" -> throwOnDefaultDispatcher {
                    UUID.fromString("not-a-uuid")
                    throw AssertionError("unreachable")
                }

                "jdk-resumed" -> resumeFromCallbackThread {
                    runCatching { UUID.fromString("not-a-uuid") }.exceptionOrNull()!!
                }

                "third-party-resumed" -> resumeFromCallbackThread {
                    runCatching { ExternalLibraryGuards.requireInternal("secret-token") }.exceptionOrNull()!!
                }

                "domain-ise-resumed" -> resumeFromCallbackThread {
                    runCatching { Holds.checkHoldInvariant() }.exceptionOrNull()!!
                }
            }
            Decision.NoOp
        }
    }

    @Test
    fun `coroutine recovery produces a synthetic boundary frame on resumed exceptions in the test JVM`() = runTest {
        val caught = runCatching {
            resumeFromCallbackThread {
                runCatching { Holds.requireHoldable(0) }.exceptionOrNull()!!
            }
        }.exceptionOrNull()!!
        caught.stackTrace.first().className.assert().isEqualTo("_COROUTINE._BOUNDARY")
        caught.cause.assert().isNotNull()
        ThrownRejections.originFrameOf(caught)!!.className.assert().isEqualTo(Holds::class.java.name)
    }

    @Test
    fun `suspending domain IAE across coroutine boundary should reject as command invalid while JDK and third-party IAE fail`() =
        runTest {
            val model = buildSuspendingModel()
            val ref = model.type.ref("t", "sku-1")
            val log = InMemoryEventLog()
            val kernel = Kernel(log)
            kernel.execute(model, Command("c-0", "r-0", ref, CreateSku("init")))

            val asyncRejected = kernel.execute(
                model,
                Command("c-1", "r-1", ref, CreateSku("domain-async")),
            ) as CommandOutcome.Rejected
            asyncRejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            asyncRejected.rejection.message.assert().isEqualTo("Hold amount must be positive.")

            val resumedRejected = kernel.execute(
                model,
                Command("c-2", "r-2", ref, CreateSku("domain-resumed")),
            ) as CommandOutcome.Rejected
            resumedRejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            resumedRejected.rejection.message.assert().isEqualTo("Hold amount must be positive.")

            runCatching { kernel.execute(model, Command("c-3", "r-3", ref, CreateSku("jdk-async"))) }
                .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)

            val jdkResumed = runCatching { kernel.execute(model, Command("c-4", "r-4", ref, CreateSku("jdk-resumed"))) }
                .exceptionOrNull()
            jdkResumed.assert().isInstanceOf(IllegalArgumentException::class.java)
            jdkResumed!!.stackTrace.first().className.assert().isEqualTo("_COROUTINE._BOUNDARY")

            val libResumed = runCatching {
                kernel.execute(model, Command("c-5", "r-5", ref, CreateSku("third-party-resumed")))
            }.exceptionOrNull()
            libResumed.assert().isInstanceOf(IllegalArgumentException::class.java)
            libResumed!!.stackTrace.first().className.assert().isEqualTo("_COROUTINE._BOUNDARY")

            runCatching { kernel.execute(model, Command("c-6", "r-6", ref, CreateSku("domain-ise-resumed"))) }
                .exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
        }

    @Test
    fun `originFrameOf should unwrap nested coroutine boundary copies to original frame and preserve non-domain attribution`() {
        val originalDomain = IllegalArgumentException("domain").apply {
            stackTrace = arrayOf(domainGuardFrame)
        }
        val midDomain = IllegalArgumentException("domain", originalDomain).apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        val outerDomain = IllegalArgumentException("domain", midDomain).apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }

        ThrownRejections.originFrameOf(originalDomain).assert().isEqualTo(domainGuardFrame)
        ThrownRejections.originFrameOf(outerDomain).assert().isEqualTo(domainGuardFrame)
        ThrownRejections.isFromDomain(
            outerDomain,
            SkuState::class.java,
            SkuState::class.java,
            CreateSku::class.java,
        ).assert().isTrue()

        // Outer frame [1] is a domain model frame, but original cause is java.util.UUID -> MUST stay non-domain!
        val originalJdk = IllegalArgumentException("Invalid UUID string: bad").apply {
            stackTrace = arrayOf(jdkUuidFrame)
        }
        val midJdk = IllegalArgumentException("Invalid UUID string: bad", originalJdk).apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        val outerJdk = IllegalArgumentException("Invalid UUID string: bad", midJdk).apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }

        ThrownRejections.originFrameOf(outerJdk).assert().isEqualTo(jdkUuidFrame)
        ThrownRejections.isFromDomain(
            outerJdk,
            SkuState::class.java,
            SkuState::class.java,
            CreateSku::class.java,
        ).assert().isFalse()
    }

    @Test
    fun `originFrameOf should fail closed when boundary copy has null cause, different cause class, empty cause trace, or cycles`() {
        // Missing cause: never skip _COROUTINE._BOUNDARY to outerModelFrame at stackTrace[1].
        val nullCause = IllegalArgumentException("missing cause").apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        ThrownRejections.originFrameOf(nullCause).assert().isEqualTo(boundaryFrame)
        ThrownRejections.isFromDomain(nullCause, SkuState::class.java, SkuState::class.java).assert().isFalse()

        // Different cause class: never unwrap across exception types.
        val domainRuntimeCause = RuntimeException("wrapped").apply {
            stackTrace = arrayOf(domainGuardFrame)
        }
        val differentClassCause = IllegalArgumentException("different class", domainRuntimeCause).apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        ThrownRejections.originFrameOf(differentClassCause).assert().isEqualTo(boundaryFrame)
        ThrownRejections.isFromDomain(differentClassCause, SkuState::class.java, SkuState::class.java)
            .assert().isFalse()

        // Same-class cause with empty stack trace -> null origin frame -> fail closed.
        val stacklessCause = IllegalArgumentException("no frames").apply {
            stackTrace = emptyArray()
        }
        val wrappedStackless = IllegalArgumentException("no frames", stacklessCause).apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        ThrownRejections.originFrameOf(wrappedStackless).assert().isNull()
        ThrownRejections.isFromDomain(wrappedStackless, SkuState::class.java, SkuState::class.java).assert().isFalse()

        // Two-node cause cycle (a -> b -> a): terminates safely and fails closed.
        val cycleA = IllegalArgumentException("cycle-a").apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        val cycleB = IllegalArgumentException("cycle-b").apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        cycleA.initCause(cycleB)
        cycleB.initCause(cycleA)
        ThrownRejections.originFrameOf(cycleA).assert().isEqualTo(boundaryFrame)
        ThrownRejections.isFromDomain(cycleA, SkuState::class.java, SkuState::class.java).assert().isFalse()

        // Self-cycle (custom cause override): terminates safely on first hop.
        val selfCycle = object : IllegalArgumentException("self-cycle") {
            override val cause: Throwable get() = this
        }.apply {
            stackTrace = arrayOf(boundaryFrame, outerModelFrame)
        }
        ThrownRejections.originFrameOf(selfCycle).assert().isEqualTo(boundaryFrame)
    }
}
