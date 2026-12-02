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

/** A Java command: no Kotlin nullability or defaults to read, an array, and a property of a class of its own. */
public class JavaShipment {
    public String carrier;
    public int[] parcels;
    public Address address;

    /** An address: a class, since Jackson writes a value held as an interface as whichever class it is (#7833). */
    public static class Address {
        public String line;
    }
}
