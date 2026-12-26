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

package me.ahoo.wow.kernel.schedule

import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException.Part
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.zone.ZoneRules
import java.time.zone.ZoneRulesProvider
import java.util.NavigableMap
import java.util.TreeMap

/**
 * A stored rule this node cannot step through (#7537 C): the part that fails is found by reading the rule's expression
 * and then its zone, and the reason a timer parks with names the schedule's key and that part, never the rule's text.
 */
class UnreadableScheduleRuleExceptionTest {
    private val reasons = FailureReasons.DEFAULT

    private fun failureOf(rule: ScheduleRule.Cron): Throwable =
        assertThrows<IllegalArgumentException> { ScheduleSlots.next(rule, 0L) }

    @Test
    fun `the part is the expression when it does not parse, else the zone, else the step`() {
        val unparsed = ScheduleRule.Cron("0 0 0 32 * *", "Mars/Olympus")
        UnreadableScheduleRuleException.of("remind", unparsed, failureOf(unparsed)).part.assert()
            .isEqualTo(Part.EXPRESSION)
        val unknownZone = ScheduleRule.Cron("0 0 0 1 * *", "Mars/Olympus")
        UnreadableScheduleRuleException.of("remind", unknownZone, failureOf(unknownZone)).part.assert()
            .isEqualTo(Part.TIME_ZONE)
        val readable = ScheduleRule.Cron("0 0 0 1 * *")
        UnreadableScheduleRuleException.of("remind", readable, ArithmeticException("overflow")).part.assert()
            .isEqualTo(Part.NEXT_TIME)
        UnreadableScheduleRuleException.of("remind", ScheduleRule.At(0L), ArithmeticException("overflow")).part
            .assert().isEqualTo(Part.NEXT_TIME)
    }

    @Test
    fun `a fatal error while the part is found passes`() {
        val rule = ScheduleRule.Cron("0 0 0 1 * *", FatalZone.ID)
        assertThrows<OutOfMemoryError> { UnreadableScheduleRuleException.of("remind", rule, ArithmeticException()) }
    }

    @Test
    fun `a fatal error in what reading the zone threw is thrown itself, and any other failure is the zone's`() {
        listOf(FatalZone.CAUSED, FatalZone.SUPPRESSED).forEach { zone ->
            val rule = ScheduleRule.Cron("0 0 0 1 * *", zone)
            assertThrows<OutOfMemoryError> { UnreadableScheduleRuleException.of("remind", rule, ArithmeticException()) }
                .message.assert().isEqualTo("Reading the rules of $zone ran out of memory.")
        }
        listOf(FatalZone.OVERFLOWN, FatalZone.CANCELLED).forEach { zone ->
            val rule = ScheduleRule.Cron("0 0 0 1 * *", zone)
            UnreadableScheduleRuleException.of("remind", rule, ArithmeticException()).part
                .assert().describedAs(zone).isEqualTo(Part.TIME_ZONE)
        }
    }

    @Test
    fun `the reason names the key and the part, and the causes by their classes only`() {
        val unknownZone = ScheduleRule.Cron("0 0 0 1 * *", "Mars/Olympus")
        val reason = reasons.reasonOf(UnreadableScheduleRuleException.of("remind", unknownZone, failureOf(unknownZone)))
        reason.assert().isEqualTo(
            "me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException: schedule 'remind' time zone not readable; " +
                "caused by java.lang.IllegalArgumentException; caused by java.time.zone.ZoneRulesException",
        )
        val unparsed = ScheduleRule.Cron("0 0 0 32 * *")
        reasons.reasonOf(UnreadableScheduleRuleException.of("remind", unparsed, failureOf(unparsed))).assert()
            .isEqualTo(
                "me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException: schedule 'remind' expression not " +
                    "readable; caused by java.lang.IllegalArgumentException; caused by java.lang.IllegalArgumentException",
            )
        // A key a description does not take as a name is left out, the rest kept.
        reasons.reasonOf(UnreadableScheduleRuleException.of("remind me", unknownZone, failureOf(unknownZone)))
            .assert().startsWith("me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException: schedule time zone not")
        // The message, which only the node's log shows, keeps the cause's words.
        UnreadableScheduleRuleException.of("remind", unknownZone, failureOf(unknownZone)).message.assert()
            .contains("Mars/Olympus")
    }

    /**
     * Regions whose rules run out of memory as they are read: a fatal error, thrown as it is ([ID]), in another failure
     * ([CAUSED], [SUPPRESSED]) or as what cancelled the reading ([CANCELLED]); [OVERFLOWN] overflows the stack only.
     * Registered for the test JVM's life (a provider cannot be unregistered): a test that reads the rules of every
     * available zone would meet them.
     */
    @Suppress("MayBeConst") // Not inlined: reading one initializes the object, which registers the provider.
    private object FatalZone : ZoneRulesProvider() {
        val ID = "Wow/Fatal-7537"
        val CAUSED = "Wow/Caused-11233"
        val SUPPRESSED = "Wow/Suppressed-11233"
        val CANCELLED = "Wow/Cancelled-11233"
        val OVERFLOWN = "Wow/Overflown-11233"

        init {
            registerProvider(this)
        }

        override fun provideZoneIds(): Set<String> = setOf(ID, CAUSED, SUPPRESSED, CANCELLED, OVERFLOWN)

        override fun provideRules(zoneId: String, forCaching: Boolean): ZoneRules {
            val fatal = OutOfMemoryError("Reading the rules of $zoneId ran out of memory.")
            throw when (zoneId) {
                CAUSED -> IllegalStateException("not read", fatal)
                SUPPRESSED -> IllegalStateException("not read").apply { addSuppressed(fatal) }
                CANCELLED -> CancellationException("stopped").apply { initCause(fatal) }
                OVERFLOWN -> IllegalStateException("not read", StackOverflowError("nested"))
                else -> fatal
            }
        }

        override fun provideVersions(zoneId: String): NavigableMap<String, ZoneRules> = TreeMap()
    }
}
