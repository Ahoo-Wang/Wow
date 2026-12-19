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

import type { WowToolErrorCode } from '@ahoo-wang/wow-client/dsl';
import type { FieldOption, RecordKey, TextResolver } from '../model/index.js';
import type { RecordRow } from '../record/index.js';
import {
  choiceOf,
  confirmOf,
  type ActionInput,
  type RecordAction,
} from '../runtime/actions.js';
import type { WorkbenchActionPlace } from './types.js';
import { formatBoundedList, formatUnknownArg, resolveText } from './text.js';

/** The record keys an argument names, or `undefined` when it is no list. */
export function parseRowKeys(raw: unknown): RecordKey[] | undefined {
  return Array.isArray(raw)
    ? raw.filter(
        (e): e is RecordKey => typeof e === 'string' || typeof e === 'number',
      )
    : undefined;
}

/** The place an argument names, or `undefined` for none of the four. */
export function parsePlace(raw: unknown): WorkbenchActionPlace | undefined {
  return raw === 'global' || raw === 'bulk' || raw === 'row' || raw === 'detail'
    ? raw
    : undefined;
}

/** The option a choice action runs with, as the confirmation shows it. */
export interface ChosenOption {
  readonly field: string;
  readonly fieldLabel: string;
  readonly value: string | number;
  readonly label: string;
}

/** Why an argument names no press the screen offers. */
export interface InputRefusal {
  readonly ok: false;
  readonly code: WowToolErrorCode;
  readonly message: string;
  readonly hint: string;
}

/**
 * The declared option `raw` names: the one whose value it is, else the one
 * option whose value it spells (`2` for `'2'`); `undefined` for none, or
 * for a spelling two options share.
 */
export function pickOption(
  options: readonly FieldOption[],
  raw: unknown,
): FieldOption | undefined {
  if (typeof raw !== 'string' && typeof raw !== 'number') return undefined;
  const exact = options.find(option => option.value === raw);
  if (exact) return exact;
  const spelled = options.filter(
    option => String(option.value) === String(raw),
  );
  return spelled.length === 1 ? spelled[0] : undefined;
}

/**
 * The option a choice action runs with, as its menu offers them (`inputFor`
 * in `ui/actions/ActionButtons.tsx`): one of its declared options, never
 * none. `chosen` is `undefined` for an action that is no choice.
 */
export function chooseOption(
  action: RecordAction,
  raw: unknown,
  resolver: TextResolver,
):
  | { readonly ok: true; readonly chosen: ChosenOption | undefined }
  | InputRefusal {
  const choice = choiceOf(action);
  if (!choice) return { ok: true, chosen: undefined };
  const option = pickOption(choice.options, raw);
  if (!option) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message:
        raw === undefined
          ? `Action "${action.id}" runs with one option of "${choice.name}"; pass it as choice.`
          : `choice "${formatUnknownArg(raw)}" is not an option of action "${action.id}".`,
      hint: `Pass choice as one of: ${formatBoundedList(choice.options.map(entry => String(entry.value)))}.`,
    };
  }
  return {
    ok: true,
    chosen: {
      field: choice.name,
      fieldLabel: resolveText(choice.field.label, resolver),
      value: option.value,
      label: resolveText(option.label, resolver),
    },
  };
}

/** The lane a kanban move runs to, as the confirmation shows it. */
export interface ChosenLane {
  readonly field: string;
  readonly value: string | number;
  readonly label: string;
}

/**
 * The lane `raw` names among the options of the field a move action sets
 * (`moves`): a kanban's lanes are that field's options, and a card dropped
 * on one runs with the option's own value. Refused for no lane, or a lane
 * the field does not offer.
 */
export function chooseLane(
  action: RecordAction,
  raw: string | undefined,
  fields: readonly {
    readonly name: string;
    readonly options?: readonly FieldOption[];
  }[],
  resolver: TextResolver,
): { readonly ok: true; readonly lane: ChosenLane } | InputRefusal {
  const field = fields.find(entry => entry.name === action.moves);
  const options = field?.options ?? [];
  const option = pickOption(options, raw);
  if (!field || !option) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message:
        raw === undefined
          ? `Kanban move action "${action.id}" requires moveToLane for field "${action.moves ?? ''}".`
          : `moveToLane "${raw}" is not a lane of field "${action.moves ?? ''}".`,
      hint:
        options.length > 0
          ? `Pass moveToLane as one of: ${formatBoundedList(options.map(entry => String(entry.value)))}.`
          : `Field "${action.moves ?? ''}" offers no lanes; this action cannot be run from here.`,
    };
  }
  return {
    ok: true,
    lane: {
      field: field.name,
      value: option.value,
      label: resolveText(option.label, resolver),
    },
  };
}

/**
 * Why `keys` name no records an action may run on, or `null`: each must be
 * a record loaded on screen (a row, a card, the open detail), as the screen
 * runs an action only on what it shows, and each once.
 */
export function rowKeysProblem(
  keys: readonly RecordKey[],
  rowByKey: ReadonlyMap<RecordKey, RecordRow>,
): InputRefusal | null {
  if (new Set(keys).size !== keys.length) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message: 'rowKeys names a record more than once.',
      hint: 'Pass each target rowKey once.',
    };
  }
  const unloaded = keys.filter(key => !rowByKey.has(key));
  if (unloaded.length === 0) return null;
  return {
    ok: false,
    code: 'not_found',
    message: `Row(s) ${formatBoundedList(unloaded.map(key => `"${String(key)}"`))} are not currently loaded on screen.`,
    hint: 'Filter or paginate the view via view_query so the target rows are loaded on screen, then retry.',
  };
}

/** The question `action` asks with `input`, in words, as a plan's field. */
export function askedBy(
  action: RecordAction,
  input: ActionInput,
  resolver: TextResolver,
): { question?: { title: string; body?: string } } {
  const asked = confirmOf(action, input);
  if (!asked) return {};
  const title = resolveText(asked.title, resolver);
  return asked.body === undefined
    ? { question: { title } }
    : { question: { title, body: resolveText(asked.body, resolver) } };
}
