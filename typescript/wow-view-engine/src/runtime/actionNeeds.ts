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
 * The fields of a record an action sends as they are read: its target's id
 * and its tenant (`RecordAction.needs`). A source that masks one, or never
 * hands it out, does not say which target the record names, so the action is
 * not taken there, and says why.
 */

import {
  isMaskedColumn,
  isMaskedField,
  text,
  type DataViewDefinition,
} from '../model/index.js';
import type { RecordAction, RecordActions } from './actions.js';

/** Why an action is refused a record that does not say whose it is. */
const WITHHELD_TARGET = text('label.action.target-withheld');

/**
 * Whether `definition` says of the field `name` that a row does not hold its
 * value: it comes masked, or it is never handed out.
 */
function isFieldUnsaid(name: string, definition: DataViewDefinition): boolean {
  // A column the dataset masks counts whether or not the view declares it,
  // and a path inside a masked field or column counts as it does. Inside a
  // field never handed out, only a child the view declares as handed out
  // is fetched (`recordProjection`); any other path is not.
  const fieldOf = (path: string) =>
    definition.fields.find(each => each.name === path);
  const own = fieldOf(name);
  const parts = name.split('.');
  return parts.some((_, at) => {
    const path = parts.slice(0, at + 1).join('.');
    if (isMaskedColumn(path, definition.access)) return true;
    const field = fieldOf(path);
    if (field === undefined) return false;
    if (isMaskedField(field, definition.access)) return true;
    return (
      field.projectable === false &&
      (path === name || own === undefined || own.projectable === false)
    );
  });
}

/** Whether `data` holds no value at the dotted path `name`. */
function rowLacksField(
  data: Readonly<Record<string, unknown>>,
  name: string,
): boolean {
  let current: unknown = data;
  for (const part of name.split('.')) {
    if (
      current === null ||
      typeof current !== 'object' ||
      !Object.prototype.hasOwnProperty.call(current, part)
    )
      return true;
    current = (current as Record<string, unknown>)[part];
    if (current === undefined) return true;
  }
  return false;
}

/**
 * `list` as it is taken over the records of `runtime`: an action that needs a
 * field is refused where the view, as it runs now, does not hand it out. The
 * definition is read each time it is asked, so a mask that comes while the
 * view is open counts from then on.
 * @experimental
 */
export function actionsOver(
  list: RecordActions | undefined,
  runtime: { readonly definition: DataViewDefinition } | null,
): RecordActions | undefined {
  if (!runtime || !list?.some(action => action.needs?.length)) return list;
  return list.map(action => {
    if (!action.needs?.length) return action;
    const available: RecordAction['available'] = (row, context) =>
      action.needs?.some(
        name =>
          isFieldUnsaid(name, runtime.definition) ||
          rowLacksField(row.data, name),
      )
        ? WITHHELD_TARGET
        : (action.available?.(row, context) ?? true);
    // The action itself stays underneath, every member of it read through.
    // Defined, not assigned, so a frozen action's own `available` is no bar;
    // and as an assigned one would be, so a later reading may wrap it again.
    return Object.create(action, {
      available: {
        value: available,
        enumerable: true,
        writable: true,
        configurable: true,
      },
    }) as RecordAction;
  });
}
