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
 * A field's canonical path under `renamed`: its own mapping when listed, else
 * its longest dot-separated prefix in `renamed` with the tail kept, as the
 * server's `QueryModelSchema.canonical` resolves aliases (`state.oldName.city`
 * → `state.newName.city`, `lines.sku` → `items.sku`).
 *
 * When a renamed parent and a renamed child inside it are recorded separately
 * (`lines` → `items` and `items.code` → `items.sku`), resolves each step
 * without reusing an alias key.
 *
 * @experimental
 */
export function canonicalFieldPath(
  field: string,
  renamed: Readonly<Record<string, string>>,
): string {
  // Stored configs are untrusted JSON (#9068): leave non-string values as they
  // are for admission to report rather than throwing on string methods.
  if (typeof field !== 'string') return field;
  const own = (key: string): string | undefined =>
    Object.prototype.hasOwnProperty.call(renamed, key)
      ? renamed[key]
      : undefined;
  let current = field;
  let used: Set<string> | undefined;
  for (;;) {
    const matched = matchPrefix(current, own, used);
    if (!matched) return current;
    used ??= new Set();
    used.add(matched.key);
    current = matched.next;
  }
}

function matchPrefix(
  field: string,
  own: (key: string) => string | undefined,
  used: ReadonlySet<string> | undefined,
): { key: string; next: string } | null {
  if (!used?.has(field)) {
    const direct = own(field);
    if (direct !== undefined) return { key: field, next: direct };
  }
  let end = field.lastIndexOf('.');
  while (end > 0) {
    const prefix = field.slice(0, end);
    if (!used?.has(prefix)) {
      const target = own(prefix);
      if (target !== undefined)
        return { key: prefix, next: `${target}${field.slice(end)}` };
    }
    end = field.lastIndexOf('.', end - 1);
  }
  return null;
}
