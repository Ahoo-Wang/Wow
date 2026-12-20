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

package me.ahoo.wow.example.eshop.catalog.domain.category

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.AggregateRestored
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.example.eshop.catalog.api.category.CategoryCreated
import me.ahoo.wow.example.eshop.catalog.api.category.CategoryRenamed
import me.ahoo.wow.example.eshop.catalog.api.category.CreateCategory
import me.ahoo.wow.example.eshop.catalog.api.category.RemoveCategory
import me.ahoo.wow.example.eshop.catalog.api.category.RenameCategory
import me.ahoo.wow.example.eshop.catalog.api.category.RestoreCategory
import me.ahoo.wow.example.eshop.catalog.domain.CatalogNames

/** The state of a [Category]. */
class CategoryState {
    var name: String = ""
        private set

    fun onSourcing(event: CategoryCreated) {
        name = event.name
    }

    fun onSourcing(event: CategoryRenamed) {
        name = event.name
    }
}

/**
 * A category of the catalog's products (the classic eShop's catalog type). Its name is unique among the categories,
 * ignoring case and surrounding blanks: the category reserves it (`DecideScope.reserve`) as it takes it. A rename releases the old name (`DecideScope.release`)
 * once it commits, so another category may take it then.
 *
 * Its own delete and restore are its only ones: a built-in `DeleteAggregate` would keep the name reserved for good, and
 * a built-in `RestoreAggregate` would bring the category back without its name.
 *
 * Like a product, a category belongs to its tenant (`Ownership.TENANT`): every shopper reads it.
 */
@AggregateRoot(ownership = Ownership.TENANT, lifecycle = [TransferSpace::class])
@Description("A category of the catalog's products")
class Category(private val state: CategoryState) {
    suspend fun onCommand(command: CreateCategory, scope: DecideScope): CategoryCreated {
        take(command.name, scope)
        return CategoryCreated(command.name.trim())
    }

    suspend fun onCommand(command: RenameCategory, scope: DecideScope): CategoryRenamed? {
        if (command.name.trim() == state.name) return null
        take(command.name, scope)
        // A new spelling of the same name keeps its key.
        if (CatalogNames.key(command.name) != CatalogNames.key(state.name)) {
            scope.release(CatalogNames.CATEGORY_NAMES, CatalogNames.key(state.name))
        }
        return CategoryRenamed(command.name.trim())
    }

    /** Deletes the category and gives its name up. */
    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    fun onCommand(command: RemoveCategory, scope: DecideScope): AggregateDeleted {
        scope.release(CatalogNames.CATEGORY_NAMES, CatalogNames.key(state.name))
        return AggregateDeleted()
    }

    /** Restores the category with its name, or rejects the command when another category holds it by now. */
    @OnCommand(onDeleted = true)
    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    suspend fun onCommand(command: RestoreCategory, scope: DecideScope): AggregateRestored {
        take(state.name, scope)
        return AggregateRestored()
    }

    /** Takes [name] for this category, or rejects the command when another category holds it. */
    private suspend fun take(name: String, scope: DecideScope) {
        if (!scope.reserve(CatalogNames.CATEGORY_NAMES, CatalogNames.key(name))) {
            reject(Rejections.NAME_TAKEN, "Another category is named \"${name.trim()}\".")
        }
    }

    /**
     * The codes the aggregate rejects a command with, by their local names: the compiler and the kernel name them
     * `<context>.category.<code>`, as its peers read them from the api's generated contract.
     */
    object Rejections {
        @ErrorCode(description = "Another category has this name.", status = 409)
        const val NAME_TAKEN = "name-taken"
    }
}
