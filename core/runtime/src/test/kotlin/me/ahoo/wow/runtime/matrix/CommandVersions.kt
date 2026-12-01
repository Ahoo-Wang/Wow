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

package me.ahoo.wow.runtime.matrix

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateModelBuilder
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.CONTEXT
import me.ahoo.wow.runtime.cluster.Deposited

/** N's deposit, for every row whose N+1 adds to it. */
data class MatrixDeposit(val amount: Int = 1)

/** N+1's deposit with a nullable note. */
data class NotedMatrixDeposit(val amount: Int = 1, val note: String? = null)

/** N+1's deposit with a defaulted priority. */
data class PrioritisedMatrixDeposit(val amount: Int = 1, val priority: Int = 0)

/** N+1's deposit with a computed getter. */
data class DoubledMatrixDeposit(val amount: Int = 1) {
    val doubled: Int get() = amount * 2
}

/** N+1's deposit with a nullable write-only PIN. */
data class PinnedMatrixDeposit(
    val amount: Int = 1,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String? = null,
)

/** N+1's deposit renamed `PutDeposit`, with `Deposit` its alias. */
data class PutMatrixDeposit(val amount: Int = 1)

/** A deposit of both versions whose aggregate id is write-only (#7657). */
data class RekeyMatrixDeposit(
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val accountId: String,
    val amount: Int = 1,
)

/** A deposit of both versions whose declared time is write-only (#7672, #7703). */
data class ImportMatrixDeposit(
    val amount: Int = 1,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val openedAt: Long,
)

/** A deposit that reads a value into no property it writes (#7684). */
class HiddenPinMatrixDeposit(val amount: Int, pin: String) {
    init {
        require(pin.isNotEmpty())
    }
}

/** A deposit whose declared time is stored and not read (#7705). */
@JsonIgnoreProperties(value = ["openedAt"], allowGetters = true)
data class WrittenOnlyMatrixDeposit(val amount: Int = 1, val openedAt: Long? = null)

/** When an imported account was opened: a time the node's clock has passed. */
const val MATRIX_OPENED: Long = 1_764_000_000_000

/**
 * A row's command as a sender of one version builds it for the account [id]: its command type's [name], its [body],
 * and the values it [gives], each by its property's name, which the receiver must hold.
 */
class Sent(val name: String, val body: Any, val gives: Map<String, Any?>)

/** The classes, models and commands of each version of a [CommandRow]. */
object CommandVersions {
    /** What a sender of [version] sends for [row] to the account [id]. */
    fun sent(row: CommandRow, version: Version, id: String): Sent = when (row) {
        CommandRow.ADDED_NULLABLE -> deposit(version) { NotedMatrixDeposit() }
        CommandRow.ADDED_NULLABLE_GIVEN -> if (version == Version.N1) {
            Sent("Deposit", NotedMatrixDeposit(note = "for you"), mapOf("note" to "for you"))
        } else {
            deposit(version) { NotedMatrixDeposit() }
        }

        CommandRow.ADDED_DEFAULTED -> deposit(version) { PrioritisedMatrixDeposit() }
        CommandRow.ADDED_COMPUTED -> deposit(version) { DoubledMatrixDeposit() }
        CommandRow.ADDED_WRITE_ONLY -> if (version == Version.N1) {
            Sent("Deposit", PinnedMatrixDeposit(pin = "1234"), mapOf("pin" to "1234"))
        } else {
            deposit(version) { PinnedMatrixDeposit() }
        }

        CommandRow.RENAMED -> if (version == Version.N1) {
            Sent("PutDeposit", PutMatrixDeposit(), emptyMap())
        } else {
            Sent("Deposit", MatrixDeposit(), emptyMap())
        }

        CommandRow.WRITE_ONLY_ID -> Sent("Deposit", RekeyMatrixDeposit(id), mapOf("accountId" to id))
        CommandRow.WRITE_ONLY_OCCURRED_AT ->
            Sent("Deposit", ImportMatrixDeposit(openedAt = MATRIX_OPENED), mapOf("openedAt" to MATRIX_OPENED))

        CommandRow.UNWRITTEN_READ, CommandRow.STORED_OCCURRED_AT -> error("${row.key} is out of contract")
    }

    /** N's plain deposit, or N+1's [newer] one, left as its class defaults it. */
    private fun deposit(version: Version, newer: () -> Any): Sent =
        Sent("Deposit", if (version == Version.N1) newer() else MatrixDeposit(), emptyMap())

    /** The account's model of [version] for [row], each command it decides put in [received]. */
    fun model(row: CommandRow, version: Version, received: MutableList<Any>): AggregateModel<Account> {
        val n1 = version == Version.N1
        return when (row) {
            CommandRow.ADDED_NULLABLE, CommandRow.ADDED_NULLABLE_GIVEN ->
                if (n1) versioned<NotedMatrixDeposit>(received) else versioned<MatrixDeposit>(received)

            CommandRow.ADDED_DEFAULTED ->
                if (n1) versioned<PrioritisedMatrixDeposit>(received) else versioned<MatrixDeposit>(received)

            CommandRow.ADDED_COMPUTED ->
                if (n1) versioned<DoubledMatrixDeposit>(received) else versioned<MatrixDeposit>(received)

            CommandRow.ADDED_WRITE_ONLY ->
                if (n1) versioned<PinnedMatrixDeposit>(received) else versioned<MatrixDeposit>(received)

            CommandRow.RENAMED -> if (n1) {
                versioned<PutMatrixDeposit>(
                    received,
                    "PutDeposit"
                ) { alias<PutMatrixDeposit>("$CONTEXT.account.Deposit") }
            } else {
                versioned<MatrixDeposit>(received)
            }

            CommandRow.WRITE_ONLY_ID ->
                versioned<RekeyMatrixDeposit>(received) { aggregateId<RekeyMatrixDeposit> { it.accountId } }

            CommandRow.WRITE_ONLY_OCCURRED_AT -> versioned<ImportMatrixDeposit>(received, creation = creationOf(row)) {
                occurredAt<ImportMatrixDeposit> { it.openedAt }
            }

            CommandRow.UNWRITTEN_READ, CommandRow.STORED_OCCURRED_AT -> error("${row.key} is out of contract")
        }
    }

    /** How [row]'s deposit creates its aggregate: a declared time is a creation's. */
    fun creationOf(row: CommandRow): Creation =
        if (row == CommandRow.WRITE_ONLY_OCCURRED_AT) Creation.REQUIRED else Creation.ALLOWED

    /** A model whose command [C] is named `bank.account.<name>`, each one it decides put in [received]. */
    private inline fun <reified C : Any> versioned(
        received: MutableList<Any>,
        name: String = "Deposit",
        creation: Creation = Creation.ALLOWED,
        crossinline configure: AggregateModelBuilder<Account>.() -> Unit = {},
    ): AggregateModel<Account> = aggregate(CONTEXT, "account") {
        initial { Account() }
        decide<C>(creation, name = "$CONTEXT.account.$name") { _, body ->
            received += body
            Decision.events(Deposited(1))
        }
        evolve<Deposited> { balance += it.amount }
        configure()
    }
}
