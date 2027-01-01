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

package me.ahoo.wow.client

/**
 * The positions of a streamed list's rows over the requests it takes, [opening] the one the first continues after
 * (null from the start): a row read twice would be counted twice by whoever reads the list, and nobody would see it.
 *
 * A position names one row, so a row at a position already read is refused, as is one that comes without a position
 * once the stream was resumed, which cannot be told from one read before. Either says that a peer, or a proxy before
 * it, left out `Last-Event-ID` and answered from elsewhere.
 *
 * What is remembered is bounded: the last [MAX_REMEMBERED] positions and, however long the stream, [opening], the first
 * one read and the one it was last resumed after, which is where an answer that starts over, or that repeats the last
 * row, begins. An answer that starts at an older row between those is not noticed.
 */
internal class StreamPositions(private val opening: String?) {
    /** The position the next request continues after; null from the start, or when the last row had none. */
    var last: String? = opening
        private set

    private var first: String? = null
    private var resumedAfter: String? = null
    private var resumed = false
    private val recent = LinkedHashSet<String>()

    /**
     * The stream is asked for again after [last]. With none it starts over, as nothing of it was read, and is no
     * resume: the rows of a list that has no positions are then taken as they came at first.
     */
    fun resuming() {
        resumedAfter = last
        resumed = last != null
    }

    /**
     * Takes the row at [position] as read: null when it is a new one, else why it is refused, which never quotes the
     * position, as it encodes values of the row. A row without a position leaves none to resume after, so a stream cut
     * past it fails rather than resumes from an older row.
     */
    fun read(position: String?): String? {
        if (position == null) {
            if (resumed) return "without a position after a resume"
            last = null
            return null
        }
        if (alreadySeen(position)) {
            return "at a position it had already passed"
        }
        if (first == null) first = position
        if (recent.size >= MAX_REMEMBERED) {
            recent.iterator().run {
                next()
                remove()
            }
        }
        recent += position
        last = position
        return null
    }

    private fun alreadySeen(position: String): Boolean = position in recent || isPinned(position)

    private fun isPinned(position: String): Boolean =
        position == opening || position == first || position == resumedAfter

    /** How many of the last positions are remembered, for a test. */
    internal fun rememberedCount(): Int = recent.size

    internal companion object {
        /** How many of the last positions are remembered. */
        const val MAX_REMEMBERED: Int = 10_000
    }
}
