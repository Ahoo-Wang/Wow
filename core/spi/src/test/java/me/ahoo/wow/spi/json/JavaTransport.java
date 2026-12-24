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

package me.ahoo.wow.spi.json;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** A Java sealed type that lists no subtypes: Jackson finds the permitted ones, an enum's constant classes too. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
public sealed interface JavaTransport permits JavaTransport.Van, JavaTransport.Post, JavaTransport.Bike {
    @JsonTypeName("van")
    record Van(int seats) implements JavaTransport {
    }

    /** Permitted, and no value's own class. */
    abstract sealed class Post implements JavaTransport permits Letter {
    }

    @JsonTypeName("letter")
    final class Letter extends Post {
        public String getStamp() {
            return "stamp";
        }
    }

    /** An enum whose constants have bodies is sealed too, permitting the class of each. */
    @JsonTypeName("bike")
    enum Bike implements JavaTransport {
        CARGO {
            @Override
            int load() {
                return 80;
            }
        },
        CITY {
            @Override
            int load() {
                return 10;
            }
        };

        abstract int load();
    }
}
