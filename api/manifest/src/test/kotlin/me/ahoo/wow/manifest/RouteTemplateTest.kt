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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** The unified route-template grammar ([RouteTemplate]): variables, match form, id variable, and specificity. */
class RouteTemplateTest {
    @Test
    fun `variables should extract plain, constrained, nested-quantifier, catch-all and mixed names in order`() {
        RouteTemplate("/shop/entries/{id}").variables.assert().containsExactly("id")
        RouteTemplate("/shop/entries/{kind:[a-z]+}/{year:[0-9]{4}}").variables.assert()
            .containsExactly("kind", "year")
        RouteTemplate("/shop/files/{*rest}").variables.assert().containsExactly("rest")
        RouteTemplate("/shop/entries/by-{kind:[a-z]+}/a}b/{}/{*}/{:[a-z]+}/{kind}").variables.assert()
            .containsExactly("kind")
        RouteTemplate("/shop/static/path").variables.assert().isEmpty()
    }

    @Test
    fun `matchForm should erase variable names while preserving regex constraints, catch-alls and stray braces`() {
        RouteTemplate("/shop/lookup/{id}").matchForm.assert().isEqualTo("/shop/lookup/{}")
        RouteTemplate("/shop/entries/{kind:[a-z]+}").matchForm.assert().isEqualTo("/shop/entries/{:[a-z]+}")
        RouteTemplate("/shop/entries/{year:[0-9]{4}}").matchForm.assert().isEqualTo("/shop/entries/{:[0-9]{4}}")
        RouteTemplate("/shop/entries/{*rest}").matchForm.assert().isEqualTo("/shop/entries/{*}")
        RouteTemplate("/shop/entries/by-{kind:[a-z]+}").matchForm.assert().isEqualTo("/shop/entries/by-{:[a-z]+}")
        RouteTemplate("/shop/entries/{a}b}c").matchForm.assert().isEqualTo("/shop/entries/{}b}c")
        RouteTemplate("/shop/entries/x{unclosed").matchForm.assert().isEqualTo("/shop/entries/x{unclosed")
        RouteTemplate("/").matchForm.assert().isEqualTo("/")
    }

    @Test
    fun `positionForm should erase variable names and regex constraints while keeping catch-alls distinct`() {
        RouteTemplate("/shop/lookup/{id}").positionForm.assert().isEqualTo("/shop/lookup/{}")
        RouteTemplate("/shop/entries/{kind:[a-z]+}").positionForm.assert().isEqualTo("/shop/entries/{}")
        RouteTemplate("/shop/entries/{year:[0-9]{4}}").positionForm.assert().isEqualTo("/shop/entries/{}")
        RouteTemplate("/shop/entries/{*rest}").positionForm.assert().isEqualTo("/shop/entries/{*}")
        RouteTemplate("/shop/entries/by-{kind:[a-z]+}").positionForm.assert().isEqualTo("/shop/entries/by-{}")
        RouteTemplate("/shop/entries/{a}b}c").positionForm.assert().isEqualTo("/shop/entries/{}b}c")
        RouteTemplate("/shop/entries/x{unclosed").positionForm.assert().isEqualTo("/shop/entries/x{unclosed")
        RouteTemplate("/").positionForm.assert().isEqualTo("/")
    }

    @Test
    fun `idVariable should prefer id and fall back to the first plain variable segment`() {
        RouteTemplate("/shop/cart/{id}/open-cart").idVariable.assert().isEqualTo("id")
        RouteTemplate("/shop/cart/{cartId}/open-cart").idVariable.assert().isEqualTo("cartId")
        RouteTemplate("/shop/cart/{cartId}/items/{id}").idVariable.assert().isEqualTo("id")
        RouteTemplate("/shop/cart/{kind:[a-z]+}/open-cart").idVariable.assert().isNull()
        RouteTemplate("/shop/cart/{*rest}").idVariable.assert().isNull()
        RouteTemplate("/shop/cart/open-cart").idVariable.assert().isNull()
    }

    @Test
    fun `specificity should rank literal, partial, plain variable, wildcard, end and catch-all left to right`() {
        val ordered = listOf(
            "/shop/pat/item-1",
            "/shop/pat/item-{id}",
            "/shop/pat/{id:[0-9]+}",
            "/shop/pat/{id}",
            "/shop/pat/*",
            "/shop/pat",
            "/shop/pat/{*rest}",
            "/shop/pat/**",
        )
        // Strict pairs between each rank tier.
        RouteTemplate.compareSpecificity(ordered[0], ordered[1]).assert().isLessThan(0)
        RouteTemplate.compareSpecificity(ordered[1], ordered[3]).assert().isLessThan(0)
        RouteTemplate.compareSpecificity(ordered[2], ordered[3]).assert().isLessThan(0)
        RouteTemplate.compareSpecificity(ordered[3], ordered[4]).assert().isLessThan(0)
        RouteTemplate.compareSpecificity(ordered[4], ordered[5]).assert().isLessThan(0)
        RouteTemplate.compareSpecificity(ordered[5], ordered[6]).assert().isLessThan(0)
        // Partial and regex patterns share the same tier; catch-all forms share the same tier.
        RouteTemplate.compareSpecificity(ordered[1], ordered[2]).assert().isEqualTo(0)
        RouteTemplate.compareSpecificity(ordered[6], ordered[7]).assert().isEqualTo(0)
        // Root path has empty segments (END) so it ranks before catch-all and after a literal segment.
        RouteTemplate("/").segments.assert().isEmpty()
        RouteTemplate.compareSpecificity("/", "/{*rest}").assert().isLessThan(0)
        RouteTemplate.compareSpecificity("/shop", "/").assert().isLessThan(0)
        RouteTemplate.compareSpecificity("/", "/").assert().isEqualTo(0)
    }

    @Test
    fun `isPatternSegment should identify brace, star and question-mark patterns`() {
        RouteTemplate.isPatternSegment("cart").assert().isFalse()
        RouteTemplate.isPatternSegment("{id}").assert().isTrue()
        RouteTemplate.isPatternSegment("c{rest}").assert().isTrue()
        RouteTemplate.isPatternSegment("*").assert().isTrue()
        RouteTemplate.isPatternSegment("x?").assert().isTrue()
    }
}
