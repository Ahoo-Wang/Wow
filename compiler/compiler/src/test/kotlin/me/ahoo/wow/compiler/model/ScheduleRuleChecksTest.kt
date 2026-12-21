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

package me.ahoo.wow.compiler.model

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * An `@OnSchedule` job's cron and time zone are checked as the runtime reads them, by `CronExpression.parse` and
 * `ZoneId.of` (#9845): one the runtime cannot read passes the build on `main` and fails the host's start. A cron that
 * names no time that ever comes builds, as the runtime starts with it and only warns.
 */
@OptIn(ExperimentalCompilerApi::class)
class ScheduleRuleChecksTest {
    /** A case: the job's [cron] and [timeZone], and the problems the build reports, none for one the runtime reads. */
    class Row(val name: String, val cron: String, val timeZone: String, vararg val problems: String) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a job's cron is checked as the runtime reads it`(row: Row) {
        val source = SourceFile.kotlin(
            "Sweeping.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            @Saga
            object Sweeping {
                @OnSchedule(name = "sweep", cron = "${row.cron}", timeZone = "${row.timeZone}")
                fun sweep(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", modelOptions("billing"), source)
        if (row.problems.isEmpty()) {
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        } else {
            result.exitCode.assert().withFailMessage { result.messages }
                .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
            row.problems.forEach { result.messages.assert().contains("handler Sweeping.sweep $it") }
        }
    }

    companion object {
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row("#9845 an hour out of range", "0 0 25 * * *", "UTC", cron("0 0 25 * * *")),
            Row("#9845 a macro the runtime has not", "@reboot", "UTC", cron("@reboot")),
            Row("a time zone that is none", "0 0 3 * * *", "Mars/Olympus", zone("Mars/Olympus")),
            Row("a blank time zone", "0 0 3 * * *", "", zone("")),
            Row(
                "a cron and a time zone, each reported",
                "0 0 *",
                "Mars/Olympus",
                "runs by a cron the runtime cannot read: Cron expression \"0 0 *\" has 3 fields",
                zone("Mars/Olympus"),
            ),
            Row("a day that never comes builds: the runtime starts with it and warns", "0 0 0 30 2 *", "UTC"),
            Row("a macro the runtime reads", "@daily", "UTC"),
            Row("a cron and a time zone the runtime reads", "0 0 3 * * *", "Asia/Shanghai"),
        )

        private fun cron(expression: String) =
            "runs by a cron the runtime cannot read: Cron expression \"$expression\""

        private fun zone(timeZone: String) = "runs in the time zone \"$timeZone\", which the runtime does not know"
    }

    @Test
    fun `two sagas declaring one job name with different rules fail the build, naming both handlers (#10015)`() {
        val conflicting = SourceFile.kotlin(
            "Jobs.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            @Saga
            object Sweeping {
                @OnSchedule(name = "sweep", cron = "0 0 3 * * *")
                fun sweep(tick: ScheduleTick) = Unit
            }

            @Saga
            object Cleaning {
                @OnSchedule(name = "sweep", cron = "0 0 4 * * *")
                fun clean(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", modelOptions("billing"), conflicting)
        result.exitCode.assert().withFailMessage { result.messages }
            .isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
        result.messages.assert().contains(
            "handlers sample.billing.Cleaning.clean and sample.billing.Sweeping.sweep declare the job sweep " +
                "with different rules: a job has one rule",
        )
    }

    @Test
    fun `two sagas declaring one job name with identical rules pass the build (#10015)`() {
        val aligned = SourceFile.kotlin(
            "AlignedJobs.kt",
            """
            package sample.billing

            import me.ahoo.wow.api.annotation.OnSchedule
            import me.ahoo.wow.api.annotation.Saga
            import me.ahoo.wow.api.schedule.ScheduleTick

            @Saga
            object Sweeping {
                @OnSchedule(name = "sweep", cron = "0 0 3 * * *")
                fun sweep(tick: ScheduleTick) = Unit
            }

            @Saga
            object Cleaning {
                @OnSchedule(name = "sweep", cron = "0 0 3 * * *")
                fun clean(tick: ScheduleTick) = Unit
            }
            """.trimIndent(),
        )
        val (_, result) = compileModel("generate", modelOptions("billing"), aligned)
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    }
}
