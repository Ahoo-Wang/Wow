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

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.function.Supplier;

/**
 * A Java value type written by a {@code @JsonValue} method that implements a generic one: javac also declares the
 * bridge {@code Object get()}, which carries the method's annotations.
 */
public class JavaSuppliedIban implements Supplier<JavaIban> {
    @JsonValue
    @Override
    public JavaIban get() {
        return new JavaIban("x");
    }
}
