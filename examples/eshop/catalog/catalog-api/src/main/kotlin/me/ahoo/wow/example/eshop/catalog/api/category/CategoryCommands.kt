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

package me.ahoo.wow.example.eshop.catalog.api.category

import jakarta.validation.constraints.NotBlank
import me.ahoo.wow.api.annotation.CreateAggregate
import me.ahoo.wow.api.annotation.Summary

/** Adds a category named [name] to the catalog; the name is unique among the catalog's categories, ignoring case. */
@CreateAggregate
@Summary("Create a category")
data class CreateCategory(@field:NotBlank val name: String)

/** Renames the category; the new name is unique too. */
@Summary("Rename a category")
data class RenameCategory(@field:NotBlank val name: String)

/** Deletes the category and gives its name up, so that another category may take it; [RestoreCategory] takes both back. */
@Summary("Remove a category")
data object RemoveCategory

/** Restores a removed category with its name, unless another category took the name meanwhile. */
@Summary("Restore a removed category")
data object RestoreCategory
