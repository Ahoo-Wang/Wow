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
import java.util.Optional;

/**
 * A Java record of references and a primitive (#7706): a reference nothing marks and one each non-null mark names
 * (Jakarta's, JSpecify's, JetBrains'), which Wow's JSON reads as {@code null} when a body leaves it out all the same, one
 * JSpecify's {@code @Nullable} marks, a class, a list and an {@code Optional}; and a primitive, which a body may not
 * leave out.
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
    List<String> tags,
    Optional<String> maybe
) {
    /** A class a property holds: a nullable reference to it. */
    public record Item(String code) {
    }
}
