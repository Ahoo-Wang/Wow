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

import {
  choiceOf,
  type ActionInput,
  type RecordAction,
} from '../runtime/actions.js';
import type { FieldDefinition } from '../model/index.js';
import type { PendingFieldOptions } from './actionFieldOptions.js';

/**
 * The words a choice's (or single dynamic-option field's) `{value}` is said
 * with: the option picked. A kanban move's is its lane as the board names it
 * — the moved field's option, else its form's — with or without a form, as
 * the assistant's question says it (#10148).
 */
export function actionValueOf(
  action: RecordAction,
  input: ActionInput,
  fieldOptions?: Readonly<Record<string, PendingFieldOptions>>,
  fields?: readonly FieldDefinition[],
): string | null {
  if (action.moves !== undefined) {
    const declared = fields?.find(field => field.name === action.moves);
    const options = declared?.options?.length
      ? declared.options
      : (action.form?.[action.moves]?.options ?? []);
    return said(input[action.moves], options);
  }
  const choice = choiceOf(action);
  if (choice) {
    const picked = input[choice.name];
    const option = choice.options.find(each => each.value === picked);
    if (option) return option.label;
    // A value outside the options is shown as it is, where it is a value.
    return typeof picked === 'string' || typeof picked === 'number'
      ? String(picked)
      : null;
  }
  const entries = Object.entries(action.form ?? {});
  if (entries.length !== 1) return null;
  const [name] = entries[0];
  const resolved = fieldOptions?.[name];
  if (resolved?.status !== 'ready') return null;
  const picked = input[name];
  const option = resolved.options.find(each => each.value === picked);
  if (option) return option.label;
  return typeof picked === 'string' || typeof picked === 'number'
    ? String(picked)
    : null;
}

/** The option `picked` names, by its label; a value outside them as it is. */
function said(
  picked: unknown,
  options: readonly { value: unknown; label: string }[],
): string | null {
  const option = options.find(each => each.value === picked);
  if (option) return option.label;
  return typeof picked === 'string' || typeof picked === 'number'
    ? String(picked)
    : null;
}
