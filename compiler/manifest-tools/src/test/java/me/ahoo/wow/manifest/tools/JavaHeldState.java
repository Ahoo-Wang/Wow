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

/**
 * A private field read back through itself, its getter visible; a static counter, no member of a state; a final
 * transient field, which no sourcing function assigns; a transient field Jackson writes and reads through its getter
 * and setter.
 */
public class JavaHeldState {
    public static int created;
    private String owner = "";
    private final transient String stamp = "s";
    private transient String label = "l";

    public String getOwner() {
        return owner;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String value) {
        label = value;
    }

    public void rename(String value) {
        owner = value;
    }
}
