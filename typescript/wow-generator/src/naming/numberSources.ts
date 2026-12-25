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

const NUMBER_SOURCES = new WeakMap<object, Map<string, string>>();

/**
 * Records the raw JSON source text of a numeric property or array element
 * captured during JSON parsing so exact-number literals keep full precision.
 */
export function recordExactNumberSource(
  container: object,
  key: string,
  source: string,
): void {
  let sources = NUMBER_SOURCES.get(container);
  if (sources === undefined) {
    sources = new Map<string, string>();
    NUMBER_SOURCES.set(container, sources);
  }
  sources.set(key, source);
}

/**
 * The raw JSON source text of a numeric property or array element captured
 * when the document was parsed from JSON; undefined for YAML or in-memory
 * objects.
 */
export function exactNumberSource(
  container: object,
  key: string | number,
): string | undefined {
  return NUMBER_SOURCES.get(container)?.get(String(key));
}

/**
 * Copies any recorded exact JSON number source texts from `from` onto `to`
 * when a schema object is shallow-copied during analysis.
 */
export function copyExactNumberSources(from: object, to: object): void {
  const sources = NUMBER_SOURCES.get(from);
  if (sources !== undefined) {
    NUMBER_SOURCES.set(to, new Map(sources));
  }
}
