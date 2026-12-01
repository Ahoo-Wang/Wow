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

/** A record in a JSpecify null-marked scope: a reference is never null unless {@code @Nullable} marks it (#7706). */
@NullMarked
public record JavaNullMarked(String plain, @Nullable String marked, int count, Nested nested, Loose loose) {
    /** A class nested in the scope, which it reaches. */
    public record Nested(String code) {
    }

    /** A class nested in the scope that leaves it: its references take null again. */
    @NullUnmarked
    public record Loose(String code) {
    }
}
