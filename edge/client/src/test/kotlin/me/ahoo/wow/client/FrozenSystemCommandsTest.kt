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

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.ApplyParkedRetrySpec
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.MarkParkedRecoverable
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.FrozenRelease
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.SerializationFeature
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The commands of a sample by their system names, each by what tells its bodies apart. */
private typealias SampleCommands = Map<String, Map<String, Any>>

/**
 * Versioned sample of the system commands' bodies, as the client writes them to a peer ([CommandBodies], #11548).
 *
 * A peer may run an earlier minor, whose port refuses a member its class lacks, `null` or not. So every
 * `src/test/resources/frozen/<x.Y.0>/system-commands.json` is compared in every later version too, released or not,
 * unlike the samples a store or a topic holds: a command given only that minor's members is written as it was then. An
 * optional member added later is left out while it is null (`@get:JsonInclude(JsonInclude.Include.NON_NULL)`).
 *
 * `-Dwow-test.snapshot.update=true` writes the sample of the current minor alone, and never a released one's
 * ([FrozenSamplesSupport.verifyOrUpdateReleaseDirectory]).
 */
class FrozenSystemCommandsTest {
    /** A command as a minor released it, and as a later one adds a member to it, by either way to write its null. */
    class Released(val key: String)
    class LaterWritten(val key: String, val later: String? = null)
    class LaterLeftOut(
        val key: String,
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val later: String? = null,
    )

    @Test
    fun `every minor's sample should hold its system commands as the client writes them, released or not`() {
        val root = Path.of(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "$REPOSITORY_ROOT is not set." })
        val current = FrozenSamplesSupport.currentProjectRelease(root)
        val commands = commandsOf(current)
        commands.forEach { (name, bodies) ->
            val type = SystemCommandGroups.ALL.classOf(name)
            bodies.values.map { it.javaClass }.distinct().assert().describedAs(name).isEqualTo(listOf(type))
        }
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
            root = SAMPLES,
            release = current,
            files = mapOf(FILE_NAME to render(commands)),
            update = System.getProperty(FrozenSamplesSupport.UPDATE_PROP).equals("true", ignoreCase = true),
            storeLabel = "system-command",
        )
        val sample = ClientJson.mapper.readTree(SAMPLES.resolve(current.minorDirectory).resolve(FILE_NAME).readText())
        sample.propertyNames().toList().assert().isEqualTo(SystemCommandGroups.ALL.commands.keys.sorted())
        verifyEverySample(SAMPLES, current.major) { commandsOf(it) }
    }

    @Test
    fun `a member added later should fail an earlier sample when its null is written, and pass when left out`(
        @TempDir samples: Path,
    ) {
        samples.resolve("10.0.0").createDirectories().resolve(FILE_NAME).writeText(render(sampleOf(Released("k"))))

        bodyOf(LaterWritten("k")).assert().isEqualTo("""{"key":"k","later":null}""")
        assertThrownBy<AssertionError> { verifyEverySample(samples, 10) { sampleOf(LaterWritten("k")) } }
            .hasMessageContaining("10.0.0")

        bodyOf(LaterLeftOut("k")).assert().isEqualTo("""{"key":"k"}""")
        verifyEverySample(samples, 10) { sampleOf(LaterLeftOut("k")) }
    }

    private fun sampleOf(command: Any): SampleCommands = mapOf(SAMPLE_COMMAND to mapOf(BODY to command))

    private fun bodyOf(command: Any): String = CommandBodies.of(SAMPLE_COMMAND, command, null, null).decodeToString()

    private fun verifyEverySample(samples: Path, major: Int, commandsOf: (FrozenRelease) -> SampleCommands) {
        FrozenSamplesSupport.versionedDirectories(samples, major).forEach { directory ->
            render(commandsOf(FrozenRelease.parse(directory.name))).assert()
                .describedAs(
                    "A peer of ${directory.name} refuses a system command's body with a member its sample lacks: " +
                        "leave one added later out while it is null, @get:JsonInclude(JsonInclude.Include.NON_NULL)",
                )
                .isEqualTo(directory.resolve(FILE_NAME).readText())
        }
    }

    /** The text of a sample of [commands]: each body as the client writes it, its members sorted by their names. */
    private fun render(commands: SampleCommands): String {
        val written = commands.mapValues { (name, bodies) ->
            bodies.mapValues { (_, command) ->
                ClientJson.mapper.readValue(CommandBodies.of(name, command, null, null), Any::class.java)
            }
        }
        return ClientJson.mapper.writerWithDefaultPrettyPrinter()
            .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .writeValueAsString(written) + "\n"
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val FILE_NAME = "system-commands.json"
        const val SAMPLE_COMMAND = "wow.sample.Later"
        val SAMPLES: Path = Path.of("src/test/resources/frozen")

        /** What names the body of a command written in one way only, and those of one with optional members. */
        const val BODY = "body"
        const val GIVEN = "given"
        const val OMITTED = "omitted"

        const val SUBSCRIPTION = "CartSaga.onOrderCreated"
        const val FAILED_AT = 1_700_000_000_000L
        val PARKED = AggregateType("shop", "cart").ref("t1", "cart-1")
        val RULE = JobRule.of("0 0 2 * * *", "Asia/Shanghai", Misfire.CATCH_UP)

        fun schedule(rule: ScheduleRule): SetSchedule = SetSchedule.of(
            "expiry",
            rule,
            "shop.order.Cancel",
            ClientJson.mapper.createObjectNode().put("reason", "unpaid"),
        )

        /**
         * The commands with the members each minor has, by the minor that last added one. A minor that adds a command
         * or a member adds its own here, and leaves the earlier ones as they are.
         */
        val COMMANDS: Map<String, SampleCommands> = mapOf(
            "10.0.0" to mapOf(
                Lifecycle.DELETE_AGGREGATE to mapOf(BODY to DeleteAggregate()),
                Lifecycle.RESTORE_AGGREGATE to mapOf(BODY to RestoreAggregate()),
                Lifecycle.TRANSFER_OWNER to mapOf(BODY to TransferOwner.of("owner-2")),
                Lifecycle.TRANSFER_SPACE to mapOf(BODY to TransferSpace.of("space-2")),
                Schedules.SET_SCHEDULE to mapOf(
                    "at" to schedule(ScheduleRule.At.of(1_800_000_000_000)),
                    "after" to schedule(ScheduleRule.After.of(1_800_000)),
                    "cron" to schedule(ScheduleRule.Cron.of("0 0 2 * * *", "Asia/Shanghai", Misfire.CATCH_UP)),
                ),
                Schedules.CANCEL_SCHEDULE to mapOf(BODY to CancelSchedule.of("expiry")),
                ScheduleJobs.ENABLE_JOB to mapOf(
                    GIVEN to EnableJob.of("daily", RULE),
                    OMITTED to EnableJob.of("daily"),
                ),
                ScheduleJobs.RESCHEDULE_JOB to mapOf(GIVEN to RescheduleJob.of(RULE), OMITTED to RescheduleJob.of()),
                ScheduleJobs.DISABLE_JOB to mapOf(BODY to DisableJob()),
                ScheduleJobs.TICK_JOB to mapOf(BODY to TickJob()),
                SnapshotRebuilds.REBUILD_SNAPSHOT to mapOf(BODY to RebuildSnapshot.of(listOf("cart-1", "cart-2"))),
                Ledger.RETRY_PARKED to mapOf(
                    GIVEN to RetryParked.of(SUBSCRIPTION, PARKED, FAILED_AT),
                    OMITTED to RetryParked.of(SUBSCRIPTION, PARKED),
                ),
                Ledger.SKIP_PARKED to mapOf(BODY to SkipParked.of(SUBSCRIPTION, PARKED, FAILED_AT)),
                Ledger.MARK_PARKED_RECOVERABLE to mapOf(
                    GIVEN to MarkParkedRecoverable.of(SUBSCRIPTION, PARKED, Recoverable.UNRECOVERABLE, FAILED_AT),
                    OMITTED to MarkParkedRecoverable.of(SUBSCRIPTION, PARKED, Recoverable.RECOVERABLE),
                ),
                Ledger.APPLY_PARKED_RETRY_SPEC to mapOf(
                    GIVEN to ApplyParkedRetrySpec.of(SUBSCRIPTION, PARKED, 5, "3m", "2m", FAILED_AT),
                    OMITTED to ApplyParkedRetrySpec.of(SUBSCRIPTION, PARKED),
                ),
            ),
        )

        /** The commands with the members [release]'s minor has: those of the last minor of [COMMANDS] up to it. */
        fun commandsOf(release: FrozenRelease): SampleCommands =
            COMMANDS.entries.last { (minor, _) -> FrozenRelease.parse(minor) <= release }.value
    }
}
