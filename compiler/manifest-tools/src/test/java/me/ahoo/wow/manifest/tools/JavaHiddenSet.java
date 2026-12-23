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

import java.util.LinkedHashSet;
import java.util.Set;

/** A state whose final field holds a collection Wow's JSON does not show, which the build cannot tell is filled. */
public class JavaHiddenSet {
    private final Set<String> refunded = new LinkedHashSet<>();

    public String id = "i";

    public void refund(String line) {
        refunded.add(line);
    }

    public Set<String> refundedOf() {
        return Set.copyOf(refunded);
    }
}
