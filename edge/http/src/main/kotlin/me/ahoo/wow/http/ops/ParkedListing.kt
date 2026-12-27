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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.runtime.node.ListingKey
import me.ahoo.wow.runtime.node.ListingKeys
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.springframework.http.HttpStatus
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The listing of the parked entries ([parkedRoutes]), page by page over any node of the service, telling its caller
 * nothing of the entries it leaves out but that there is more to look at.
 *
 * A page judges a bounded number of entries, so it may show few or none and still have a next one, which goes on from
 * an entry the caller may not read. So the cursor is sealed with the node's key ([ListingKeys]), which every other node
 * opens. Whoever holds it can neither read it, nor alter it, nor write one: a position of the caller's own choice would
 * let it search for the entries it is not shown.
 *
 * A cursor holds a position, not a count, so an entry that goes or comes meanwhile moves nothing: an entry that stays
 * parked and readable for the whole listing is shown before the last page. It also holds which subscriptions are done
 * and which are not, by a hash of each, since the nodes of a rolling release may not serve the same: a node that does
 * not serve one left to list refuses the page (503, to be sent again), and one that serves more lists those too.
 */
internal class ParkedListing(
    private val ops: ParkedOps,
    private val keys: ListingKeys,
    /**
     * How many entries a page judges at most: drawn at random on each page so a caller that parks entries of its own
     * around a hidden one cannot pinpoint it from one or a few probes.
     */
    private val budget: () -> Int = { SCANNED + Random.nextInt(SCANNED) },
    private val time: TimeSource = TimeSource.Monotonic,
) {
    private val random = SecureRandom()

    /** What a page shows, and the cursor of the [next]; null when nothing is left. */
    class Page(val entries: List<ParkedView>, val next: String?)

    /**
     * Up to [limit] of the entries [readable] lets [caller] see, of [filter]'s subscription when given, from where the
     * page that gave [after] ended. Null when [after] is no cursor of this listing: made up, altered, too old, or of a
     * listing of another subscription or tenant, which are not told apart.
     */
    suspend fun page(
        caller: Caller,
        filter: SubscriptionId?,
        after: String?,
        limit: Int,
        readable: suspend (AggregateRef) -> Boolean,
    ): Page? {
        val tenant = TenantPolicy.confinedTo(caller)
        val scope = sha256("${filter?.key.orEmpty()}$NUL${tenant.orEmpty()}")
        val from = if (after == null) null else positionOf(after, scope) ?: return null
        val own = ops.subscriptions.filter { filter == null || it == filter }.associateBy(::hashOf)
        if (from != null && !own.keys.containsAll(from.left)) {
            throw ProblemException(servedElsewhere())
        }
        val walk = Walk(limit, tenant, readable)
        val known = own.keys + from?.done.orEmpty()
        var done = from?.done.orEmpty()
        // The subscription the last page stopped in first, then the others, those this node alone serves among them.
        for (current in (setOfNotNull(from?.current) + own.keys) - done) {
            val start = from?.takeIf { it.current == current }?.ref
            val finished = done
            val left = known - finished
            val stop = walk.through(own.getValue(current), start) { ref -> Position(finished, left, current, ref) }
            if (stop != null) {
                return Page(walk.shown, seal(stop, scope))
            }
            done = finished + current
        }
        return Page(walk.shown, null)
    }

    /** One page's way through the ledger: what it [shown], and how much further it may go. */
    private inner class Walk(
        private val limit: Int,
        private val tenant: String?,
        private val readable: suspend (AggregateRef) -> Boolean,
    ) {
        val shown = ArrayList<ParkedView>()
        private val started = time.markNow()
        private var left = budget()
        private var lastShown: Position? = null
        private var lastJudged: Position? = null

        /**
         * Judges [subscription]'s entries after [start], each at the position [at] gives it. Answers where the next
         * page starts after: the last entry shown, once the page is full and another is there to show; the last one
         * judged, once the page judged all it may, or for as long as it may. Null when the subscription is done.
         */
        suspend fun through(
            subscription: SubscriptionId,
            start: AggregateRef?,
            at: (AggregateRef) -> Position,
        ): Position? {
            var last = start
            while (left > 0) {
                val wanted = maxOf(limit + 1 - shown.size, ParkedOps.DEFAULT_LIMIT)
                val size = minOf(wanted, ParkedOps.MAX_LIMIT, left)
                val read = ops.list(subscription, last?.let { ParkedKey(subscription, it) }, size, tenant).entries
                for (view in read) {
                    val position = at(view.entry.ref)
                    if (readable(position.ref)) {
                        if (shown.size == limit) {
                            return lastShown
                        }
                        shown += view
                        lastShown = position
                    }
                    lastJudged = position
                    last = position.ref
                    left--
                    if (started.elapsedNow() >= PATIENCE) {
                        return position
                    }
                }
                if (read.size < size) {
                    return null
                }
            }
            return lastJudged
        }
    }

    /**
     * [position] as a cursor of the listing of [scope]: `version | key id | nonce | sealed`, in URL-safe Base64. What
     * comes before the sealed bytes, and [scope], are authenticated with them.
     */
    private suspend fun seal(position: Position, scope: ByteArray): String {
        val key = keys.own()
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(VERSION).putLong(key.id).put(nonce).array()
        val sealed = cipherOf(Cipher.ENCRYPT_MODE, key, header, scope).doFinal(position.toBytes())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(header + sealed)
    }

    /** The position [cursor] holds, null when no node of the service sealed it so for the listing of [scope]. */
    private suspend fun positionOf(cursor: String, scope: ByteArray): Position? {
        val bytes = try {
            Base64.getUrlDecoder().decode(cursor)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size < HEADER_BYTES + TAG_BITS / Byte.SIZE_BITS || bytes[0] != VERSION) {
            return null
        }
        val key = keys.find(ByteBuffer.wrap(bytes, 1, Long.SIZE_BYTES).getLong()) ?: return null
        return try {
            val cipher = cipherOf(Cipher.DECRYPT_MODE, key, bytes.copyOf(HEADER_BYTES), scope)
            Position.of(cipher.doFinal(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES))
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun cipherOf(mode: Int, key: ListingKey, header: ByteArray, scope: ByteArray): Cipher {
        val nonce = GCMParameterSpec(TAG_BITS, header, HEADER_BYTES - NONCE_BYTES, NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key.secret(), "AES"), nonce)
        cipher.updateAAD(header)
        cipher.updateAAD(scope)
        return cipher
    }

    companion object {
        /** A page that ends on the entries it judged has judged this many at least, and fewer than twice as many. */
        const val SCANNED: Int = 1_000

        /** How long a page judges entries before it ends, however few they were. */
        val PATIENCE = 5.seconds

        /** Of a cursor: a release that writes another refuses this one's, and the other way round (400: list again). */
        private const val VERSION: Byte = 1
        private const val NONCE_BYTES = 12
        private const val HEADER_BYTES = 1 + Long.SIZE_BYTES + NONCE_BYTES
        private const val TAG_BITS = 128
        private const val NUL = '\u0000'

        /** A subscription as a cursor names it: the first eight bytes of its key's SHA-256. */
        private fun hashOf(subscription: SubscriptionId): Long = ByteBuffer.wrap(sha256(subscription.key)).getLong()

        private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

        /** What a node that does not serve all that is left to list answers: it names nothing, and is to be retried. */
        private fun servedElsewhere(): Problem = Problem.ofStatus(
            HttpStatus.SERVICE_UNAVAILABLE,
            "This node does not serve all that is left of the listing; another node may: send the request again.",
        ).copyWith(retry = RetryAdvice.NEW_REQUEST)
    }
}

/**
 * Where a listing stands: the subscriptions it is [done] with and those it has [left], each by its hash, and the entry
 * it goes on after, [ref] of [current], one of those left.
 */
private class Position(val done: Set<Long>, val left: Set<Long>, val current: Long, val ref: AggregateRef) {
    /**
     * `n | n × (hash, done) | index of current | context, name, tenant and id, each after its length | padding`.
     *
     * The bytes are padded to a multiple of [BLOCK], [BLOCK] itself for a service of up to 27 subscriptions. The ref
     * takes the room of the longest admission lets in ([REF_ROOM]) whatever it takes itself: so their number tells how
     * many subscriptions the service has, and nothing of the entry.
     */
    fun toBytes(): ByteArray {
        val names = listOf(ref.type.context, ref.type.name, ref.tenantId, ref.id).map { it.toByteArray() }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run {
            writeShort(done.size + left.size)
            done.forEach { writeListed(it, true) }
            left.forEach { writeListed(it, false) }
            writeShort(done.size + left.indexOf(current))
            names.forEach { name ->
                writeShort(name.size)
                write(name)
            }
        }
        val ofRef = names.sumOf { Short.SIZE_BYTES + it.size }
        val length = bytes.size() - ofRef + maxOf(ofRef, REF_ROOM)
        return bytes.toByteArray().copyOf(maxOf(BLOCK, (length + BLOCK - 1) / BLOCK * BLOCK))
    }

    companion object {
        /** What the plain bytes of a cursor are a multiple of. */
        private const val BLOCK = 2_048

        /**
         * The most a ref takes: 512 bytes of context and name (`AggregateIdLimits.MAX_ROUTE_REST`), 768 of a tenant of
         * 256 characters, 512 of an id (`AggregateIdLimits.MAX_BYTES`), and the length of each.
         */
        private const val REF_ROOM = 1_800

        /** The position [toBytes] wrote as [bytes], which were opened: no one else can have written them. */
        fun of(bytes: ByteArray): Position = DataInputStream(bytes.inputStream()).run {
            val listed = List(readUnsignedShort()) { readLong() to readBoolean() }
            val current = listed[readUnsignedShort()].first
            val ref = AggregateType(readPart(), readPart()).ref(readPart(), readPart())
            val (done, left) = listed.partition { it.second }
            Position(
                done.mapTo(LinkedHashSet()) { it.first },
                left.mapTo(LinkedHashSet()) { it.first },
                current,
                ref,
            )
        }

        private fun DataInputStream.readPart(): String = String(readNBytes(readUnsignedShort()))

        private fun DataOutputStream.writeListed(hash: Long, done: Boolean) {
            writeLong(hash)
            writeBoolean(done)
        }
    }
}
