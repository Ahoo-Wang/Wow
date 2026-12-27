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

package me.ahoo.wow.http.ops

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The cursors of a listing of the parked entries ([parkedRoutes]), each the key of an entry the next page starts after:
 *
 * - of an entry the page shows, in the clear ([encodeCursor]): whoever holds it has read the entry;
 * - of any other, sealed ([sealed]): the listing stopped at an entry its caller may not see, so the cursor tells its
 *   holder nothing of it, neither its aggregate nor, but for a rounded length, how long its names are.
 *
 * The key that seals is random, this object's alone and never stored. So a sealed cursor is one of the node that wrote
 * it until it restarts, and any other node refuses it as no cursor of its listing: the client then lists from the
 * start.
 */
internal class ParkedCursors {
    private val random = SecureRandom()
    private val key = SecretKeySpec(ByteArray(KEY_BYTES).also(random::nextBytes), "AES")

    /** The cursor of [position], an entry its reader may not see. */
    fun sealed(position: ParkedKey): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val text = textOf(position).toByteArray()
        // Rounded up with NULs, which no name or id holds.
        val padded = text.copyOf((text.size / BLOCK_BYTES + 1) * BLOCK_BYTES)
        return SEALED + encoder.encodeToString(iv + cipher(Cipher.ENCRYPT_MODE, iv).doFinal(padded))
    }

    /** The key [cursor] holds, in the clear or sealed by this object; null when no listing of it wrote it. */
    fun read(cursor: String): ParkedKey? {
        val sealed = cursor.startsWith(SEALED)
        val bytes = bytesOf(cursor.removePrefix(SEALED)) ?: return null
        return (if (sealed) opened(bytes) else String(bytes))?.let(::keyOf)
    }

    private fun opened(bytes: ByteArray): String? {
        if (bytes.size <= IV_BYTES) {
            return null
        }
        return try {
            val text = cipher(Cipher.DECRYPT_MODE, bytes.copyOf(IV_BYTES))
                .doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
            String(text).trimEnd(NUL)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, iv: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(TAG_BITS, iv))
    }

    private companion object {
        /** What a sealed cursor starts with: the `.` is in no Base64 text, so no cursor in the clear starts so. */
        const val SEALED = "s1."
        const val KEY_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val BLOCK_BYTES = 256
    }
}

/** A listing's cursor in the clear: [key], of an entry the page shows, as URL-safe Base64 of [textOf] it. */
internal fun encodeCursor(key: ParkedKey): String = encoder.encodeToString(textOf(key).toByteArray())

/** [key]'s subscription and aggregate, separated by NUL, which no name or id holds. */
private fun textOf(key: ParkedKey): String {
    val ref = key.ref
    val subscription = key.subscription
    return listOf(subscription.context, subscription.name, ref.type.context, ref.type.name, ref.tenantId, ref.id)
        .joinToString(NUL.toString())
}

/** The key [text] writes as [textOf] does; null for any other text. */
private fun keyOf(text: String): ParkedKey? {
    val part = text.split(NUL).takeIf { it.size == PARTS } ?: return null
    return try {
        ParkedKey(SubscriptionId(part[0], part[1]), AggregateType(part[2], part[3]).ref(part[4], part[5]))
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun bytesOf(text: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(text)
} catch (_: IllegalArgumentException) {
    null
}

private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private const val NUL = '\u0000'
private const val PARTS = 6
