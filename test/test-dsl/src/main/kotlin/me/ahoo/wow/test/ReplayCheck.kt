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

package me.ahoo.wow.test

import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whether a state is a function of its events alone, as every node that replays the log rebuilds it: each state a
 * commit left is written as JSON when it commits ([record]), and once the JVM's clock has moved on, the state at that
 * version is rebuilt under another default time zone and locale from what the specification was given, its events or
 * its given state, and the streams since ([replay]), and written again ([verify]). A property or a sourcing function
 * that reads a clock finer than a millisecond, a random source, or the JVM's default time zone or locale makes the two
 * differ every time; one that reads a coarse date, or compares with a deadline, only across its boundary, which a
 * detekt purity rule catches at build time instead. There is nothing to allow: a state that its events do not
 * determine differs between the nodes that rebuild it.
 *
 * [replay] goes by the events alone, as the log gives them back, and never reads the state from its JSON: the state the
 * commit left was decided on and evolved from one read back so ([AggregateSpec]), and a rebuild that took the same way
 * would hide what that way changes, the order of a map's keys (#10418) or one object held twice (#10694).
 */
internal class ReplayCheck(
    private val codec: EventCodec,
    private val stored: StoredForm,
    private val replay: (Int) -> Any,
) {
    private class Left(
        val command: String,
        val version: Int,
        val state: JsonNode,
        val writtenAt: Long,
        val commitTime: Long,
    )

    private val left = mutableListOf<Left>()

    /** Writes the state [outcome] of [command] left, when it committed one. */
    fun record(command: Command<*>, outcome: CommandOutcome) {
        if (outcome !is CommandOutcome.Committed) return
        val name = "${command.body.javaClass.simpleName} (${command.id})"
        left += Left(
            name,
            outcome.stream.version,
            treeOf(outcome.state),
            System.currentTimeMillis(),
            outcome.stream.commitTime,
        )
    }

    /**
     * The JSON of [state] as a store gives it back, read as a tree: a number's own class (a small `Long` in an `Any`
     * member, which reads back as an `Int`) is no difference between two states.
     */
    private fun treeOf(state: Any): JsonNode = codec.mapper.readTree(stored.of(codec.stateText(state)))

    /**
     * Rebuilds each state [record] wrote, once the clock has moved past the time it was written at, under another
     * default time zone and locale, and fails, by [located], on the first that differs: never on a coroutine's thread,
     * which a wait of up to a millisecond would hold.
     */
    fun verify(located: (AssertionError, String) -> AssertionError) {
        // The last was written last.
        val written = left.lastOrNull()?.writtenAt ?: return
        val checked = left.toList()
        left.clear()
        awaitTick(written)
        checked.forEach { entry ->
            val rebuilt = withAlternateDefaults(entry.commitTime) { treeOf(replay(entry.version)) }
            val differences = StructuralDiff.of(entry.state, rebuilt)
            if (differences.isNotEmpty()) {
                throw located(
                    AssertionError(MESSAGE + StructuralDiff.lines(differences) + "\n" + WAY_OUT),
                    entry.command,
                )
            }
        }
    }

    internal companion object {
        private val MAX_WAIT = 100.milliseconds
        private val DEFAULTS_LOCK = Any()
        private val PLUS_FOURTEEN = TimeZone.getTimeZone("Pacific/Kiritimati")
        private val MINUS_ELEVEN = TimeZone.getTimeZone("Pacific/Niue")
        private val TURKISH = Locale.forLanguageTag("tr-TR")

        /**
         * Runs [block] while the JVM default [TimeZone] and [Locale] are temporarily switched to values guaranteed to
         * differ from the current defaults (including a different calendar date at [commitTime], since UTC+14 and
         * UTC-11 are 25 hours apart), restoring both in `finally` under [DEFAULTS_LOCK].
         */
        internal fun <T> withAlternateDefaults(commitTime: Long, block: () -> T): T = synchronized(DEFAULTS_LOCK) {
            val previousZone = TimeZone.getDefault()
            val previousLocale = Locale.getDefault()
            val previousDisplay = Locale.getDefault(Locale.Category.DISPLAY)
            val previousFormat = Locale.getDefault(Locale.Category.FORMAT)
            TimeZone.setDefault(alternateZoneFor(previousZone, commitTime))
            Locale.setDefault(alternateLocaleFor(previousLocale))
            try {
                block()
            } finally {
                TimeZone.setDefault(previousZone)
                Locale.setDefault(previousLocale)
                Locale.setDefault(Locale.Category.DISPLAY, previousDisplay)
                Locale.setDefault(Locale.Category.FORMAT, previousFormat)
            }
        }

        internal fun alternateZoneFor(current: TimeZone, commitTime: Long): TimeZone {
            val instant = Instant.ofEpochMilli(commitTime)
            val currentDate = instant.atZone(current.toZoneId()).toLocalDate()
            val plusDate = instant.atZone(PLUS_FOURTEEN.toZoneId()).toLocalDate()
            return if (plusDate != currentDate) PLUS_FOURTEEN else MINUS_ELEVEN
        }

        internal fun alternateLocaleFor(current: Locale): Locale =
            if (current.language.equals(TURKISH.language, ignoreCase = true)) Locale.US else TURKISH

        /**
         * Waits for the JVM's clock ([wallClock], milliseconds) to move past [millis], spinning: under a millisecond,
         * failing once [MAX_WAIT] has passed on [monotonic] (nanoseconds) and the clock has still not moved. The clock
         * is read again when the wait is over, so a spinning thread descheduled past the deadline, on a machine busy
         * with other work, wakes to a clock that moved meanwhile and goes on (#6776).
         */
        fun awaitTick(
            millis: Long,
            wallClock: () -> Long = System::currentTimeMillis,
            monotonic: () -> Long = System::nanoTime,
        ) {
            val deadline = monotonic() + MAX_WAIT.inWholeNanoseconds
            while (wallClock() <= millis) {
                if (monotonic() >= deadline) {
                    check(wallClock() > millis) {
                        "The JVM's clock did not move on in $MAX_WAIT, so a state rebuilt from the log cannot be " +
                            "told apart from one that read the clock."
                    }
                    return
                }
                Thread.onSpinWait()
            }
        }

        private const val MESSAGE = "Rebuilt from its log once the clock had moved on, the state is not the one the " +
            "command left (expected the command's, was the rebuilt one's):"
        private const val WAY_OUT = "A state is a function of its events: take the time from the event, its commit " +
            "or the command's @OccurredAt, not the clock; pass an explicit ZoneId or Locale rather than the JVM " +
            "default; a random value is made in the command function and carried by the event. A map's keys come back " +
            "in another order: go by the key, sort them, or keep the order in a list. One mutable object held in two " +
            "members comes back as two: keep it in one, and its id in the other."
    }
}
