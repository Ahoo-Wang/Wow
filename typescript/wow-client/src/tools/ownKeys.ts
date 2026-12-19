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

/**
 * Reads and writes by a key that comes from outside the code (a tool argument
 * a model wrote, an answer a service sent), on plain objects (internal). A key
 * finds only what the object holds as its own, never what every object
 * inherits (`constructor`, `toString`, `__proto__`), and a copy keeps an own
 * `__proto__` key as an ordinary key instead of setting the copy's prototype.
 */

/** Whether `record` holds `key` as its own property. */
export function hasOwnKey(record: object, key: string): boolean {
  return Object.prototype.hasOwnProperty.call(record, key);
}

/** `record[key]` when `record` holds `key` as its own, else `undefined`. */
export function ownValue<T>(
  record: Readonly<Record<string, T>>,
  key: string,
): T | undefined {
  return hasOwnKey(record, key) ? record[key] : undefined;
}

/** Sets `key` on `record` as an own enumerable property, `__proto__` included. */
export function setOwnKey<T>(
  record: Record<string, T>,
  key: string,
  value: T,
): void {
  Object.defineProperty(record, key, {
    value,
    enumerable: true,
    writable: true,
    configurable: true,
  });
}
