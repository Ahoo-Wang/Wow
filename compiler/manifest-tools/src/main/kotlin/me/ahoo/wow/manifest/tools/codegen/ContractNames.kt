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

package me.ahoo.wow.manifest.tools.codegen

import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest

/**
 * The contract generator's defence for a Manifest that did not come from the Wow compiler. The compiler
 * refuses a name or a rejection code that breaks the rules of [NameRules], so the generator, which takes an object, a
 * constant or a hop from every one of them, meets one only in a Manifest something else wrote. It refuses that
 * Manifest naming the entry: no identifier is guessed for a name none comes from, and no exception leaves without one
 * (a code ending in a dot once ended the generation with `NoSuchElementException`).
 *
 * Names that each pass the rules can still give one identifier: the aggregates `order-item` and `order_item` are both
 * the object `OrderItem`, the commands `PlaceOrder` and `place-order` both the constant `PLACE_ORDER`. The compiler
 * sees one module and cannot tell, so the generator, which reads the whole context, refuses the two by name: the
 * contract it wrote for them did not compile (`Conflicting declarations`), with nothing saying which names met. Two
 * rejection codes of one constant (`invalid-item`, `invalid_item`: `INVALID_ITEM`) are refused the same way: the second
 * was once left out of the contract in silence.
 *
 * Names that give two identifiers apart only by case are refused where the two are files: an aggregate's object is a
 * class file of its own (`ShopContract$OrderItem.class`), and so is a state's view, a source file too ([files]). A file system
 * that folds case, macOS's and Windows's by default, keeps one of the two, and the build that passed loads the wrong
 * class. Constants are fields of one class file and are not held apart by case.
 */
internal object ContractNames {
    private const val NOT_COMPILED =
        "The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it."

    /**
     * Fails for the first entry of [context] that breaks its rule: an aggregate's name, a command's or an event's
     * (one of the framework's own apart), each part of a subscription's (`processor.handler`), or a rejection code.
     * Then for the first two aggregates that are one object of [contract], the context's object, or objects apart
     * only by case, the first two commands of an aggregate that are one constant of its `Commands`, or the first two
     * codes that are one constant of an `Errors`.
     */
    fun check(context: ContextManifest, contract: String) {
        val of = "of the context ${context.name}"
        context.aggregates.forEach { aggregate ->
            name("The aggregate \"${aggregate.name}\" $of", aggregate.name)
            NameRules.reservedAggregateProblem(aggregate.name)?.let {
                error("The aggregate \"${aggregate.name}\" $of $it. $NOT_COMPILED")
            }
            val owner = "of the aggregate ${aggregate.name} $of"
            aggregate.commands.forEach { typeName("The command \"${it.name}\" $owner", it.name) }
            aggregate.events.forEach { typeName("The event \"${it.name}\" $owner", it.name) }
        }
        context.commands.forEach { typeName("The command \"${it.name}\" $of", it.name) }
        context.subscriptions.forEach { subscription ->
            val entry = "The subscription \"${subscription.name}\" $of, a processor's name and a handler's joined " +
                "by a dot,"
            subscription.name.split('.').forEach { name(entry, it) }
        }
        context.errors.map { it.code }.forEach { code ->
            NameRules.codeProblem(code)?.let { error("The error code \"$code\" $of $it. $NOT_COMPILED") }
        }
        apart(context.aggregates.map { it.name }, ContractSources::aggregateObject) { first, second, shared ->
            "The aggregates $first and $second $of are both $contract.$shared: name one of them otherwise (@Name), " +
                "so that each object is one aggregate's."
        }
        classFilesApart(context, of, contract)
        context.aggregates.forEach { aggregate -> commandsApart(aggregate, of, contract) }
        codesApart(context, of, contract)
    }

    /**
     * The [sources] as the files they are written to under one source root, none written over another. Two of one
     * path are one file when their text is the same; when it differs, the second would replace the first in silence
     * (two contexts of one contract package whose states are both an `OrderState`: one `OrderStateView.kt`), and the
     * generation fails naming the path and what each is generated from. It fails too for two paths apart only by
     * case: `CartStateView.kt` and `CartstateView.kt` are one file where the file system folds case.
     */
    fun files(sources: List<ContractSources.Source>): List<ContractSources.Source> {
        val files = linkedMapOf<String, ContractSources.Source>()
        sources.forEach { source ->
            val other = files.putIfAbsent(source.path, source) ?: return@forEach
            check(other.text == source.text) {
                "The generated file ${source.path} is written twice, with different contents: for ${other.from} " +
                    "and for ${source.from}. The second would replace the first: rename one of the classes it is " +
                    "named after, or give the two contexts contract packages of their own."
            }
        }
        apart(files.keys.toList(), String::lowercase) { first, second, _ ->
            "The generated files $first, for ${files.getValue(first).from}, and $second, for " +
                "${files.getValue(second).from}, are apart only by case, and are one file on a file system that " +
                "folds case: rename one of the classes they are named after."
        }
        return files.values.toList()
    }

    /**
     * Fails for the first aggregate of [context] whose object in [contract] is apart only by case from another
     * aggregate's, or from an object the contract declares itself: each is a class file.
     */
    private fun classFilesApart(context: ContextManifest, of: String, contract: String) {
        val objectOf = ContractSources::aggregateObject
        apart(context.aggregates.map { it.name }, { objectOf(it).lowercase() }) { first, second, _ ->
            "The aggregates $first and $second $of are $contract.${objectOf(first)} and " +
                "$contract.${objectOf(second)}, apart only by case: their class files are one on a file system " +
                "that folds case. Name one of them otherwise (@Name)."
        }
        context.aggregates.forEach { aggregate ->
            val own = ContractSources.CONTRACT_OBJECTS.firstOrNull { it.equals(objectOf(aggregate.name), true) }
            check(own == null) {
                "The aggregate ${aggregate.name} $of is $contract.${objectOf(aggregate.name)}, apart only by case " +
                    "from the contract's own $contract.$own: their class files are one on a file system that folds " +
                    "case. Name it otherwise (@Name)."
            }
        }
    }

    /**
     * Fails for the first two codes of [context] that are one constant: of the `Errors` of an aggregate's object in
     * [contract], or of the `Errors` the context shares.
     */
    private fun codesApart(context: ContextManifest, of: String, contract: String) {
        val shared = ContractSources.sharedErrors(context)
            .associate { it.code to ContractSources.errorName(ContractSources.sharedCodeName(context, it.code)) }
        apart(shared.keys.toList(), shared::getValue) { first, second, constant ->
            codesMessage(first, second, of, "$contract.Errors.$constant")
        }
        context.aggregates.forEach { aggregate ->
            val errors = "$contract.${ContractSources.aggregateObject(aggregate.name)}.Errors"
            val names = ContractSources.aggregateErrors(context, aggregate)
                .associate { it.code to ContractSources.errorName(it.code.substringAfterLast('.')) }
            apart(names.keys.toList(), names::getValue) { first, second, constant ->
                codesMessage(first, second, of, "$errors.$constant")
            }
        }
    }

    private fun codesMessage(first: String, second: String, of: String, constant: String): String =
        "The error codes $first and $second $of are both $constant: give one of them another code, so that each " +
            "constant is one code's."

    /** Fails for the first two commands of [aggregate] that are one constant of its `Commands` in [contract]. */
    private fun commandsApart(aggregate: AggregateManifest, of: String, contract: String) {
        val commands = "$contract.${ContractSources.aggregateObject(aggregate.name)}.Commands"
        val names = ContractSources.constantCommands(aggregate).map { it.name }
        apart(names, ContractSources::commandName) { first, second, shared ->
            "The commands $first and $second of the aggregate ${aggregate.name} $of are both $commands.$shared: " +
                "name one of them otherwise (@Name), so that each constant is one command's."
        }
    }

    /**
     * Fails for the first two of [names] that [identifier] gives one identifier, with the [message] of the two, in
     * the order given, and the identifier they share.
     */
    private fun apart(
        names: List<String>,
        identifier: (String) -> String,
        message: (first: String, second: String, shared: String) -> String,
    ) {
        val taken = mutableMapOf<String, String>()
        names.forEach { name ->
            val shared = identifier(name)
            taken.put(shared, name)?.let { other -> error(message(other, name, shared)) }
        }
    }

    /** Fails unless [name], the name of [entry], is a name or one of the framework's own. */
    private fun typeName(entry: String, name: String) {
        if (!NameRules.isFrameworkName(name)) {
            name(entry, name)
        }
    }

    /** Fails unless [name], the name of [entry] or a part of it, is a name. */
    private fun name(entry: String, name: String) {
        NameRules.nameProblem(name)?.let { error("$entry $it. $NOT_COMPILED") }
    }
}
