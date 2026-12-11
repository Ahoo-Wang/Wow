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
import com.example.catalog.domain.sku.SkuState
import com.example.catalog.domain.sku.skuModel
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.net.URI

/**
 * Domain-origin attribution for thrown `IllegalArgumentException` across Wow's `:api`, `:domain`, and shared internal
 * organization modules (#8839), while preserving #8442's failure classification for `IllegalStateException` and
 * JDK/Kotlin/framework/third-party `IllegalArgumentException`.
 */
class ThrownRejectionsDomainOriginsTest {
    private val model = skuModel()
    private val ref = model.type.ref("t", "sku-1")

    private fun command(seq: Int, body: Any) = Command("c-$seq", "r-$seq", ref, body)

    @TestFactory
    fun `api command validation, sibling domain helpers, and shared org value objects should reject as command invalid`(): List<DynamicTest> =
        listOf(
            "api-validate" to "SKU command validation rejected.",
            "api-validator" to "Composite items must not be empty.",
            "api-subpackage" to "Exactly one base measure unit is required.",
            "api-common" to "SKU code must not be blank.",
            "sibling-domain" to "Hold amount must be positive.",
            "shared-org-vo" to "Delivery end hour must be after start hour.",
            "shared-org-parse" to "Weight must be a valid number.",
            "hook-api-validate" to "SKU command validation rejected.",
            "hook-sibling-domain" to "Hold amount must be positive.",
            "hook-shared-org" to "Delivery end hour must be after start hour.",
        ).map { (case, expectedMessage) ->
            DynamicTest.dynamicTest(case) {
                runTest {
                    val log = InMemoryEventLog()
                    val kernel = Kernel(log)
                    kernel.execute(model, command(1, CreateSku("ok")))
                    val outcome = kernel.execute(model, command(2, CreateSku(case))) as CommandOutcome.Rejected
                    outcome.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
                    outcome.rejection.message.assert().isEqualTo(expectedMessage)
                }
            }
        }

    @TestFactory
    fun `JDK, Kotlin, framework, third-party IAE and domain or api ISE should remain command failures`(): List<DynamicTest> =
        listOf(
            "api-check" to IllegalStateException::class.java,
            "api-error" to IllegalStateException::class.java,
            "sibling-domain-check" to IllegalStateException::class.java,
            "shared-org-error" to IllegalStateException::class.java,
            "jdk-uuid" to IllegalArgumentException::class.java,
            "jdk-uri" to IllegalArgumentException::class.java,
            "jdk-local-date" to RuntimeException::class.java,
            "kotlin-duration" to IllegalArgumentException::class.java,
            "third-party-lib" to IllegalArgumentException::class.java,
            "wow-package-lib" to IllegalArgumentException::class.java,
            "hook-third-party" to IllegalArgumentException::class.java,
            "hook-api-check" to IllegalStateException::class.java,
        ).map { (case, expectedType) ->
            DynamicTest.dynamicTest(case) {
                runTest {
                    val log = InMemoryEventLog()
                    val kernel = Kernel(log)
                    kernel.execute(model, command(1, CreateSku("ok")))
                    val failure = runCatching { kernel.execute(model, command(2, CreateSku(case))) }.exceptionOrNull()
                    failure.assert().isNotNull().isInstanceOf(expectedType)
                }
            }
        }

    @Test
    fun `a lifecycle override should allow sibling domain helpers while excluding wow lifecycle packages`() = runTest {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(model, command(1, CreateSku("ok")))
        val rejected = kernel.execute(model, command(2, DeleteAggregate())) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert().isEqualTo("Hold amount must be positive.")

        // System command DeleteAggregate must not add me.ahoo.wow.api.lifecycle as a domain origin.
        val fakeLifecycleThrow = IllegalArgumentException("internal").apply {
            stackTrace = arrayOf(
                StackTraceElement("me.ahoo.wow.api.lifecycle.DeleteAggregate", "check", "DeleteAggregate.kt", 1),
            )
        }
        ThrownRejections.isFromDomain(
            fakeLifecycleThrow,
            SkuState::class.java,
            SkuState::class.java,
            DeleteAggregate::class.java,
        ).assert().isFalse()
    }

    @Test
    fun `private org roots, hosting namespaces, and two-label TLDs should widen safely`() {
        ThrownRejections.matchesDomainOrigins(
            "com.linyikj.infra.core.DeliveryTime",
            handlerPkg = "com.linyikj.finance.domain.settlement",
            statePkg = "com.linyikj.finance.domain.settlement",
            commandPkg = "com.linyikj.finance.api.settlement",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "com.linyikj2.other.EvilGuard",
            handlerPkg = "com.linyikj.finance.domain.settlement",
            statePkg = "com.linyikj.finance.domain.settlement",
            commandPkg = "com.linyikj.finance.api.settlement",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "com.jd.infra.core.DeliveryTime",
            handlerPkg = "com.jd.finance.domain.settlement",
            statePkg = "com.jd.finance.domain.settlement",
            commandPkg = "com.jd.finance.api.settlement",
        ).assert().isTrue()

        ThrownRejections.matchesDomainOrigins(
            "io.github.myorg.shared.core.DeliveryTime",
            handlerPkg = "io.github.myorg.finance.domain.settlement",
            statePkg = "io.github.myorg.finance.domain.settlement",
            commandPkg = "io.github.myorg.finance.api.settlement",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "io.github.oshai.kotlinlogging.KLogger",
            handlerPkg = "io.github.myorg.finance.domain.settlement",
            statePkg = "io.github.myorg.finance.domain.settlement",
            commandPkg = "io.github.myorg.finance.api.settlement",
        ).assert().isFalse()

        ThrownRejections.matchesDomainOrigins(
            "cn.com.acme.shared.core.DeliveryTime",
            handlerPkg = "cn.com.acme.finance.domain.settlement",
            statePkg = "cn.com.acme.finance.domain.settlement",
            commandPkg = "cn.com.acme.finance.api.settlement",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "cn.com.otherlib.Guard",
            handlerPkg = "cn.com.acme.finance.domain.settlement",
            statePkg = "cn.com.acme.finance.domain.settlement",
            commandPkg = "cn.com.acme.finance.api.settlement",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "com.cn.acme.shared.core.DeliveryTime",
            handlerPkg = "com.cn.acme.finance.domain.settlement",
            statePkg = "com.cn.acme.finance.domain.settlement",
            commandPkg = "com.cn.acme.finance.api.settlement",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "com.cn.otherlib.Guard",
            handlerPkg = "com.cn.acme.finance.domain.settlement",
            statePkg = "com.cn.acme.finance.domain.settlement",
            commandPkg = "com.cn.acme.finance.api.settlement",
        ).assert().isFalse()
    }

    @Test
    fun `shared vendor namespaces and wow packages should stay scoped to the service`() {
        ThrownRejections.matchesDomainOrigins(
            "com.google.myapp.domain.common.Holds",
            handlerPkg = "com.google.myapp.domain.order",
            statePkg = "com.google.myapp.domain.order",
            commandPkg = "com.google.myapp.api.order",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "com.google.myapp.domain.common.Holds",
            handlerPkg = "com.google.myapp.domain.order",
            statePkg = "com.google.myapp.domain.order",
            commandPkg = null,
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "com.google.common.base.Preconditions",
            handlerPkg = "com.google.myapp.domain.order",
            statePkg = "com.google.myapp.domain.order",
            commandPkg = "com.google.myapp.api.order",
        ).assert().isFalse()

        ThrownRejections.matchesDomainOrigins(
            "me.ahoo.wow.example.eshop.catalog.domain.common.Holds",
            handlerPkg = "me.ahoo.wow.example.eshop.catalog.domain.product",
            statePkg = "me.ahoo.wow.example.eshop.catalog.domain.product",
            commandPkg = "me.ahoo.wow.example.eshop.catalog.api.product",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "me.ahoo.wow.kernel.Decisions",
            handlerPkg = "me.ahoo.wow.example.eshop.catalog.domain.product",
            statePkg = "me.ahoo.wow.example.eshop.catalog.domain.product",
            commandPkg = "me.ahoo.wow.example.eshop.catalog.api.product",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "me.ahoo.wow.thirdparty.ThirdPartyGuards",
            handlerPkg = "me.ahoo.wow.example.eshop.catalog.domain.product",
            statePkg = "me.ahoo.wow.example.eshop.catalog.domain.product",
            commandPkg = "me.ahoo.wow.example.eshop.catalog.api.product",
        ).assert().isFalse()
    }

    @Test
    fun `external commands, short packages, and third-party libraries should never leak as domain origins`() {
        ThrownRejections.matchesDomainOrigins(
            "com.external.webhook.WebhookPayload",
            handlerPkg = "com.linyikj.payment.domain.payment",
            statePkg = "com.linyikj.payment.domain.payment",
            commandPkg = "com.external.webhook",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "com.external.sdk.Client",
            handlerPkg = "com.linyikj.payment.domain.payment",
            statePkg = "com.linyikj.payment.domain.payment",
            commandPkg = "com.external.webhook",
        ).assert().isFalse()

        ThrownRejections.matchesDomainOrigins(
            "com.other.Guard",
            handlerPkg = "com.acme",
            statePkg = "com.acme",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "io.github.other.Guard",
            handlerPkg = "io.github.myorg",
            statePkg = "io.github.myorg",
        ).assert().isFalse()

        listOf(
            "java.util.UUID",
            "java.net.URI",
            "jakarta.validation.Validation",
            "kotlin.time.DurationKt",
            "org.springframework.util.Assert",
            "com.fasterxml.jackson.databind.ObjectMapper",
            "tools.jackson.databind.ObjectMapper",
            "io.netty.buffer.ByteBuf",
            "me.ahoo.wow.kernel.Kernel",
        ).forEach { frame ->
            ThrownRejections.matchesDomainOrigins(
                frame,
                handlerPkg = "com.linyikj.catalog.domain.sku",
                statePkg = "com.linyikj.catalog.domain.sku",
                commandPkg = "com.linyikj.catalog.api.sku",
            ).assert().describedAs(frame).isFalse()
        }
    }

    @Test
    fun `common prefixes and origin filtering should never widen to TLDs, hosting roots, or excluded packages`() {
        // Completely disjoint TLDs (null common prefix) and shared 1-segment TLD ("com")
        ThrownRejections.matchesDomainOrigins(
            "org.unrelated.Guard",
            handlerPkg = "com.acme.domain.order",
            statePkg = "com.acme.domain.order",
            commandPkg = "org.other.api.order",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "com.thirdparty.Guard",
            handlerPkg = "com.acme.domain.order",
            statePkg = "com.acme.domain.order",
            commandPkg = "com.other.api.order",
        ).assert().isFalse()

        // Distinct orgs sharing a 2-label TLD, hosting root, or umbrella vendor must not widen to that root
        ThrownRejections.matchesDomainOrigins(
            "cn.com.third.Guard",
            handlerPkg = "cn.com.acme.order",
            statePkg = "cn.com.acme.order",
            commandPkg = "cn.com.other.order",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "io.github.third.Guard",
            handlerPkg = "io.github.org1.order",
            statePkg = "io.github.org1.order",
            commandPkg = "io.github.org2.order",
        ).assert().isFalse()
        ThrownRejections.matchesDomainOrigins(
            "com.google.common.base.Preconditions",
            handlerPkg = "com.google.app1.order",
            statePkg = "com.google.app1.order",
            commandPkg = "com.google.app2.order",
        ).assert().isFalse()

        // Exact prefix nesting and layer segments at boundary positions
        ThrownRejections.matchesDomainOrigins(
            "com.google.myapp.sub.Helper",
            handlerPkg = "com.google.myapp",
            statePkg = "com.google.myapp.sub",
            commandPkg = "com.google.myapp.domain",
        ).assert().isTrue()
        ThrownRejections.matchesDomainOrigins(
            "com.domain.other.Guard",
            handlerPkg = "com.domain.order",
            statePkg = "com.domain.order",
        ).assert().isTrue()

        // Null, empty, and JDK/Kotlin excluded origins produce no match
        ThrownRejections.matchesDomainOrigins("com.acme.Guard", null, null, null).assert().isFalse()
        ThrownRejections.matchesDomainOrigins("com.acme.Guard", "", "java.lang", "kotlin.time").assert().isFalse()
        ThrownRejections.matchesDomainOrigins("com.acme.Guard", "java.net", "", "").assert().isFalse()
        ThrownRejections.isFromDomain(
            IllegalArgumentException("from test"),
            URI::class.java,
            String::class.java,
        ).assert().isFalse()
    }
}
