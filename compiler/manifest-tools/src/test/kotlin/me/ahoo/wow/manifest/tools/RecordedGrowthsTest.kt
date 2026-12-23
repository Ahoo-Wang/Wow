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
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Build
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Member
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.UNREADABLE
import me.ahoo.wow.manifest.tools.compat.Baseline
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File

/**
 * Baselines a Wow before #8960 recorded across a one-subtype type's growth with `-Pwow.manifest.discardHistory`, which
 * it refused, read by a build of this one (#8980). Each was recorded by running that Wow's code, `v10.0.0-rc.9` for an
 * event's body and f5c3419c2a (#8963) for a scheduled command's, which rc.9 keeps no removed fields of; f5c3419c2a
 * records an event's the same, byte for byte. Their walk compared the one subtype with the union, which has no
 * properties, so they keep every property of the one subtype at the type's own path, its type id's among them:
 * `payment.kind` `{const: "card"}`, `payment.holder` and `payment.number` (a string). Every value those keys guard is a
 * `card` and carries its type id, so the key `kind` names is read as `card`'s, and so are the others where no other
 * subtype is the union's `defaultImpl`.
 */
class RecordedGrowthsTest {
    private fun Build.from(name: String, member: Member) {
        val text = requireNotNull(javaClass.getResource("/recorded-growths/$name-${member.name.lowercase()}.json")) {
            name
        }.readText()
        baseline.parentFile.mkdirs()
        baseline.writeText(text)
    }

    /** The answer to [holder] at [version] over the baseline [name], which must refuse it. */
    private fun Build.refused(name: String, member: Member, holder: Class<*>, version: String): String {
        from(name, member)
        write(member.manifest(holder, version))
        return requireNotNull(assertThrows<IllegalStateException> { check() }.message)
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `an unchanged build over a recorded growth passes and records nothing new`(
        member: Member,
        @TempDir directory: File,
    ) {
        // The last release of each, unchanged: the type id's key and the shared `number` are read as `card`'s.
        listOf(
            Triple("grown", GrowHeldTwoHolder::class.java, "11.0.0"),
            Triple("less-grown", GrowHeldLessTwoHolder::class.java, "12.0.0"),
        ).forEach { (name, holder, version) ->
            val build = Build(File(directory, name))
            build.from(name, member)
            val kept = Baseline.read(build.baseline)
            build.write(member.manifest(holder, version))
            // An event's class names a field it lost, which a baseline of before #10338 does not say.
            if ("x-wow-given-up" in build.current.readText()) build.record()
            val recorded = build.baseline.readBytes()
            build.check()
            // A reading at the check, not a key moved: the gate's own record of the build is the baseline as it is.
            build.record()
            build.baseline.readBytes().assert().isEqualTo(recorded)
            Baseline.read(build.baseline).eventTombstones.assert().isEqualTo(kept.eventTombstones)
        }
    }

    @Test
    fun `an event's field recorded before is lost in the subtype its values are read as alone`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.from("less-grown", Member.EVENT)
        // `holder`, which `card` still holds, is no loss of `bank`'s (#10338).
        ManifestJson.write(Member.EVENT.manifest(GrowHeldLessTwoHolder::class.java, "12.0.0"), build.current)
        requireNotNull(assertThrows<IllegalStateException> { build.check() }.message).assert()
            .contains(" has 1 field(s) of its stored events", "${Member.EVENT.path}.schema.$CARD_NUMBER: ")
    }

    @Test
    fun `the fields of a subtype removed whole are asked of none left`(@TempDir directory: File) {
        val build = Build(directory)
        ManifestJson.write(Member.EVENT.manifest(GrowHeldLessTwoHolder::class.java, "10.1.0"), build.current)
        build.record()
        // `card` alone, `iban` having been `bank`'s: what is left never had it (#10338).
        ManifestJson.write(Member.EVENT.manifest(GrowHeldLessHolder::class.java, "11.0.0"), build.current)
        requireNotNull(assertThrows<IllegalStateException> { build.record() }.message).assert()
            .contains(UNREADABLE).doesNotContain("iban")
        build.record(discardHistory = true)
        build.fields(Member.EVENT).assert().contains("payment.anyOf[kind=\"bank\"].iban")
        // Recorded, by this Wow or an earlier one, it is still nobody's.
        build.check().assert().isZero()
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a field the one subtype lost comes back in another subtype`(member: Member, @TempDir directory: File) {
        val build = Build(directory)
        build.from("less-grown", member)
        build.write(member.manifest(GrowHeldBankBackHolder::class.java, "13.0.0"))
        // Recorded: the gate lets it through, as a release that changed nothing else would pass it.
        build.record()
        build.recordReport.readText().assert().doesNotContain("UNREADABLE")
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a field the one subtype lost comes back in it at another shape`(member: Member, @TempDir directory: File) {
        val message = Build(directory).refused("less-grown", member, GrowHeldCardBackHolder::class.java, "13.0.0")
        message.assert().contains(UNREADABLE, "${member.path}.schema.$CARD_NUMBER", "field 'payment.number'")
        message.assert().doesNotContain("${member.path}.schema.$BANK_KIND")
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `with another subtype the defaultImpl a shared name stays checked, the type id's is not`(
        member: Member,
        @TempDir directory: File,
    ) {
        // A value with no type id is read as a `bank`, so `number` is checked against `bank`'s, as on main with #8960.
        val message = Build(directory).refused("grown-default", member, GrowHeldDefaultTwoHolder::class.java, "11.0.0")
        message.assert().contains(UNREADABLE, "${member.path}.schema.$BANK_NUMBER", "field 'payment.number'")
        message.assert().doesNotContain("${member.path}.schema.$BANK_KIND", "field 'payment.kind'")
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a plain object made a union, recorded before, is still checked against every subtype`(
        member: Member,
        @TempDir directory: File,
    ) {
        // Named, as on main with #8960: nothing in the baseline says which subtype its values are read as (#8980).
        val message = Build(directory).refused("plain-grown", member, GrowHeldTwoHolder::class.java, "11.0.0")
        message.assert().contains(UNREADABLE, "${member.path}.schema.$BANK_NUMBER", "field 'payment.number'")
    }

    companion object {
        // The generator orders a sealed type's subtypes by name, `bank` before `card`.
        private const val BANK_KIND = "payment.anyOf[0].kind"
        private const val BANK_NUMBER = "payment.anyOf[0].number"
        private const val CARD_NUMBER = "payment.anyOf[1].number"
    }
}
