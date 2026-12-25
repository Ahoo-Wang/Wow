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

package me.ahoo.wow.api.query.annotation

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class SensitiveTest {
    @Test
    fun `default mask masks every Unicode code point`() {
        val mask = KeepMaskStrategy()
        mask.mask("A中😀".displayed()).assert().isEqualTo("***")
        mask.mask("".displayed()).assert().isEmpty()
    }

    @Test
    fun `keep mask preserves edges and fully masks short values`() {
        KeepMaskStrategy(3, 4).mask("13800138000".displayed()).assert().isEqualTo("138****8000")
        KeepMaskStrategy(3, 4).mask("1234567".displayed()).assert().isEqualTo("*******")
        KeepMaskStrategy(Int.MAX_VALUE, 1).mask("short".displayed()).assert().isEqualTo("*****")
        KeepMaskStrategy(2, 2).mask("A中😀BCD".displayed()).assert().isEqualTo("A中**CD")
    }

    @Test
    fun `a sensitive value is its value and level, and its text never shows the value`() {
        val value = SensitiveValue.of("13800138000", SensitivityLevel.CONFIDENTIAL)
        value.value.assert().isEqualTo("13800138000")
        value.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        value.equals(value).assert().isTrue()
        value.assert().isEqualTo(SensitiveValue.of("13800138000", SensitivityLevel.CONFIDENTIAL))
        value.hashCode().assert().isEqualTo(SensitiveValue.of("13800138000", SensitivityLevel.CONFIDENTIAL).hashCode())
        value.assert().isNotEqualTo(SensitiveValue.of("13800138000", SensitivityLevel.DISPLAY))
        value.assert().isNotEqualTo(SensitiveValue.of("other", SensitivityLevel.CONFIDENTIAL))
        (value as Any).assert().isNotEqualTo("13800138000")
        value.toString().assert().isEqualTo("SensitiveValue(level=CONFIDENTIAL)").doesNotContain("13800138000")
    }

    @Test
    fun `a strategy written as a lambda reads the value and its level`() {
        val strategy = MaskStrategy { "${it.level.name.lowercase()}:${it.value.length}" }
        strategy.mask(SensitiveValue.of("13800138000", SensitivityLevel.DISPLAY)).assert().isEqualTo("display:11")
    }

    @Test
    fun `keep mask rejects negative parameters`() {
        assertThrownBy<IllegalArgumentException> { KeepMaskStrategy(keepPrefix = -1) }
    }

    @Test
    fun `sensitive annotation is retained with its level and mask`() {
        val confidential = Fixture::class.java.getDeclaredField("password").getAnnotation(Sensitive::class.java)
        confidential.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        confidential.mask.assert().isEqualTo(Mask())
        confidential.mask.strategy.assert().isEqualTo(MaskStrategy::class)

        val display = Fixture::class.java.getDeclaredMethod("getPhone").getAnnotation(Sensitive::class.java)
        display.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
        display.mask.assert().isEqualTo(Mask(keepPrefix = 3, keepSuffix = 4))
    }

    @Test
    fun `temporal annotation is retained on fields and getters`() {
        Fixture::class.java.getDeclaredField("createdAt").getAnnotation(QueryTemporal::class.java).assert()
            .isEqualTo(QueryTemporal())
        Fixture::class.java.getDeclaredMethod("getUpdatedAt").getAnnotation(QueryTemporal::class.java).unit
            .assert().isEqualTo(TimeUnit.SECONDS)
        Fixture::class.java.getDeclaredField("placedOn").getAnnotation(QueryTemporal::class.java).pattern
            .assert().isEqualTo("yyyy-MM-dd")
    }

    @Test
    fun `sensitivity level defines a total protection order and wire-name resolution`() {
        (SensitivityLevel.compare(null, null) == 0).assert().isTrue()
        (SensitivityLevel.compare(null, SensitivityLevel.DISPLAY) < 0).assert().isTrue()
        (SensitivityLevel.compare(SensitivityLevel.DISPLAY, SensitivityLevel.CONFIDENTIAL) < 0).assert().isTrue()
        (SensitivityLevel.compare(SensitivityLevel.CONFIDENTIAL, SensitivityLevel.DISPLAY) > 0).assert().isTrue()
        SensitivityLevel.DISPLAY.isLooserThan(SensitivityLevel.CONFIDENTIAL).assert().isTrue()
        SensitivityLevel.CONFIDENTIAL.isLooserThan(SensitivityLevel.DISPLAY).assert().isFalse()
        SensitivityLevel.DISPLAY.isLooserThan(SensitivityLevel.DISPLAY).assert().isFalse()

        SensitivityLevel.DISPLAY.stricterOf(SensitivityLevel.CONFIDENTIAL).assert()
            .isEqualTo(SensitivityLevel.CONFIDENTIAL)
        SensitivityLevel.CONFIDENTIAL.stricterOf(SensitivityLevel.DISPLAY).assert()
            .isEqualTo(SensitivityLevel.CONFIDENTIAL)
        SensitivityLevel.stricterOf(null, null).assert().isNull()
        SensitivityLevel.stricterOf(null, SensitivityLevel.DISPLAY).assert().isEqualTo(SensitivityLevel.DISPLAY)
        SensitivityLevel.stricterOf(SensitivityLevel.DISPLAY, null).assert().isEqualTo(SensitivityLevel.DISPLAY)
        SensitivityLevel.stricterOf(SensitivityLevel.DISPLAY, SensitivityLevel.CONFIDENTIAL).assert()
            .isEqualTo(SensitivityLevel.CONFIDENTIAL)

        SensitivityLevel.parseOrNull(null).assert().isNull()
        SensitivityLevel.parseOrNull(" ").assert().isNull()
        SensitivityLevel.parseOrNull("display").assert().isEqualTo(SensitivityLevel.DISPLAY)
        SensitivityLevel.parseOrNull("CONFIDENTIAL").assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        SensitivityLevel.parseOrNull("sealed").assert().isNull()

        SensitivityLevel.fromWireNameOrConfidential(null).assert().isNull()
        SensitivityLevel.fromWireNameOrConfidential("  ").assert().isNull()
        SensitivityLevel.fromWireNameOrConfidential("display").assert().isEqualTo(SensitivityLevel.DISPLAY)
        SensitivityLevel.fromWireNameOrConfidential("confidential").assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        SensitivityLevel.fromWireNameOrConfidential("sealed").assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)

        (SensitivityLevel.compareWireNames(null, "") == 0).assert().isTrue()
        (SensitivityLevel.compareWireNames("", "display") < 0).assert().isTrue()
        (SensitivityLevel.compareWireNames("display", "confidential") < 0).assert().isTrue()
        (SensitivityLevel.compareWireNames("confidential", "future-level") < 0).assert().isTrue()
        (SensitivityLevel.compareWireNames("future-a", "future-b") == 0).assert().isTrue()
    }

    private data class Fixture(
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val password: String,
        @get:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        val phone: String,
        @field:QueryTemporal
        val createdAt: Long,
        @get:QueryTemporal(unit = TimeUnit.SECONDS)
        val updatedAt: Long,
        @field:QueryTemporal(pattern = "yyyy-MM-dd")
        val placedOn: String,
    )
}

private fun String.displayed(): SensitiveValue = SensitiveValue.of(this, SensitivityLevel.DISPLAY)
