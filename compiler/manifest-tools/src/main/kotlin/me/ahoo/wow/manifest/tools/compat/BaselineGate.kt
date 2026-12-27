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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.BaselineComparison
import me.ahoo.wow.manifest.tools.CompatibilityReport
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.ManifestCompatibility
import me.ahoo.wow.manifest.tools.ManifestJson
import me.ahoo.wow.manifest.tools.ManifestTools
import me.ahoo.wow.manifest.tools.ManifestTools.ALLOW_BREAKING
import me.ahoo.wow.manifest.tools.ManifestTools.DISCARD_HISTORY
import me.ahoo.wow.manifest.tools.codegen.FrameworkText
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.MalformedSchemaException
import java.io.File
import java.util.function.Consumer

/**
 * The Manifest gate a service is held to, against its committed baseline: [gate] what
 * [ManifestTools.checkCompatibility] runs, [record] what [ManifestTools.recordBaseline] runs, which say what each
 * refuses.
 */
internal object BaselineGate {
    fun gate(
        baseline: File,
        current: File,
        report: File,
        owner: String,
        classpath: List<File>,
    ): Int {
        report.parentFile.mkdirs()
        val update = "$UPDATE_BASELINE_TASK of $owner"
        check(baseline.isFile) {
            "$owner has no Manifest baseline (${baseline.absolutePath}): run $update to record the Manifest this build " +
                "produces, review it and commit it."
        }
        val recorded = try {
            Baseline.read(baseline)
        } catch (unreadable: UnreadableBaselineException) {
            throw unreadableBaseline(owner, baseline.name, unreadable.reason, update, unreadable)
        }
        val manifest = ManifestJson.read(current)
        recorded.legacy?.let { legacy ->
            val message = legacy.refusalMessage(owner, baseline.name, update, manifest)
            report.writeText("$message\n")
            error(message)
        }
        val version = manifest.service?.version
        val builtManifest = Baseline.of(manifest, Baseline.majorOf(version) ?: recorded.line)
        checkGeneratorRevision(recorded, builtManifest, owner, baseline.name, update, report)
        val peers = peerContracts(classpath)
        val floors = EventUpgrades.onClasspath(classpath)
        val comparison = compareForGate(recorded, builtManifest, peers, floors, baseline, current, owner, update)
        val result = comparison.report
        val built = builtManifest.copy(
            lostNames = comparison.lostNames,
            storedCommands = StoredCommands.next(recorded, builtManifest.manifest, peers),
            eventUpgrades = EventUpgrades.of(builtManifest.manifest, floors),
        )
        val allowed = Baseline.allowsBreaking(recorded.line, version)
        val (differences, text) = drift(recorded, built)
        report.writeText(
            result.render() + lineOf(recorded.line, version, allowed) + driftText(differences, text, baseline.name, update),
        )
        val within = result.breaking.takeUnless { allowed }.orEmpty()
        // Blocking failures first (unreadable after breaking), followed by any non-blocking warnings.
        check(result.unreadable.isEmpty() && within.isEmpty()) {
            within.takeIf { it.isNotEmpty() }?.let {
                breaks("The Manifest of $owner has", it, recorded.line, version) +
                    "Keep the contract (keep the field optional, keep a renamed command's old name as an alias and " +
                    "an event's name, add a new event beside the old one); a break needs the service's next major " +
                    "version, then run $update.\n"
            }.orEmpty() +
                unreadableText("The Manifest of $owner has", result.unreadable, update) +
                warnedText(result.changes, shown = within + result.unreadable)
        }
        if (differences != null) {
            error(
                stale(owner, result, recorded.line, built.line, report.name, update) +
                    BaselineDifferences.message(differences, baseline.name, report.name, update) +
                    warnedText(result.changes, leadingNewline = differences.isEmpty()),
            )
        }
        return result.additive.size
    }

    /**
     * What [recorded] differs from [built] in: the differences that fail the gate, null for none, and the framework's own
     * text ([FrameworkText]) when that is all they differ in, which passes. A baseline unequal to the build at no path
     * the record writes still fails, as it did.
     */
    internal fun drift(recorded: Baseline, built: Baseline): Pair<List<BaselineDifference>?, List<BaselineDifference>> {
        if (recorded == built) return null to emptyList()
        val recordedTree = recorded.tree()
        val builtTree = built.tree()
        val differences = BaselineDifferences.of(recordedTree, builtTree)
        val judged = BaselineDifferences.of(FrameworkText.strip(recordedTree), FrameworkText.strip(builtTree))
        return if (differences.isNotEmpty() && judged.isEmpty()) null to differences else differences to emptyList()
    }

    /**
     * The report's lines of what the record would rewrite, named whether or not a classified change explains it
     * ([differences]), or of the framework's own [text] when that is all, which the baseline need not equal (#9029).
     */
    private fun driftText(
        differences: List<BaselineDifference>?,
        text: List<BaselineDifference>,
        baseline: String,
        update: String,
    ): String = differences?.let { BaselineDifferences.report(it, baseline, update) }.orEmpty() +
        text.takeIf { it.isNotEmpty() }?.let { FrameworkText.report(it, baseline, update) }.orEmpty()

    /** The lines of the [changes] the gate warns of not already in [shown], under a heading, empty when none. */
    private fun warnedText(
        changes: List<ManifestChange>,
        shown: List<ManifestChange> = emptyList(),
        leadingNewline: Boolean = false,
    ): String {
        val warned = changes.filter { it.isWarned && it !in shown }
        if (warned.isEmpty()) return ""
        val lead = if (leadingNewline) "\nWarnings:\n" else "Warnings:\n"
        return lead + warned.joinToString("") { "  - ${it.path}: ${it.description}\n" }
    }

    /** The lead of the failure of a baseline that does not record what the build would: what the comparison found. */
    private fun stale(
        owner: String,
        result: CompatibilityReport,
        recorded: Int?,
        built: Int?,
        report: String,
        update: String,
    ): String =
        "The Manifest baseline of $owner does not record the Manifest this build produces " +
            "(${result.additive.size} additive change(s), ${result.breaking.size} breaking one(s) a new major or an " +
            "open pre-release allows; recorded on the line ${recorded ?: "(none)"}, built on " +
            "${built ?: "(none)"}; see $report): run $update, review the diff and commit it."

    fun record(
        manifest: File,
        baseline: File,
        allowBreaking: Boolean,
        report: File,
        owner: String,
        classpath: List<File>,
        discardHistory: Boolean,
        warn: Consumer<String>,
    ) {
        report.parentFile.mkdirs()
        val current = ManifestJson.read(manifest)
        val version = current.service?.version
        // An unreadable baseline compares nothing, so recording over it gives up what either flag guards.
        val anew = allowBreaking && discardHistory
        val (existing, unreadableReason) = readExistingBaseline(baseline, anew, owner)
        val droppedLegacy = existing?.legacy
        if (droppedLegacy != null && !anew) {
            val message = droppedLegacy.refusalMessage(owner, baseline.name, "$UPDATE_BASELINE_TASK of $owner", current)
            report.writeText("$message\n")
            error(message)
        }
        val recordedBase = Baseline.of(current, Baseline.majorOf(version) ?: existing?.line)
        val peers = peerContracts(classpath)
        val floors = EventUpgrades.onClasspath(classpath)
        // Another generator's schemas are compared where it only said less, and what goes by name always (#9835).
        val (comparison, malformedReason) = compareForRecord(
            existing,
            recordedBase,
            peers,
            floors,
            baseline,
            manifest,
            anew,
        )
        val result = comparison?.report
        val replacedUnreadable = unreadableReason ?: malformedReason
        val carried = carried(existing, replacedUnreadable)
        val uncompared = carried?.takeUnless { it.isCompared }
            ?.let { LostNames.checkAndPruneUncompared(it, recordedBase.manifest, peers) }
        val within = result?.breaking.orEmpty().takeUnless { Baseline.allowsBreaking(existing?.line, version) }
        val unreadable = result?.unreadable.orEmpty() + uncompared?.refusals.orEmpty()
        val refusedWithin = within.orEmpty().takeUnless { allowBreaking }.orEmpty()
        val refusedUnreadable = refused(unreadable, discardHistory)
        check(refusedUnreadable.isEmpty() && refusedWithin.isEmpty()) {
            refusedWithin.takeIf { it.isNotEmpty() }?.let {
                breaks("$owner refuses to record", it, existing?.line, version) +
                    "Keep the contract, raise the service's major version, or, for a pre-release, record it with " +
                    "-P$ALLOW_BREAKING.\n"
            }.orEmpty() + unreadableText("$owner refuses to record", refusedUnreadable, null)
        }
        val recorded = recordedBase.copy(
            lostNames = nextLostNames(carried, comparison, uncompared),
            storedCommands = StoredCommands.next(carried, recordedBase.manifest, peers),
            eventUpgrades = EventUpgrades.of(recordedBase.manifest, floors),
        )
        recorded.write(baseline)
        writeRecordReport(report, baseline, existing, recorded, version, result, replacedUnreadable, droppedLegacy, within, unreadable, warn)
    }

    private fun nextLostNames(
        carried: Baseline?,
        comparison: BaselineComparison?,
        uncompared: LostNames.UncomparedCheck?,
    ): LostNames = when {
        carried == null -> LostNames.EMPTY
        carried.isCompared -> comparison?.lostNames ?: LostNames.EMPTY
        else -> uncompared?.lostNames ?: LostNames.EMPTY
    }

    @Suppress("LongParameterList")
    private fun writeRecordReport(
        report: File,
        baseline: File,
        existing: Baseline?,
        recorded: Baseline,
        version: String?,
        result: CompatibilityReport?,
        replacedUnreadable: String?,
        droppedLegacy: LegacyRemovedFields?,
        within: List<ManifestChange>?,
        unreadable: List<ManifestChange>,
        warn: Consumer<String>,
    ) {
        val revisionNote = revisionChangedNote(existing, recorded, baseline.name)
        revisionNote?.let(warn::accept)
        val droppedLegacyNotes = droppedLegacy?.listingLines().orEmpty().map {
            "With -P$ALLOW_BREAKING -P$DISCARD_HISTORY: dropped legacy $it"
        }
        droppedLegacyNotes.forEach { warn.accept(it) }
        val discarded = unreadable.map { "With -P$DISCARD_HISTORY: recorded ${it.path}: ${it.description}" }
        discarded.forEach { warn.accept(it) }
        result?.changes.orEmpty().filter { it.isWarned }.forEach { warn.accept("${it.path}: ${it.description}") }
        report.writeText(
            "Recorded on the compatibility line ${recorded.line ?: "(none)"} (version ${version ?: "(none)"})\n" +
                "Schema generator revision ${recorded.generatorRevision}\n" +
                result?.render().orEmpty() +
                revisionNote?.let { "$it\n" }.orEmpty() +
                replacedUnreadable?.let {
                    "With -P$ALLOW_BREAKING -P$DISCARD_HISTORY: replaced unreadable baseline ${baseline.name} ($it)\n"
                }.orEmpty() +
                droppedLegacyNotes.joinToString("") { "$it\n" } +
                within.orEmpty().takeIf { it.isNotEmpty() }
                    ?.let { "With -P$ALLOW_BREAKING: recorded ${it.size} breaking change(s) within the line\n" }
                    .orEmpty() +
                discarded.joinToString("") { "$it\n" },
        )
    }

    /**
     * The peer contracts on [classpath], as the merge reads them ([ManifestJson.contract]); what one leaves out of a
     * newer Wow's was told when the Manifest was merged, and is not told again.
     */
    private fun peerContracts(classpath: List<File>): List<Manifest> =
        classpath.mapNotNull { entry -> ManifestJson.contract(entry) {}?.manifest }

    private fun readExistingBaseline(
        baseline: File,
        anew: Boolean,
        owner: String,
    ): Pair<Baseline?, String?> {
        if (!baseline.isFile) return null to null
        return try {
            Baseline.read(baseline) to null
        } catch (unreadable: UnreadableBaselineException) {
            if (!anew) {
                throw IllegalStateException(
                    "$owner cannot read its Manifest baseline (${baseline.name}): ${unreadable.reason}. " +
                        "Expected a valid Manifest baseline JSON object; fix or delete ${baseline.name}, or run " +
                        "with -P$ALLOW_BREAKING -P$DISCARD_HISTORY to record anew over it, which compares nothing " +
                        "with it.",
                    unreadable,
                )
            }
            null to unreadable.reason
        }
    }

    @Suppress("LongParameterList") // The two sides, what they are read with, and how far to compare them.
    private fun compareForRecord(
        existing: Baseline?,
        recorded: Baseline,
        peers: List<Manifest>,
        floors: Map<String, Int>,
        baseline: File,
        manifest: File,
        anew: Boolean,
    ): Pair<BaselineComparison?, String?> {
        if (existing == null) return null to null
        return try {
            ManifestCompatibility.compareForBaseline(
                existing.manifest,
                recorded.manifest,
                peers,
                baseline.name,
                manifest.name,
                if (existing.isCompared) existing.lostNames else LostNames.EMPTY,
                existing.storedCommands,
                existing.isCompared,
                EventFloors(existing.eventUpgrades, floors),
                untold = existing.generatorRevision < JsonReading.SINCE,
            ) to null
        } catch (malformed: MalformedSchemaException) {
            if (malformed.source != baseline.name) throw malformed
            if (!anew) {
                throw IllegalStateException(
                    "${malformed.message} Fix or delete ${baseline.name}, or run with -P$ALLOW_BREAKING " +
                        "-P$DISCARD_HISTORY to record anew over it, which compares nothing with it.",
                    malformed,
                )
            }
            null to malformed.message
        }
    }

    /** What of [unreadable] is not recorded: with [discardHistory] still what a stored event or command reads (#10338). */
    private fun refused(unreadable: List<ManifestChange>, discardHistory: Boolean): List<ManifestChange> =
        if (discardHistory) unreadable.filter { it.pinned } else unreadable

    /** The failure's lines of the [unreadable] changes, none for none: what is read otherwise than stored, then the rest. */
    private fun unreadableText(lead: String, unreadable: List<ManifestChange>, update: String?): String {
        val (pinned, changes) = unreadable.partition { it.pinned }
        val reads = "$lead ${pinned.size} change(s) to what its stored events and scheduled commands read, which no version " +
            "and no flag allows:\n" + pinned.joinToString("") { "  - ${it.path}: ${it.description}\n" }
        return reads.takeIf { pinned.isNotEmpty() }.orEmpty() + historyText(lead, changes, update)
    }

    /**
     * The failure's lines of the [unreadable] changes, none for none: each names what keeps the history readable, and
     * the lead says no version allows them. [update], the task that records them, is named with [DISCARD_HISTORY] for
     * a service that gives that history up; the refusal of the update itself names the flag alone.
     */
    private fun historyText(lead: String, unreadable: List<ManifestChange>, update: String?): String {
        if (unreadable.isEmpty()) return ""
        val record = if (update == null) "record it with -P$DISCARD_HISTORY" else "run $update with -P$DISCARD_HISTORY"
        return "$lead ${unreadable.size} change(s) that leave the service's own stored history unreadable, which no " +
            "version allows:\n" + unreadable.joinToString("") { "  - ${it.path}: ${it.description}\n" } +
            "Keep the history readable: retire an event the aggregate no longer has, keep a former name as an @Alias, " +
            "raise an event's @Revision with an @Upgrade instead of changing it in place, keep an aggregate's and a " +
            "context's name. Only if this history is given up (no store holds it, as for a service never deployed, or " +
            "an aggregate removed on purpose), $record.\n"
    }

    /** The failure's lines of the [breaking] changes within the compatibility [line] of a service at [version]. */
    private fun breaks(lead: String, breaking: List<ManifestChange>, line: Int?, version: String?): String =
        "$lead ${breaking.size} breaking change(s) within its compatibility line ${line ?: "(none)"} " +
            "(version ${version ?: "(none)"}):\n" + breaking.joinToString("") { "  - ${it.path}: ${it.description}\n" }

    /** The report's line of the compatibility [line] of a service at [version], and whether it [allowed] a break. */
    private fun lineOf(line: Int?, version: String?, allowed: Boolean): String =
        "Compatibility line ${line ?: "(none)"}, version ${version ?: "(none)"}: " +
            (if (allowed) "breaking changes allowed (a later major, or an open pre-release)" else "breaking changes fail") +
            "; unreadable changes fail on every line\n"

    private fun checkGeneratorRevision(
        recorded: Baseline,
        built: Baseline,
        owner: String,
        baseline: String,
        update: String,
        report: File,
    ) {
        if (recorded.generatorRevision == built.generatorRevision) return
        val message = generatorRevisionMismatch(
            owner,
            baseline,
            recorded.generatorRevision,
            built.generatorRevision,
            update,
        )
        report.writeText("$message\n")
        error(message)
    }

    /**
     * The baseline whose `lostNames` and stored-command records a record carries: [existing], unless an unreadable
     * baseline replaced ([replacedUnreadable]) left nothing readable to carry. A schema generator revision change that
     * skips schema comparison ([Baseline.isCompared]) still checks and carries prior `lostNames`, `x-wow-given-up`, and
     * stored-command entries (#8944, #10491).
     */
    private fun carried(existing: Baseline?, replacedUnreadable: String?): Baseline? =
        existing.takeUnless { replacedUnreadable != null }

    private fun generatorRevisionMismatch(
        owner: String,
        baseline: String,
        recorded: Int,
        current: Int,
        update: String,
    ): String =
        "The Manifest baseline of $owner ($baseline) was recorded by schema generator revision $recorded, but this " +
            "build uses revision $current, so differences cannot be told apart from a generator change: run $update, " +
            "review the diff and commit it."

    private fun revisionChangedNote(existing: Baseline?, recorded: Baseline, baseline: String): String? {
        if (existing == null || existing.generatorRevision == recorded.generatorRevision) return null
        val compared = if (existing.isCompared) "its \$defs schemas too" else "not its \$defs schemas"
        return "Schema generator revision changed from ${existing.generatorRevision} to " +
            "${recorded.generatorRevision}: recorded $baseline comparing what goes by name with the earlier " +
            "generator revision's, $compared; review the diff."
    }

    @Suppress("LongParameterList") // The two sides, what they are read with, and what a failure names.
    private fun compareForGate(
        recorded: Baseline,
        built: Baseline,
        peers: List<Manifest>,
        floors: Map<String, Int>,
        baseline: File,
        current: File,
        owner: String,
        update: String,
    ): BaselineComparison = try {
        ManifestCompatibility.compareForBaseline(
            recorded.manifest,
            built.manifest,
            peers,
            baseline.name,
            current.name,
            recorded.lostNames,
            recorded.storedCommands,
            floors = EventFloors(recorded.eventUpgrades, floors),
        )
    } catch (malformed: MalformedSchemaException) {
        if (malformed.source != baseline.name) throw malformed
        throw unreadableBaseline(owner, baseline.name, malformed.message.removeSuffix("."), update, malformed)
    }

    /** The refusal of an unreadable or schema-malformed baseline, naming [reason] and the remedies. */
    private fun unreadableBaseline(
        owner: String,
        baseline: String,
        reason: String,
        update: String,
        cause: Throwable,
    ): IllegalStateException = IllegalStateException(
        "$owner has an unreadable Manifest baseline ($baseline): $reason. " +
            "Expected a valid Manifest baseline JSON object; fix or delete $baseline and run $update, " +
            "or run $update with -P$ALLOW_BREAKING -P$DISCARD_HISTORY to record anew over it, which compares " +
            "nothing with it.",
        cause,
    )

    private const val UPDATE_BASELINE_TASK = "updateWowManifestBaseline"
}
