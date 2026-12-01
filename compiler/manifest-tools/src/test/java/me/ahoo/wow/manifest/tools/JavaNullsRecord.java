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

package me.ahoo.wow.manifest.tools;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * A Java record of each nullability a property may have (#7706): a reference nothing marks, one each mark the
 * generator reads names as never null (Jakarta's, which a record component gives its field, accessor and constructor
 * parameter, and JSpecify's, on their types), one JetBrains' marks, whose class retention hides it from reflection, one
 * JSpecify's {@code @Nullable} marks, a primitive, a class and a list.
 */
public record JavaNullsRecord(
    String plain,
    Integer boxed,
    int count,
    @NotNull String jakarta,
    @NotBlank String blank,
    @NonNull String jspecify,
    @org.jetbrains.annotations.NotNull String jetbrains,
    @Nullable String marked,
    Item item,
    List<String> tags
) {
    /** A class a property holds: a nullable reference to it. */
    public record Item(String code) {
    }
}
