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

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;

/**
 * A record in a JSpecify null-marked scope, which says its references are never null: Wow's JSON reads one a body leaves
 * out as null all the same, so its schema takes null for each, the mark not read (#7706).
 */
@NullMarked
public record JavaNullMarked(String plain, @Nullable String marked, int count, Nested nested, Loose loose) {
    /** A class nested in the scope, which it reaches: its reference takes null as well. */
    public record Nested(String code) {
    }

    /** A class nested in the scope that leaves it: its reference takes null, as every one does. */
    @NullUnmarked
    public record Loose(String code) {
    }
}
