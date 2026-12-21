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
 * What a press carries onto another saved view (D26 Q30): a condition goes
 * where the target has a field of its name and filter type, the rule
 * auto-connect wires by (D22 G). The reader's own conditions go where they
 * can; what the page holds the board to goes whole, or the press goes
 * nowhere (#9891), so the target never opens over more than the board shows.
 */

import {
  sameFilterType,
  type FieldDefinition,
  type FilterNode,
  type FilterTree,
} from '../../model/index.js';
import { filterFields } from '../../filter/index.js';

/**
 * Whether a condition on a field of the panel's view can be carried onto
 * another view: it has a field of that name and of the same filter type.
 */
export function carriedOnto(
  source: readonly FieldDefinition[],
  target: readonly FieldDefinition[],
): (field: string) => boolean {
  const byName = new Map(target.map(field => [field.name, field]));
  return name => {
    const from = source.find(field => field.name === name);
    const to = byName.get(name);
    return !!from && !!to && sameFilterType(from.kind, to.kind);
  };
}

/**
 * The conjuncts of a tree another view can carry: each one whose every
 * field it has (`carries`); one that names a field it lacks is left out
 * whole rather than cut down to a question it never asked.
 */
export function kept(
  tree: FilterTree | null,
  carries: (field: string) => boolean,
): FilterNode[] {
  if (!tree) return [];
  const conjuncts = tree.op === 'and' ? tree.children : [tree];
  return conjuncts.filter(node =>
    filterFields({ op: 'and', children: [node] }).every(carries),
  );
}

/** Conditions as one "all of" tree, or `null` for none. */
export function tree(children: FilterNode[]): FilterTree | null {
  return children.length > 0 ? { op: 'and', children } : null;
}

/** The fields of a held scope the target cannot take, each named once. */
export function uncarried(
  scope: FilterTree | null,
  carries: (field: string) => boolean,
): string[] {
  const fields = scope ? filterFields(scope) : [];
  return [...new Set(fields.filter(field => !carries(field)))];
}

/** Fields named as the panel's view labels them, for a reader to recognise. */
export function labelsOf(
  names: readonly string[],
  fields: readonly FieldDefinition[],
): string {
  const label = (name: string) =>
    fields.find(field => field.name === name)?.label ?? name;
  return names.map(label).join(', ');
}
