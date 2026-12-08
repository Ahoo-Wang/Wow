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

package me.ahoo.wow.spi.auth

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AuthorizationTest {
    @Test
    fun `denied defaults to AUTH_FORBIDDEN, accepts application codes, and rejects blank codes`() {
        val defaultDenied = Authorization.Denied.of("Only an operator may act.")
        defaultDenied.message.assert().isEqualTo("Only an operator may act.")
        defaultDenied.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        val appDenied = Authorization.Denied.of("Only clerks may access.", "shop.clerks-only")
        appDenied.message.assert().isEqualTo("Only clerks may access.")
        appDenied.code.assert().isEqualTo("shop.clerks-only")

        assertThrows<IllegalArgumentException> { Authorization.Denied.of("No.", "") }
        assertThrows<IllegalArgumentException> { Authorization.Denied.of("No.", "   ") }
    }

    @Test
    fun `denied compares by value and exposes no data-class members`() {
        val one = Authorization.Denied.of("no")
        val same = Authorization.Denied("no")
        val differentMessage = Authorization.Denied.of("other")
        val differentCode = Authorization.Denied.of("no", "shop.denied")

        one.assert().isEqualTo(one)
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.assert().isNotEqualTo(differentMessage)
        one.assert().isNotEqualTo(differentCode)
        one.assert().isNotEqualTo(Authorization.Allowed)
        one.assert().isNotEqualTo("not-a-denial")
        one.toString().assert().isEqualTo("Denied(message=no, code=${FrameworkCodes.AUTH_FORBIDDEN})")

        val methods = Authorization.Denied::class.java.declaredMethods.map { it.name }.toSet()
        methods.none { it == "copy" || it.startsWith("component") }.assert().isTrue()
    }
}
