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

package me.ahoo.wow.spi

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class RedactionSuppressedTest {
    @Test
    fun `redacted preserves suppressed throwables without their messages`() {
        val suppressedInner = IllegalArgumentException("secret-suppressed-inner")
        val suppressed = IllegalStateException("secret-suppressed-outer", suppressedInner)
        val cause = RuntimeException("secret-cause")
        val root = IllegalStateException("secret-root", cause).apply { addSuppressed(suppressed) }

        val redacted = root.redacted()
        redacted.message.assert().isEqualTo(IllegalStateException::class.java.name)
        redacted.suppressed.assert().hasSize(1)
        val redactedSuppressed = redacted.suppressed.single()
        redactedSuppressed.message.assert().isEqualTo(IllegalStateException::class.java.name)
        redactedSuppressed.stackTrace.assert().isEqualTo(suppressed.stackTrace)
        redactedSuppressed.cause!!.message.assert().isEqualTo(IllegalArgumentException::class.java.name)
        redactedSuppressed.cause!!.stackTrace.assert().isEqualTo(suppressedInner.stackTrace)
    }

    @Test
    fun `redacted handles cyclic suppressed references safely`() {
        val first = IllegalStateException("secret-first")
        val second = IllegalArgumentException("secret-second")
        first.addSuppressed(second)
        second.addSuppressed(first)

        val redacted = first.redacted()
        redacted.suppressed.assert().hasSize(1)
        val child = redacted.suppressed.single()
        child.message.assert().isEqualTo(IllegalArgumentException::class.java.name)
        child.suppressed.assert().isEmpty()
    }
}
