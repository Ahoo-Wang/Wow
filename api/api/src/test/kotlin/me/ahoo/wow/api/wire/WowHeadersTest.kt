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

package me.ahoo.wow.api.wire

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

/**
 * Every `Wow-` header constant declared on [WowHeaders] or [DevelopmentHeaders] belongs to exactly one of
 * [WowHeaders.CLIENT], [WowHeaders.INTERNAL], or [WowHeaders.RESPONSE].
 */
class WowHeadersTest {
    private fun wowConstants(holder: Class<*>): Set<String> = holder.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
        .map { it.apply { isAccessible = true }.get(null) as String }
        .filter { it.startsWith(WOW_PREFIX) }
        .toSet()

    @Test
    fun `CLIENT, INTERNAL and RESPONSE partition every Wow- header constant`() {
        WowHeaders.CLIENT.assert().isNotEmpty()
        WowHeaders.INTERNAL.assert().isNotEmpty()
        WowHeaders.RESPONSE.assert().isNotEmpty()

        val groups = listOf(WowHeaders.CLIENT, WowHeaders.INTERNAL, WowHeaders.RESPONSE)
        groups.flatten().forEach { name ->
            name.assert().describedAs(name).startsWith(WOW_PREFIX)
        }

        WowHeaders.CLIENT.intersect(WowHeaders.INTERNAL).assert().isEmpty()
        WowHeaders.CLIENT.intersect(WowHeaders.RESPONSE).assert().isEmpty()
        WowHeaders.INTERNAL.intersect(WowHeaders.RESPONSE).assert().isEmpty()

        val declared = wowConstants(WowHeaders::class.java) + wowConstants(DevelopmentHeaders::class.java)
        declared.assert().contains(
            WowHeaders.REQUEST_ID,
            WowHeaders.CALL,
            WowHeaders.REBUILDING,
            DevelopmentHeaders.USER,
        )
        (WowHeaders.CLIENT + WowHeaders.INTERNAL + WowHeaders.RESPONSE).assert().isEqualTo(declared)
    }

    @Test
    fun `CLIENT, INTERNAL and RESPONSE preserve deterministic header membership`() {
        WowHeaders.CLIENT.toList().assert().containsExactly(
            WowHeaders.REQUEST_ID,
            WowHeaders.WAIT,
            WowHeaders.WAIT_TIMEOUT,
            WowHeaders.SCOPE,
            WowHeaders.SPACE,
            DevelopmentHeaders.USER,
            DevelopmentHeaders.OWNER,
            DevelopmentHeaders.ROLES,
            DevelopmentHeaders.TENANT,
            DevelopmentHeaders.APP,
        )
        WowHeaders.INTERNAL.toList().assert().containsExactly(
            WowHeaders.CALL,
            WowHeaders.REVEAL,
            WowHeaders.SERVICE,
        )
        WowHeaders.RESPONSE.toList().assert().containsExactly(
            WowHeaders.REBUILDING,
        )
    }

    private companion object {
        const val WOW_PREFIX = "Wow-"
    }
}
