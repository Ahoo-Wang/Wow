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
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File

/**
 * What the baseline keeps of a key kept at a polymorphic type's own path (`payment.number`) at the release that makes the
 * type a union of several (#8980): the key of the one subtype its values are read as, `payment.anyOf[kind="card"].number`,
 * when the type had that one subtype, or was a class with no type id that held `card`'s at the union's place; so the
 * key is cleared when `card` holds the field again, and later releases need not read the earlier schema.
 */
class OwnPathKeysTest {
    private fun Build.release(member: Member, holder: Class<*>, version: String, discard: Boolean = false) {
        write(member.manifest(holder, version))
        record(discardHistory = discard)
    }

    /** Records the build, which the gate lets through: a release that changed nothing else would pass it. */
    private fun Build.passes() {
        record()
        recordReport.readText().assert().doesNotContain("UNREADABLE")
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a key the one subtype kept is named by its type id as the type grows`(
        member: Member,
        @TempDir directory: File,
    ) {
        listOf(
            listOf(GrowHeldOneHolder::class.java, GrowHeldLessHolder::class.java, GrowHeldLessTwoHolder::class.java),
            listOf(
                GrowNullableHeldOneHolder::class.java,
                GrowNullableHeldLessHolder::class.java,
                GrowNullableHeldLessTwoHolder::class.java,
            ),
        ).forEachIndexed { index, holders ->
            val build = Build(File(directory, "$index"))
            holders.forEachIndexed { release, holder -> build.release(member, holder, "1$release.0.0") }
            build.fields(member).assert().containsExactly(CARD_NUMBER)
        }
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a key named so is checked against the one subtype's field alone`(member: Member, @TempDir directory: File) {
        val build = Build(directory)
        build.release(member, GrowNullableHeldOneHolder::class.java, "10.0.0")
        build.release(member, GrowNullableHeldLessHolder::class.java, "11.0.0")
        build.release(member, GrowNullableHeldLessTwoHolder::class.java, "12.0.0")
        build.write(member.manifest(GrowNullableHeldBankBackHolder::class.java, "13.0.0"))
        build.passes()
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a field the one subtype holds again as the type grows clears its key`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.release(member, GrowHeldOneHolder::class.java, "10.0.0")
        build.release(member, GrowHeldLessHolder::class.java, "11.0.0")
        // A Wow before #10338 recorded it, whose class did not give `number` up: one that did never reads it again.
        build.unsaid()
        // `card` holds `number` again as it was; `bank` holds it at a shape no stored `card` was written at.
        build.write(member.manifest(GrowHeldAgainHolder::class.java, "12.0.0"))
        build.passes()
        build.fields(member).assert().isEmpty()
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a class that held the type id of one subtype is read as it when it becomes a union`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.release(member, GrowKindPlainHolder::class.java, "10.0.0")
        build.release(member, GrowKindPlainLessHolder::class.java, "11.0.0")
        build.write(member.manifest(GrowHeldLessTwoHolder::class.java, "12.0.0"))
        runCatching { build.check() }.exceptionOrNull()?.message.orEmpty().assert().doesNotContain("field 'payment")
        build.record(discardHistory = true)
        // `kind` and `holder`, which `card` still holds, are cleared as soon as they are read as its.
        build.fields(member).assert().containsExactly(CARD_NUMBER)
        build.write(member.manifest(GrowHeldBankBackHolder::class.java, "13.0.0"))
        build.passes()
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a class that may not have held it is read as the union's defaultImpl may read its values`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.release(member, GrowKindOptionalPlainHolder::class.java, "10.0.0")
        build.release(member, GrowKindOptionalPlainLessHolder::class.java, "11.0.0")
        // A value with no `kind` is read as a `bank`, the union's `defaultImpl`: `number` stays checked against its.
        build.write(member.manifest(GrowBankDefaultBackHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${member.path}.schema.payment.anyOf[0].number", "field 'payment.number'")
    }

    @ParameterizedTest
    @EnumSource(Member::class)
    fun `a kept key at the type id's place that names no subtype stays checked against every subtype`(
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.release(member, GrowIntKindPlainHolder::class.java, "10.0.0")
        build.release(member, GrowIntKindPlainLessHolder::class.java, "11.0.0")
        build.fields(member).assert().containsExactly("payment.kind")
        build.write(member.manifest(GrowHeldLessTwoHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert().contains(
            UNREADABLE,
            "${member.path}.schema.payment.anyOf[0].kind",
            "${member.path}.schema.payment.anyOf[1].kind",
            "field 'payment.kind'",
        )
    }

    companion object {
        private const val CARD_NUMBER = "payment.anyOf[kind=\"card\"].number"
    }
}
