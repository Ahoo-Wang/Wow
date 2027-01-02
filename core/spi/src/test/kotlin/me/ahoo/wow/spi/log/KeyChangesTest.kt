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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException

/** The keys a commit reserved and released, and the one text a log stores them as. */
class KeyChangesTest {
    private val emailDigest = "4a6d21c8da48ebc04cdab1347cc0fd443f35b588c3ab501d8ace9336600a87de"
    private val loginDigest = "15c0a66a4a2f5e7c8021c36f4657d7615ed55c06dbb556dc6355bae0eebcc926"
    private val email = ReservationKey("user.email", emailDigest)
    private val login = ReservationKey("login", loginDigest, system = true)

    @Test
    fun `the changes of a commit round-trip through their text`() {
        listOf(
            listOf(email, login) to listOf(login),
            listOf(email) to emptyList(),
            emptyList<ReservationKey>() to listOf(login, email),
        ).forEach { (reserved, released) ->
            val hold = "h-1".takeIf { reserved.isNotEmpty() }
            val changes = KeyChanges.of(reserved, released, hold)
            val read = KeyChanges.ofText(changes.text)
            read.assert().isEqualTo(changes)
            read.hold.assert().isEqualTo(hold).isEqualTo(changes.hold)
            read.reserved.assert().isEqualTo(reserved).isEqualTo(changes.reserved)
            read.released.assert().isEqualTo(released).isEqualTo(changes.released)
        }
    }

    @Test
    fun `a list without keys, the hold of no key and a key's system flag when false are left out`() {
        KeyChanges.of(reserved = listOf(login), released = listOf(email), hold = "h-1").text.assert().isEqualTo(
            """{"hold":"h-1","reserved":[{"namespace":"login","digest":"$loginDigest","system":true}],""" +
                """"released":[{"namespace":"user.email","digest":"$emailDigest"}]}""",
        )
        KeyChanges.of(released = listOf(email)).text.assert()
            .isEqualTo("""{"released":[{"namespace":"user.email","digest":"$emailDigest"}]}""")
    }

    @Test
    fun `a member a later version adds is passed over, and kept in the text`() {
        val newer = """{"namespace":"login","digest":"$loginDigest","system":true,"ttl":5}"""
        val text = """{"hold":"h-1","reserved":[$newer],"moved":[1]}"""
        val read = KeyChanges.ofText(text)
        read.reserved.assert().containsExactly(login)
        read.released.assert().isEmpty()
        read.text.assert().isEqualTo(text)
        read.assert().isNotEqualTo(KeyChanges.of(reserved = listOf(login), hold = "h-1"))

        val unknown = KeyChanges.ofText("""{"moved":[1]}""")
        unknown.reserved.assert().isEmpty()
        unknown.released.assert().isEmpty()
    }

    @Test
    fun `a commit names the hold of the keys it reserved, and none when it reserved none`() {
        val named = KeyChanges.of(listOf(login), hold = "h-1").text
        listOf<() -> Any?>(
            { KeyChanges.of(reserved = listOf(login)) },
            { KeyChanges.of(reserved = listOf(login), hold = " ") },
            // As a release candidate wrote it: whose hold it was is not known, so no key of it is given away.
            { KeyChanges.ofText(named.replace(""""hold":"h-1",""", "")).reserved },
        ).forEach { reserving ->
            assertThrows<IllegalArgumentException> { reserving() }.message.assert().contains("names the hold")
        }
        assertThrows<IllegalArgumentException> { KeyChanges.of(released = listOf(login), hold = "h-1") }
            .message.assert().contains("has no hold")
    }

    @Test
    fun `a commit that changed no key has no changes`() {
        assertThrows<IllegalArgumentException> { KeyChanges.of() }.message.assert().contains("changed no key")
    }

    @Test
    fun `mutating the caller's lists after KeyChanges is built does not alter its reserved or released keys`() {
        val reserved = mutableListOf(email, login)
        val released = mutableListOf(login)
        val changes = KeyChanges.of(reserved, released, hold = "h-1")

        reserved.clear()
        released += email
        released.clear()

        changes.reserved.assert().containsExactly(email, login)
        changes.released.assert().containsExactly(login)
        KeyChanges.ofText(changes.text).let { read ->
            read.reserved.assert().containsExactly(email, login)
            read.released.assert().containsExactly(login)
            assertThrows<UnsupportedOperationException> { (read.reserved as MutableList<ReservationKey>).clear() }
            assertThrows<UnsupportedOperationException> { (read.released as MutableList<ReservationKey>).clear() }
        }
        assertThrows<UnsupportedOperationException> { (changes.reserved as MutableList<ReservationKey>).clear() }
        assertThrows<UnsupportedOperationException> { (changes.released as MutableList<ReservationKey>).clear() }
    }

    @Test
    fun `a text no log wrote is held as it is, and refused only once its keys are read, never read as one without`() {
        val refused = listOf(
            "",
            "[]",
            """{"reserved":"bad"}""",
            """{"reserved":["bad"]}""",
            """{"reserved":null}""",
            """{"hold":["h-1"]}""",
            """{"reserved":[{"digest":"$loginDigest"}]}""",
            """{"reserved":[{"namespace":"ns"}]}""",
            """{"released":[{"namespace":"ns","digest":"$loginDigest","system":"yes"}]}""",
        ).associateWith { JacksonException::class.java } + listOf(
            """{"hold":"h-1","reserved":[{"namespace":" ","digest":"$loginDigest"}]}""",
            """{"hold":"h-1","reserved":[{"namespace":"ns","digest":"alice@example.com"}]}""",
            """{"reserved":[{"namespace":"ns","digest":"$loginDigest"}]}""",
            """{"hold":"","reserved":[{"namespace":"ns","digest":"$loginDigest"}]}""",
        ).associateWith { IllegalArgumentException::class.java }
        refused.forEach { (text, failure) ->
            val held = KeyChanges.ofText(text)
            held.text.assert().isEqualTo(text)
            held.assert().isEqualTo(KeyChanges.ofText(text)).hasSameHashCodeAs(KeyChanges.ofText(text))
            held.toString().assert().isEqualTo("KeyChanges(${text.length} characters)")
            // Asked again, it fails again: a failure is no empty list the second time.
            repeat(2) {
                assertThrows(failure, { held.reserved }, text)
                assertThrows(failure, { held.released }, text)
            }
        }
    }
}
