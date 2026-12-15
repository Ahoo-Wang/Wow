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

package me.ahoo.wow.http.matrix.shapes

import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Accepted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused

/**
 * The rows of a Java record's reference and primitive nullability (#7613 part two, #7706):
 *
 * - Every Java reference property is described as nullable in the Manifest, whatever marks it (`@NotNull` included),
 *   and every Java primitive is never null and required by its creator.
 * - Only the compatibility gate and the TypeScript generator can tell them apart: adding Java reference properties
 *   (unmarked, `@NotNull`-marked, boxed `Integer`) to a command is additive, while adding a Java primitive (`int`) is
 *   breaking (#7534, #7706); the TypeScript generator types every Java reference as optional nullable (`T | null`) and
 *   every creator primitive as required non-null (`number`).
 */
object JavaNullableRows {
    private const val CARD = "conf-java-card"
    private const val COMMAND_NAME = "UpdateWallet"

    private val stored = Stored(
        state = """{"note":"${Shapes.PLAIN}","marked":"m","boxed":7,"count":3,"card":"$CARD"}""",
        event = """{"note":"${Shapes.PLAIN}","marked":"m","boxed":7,"count":3,"card":"$CARD"}""",
        leaves = mapOf("/card" to CARD),
    )

    private val baseDeclaration = Declaration(
        state = JavaSensitiveWallet::class.java,
        event = JavaSensitiveWallet::class.java,
        command = JavaBaseWalletCommand::class.java,
        commandName = COMMAND_NAME,
    )

    /**
     * J1 (#7706): adding Java reference properties (`String`, `@NotNull String`, `Integer`) to a command is additive in
     * the compatibility gate, masked where `@Sensitive`, and typed optional nullable in TypeScript.
     */
    val REFERENCE_ADDED = ShapeCase(
        key = "java-nullable-reference-added",
        declaration = Declaration(
            state = JavaSensitiveWallet::class.java,
            event = JavaSensitiveWallet::class.java,
            command = JavaAddedReferenceCommand::class.java,
            commandName = COMMAND_NAME,
        ),
        fragment = null,
        stored = stored,
        expected = mapOf(
            ShapeColumn.BUILD to Accepted,
            ShapeColumn.COMPATIBILITY_GATE to Accepted,
            ShapeColumn.START to Accepted,
            ShapeColumn.TYPESCRIPT_GENERATOR to Accepted,
        ) + reads(stored, Leaf.MASKED),
        baseline = baseDeclaration,
    )

    /**
     * J2 (#7706): adding a Java primitive (`int`) to a command is breaking in the compatibility gate (required and
     * never null) and typed required non-null (`number`) in TypeScript.
     */
    val PRIMITIVE_ADDED = ShapeCase(
        key = "java-primitive-added",
        declaration = Declaration(
            state = JavaSensitiveWallet::class.java,
            event = JavaSensitiveWallet::class.java,
            command = JavaAddedPrimitiveCommand::class.java,
            commandName = COMMAND_NAME,
        ),
        fragment = null,
        stored = stored,
        expected = mapOf(
            ShapeColumn.BUILD to Accepted,
            ShapeColumn.COMPATIBILITY_GATE to Refused(ShapePhrases.COMPATIBILITY_BREAKING),
            ShapeColumn.START to Accepted,
            ShapeColumn.TYPESCRIPT_GENERATOR to Accepted,
        ) + reads(stored, Leaf.MASKED),
        baseline = baseDeclaration,
    )

    val ALL: List<ShapeCase> = listOf(REFERENCE_ADDED, PRIMITIVE_ADDED)
}
