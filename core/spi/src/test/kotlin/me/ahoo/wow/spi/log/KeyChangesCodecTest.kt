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

package me.ahoo.wow.spi.log

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.reservation.ReservationKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException

/** The one text a log stores a commit's reserved and released keys as. */
class KeyChangesCodecTest {
    private val emailDigest = "4a6d21c8da48ebc04cdab1347cc0fd443f35b588c3ab501d8ace9336600a87de"
    private val loginDigest = "15c0a66a4a2f5e7c8021c36f4657d7615ed55c06dbb556dc6355bae0eebcc926"
    private val email = ReservationKey("user.email", emailDigest)
    private val login = ReservationKey("login", loginDigest, system = true)

    @Test
    fun `the changes of a commit round-trip through their text`() {
        listOf(
            KeyChanges(reserved = listOf(email, login), released = listOf(login)),
            KeyChanges(reserved = listOf(email)),
            KeyChanges(released = listOf(login, email)),
        ).forEach { KeyChangesCodec.decode(KeyChangesCodec.encode(it)).assert().isEqualTo(it) }
    }

    @Test
    fun `a list without keys and a key's system flag when false are left out`() {
        KeyChangesCodec.encode(KeyChanges(reserved = listOf(login), released = listOf(email))).assert().isEqualTo(
            """{"reserved":[{"namespace":"login","digest":"$loginDigest","system":true}],""" +
                """"released":[{"namespace":"user.email","digest":"$emailDigest"}]}""",
        )
        KeyChangesCodec.encode(KeyChanges(released = listOf(email))).assert()
            .isEqualTo("""{"released":[{"namespace":"user.email","digest":"$emailDigest"}]}""")
    }

    @Test
    fun `a member a later version adds is passed over, and changes of no key this version knows are none`() {
        val newer = """{"namespace":"login","digest":"$loginDigest","system":true,"ttl":5}"""
        KeyChangesCodec.decode("""{"reserved":[$newer],"moved":[1]}""")
            .assert().isEqualTo(KeyChanges(reserved = listOf(login)))
        KeyChangesCodec.decode("""{"moved":[1]}""").assert().isNull()
    }

    @Test
    fun `a commit that changed no key has no changes`() {
        assertThrows<IllegalArgumentException> { KeyChanges.of() }.message.assert().contains("changed no key")
    }

    @Test
    fun `a text no log wrote is refused, never read as one without keys`() {
        listOf(
            "",
            "[]",
            """{"reserved":"bad"}""",
            """{"reserved":["bad"]}""",
            """{"reserved":null}""",
            """{"reserved":[{"digest":"$loginDigest"}]}""",
            """{"reserved":[{"namespace":"ns"}]}""",
            """{"released":[{"namespace":"ns","digest":"$loginDigest","system":"yes"}]}""",
        ).forEach { text -> assertThrows<JacksonException>(text) { KeyChangesCodec.decode(text) } }
        assertThrows<IllegalArgumentException> {
            KeyChangesCodec.decode("""{"reserved":[{"namespace":" ","digest":"$loginDigest"}]}""")
        }
        assertThrows<IllegalArgumentException> {
            KeyChangesCodec.decode("""{"reserved":[{"namespace":"ns","digest":"alice@example.com"}]}""")
        }
    }
}
