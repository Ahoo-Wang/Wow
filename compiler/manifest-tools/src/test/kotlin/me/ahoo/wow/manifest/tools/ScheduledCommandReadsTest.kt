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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.ComputedLaterTest.Computes
import me.ahoo.wow.manifest.tools.ComputedLaterTest.PartKept
import me.ahoo.wow.manifest.tools.EventReadsTest.Appended
import me.ahoo.wow.manifest.tools.EventReadsTest.AppendedNote
import me.ahoo.wow.manifest.tools.EventReadsTest.Bare
import me.ahoo.wow.manifest.tools.EventReadsTest.Built
import me.ahoo.wow.manifest.tools.EventReadsTest.BuiltNote
import me.ahoo.wow.manifest.tools.EventReadsTest.CaptionOfAll
import me.ahoo.wow.manifest.tools.EventReadsTest.Counted
import me.ahoo.wow.manifest.tools.EventReadsTest.CountedAlias
import me.ahoo.wow.manifest.tools.EventReadsTest.CountedGiven
import me.ahoo.wow.manifest.tools.EventReadsTest.Given
import me.ahoo.wow.manifest.tools.EventReadsTest.GivenAlias
import me.ahoo.wow.manifest.tools.EventReadsTest.GivenRemark
import me.ahoo.wow.manifest.tools.EventReadsTest.HeldListedMap
import me.ahoo.wow.manifest.tools.EventReadsTest.HeldNote
import me.ahoo.wow.manifest.tools.EventReadsTest.HeldOpenListed
import me.ahoo.wow.manifest.tools.EventReadsTest.HeldRemark
import me.ahoo.wow.manifest.tools.EventReadsTest.HeldSame
import me.ahoo.wow.manifest.tools.EventReadsTest.HeldUnwrappedMissingAlias
import me.ahoo.wow.manifest.tools.EventReadsTest.Holding
import me.ahoo.wow.manifest.tools.EventReadsTest.HoldingGiven
import me.ahoo.wow.manifest.tools.EventReadsTest.HoldingLess
import me.ahoo.wow.manifest.tools.EventReadsTest.IncludedAlias
import me.ahoo.wow.manifest.tools.EventReadsTest.IncludedLater
import me.ahoo.wow.manifest.tools.EventReadsTest.IncludedNote
import me.ahoo.wow.manifest.tools.EventReadsTest.LineLess
import me.ahoo.wow.manifest.tools.EventReadsTest.Listed
import me.ahoo.wow.manifest.tools.EventReadsTest.ListedNote
import me.ahoo.wow.manifest.tools.EventReadsTest.Needed
import me.ahoo.wow.manifest.tools.EventReadsTest.NeededAlias
import me.ahoo.wow.manifest.tools.EventReadsTest.Note
import me.ahoo.wow.manifest.tools.EventReadsTest.NoteOfRemark
import me.ahoo.wow.manifest.tools.EventReadsTest.Open
import me.ahoo.wow.manifest.tools.EventReadsTest.OpenCounted
import me.ahoo.wow.manifest.tools.EventReadsTest.OpenCountedGiven
import me.ahoo.wow.manifest.tools.EventReadsTest.OpenHidden
import me.ahoo.wow.manifest.tools.EventReadsTest.OpenListed
import me.ahoo.wow.manifest.tools.EventReadsTest.Paid
import me.ahoo.wow.manifest.tools.EventReadsTest.PaidGiven
import me.ahoo.wow.manifest.tools.EventReadsTest.PaidLess
import me.ahoo.wow.manifest.tools.EventReadsTest.PaidRenamed
import me.ahoo.wow.manifest.tools.EventReadsTest.Pair
import me.ahoo.wow.manifest.tools.EventReadsTest.PairOfOne
import me.ahoo.wow.manifest.tools.EventReadsTest.RecordOfNoteHidden
import me.ahoo.wow.manifest.tools.EventReadsTest.Remark
import me.ahoo.wow.manifest.tools.EventReadsTest.RemarkListed
import me.ahoo.wow.manifest.tools.EventReadsTest.RemarkOfNote
import me.ahoo.wow.manifest.tools.EventReadsTest.RemarkOfNumber
import me.ahoo.wow.manifest.tools.EventReadsTest.TagsListed
import me.ahoo.wow.manifest.tools.EventReadsTest.Unnamed
import me.ahoo.wow.manifest.tools.EventReadsTest.Unwrapping
import me.ahoo.wow.manifest.tools.EventReadsTest.UnwrappingNote
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.StoredCommand
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * What a command that timers hold reads is fixed for good (#10338): it has no revision and no `@Upgrade`, so a stored
 * name may stop being read in the two ways an event's may, or the new shape is a new command. The classes are
 * [EventReadsTest]'s, as an author writes them, through the generator to the comparison, each change on a command that
 * is scheduled and on one that was. A field added is not refused here; its rollout notice is tested in
 * [ScheduledFieldAddedTest] (#10339).
 */
class ScheduledCommandReadsTest {
    /** How timers come to hold the command's body, and how a refusal names them. */
    private enum class Held(val timers: String) {
        SCHEDULED("pending timers holding $KEY"),
        ONCE_SCHEDULED("timers stored while it was scheduled, which may still be pending, holding $KEY"),
        NEVER(""),
    }

    private fun Held.built(type: Class<*>): Manifest {
        val manifest = SchemaIntrospector(javaClass.classLoader).complete(commandFragment(type))
        if (this != Held.SCHEDULED) return manifest
        return manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(aggregates = context.aggregates.map { it.copyWith(schedules = listOf(KEY)) })
            },
        )
    }

    private fun Held.unreadable(before: Class<*>, after: Class<*>): List<ManifestChange> = ManifestCompatibility.compare(
        built(before),
        built(after),
        emptyList(),
        "baseline",
        "current",
        storedCommands = if (this == Held.ONCE_SCHEDULED) mapOf(KEY to StoredCommand()) else emptyMap(),
    ).unreadable

    private class Row(val before: Class<*>, val after: Class<*>, vararg val at: String) {
        override fun toString(): String = "${before.simpleName} to ${after.simpleName}"
    }

    private inline fun <reified B : Any, reified A : Any> row(vararg at: String) =
        Row(B::class.java, A::class.java, *at)

    /** Each of these on a command that is scheduled and on one that was. */
    private fun List<Row>.tests(vararg held: Held = arrayOf(Held.SCHEDULED, Held.ONCE_SCHEDULED)): List<DynamicTest> =
        flatMap { row ->
            held.map { by ->
                dynamicTest("$row, $by") {
                    val changes = by.unreadable(row.before, row.after)
                    changes.map { it.path.substringAfter("commands[Note].schema") }.assert()
                        .containsExactlyInAnyOrder(*row.at)
                    changes.forEach { change ->
                        change.pinned.assert().isTrue()
                        change.description.assert().contains(by.timers)
                            .containsIgnoringCase("new command")
                            .doesNotContain("@Revision", "@Upgrade")
                    }
                }
            }
        }

    @TestFactory
    fun `a stored name that stops being read should be refused where it was`(): List<DynamicTest> = listOf(
        // Removed, and renamed in place.
        row<Note, Bare>(".note"),
        row<Note, Remark>(".note"),
        // A blanket names no field.
        row<Note, Unnamed>(".note"),
        // Computed now: the timer's value is lost, though the property is there.
        row<Note, Counted>(".note"),
        row<Open, OpenCounted>(".note"),
        // An open object closed: its names are not known.
        row<Open, Bare>("{}"),
        // Of a value type, in a property, a list and a map; of a subtype.
        row<Holding, HoldingLess>(".line.qty", ".lines[].qty", ".by{}.qty"),
        row<Paid, PaidLess>(".pay.anyOf[0].holder"),
    ).tests()

    @TestFactory
    fun `any other change around an alias should be refused`(): List<DynamicTest> = listOf(
        // Dropped, or moved to another property.
        row<RemarkOfNote, Remark>(".note"),
        row<RemarkOfNote, GivenRemark>(".note"),
        row<RemarkOfNote, CaptionOfAll>(".note", ".remark"),
        // The former name used again.
        row<RemarkOfNote, Pair>(".note"),
        row<RemarkOfNote, NoteOfRemark>(".note", ".remark"),
        // On a name stored beside it, or two names on one property.
        row<Pair, RemarkOfNote>(".note"),
        row<Pair, PairOfOne>(".note", ".remark"),
        // On a name given up.
        row<Note, GivenAlias>(".note"),
        // Of another type.
        row<Note, RemarkOfNumber>(".note"),
        row<HeldNote, HeldRemark>(".pair", ".two.note"),
    ).tests()

    /** At its former type too, though a value stored before it was given up would read. */
    @TestFactory
    fun `a name given up should stay so`(): List<DynamicTest> = listOf(
        row<Given, Bare>(".note"),
        row<Given, Note>(".note"),
        row<Given, RemarkOfNote>(".note"),
        row<CountedGiven, Counted>(".note"),
        row<CountedGiven, Note>(".note"),
        // Nor is what a class computes read under its name from then on.
        row<Counted, Note>(".note"),
        row<Counted, RemarkOfNote>(".note"),
    ).tests()

    @TestFactory
    fun `a name given up and a plain rename should pass`(): List<DynamicTest> = listOf(
        row<Note, Given>(),
        row<Note, GivenRemark>(),
        row<Note, CountedGiven>(),
        row<Open, OpenCountedGiven>(),
        row<Holding, HoldingGiven>(),
        row<Paid, PaidGiven>(),
        row<Note, RemarkOfNote>(),
        row<Needed, NeededAlias>(),
        row<HeldNote, HeldSame>(),
        row<Paid, PaidRenamed>(),
        // Unchanged, and a computed property gone, which no timer holds.
        row<RemarkOfNote, RemarkOfNote>(),
        row<Given, Given>(),
        row<Counted, Bare>(),
    ).tests()

    /** A field added to a scheduled command is warned of ([ScheduledFieldAddedTest], #10339), not refused as unreadable. */
    @TestFactory
    fun `a field added should not be judged here, whatever its class`(): List<DynamicTest> = listOf(
        row<Bare, Note>(),
        row<HoldingLess, Holding>(),
        row<Listed, ListedNote>(),
        row<Unwrapping, UnwrappingNote>(),
    ).tests()

    /** Restoring a field recorded under `storedCommands` on a non-plain command class is not refused as unreadable (#10339). */
    @TestFactory
    fun `a recorded lost field restored on a non-plain command class should pass`(): List<DynamicTest> {
        val recorded = mapOf(KEY to StoredCommand(fields = mapOf("note" to mapOf("type" to "string"))))
        return listOf(
            row<Listed, ListedNote>(),
            row<Unwrapping, UnwrappingNote>(),
            row<Built, BuiltNote>(),
            row<Appended, AppendedNote>(),
        ).flatMap { row ->
            listOf(Held.SCHEDULED, Held.ONCE_SCHEDULED).map { held ->
                dynamicTest("$row, $held") {
                    ManifestCompatibility.compare(
                        held.built(row.before),
                        held.built(row.after),
                        emptyList(),
                        "baseline",
                        "current",
                        storedCommands = recorded,
                    ).unreadable.assert().isEmpty()
                }
            }
        }
    }

    /**
     * A baseline of generator revision 1 says that a property is computed, not since when ([ComputedLaterTest]), so the one
     * record over it asks for what a timer may hold of one, in an object that the build holds again too.
     */
    @TestFactory
    fun `an object computed now should be asked for by its own name over an earlier baseline`(
        @TempDir directory: File,
    ): List<DynamicTest> = listOf(
        Triple(Computes::class.java, Computes::class.java, "line.qty" to "line"),
        Triple(ComputedLaterTest.Bare::class.java, PartKept::class.java, "part.line.qty" to "part.line"),
    ).flatMap { (before, after, asked) ->
        listOf(Held.SCHEDULED, Held.ONCE_SCHEDULED).map { held ->
            val (lost, at) = asked
            dynamicTest("$lost of ${after.simpleName}, $held") {
                val home = File(directory, "$lost-$held")
                val (baseline, current) = File(home, "manifest/baseline.json") to File(home, "build/manifest.json")
                val stored = mapOf(KEY to StoredCommand(mapOf(lost to mapOf("type" to "integer", "format" to "int32"))))
                Baseline.of(held.built(before), 10, generatorRevision = 1, storedCommands = stored).write(baseline)
                val service = ServiceInfo("shop-service", "10.0.0-rc.1")
                ManifestJson.write(held.built(after).copyWith(service = service), current)

                assertThrows<IllegalStateException> {
                    ManifestTools.recordBaseline(current, baseline, false, File(home, "build/report.txt"), "shop")
                }.message.assert().contains(
                    "shop refuses to record 1 change(s)",
                    "commands[Note].schema.$at: ${held.timers} store 'line'",
                    "always computed it: then nothing is lost",
                    "allowGetters = true",
                ).doesNotContain("@JsonAlias")
            }
        }
    }

    @TestFactory
    fun `a command no timer holds should break its callers alone`(): List<DynamicTest> = listOf(
        row<Note, Bare>(),
        row<Note, Remark>(),
        row<Note, Counted>(),
        row<Holding, HoldingLess>(),
        row<Open, Bare>(),
        row<RemarkOfNote, Remark>(),
    ).tests(Held.NEVER)

    /** The reader copies the text into the class it names, so it says which, and what to write there. */
    @TestFactory
    fun `the refusal should name the class that is to say what becomes of the value`(): List<DynamicTest> =
        listOf(Held.SCHEDULED, Held.ONCE_SCHEDULED).map { held ->
            dynamicTest("$held") {
                val changes = held.unreadable(Holding::class.java, HoldingLess::class.java)
                changes.assert().hasSize(3)
                changes.forEach {
                    it.description.assert().contains(
                        "'qty', which ${LineLess::class.java.name} neither reads nor names as given up",
                        "\"qty\" in @JsonIgnoreProperties on that class",
                        "allowGetters = true",
                        "@JsonAlias",
                    )
                }
            }
        }

    /**
     * Asked of every command an aggregate decides: a build sees neither that a command was scheduled once, which its
     * baseline tells, nor that another context schedules it.
     */
    @TestFactory
    fun `a name that the Manifest says is read and Jackson passes over should stop the build`(): List<DynamicTest> {
        val leftOut = "which an @JsonIncludeProperties list leaves out: name it there"
        val alone = "which gets no name but those of an @JsonIncludeProperties list: drop the list"
        val outer = EventReadsTest::class.java.name
        return listOf(
            Triple(IncludedAlias::class.java, "'note' of ", "IncludedAlias.remark, $leftOut"),
            Triple(IncludedLater::class.java, "'note' of ", "IncludedLater.remark, $leftOut"),
            Triple(RemarkListed::class.java, "'note' of ", "RemarkOfNote.remark, $leftOut"),
            Triple(
                RecordOfNoteHidden::class.java,
                "'note' of ",
                "RecordOfNoteHidden.remark, which the record has as a property it ignores: drop that one",
            ),
            Triple(OpenListed::class.java, "the any-setter of ", "OpenListed, $alone"),
            Triple(HeldOpenListed::class.java, "the any-setter of ", "Open, $alone"),
            Triple(TagsListed::class.java, "the map ", "TagsListed.tags, $alone"),
            Triple(HeldListedMap::class.java, "the map ", "ListedMap, $alone"),
            Triple(HeldUnwrappedMissingAlias::class.java, "'state' of ", "StatusAlias.status, $leftOut"),
            Triple(
                OpenHidden::class.java,
                "'note' of ",
                "OpenHidden, which the class ignores beside its any-setter without naming in @JsonIgnoreProperties: " +
                    "drop it or name it in @JsonIgnoreProperties",
            ),
            Triple(
                CountedAlias::class.java,
                "'note' of ",
                "CountedAlias.remark, which $outer\$CountedAlias also writes and does not read: " +
                    "mark its getter @get:JsonIgnore or drop it",
            ),
        ).flatMap { (type, name, told) ->
            listOf(Held.SCHEDULED, Held.NEVER).map { held ->
                dynamicTest("${type.simpleName}, $held") {
                    assertThrows<IllegalStateException> { held.built(type) }.message.assert()
                        .contains("shop.plan command Note (${type.name}): $name$outer$$told.")
                }
            }
        }
    }

    /** [IncludedNote] names what it reads; a mounted or built-in command has no class of the service's own. */
    @TestFactory
    fun `a command whose names Jackson reads, and one the aggregate does not decide, should build`(): List<DynamicTest> =
        listOf(
            "a list that names them" to commandFragment(IncludedNote::class.java),
            "a mounted command" to ofCommand(IncludedAlias::class.java) { it.copyWith(mounted = true) },
            "a built-in command" to ofCommand(IncludedAlias::class.java) { it.copyWith(system = true) },
        ).map { (name, fragment) ->
            dynamicTest(name) {
                SchemaIntrospector(javaClass.classLoader).complete(fragment).contexts.assert().hasSize(1)
            }
        }

    private fun ofCommand(type: Class<*>, change: (CommandManifest) -> CommandManifest): Manifest =
        commandFragment(type).let { fragment ->
            fragment.copyWith(
                contexts = fragment.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { it.copyWith(commands = it.commands.map(change)) },
                    )
                },
            )
        }

    private companion object {
        const val KEY = "shop.plan.Note"
    }
}
