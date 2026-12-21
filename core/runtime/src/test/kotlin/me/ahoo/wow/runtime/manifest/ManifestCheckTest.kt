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

package me.ahoo.wow.runtime.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.kernel.AggregateModelBuilder
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.Deposited
import me.ahoo.wow.runtime.cluster.accountManifest
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
/** `@InternalCommand` written through a type alias: the class file holds `@InternalCommand` itself. */
private typealias PlatformCommand = InternalCommand

/** A node refuses to start when its Manifest and its models disagree (decision D108). */
class ManifestCheckTest {
    data class Withdraw(val amount: Long)

    @InternalCommand
    data class Freeze(val reason: String = "")

    @InternalCommand
    data class ImportAccount(val source: String = "")

    data class Transfer(val account: String, val amount: Long)

    data class Withdrawn(val amount: Long)

    @PlatformCommand
    data class Settle(val reference: String = "")

    enum class Tier { GOLD, SILVER }

    private val manifest = accountManifest(context = "bank")

    /** [accountModel] of `bank`, with [more] declared besides its deposits. */
    private fun account(more: AggregateModelBuilder<Account>.() -> Unit) = aggregate<Account>("bank", "account") {
        initial { Account() }
        decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
        evolve<Deposited> { balance += it.amount }
        more()
    }

    /** [manifest] with its account aggregate changed by [change]. */
    private fun changed(
        change: (me.ahoo.wow.manifest.AggregateManifest) -> me.ahoo.wow.manifest.AggregateManifest,
    ): Manifest {
        val context = manifest.contexts.single()
        return manifest.copyWith(contexts = listOf(context.copyWith(aggregates = context.aggregates.map(change))))
    }

    @Test
    fun `a Manifest that says what the models do agrees with them`() {
        ManifestCheck.differences(manifest, listOf(accountModel("bank"))).assert().isEmpty()
        ManifestCheck.check(manifest, listOf(accountModel("bank")))
    }

    @Test
    fun `commands, former names and creation are compared`() {
        val deposit = manifest.contexts.single().aggregates.single().domainCommands.single()
        val differing = changed { aggregate ->
            aggregate.copyWith(
                commands = listOf(
                    deposit.copyWith(aliases = listOf("Pay"), creation = Creation.REQUIRED),
                    CommandManifest("Withdraw", schema = Manifest.schemaRef("Withdraw")),
                ) + aggregate.commands.filter { it.system },
            )
        }

        assertThrows<ManifestMismatchException> { ManifestCheck.check(differing, listOf(accountModel("bank"))) }
            .differences.assert().containsExactly(
                "command bank.account.Deposit has the former name bank.account.Pay in the Manifest but not in the " +
                    "model of bank.account",
                "command bank.account.Deposit creates its aggregate REQUIRED in the Manifest, ALLOWED in the model",
                "command bank.account.Withdraw is in the Manifest but the model of bank.account does not decide it",
            )
    }

    @Test
    fun `a command the model knows under another name is not the Manifest's`() {
        val renamed = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED, name = "bank.account.Credit") { _, body ->
                Decision.events(Deposited(body.amount))
            }
            alias<Deposit>("bank.account.Deposit")
            evolve<Deposited> { balance += it.amount }
        }
        ManifestCheck.differences(manifest, listOf(renamed)).assert().containsExactly(
            "command bank.account.Credit is decided by the model of bank.account but not in the Manifest",
            "command bank.account.Deposit is in the Manifest but the model of bank.account does not decide it",
        )
    }

    @Test
    fun `a command the model decides and the Manifest leaves out is found`() {
        val withdrawing = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            decide<Withdraw> { _, _ -> Decision.NoOp }
            evolve<Deposited> { balance += it.amount }
        }
        // The lifecycle commands the kernel decides are not the Manifest's commands: they are compared apart.
        withdrawing.commandTypes.map { it.name }.assert().contains("bank.account.Withdraw", Lifecycle.DELETE_AGGREGATE)
        ManifestCheck.differences(manifest, listOf(withdrawing)).assert().containsExactly(
            "command bank.account.Withdraw is decided by the model of bank.account but not in the Manifest",
        )
    }

    @Test
    fun `mounted commands are compared both ways (D182)`() {
        val mounting = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            mount<Withdraw>()
            evolve<Deposited> { balance += it.amount }
        }
        ManifestCheck.differences(manifest, listOf(mounting)).assert().containsExactly(
            "command bank.account.Withdraw is mounted by the model of bank.account but not in the Manifest",
        )
        val listed = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands + CommandManifest(
                    "Withdraw",
                    schema = Manifest.schemaRef("Withdraw"),
                    mounted = true,
                ),
            )
        }
        ManifestCheck.differences(listed, listOf(mounting)).assert().isEmpty()
        ManifestCheck.differences(listed, listOf(accountModel("bank"))).assert().containsExactly(
            "command bank.account.Withdraw is mounted in the Manifest but the model of bank.account does not mount it",
        )
    }

    @Test
    fun `a mounted command's former names are compared both ways (#7796)`() {
        val mounting = account {
            mount<Withdraw>()
            alias<Withdraw>("bank.account.Take")
        }
        fun listing(vararg aliases: String) = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands + CommandManifest(
                    "Withdraw",
                    aliases = aliases.toList(),
                    schema = Manifest.schemaRef("Withdraw"),
                    mounted = true,
                ),
            )
        }
        ManifestCheck.differences(listing("Take"), listOf(mounting)).assert().isEmpty()
        ManifestCheck.differences(listing("Draw"), listOf(mounting)).assert().containsExactly(
            "command bank.account.Withdraw has the former name bank.account.Draw in the Manifest but not in the model " +
                "of bank.account",
            "command bank.account.Withdraw has the former name bank.account.Take in the model of bank.account but " +
                "not in the Manifest",
        )
        // Listed under its former name, it is not the command the model mounts.
        val former = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands +
                    CommandManifest("Take", schema = Manifest.schemaRef("Withdraw"), mounted = true),
            )
        }
        ManifestCheck.differences(former, listOf(mounting)).assert().containsExactly(
            "command bank.account.Withdraw is mounted by the model of bank.account but not in the Manifest",
            "command bank.account.Take is mounted in the Manifest but the model of bank.account does not mount it",
        )
    }

    @Test
    fun `a former name the model reads and the Manifest leaves out is found`() {
        val aliased = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            alias<Deposit>("bank.account.Pay")
            alias<Deposit>("bank.account.Credit")
            evolve<Deposited> { balance += it.amount }
        }
        // Without a dot a former name is within the aggregate; with one it is the full name.
        val listingOne = changed { aggregate ->
            aggregate.copyWith(commands = aggregate.commands.map { it.copyWith(aliases = listOf("Pay")) })
        }
        ManifestCheck.differences(listingOne, listOf(aliased)).assert().containsExactly(
            "command bank.account.Deposit has the former name bank.account.Credit in the model of bank.account " +
                "but not in the Manifest",
        )
        val listingBoth = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands.map { it.copyWith(aliases = listOf("Pay", "bank.account.Credit")) },
            )
        }
        ManifestCheck.differences(listingBoth, listOf(aliased)).assert().isEmpty()
        // A DSL model giving a simple alias matches the Manifest's simple alias too (#7731).
        val simpleAliased = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            alias<Deposit>("Pay")
            alias<Deposit>("bank.account.Credit")
            evolve<Deposited> { balance += it.amount }
        }
        ManifestCheck.differences(listingBoth, listOf(simpleAliased)).assert().isEmpty()
    }

    @Test
    fun `creation is compared both ways`() {
        val requiring = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.REQUIRED) { _, body -> Decision.events(Deposited(body.amount)) }
            evolve<Deposited> { balance += it.amount }
        }
        ManifestCheck.differences(manifest, listOf(requiring)).assert().containsExactly(
            "command bank.account.Deposit creates its aggregate ALLOWED in the Manifest, REQUIRED in the model",
        )
        val none = changed { aggregate ->
            aggregate.copyWith(commands = aggregate.commands.map { it.copyWith(creation = Creation.NONE) })
        }
        ManifestCheck.differences(none, listOf(accountModel("bank"))).assert().containsExactly(
            "command bank.account.Deposit creates its aggregate NONE in the Manifest, ALLOWED in the model",
        )
    }

    @Test
    fun `events and their revisions are compared`() {
        val deposited = manifest.contexts.single().aggregates.single().events.single()
        val differing = changed { aggregate ->
            aggregate.copyWith(
                events = listOf(deposited.copyWith(revision = 2), deposited.copyWith(name = "Withdrawn"))
            )
        }
        ManifestCheck.differences(differing, listOf(accountModel("bank"))).assert().containsExactly(
            "event bank.account.Deposited is of revision 2 in the Manifest, 1 in the model",
            "event bank.account.Withdrawn is in the Manifest but the model of bank.account does not name it so",
        )
    }

    @Test
    fun `the lifecycle commands are compared both ways`() {
        val narrowed = aggregate<Account>("bank", "account") {
            initial { Account() }
            decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
            evolve<Deposited> { balance += it.amount }
            lifecycle(DeleteAggregate::class.java)
        }
        val differing = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.domainCommands + listOf(Lifecycle.DELETE_AGGREGATE, "wow.lifecycle.Archive")
                    .map { SystemCommands.lifecycle("bank", aggregate.name, it) },
            )
        }
        ManifestCheck.differences(differing, listOf(narrowed)).assert().containsExactly(
            "lifecycle command wow.lifecycle.Archive of bank.account is in the Manifest but not handled by the model",
        )
        ManifestCheck.differences(manifest, listOf(narrowed)).assert().hasSize(Lifecycle.COMMANDS.size - 1)
    }

    @Test
    fun `the ownership is compared both ways (#7796)`() {
        // The read side would scope an owner's reads by the Manifest's TENANT, admission its commands by the model's OWNER.
        val tenants = changed { it.copyWith(ownership = Ownership.TENANT) }
        ManifestCheck.differences(tenants, listOf(accountModel("bank"))).assert().containsExactly(
            "aggregate bank.account is of ownership TENANT in the Manifest, OWNER in the model",
        )
        val tenantModel = account { ownership(Ownership.TENANT) }
        // A tenant's aggregate has no owner to transfer, which its lifecycle says too.
        ManifestCheck.differences(manifest, listOf(tenantModel)).assert().containsExactly(
            "aggregate bank.account is of ownership OWNER in the Manifest, TENANT in the model",
            "lifecycle command wow.lifecycle.TransferOwner of bank.account is in the Manifest but not handled by the model",
        )
    }

    @Test
    fun `the id source is compared both ways (#7796)`() {
        val owned = changed { it.copyWith(idSource = AggregateIdSource.OWNER) }
        ManifestCheck.differences(owned, listOf(accountModel("bank"))).assert().containsExactly(
            "aggregate bank.account takes its id from OWNER in the Manifest, ASSIGNED in the model",
        )
        val ownedModel = account { id(AggregateIdSource.OWNER) }
        ManifestCheck.differences(manifest, listOf(ownedModel)).assert().containsExactly(
            "aggregate bank.account takes its id from ASSIGNED in the Manifest, OWNER in the model",
            "lifecycle command wow.lifecycle.TransferOwner of bank.account is in the Manifest but not handled by the model",
        )
    }

    @Test
    fun `access attributes are compared by name, type and multiplicity, both ways (#7796)`() {
        val declaring = account {
            access(AccessAttribute.single("region", String::class.java)) { "north" }
            access(AccessAttribute.multiple("teams", String::class.java)) { listOf("a") }
            access(AccessAttribute.single("level", Long::class.javaObjectType)) { 1L }
            access(AccessAttribute.single("rank", Int::class.javaObjectType)) { 1 }
            access(AccessAttribute.single("tier", Tier::class.java)) { Tier.GOLD }
            access(AccessAttribute.single("audited", Boolean::class.javaObjectType)) { true }
        }
        fun listing(vararg attributes: AccessAttributeManifest) = changed { it.copyWith(access = attributes.toList()) }
        // An enum's values are strings, an Int's and a Long's integers.
        val agreeing = listing(
            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
            AccessAttributeManifest("level", AccessAttributeManifest.Type.INTEGER),
            AccessAttributeManifest("rank", AccessAttributeManifest.Type.INTEGER),
            AccessAttributeManifest("tier", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("audited", AccessAttributeManifest.Type.BOOLEAN),
        )
        ManifestCheck.differences(agreeing, listOf(declaring)).assert().isEmpty()
        val differing = listing(
            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("level", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("rank", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("tier", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("grade", AccessAttributeManifest.Type.INTEGER),
        )
        ManifestCheck.differences(differing, listOf(declaring)).assert().containsExactly(
            "access attribute grade of bank.account is in the Manifest but the model does not declare it",
            "access attribute audited of bank.account is declared by the model but not in the Manifest",
            "access attribute teams of bank.account holds one STRING value in the Manifest, several STRING values " +
                "in the model",
            "access attribute level of bank.account holds one STRING value in the Manifest, one INTEGER value in " +
                "the model",
            "access attribute rank of bank.account holds one STRING value in the Manifest, one INTEGER value in " +
                "the model",
        )
    }

    @Test
    fun `retired events are compared both ways (#7796)`() {
        val retiring = account { retired("bank.account.Closed") }
        // Without a dot a retired name is within the aggregate, as a former name is.
        ManifestCheck.differences(changed { it.copyWith(retired = listOf("Closed")) }, listOf(retiring)).assert()
            .isEmpty()
        // With a dot it is the full name, as written: another aggregate's is not this one's.
        ManifestCheck.differences(changed { it.copyWith(retired = listOf("bank.account.Closed")) }, listOf(retiring))
            .assert().isEmpty()
        ManifestCheck.differences(changed { it.copyWith(retired = listOf("bank.ledger.Closed")) }, listOf(retiring))
            .assert().containsExactly(
                "event bank.ledger.Closed is retired in the Manifest but not by the model of bank.account",
                "event bank.account.Closed is retired by the model of bank.account but not in the Manifest",
            )
        ManifestCheck.differences(changed { it.copyWith(retired = listOf("Frozen")) }, listOf(retiring)).assert()
            .containsExactly(
                "event bank.account.Frozen is retired in the Manifest but not by the model of bank.account",
                "event bank.account.Closed is retired by the model of bank.account but not in the Manifest",
            )
    }

    @Test
    fun `an internal command is compared by its class's mark, decided or mounted (#7796)`() {
        val freezing = account {
            decide<Freeze> { _, _ -> Decision.NoOp }
            mount<ImportAccount>()
        }
        fun command(name: String, internal: Boolean, mounted: Boolean = false) =
            CommandManifest(name, schema = Manifest.schemaRef(name), internal = internal, mounted = mounted)
        fun listing(deposit: Boolean, freeze: Boolean, import: Boolean) = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands.map { if (it.name == "Deposit") it.copyWith(internal = deposit) else it } +
                    command("Freeze", freeze) + command("ImportAccount", import, mounted = true),
            )
        }
        ManifestCheck.differences(listing(deposit = false, freeze = true, import = true), listOf(freezing)).assert()
            .isEmpty()
        // A public port serves what the Manifest does not mark internal; the class says the platform alone sends it.
        ManifestCheck.differences(listing(deposit = true, freeze = false, import = false), listOf(freezing)).assert()
            .containsExactly(
                "command bank.account.ImportAccount is marked @InternalCommand by its class but is not internal in " +
                    "the Manifest",
                "command bank.account.Deposit is internal in the Manifest but its class is not marked @InternalCommand",
                "command bank.account.Freeze is marked @InternalCommand by its class but is not internal in the " +
                    "Manifest",
            )
    }

    @Test
    fun `an internal mark through a type alias is its class's, and a mounted command's is compared both ways (#7796)`() {
        val settling = account {
            decide<Settle> { _, _ -> Decision.NoOp }
            mount<Withdraw>()
        }
        fun listing(settle: Boolean, withdraw: Boolean) = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands +
                    CommandManifest("Settle", schema = Manifest.schemaRef("Settle"), internal = settle) +
                    CommandManifest("Withdraw", schema = Manifest.schemaRef("Withdraw"), internal = withdraw, mounted = true),
            )
        }
        Settle::class.java.isAnnotationPresent(InternalCommand::class.java).assert().isTrue()
        ManifestCheck.differences(listing(settle = true, withdraw = false), listOf(settling)).assert().isEmpty()
        ManifestCheck.differences(listing(settle = false, withdraw = true), listOf(settling)).assert().containsExactly(
            "command bank.account.Withdraw is internal in the Manifest but its class is not marked @InternalCommand",
            "command bank.account.Settle is marked @InternalCommand by its class but is not internal in the Manifest",
        )
    }

    @Test
    fun `an id property is compared with whether the model reads the id from the body (#7796)`() {
        val transferring = account {
            decide<Transfer> { _, _ -> Decision.NoOp }
            aggregateId<Transfer> { it.account }
        }
        fun listing(deposit: String?, transfer: String?) = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands.map { if (it.name == "Deposit") it.copyWith(idProperty = deposit) else it } +
                    CommandManifest("Transfer", schema = Manifest.schemaRef("Transfer"), idProperty = transfer),
            )
        }
        ManifestCheck.differences(listing(deposit = null, transfer = "account"), listOf(transferring)).assert()
            .isEmpty()
        ManifestCheck.differences(listing(deposit = "account", transfer = null), listOf(transferring)).assert()
            .containsExactly(
                "command bank.account.Deposit names the id property account in the Manifest but the model of " +
                    "bank.account does not read its aggregate's id from its body",
                "command bank.account.Transfer has its aggregate's id read from its body by the model of " +
                    "bank.account but names no id property in the Manifest",
            )
    }

    @Test
    fun `an event's former names and the model's events are compared both ways (#7796)`() {
        val renamed = account {
            alias<Deposited>("bank.account.Credited")
            evolve<Withdrawn> { balance -= it.amount.toInt() }
        }
        val deposited = manifest.contexts.single().aggregates.single().events.single()
        val listing = changed { aggregate ->
            aggregate.copyWith(events = listOf(deposited.copyWith(aliases = listOf("Paid"))))
        }
        ManifestCheck.differences(listing, listOf(renamed)).assert().containsExactly(
            "event bank.account.Deposited has the former name bank.account.Paid in the Manifest but not in the model " +
                "of bank.account",
            "event bank.account.Deposited has the former name bank.account.Credited in the model of bank.account " +
                "but not in the Manifest",
            "event bank.account.Withdrawn is named by the model of bank.account but not in the Manifest",
        )
        val agreeing = changed { aggregate ->
            aggregate.copyWith(
                events = listOf(
                    deposited.copyWith(aliases = listOf("Credited")),
                    deposited.copyWith(name = "Withdrawn", schema = Manifest.schemaRef("Withdrawn")),
                ),
            )
        }
        // The lifecycle and schedule events every model knows are no aggregate's own.
        ManifestCheck.differences(agreeing, listOf(renamed)).assert().isEmpty()
        // Listed under its former name, it is not the event the model names.
        val former = changed { aggregate ->
            aggregate.copyWith(
                events = listOf(
                    deposited.copyWith(name = "Credited"),
                    deposited.copyWith(name = "Withdrawn", schema = Manifest.schemaRef("Withdrawn")),
                ),
            )
        }
        ManifestCheck.differences(former, listOf(renamed)).assert().containsExactly(
            "event bank.account.Credited is in the Manifest but the model of bank.account does not name it so",
            "event bank.account.Deposited is named by the model of bank.account but not in the Manifest",
        )
    }

    @Test
    fun `one failure lists every difference of every aggregate (#7796)`() {
        val both = accountsManifest("bank", "ledger").let { manifest ->
            manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map {
                            if (context.name == "bank") {
                                it.copyWith(ownership = Ownership.TENANT)
                            } else {
                                it.copyWith(retired = listOf("Closed"))
                            }
                        },
                    )
                },
            )
        }
        val failure = assertThrows<ManifestMismatchException> {
            ManifestCheck.check(both, listOf(accountModel("bank"), accountModel("ledger")))
        }
        failure.differences.assert().containsExactly(
            "aggregate bank.account is of ownership TENANT in the Manifest, OWNER in the model",
            "event ledger.account.Closed is retired in the Manifest but not by the model of ledger.account",
        )
        failure.message.assert().isEqualTo(
            "The Manifest and the aggregate models disagree:\n" +
                "- aggregate bank.account is of ownership TENANT in the Manifest, OWNER in the model\n" +
                "- event ledger.account.Closed is retired in the Manifest but not by the model of ledger.account\n" +
                "Regenerate the Manifest fragments with the Wow Gradle plugin from the compiled classes, and remove " +
                "any stale fragment from the class path.",
        )
    }

    @Test
    fun `a model sourcing lifecycle and schedule system events agrees with a Manifest that omits them (#7861)`() {
        val sourcing = account {
            evolve<AggregateDeleted> { balance = 0 }
            evolve<ScheduleSet> { balance += 1 }
        }
        ManifestCheck.differences(manifest, listOf(sourcing)).assert().isEmpty()
    }

    @Test
    fun `duplicate access attribute names in the Manifest are reported without dropping the first entry (#7861)`() {
        val declaring = account {
            access(AccessAttribute.single("regionCode", String::class.java)) { "east" }
        }
        val duplicated = changed { aggregate ->
            aggregate.copyWith(
                access = listOf(
                    AccessAttributeManifest("regionCode", AccessAttributeManifest.Type.INTEGER),
                    AccessAttributeManifest("regioncode", AccessAttributeManifest.Type.STRING),
                ),
            )
        }
        ManifestCheck.differences(duplicated, listOf(declaring)).assert().containsExactly(
            "access attribute regioncode of bank.account is listed more than once in the Manifest",
            "access attribute regionCode of bank.account holds one INTEGER value in the Manifest, one STRING value in the model",
        )
    }

    @Test
    fun `a command's id property name is compared with the model's named property or class properties (#7861)`() {
        val named = account {
            decide<Transfer> { _, _ -> Decision.NoOp }
            aggregateId<Transfer>("account") { it.account }
        }
        val unnamed = account {
            decide<Transfer> { _, _ -> Decision.NoOp }
            aggregateId<Transfer> { it.account }
        }
        fun listing(idProperty: String) = changed { aggregate ->
            aggregate.copyWith(
                commands = aggregate.commands +
                    CommandManifest("Transfer", schema = Manifest.schemaRef("Transfer"), idProperty = idProperty),
            )
        }
        ManifestCheck.differences(listing("account"), listOf(named)).assert().isEmpty()
        ManifestCheck.differences(listing("other"), listOf(named)).assert().containsExactly(
            "command bank.account.Transfer names the id property other in the Manifest, account in the model",
        )
        ManifestCheck.differences(listing("account"), listOf(unnamed)).assert().isEmpty()
        ManifestCheck.differences(listing("ghost"), listOf(unnamed)).assert().containsExactly(
            "command bank.account.Transfer names the id property ghost in the Manifest, " +
                "which ${Transfer::class.java.name} does not declare",
        )
    }

    @Test
    fun `a system command marked internal in the Manifest is refused on both aggregate and context (#7861)`() {
        val internalSystem = manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands.map { command ->
                                if (command.name == Lifecycle.DELETE_AGGREGATE) {
                                    command.copyWith(internal = true)
                                } else {
                                    command
                                }
                            },
                        )
                    },
                    commands = SystemCommands.jobs(context.name).mapIndexed { i, cmd ->
                        if (i == 0) cmd.copyWith(internal = true) else cmd
                    },
                )
            },
        )
        ManifestCheck.differences(internalSystem, listOf(accountModel("bank"))).assert().containsExactly(
            "system command ${Lifecycle.DELETE_AGGREGATE} of bank.account is internal in the Manifest, which no system command is",
            "system command ${SystemCommands.JOBS.first()} of context bank is internal in the Manifest, which no system command is",
        )
    }
}
