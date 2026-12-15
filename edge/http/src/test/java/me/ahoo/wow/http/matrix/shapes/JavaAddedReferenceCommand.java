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

package me.ahoo.wow.http.matrix.shapes;

import jakarta.validation.constraints.NotNull;

/**
 * Evolved Java command adding reference properties, unmarked and marked with Jakarta {@code @NotNull}: per #7706,
 * every Java reference is nullable in the Manifest, so adding them is additive for compatibility and typed nullable in
 * TypeScript.
 */
public record JavaAddedReferenceCommand(
    String note,
    int count,
    String tag,
    @NotNull String marked,
    Integer boxed
) {
}
