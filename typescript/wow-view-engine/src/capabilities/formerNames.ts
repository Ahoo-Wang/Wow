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

import type { DataViewDefinition, FieldDefinition } from '../model/index.js';

/** The path of every field in `fields`, an entry's under its array's. */
function pathsOf(fields: readonly FieldDefinition[], under = ''): string[] {
  return fields.flatMap(({ name, elements = [] }) => [
    `${under}${name}`,
    ...pathsOf(elements, `${under}${name}.`),
  ]);
}

const within = (path: string, above: string) =>
  path === above || path.startsWith(`${above}.`);

/**
 * `next`, `declared` narrowed to its source's descriptor, which reads by the
 * path a field has now each path an earlier descriptor gave it too
 * (`DefinitionNarrowing.renamed`): what has been open since then names it so.
 * A name that is a field's by now, or that the source withholds, is read as it
 * is. `former` holds those paths, each with the one `declared` has for the
 * field, and takes in the ones of `next`.
 */
export function withFormerNames(
  declared: DataViewDefinition,
  next: DataViewDefinition,
  former: Map<string, string>,
): DataViewDefinition {
  const written = pathsOf(declared.fields);
  const paths = pathsOf(next.fields);
  const withheld = next.narrowing?.withheld ?? [];
  const renamed = [...former].flatMap(([was, field]) => {
    const path = paths[written.indexOf(field)];
    return path === undefined ||
      paths.some(each => within(each, was)) ||
      withheld.some(each => within(each, was) || within(was, each))
      ? []
      : [[was, path] as const];
  });
  paths.forEach((path, at) => {
    const field = written[at];
    if (field !== undefined && field !== path) former.set(path, field);
  });
  if (!next.narrowing || renamed.length === 0) return next;
  return {
    ...next,
    narrowing: {
      ...next.narrowing,
      renamed: { ...Object.fromEntries(renamed), ...next.narrowing.renamed },
    },
  };
}
