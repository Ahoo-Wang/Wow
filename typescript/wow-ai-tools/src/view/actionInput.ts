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

import type { WowToolErrorCode } from '../core/contract.js';
import { say } from '@ahoo-wang/wow-view-engine/spi';
import {
  textKeyOf,
  type FieldOption,
  type RecordKey,
  type TextResolver,
} from '@ahoo-wang/wow-view-engine';
import type { RecordRow } from '@ahoo-wang/wow-view-engine';
import { rowNameOf } from '@ahoo-wang/wow-view-engine/spi';
import {
  choiceOf,
  confirmOf,
  initialInput,
} from '@ahoo-wang/wow-view-engine/spi';
import type { ActionInput, RecordAction } from '@ahoo-wang/wow-view-engine';
import { optionsSpelled } from './formOptions.js';
import type { ToolLocale } from './titles.js';
import type { RecordSurfaceBinding, WorkbenchActionPlace } from './types.js';
import { formatBoundedList, formatUnknownArg, resolveText } from './text.js';

/** Result of parsing `rowKeys`: omitted/null (`undefined`), valid keys, or refusal. */
export type RowKeysParseOutcome =
  { readonly ok: true; readonly keys: RecordKey[] | undefined } | InputRefusal;

function describeRowKeyArg(value: unknown): string {
  if (typeof value === 'string') return JSON.stringify(value);
  if (typeof value === 'number') return String(value);
  return formatUnknownArg(value) ?? String(value);
}

/**
 * The record keys an argument names: `undefined` when omitted or `null`,
 * or refused with `invalid_arguments` when given a non-array or an entry
 * that is neither a string nor a finite number.
 */
export function parseRowKeys(raw: unknown): RowKeysParseOutcome {
  if (raw === undefined || raw === null) return { ok: true, keys: undefined };
  if (!Array.isArray(raw)) {
    return refusedArgument(
      `rowKeys must be a list of strings or numbers, got ${describeRowKeyArg(raw)}.`,
      'Pass rowKeys as an array of string or number record keys, or omit it to use the current selection.',
    );
  }
  const keys: RecordKey[] = [];
  for (let index = 0; index < raw.length; index++) {
    const entry: unknown = raw[index];
    if (
      typeof entry !== 'string' &&
      !(typeof entry === 'number' && Number.isFinite(entry))
    ) {
      return refusedArgument(
        `rowKeys[${index}] must be a string or number, got ${describeRowKeyArg(entry)}.`,
        'Pass rowKeys as an array of string or number record keys (e.g. ["o1", 303]).',
      );
    }
    keys.push(entry);
  }
  return { ok: true, keys };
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
  const spelled = optionsSpelled(options, raw);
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

/** The fields a definition declares, as a lane is read off them. */
type LaneFields = readonly {
  readonly name: string;
  readonly options?: readonly FieldOption[];
}[];

/**
 * The lane `raw` names among `options`, the lanes of `field`; refused for no
 * lane, or one `field` does not offer.
 */
function chooseLane(
  actionId: string,
  field: string,
  raw: string | undefined,
  options: readonly FieldOption[],
  resolver: TextResolver,
): { readonly ok: true; readonly lane: ChosenLane } | InputRefusal {
  const option = pickOption(options, raw);
  if (!option) {
    return {
      ok: false,
      code: 'invalid_arguments',
      message:
        raw === undefined
          ? `Kanban move action "${actionId}" requires moveToLane for field "${field}".`
          : `moveToLane "${raw}" is not a lane of field "${field}".`,
      hint:
        options.length > 0
          ? `Pass moveToLane as one of: ${formatBoundedList(options.map(entry => String(entry.value)))}.`
          : `Field "${field}" offers no lanes; this action cannot be run from here.`,
    };
  }
  return {
    ok: true,
    lane: {
      field,
      value: option.value,
      label: resolveText(option.label, resolver),
    },
  };
}

function refusedArgument(message: string, hint: string): InputRefusal {
  return { ok: false, code: 'invalid_arguments', message, hint };
}

/** What a declared action runs with, and the option or lane shown for it. */
export interface PressInput {
  readonly ok: true;
  readonly input: ActionInput;
  readonly chosen?: ChosenOption;
  readonly lane?: ChosenLane;
}

/**
 * What a declared action runs with, as the screen would press it: a move
 * (`moves`) by its lane alone — one of its field's options, or of its own
 * form's options for that field where the field declares none — and a
 * choice by one of its declared options. An argument the action does not
 * run with (a lane for no move, a choice for no choice or for a move) is
 * refused rather than shown and dropped.
 */
export function pressInput(
  action: RecordAction,
  args: { readonly choice: unknown; readonly moveToLane: string | undefined },
  fields: LaneFields,
  resolver: TextResolver,
): PressInput | InputRefusal {
  if (action.moves !== undefined) {
    if (args.choice !== undefined) {
      return refusedArgument(
        `Action "${action.id}" moves a card; it takes moveToLane, not choice.`,
        'Pass only moveToLane, the lane to move the record to.',
      );
    }
    const declared = fields.find(entry => entry.name === action.moves)?.options;
    const options =
      declared && declared.length > 0
        ? declared
        : (action.form?.[action.moves]?.options ?? []);
    const laneOutcome = chooseLane(
      action.id,
      action.moves,
      args.moveToLane,
      options,
      resolver,
    );
    if (!laneOutcome.ok) return laneOutcome;
    const { lane } = laneOutcome;
    return { ok: true, input: { [lane.field]: lane.value }, lane };
  }
  if (args.moveToLane !== undefined) {
    return refusedArgument(
      `Action "${action.id}" moves no card; it takes no moveToLane.`,
      'Leave moveToLane out for an action that is no kanban move.',
    );
  }
  if (choiceOf(action) === null && args.choice !== undefined) {
    return refusedArgument(
      `Action "${action.id}" is no choice; it takes no choice.`,
      'Leave choice out for an action whose form is not one field of options.',
    );
  }
  const chosenOutcome = chooseOption(action, args.choice, resolver);
  if (!chosenOutcome.ok) return chosenOutcome;
  const { chosen } = chosenOutcome;
  return chosen
    ? { ok: true, input: { [chosen.field]: chosen.value }, chosen }
    : { ok: true, input: {} };
}

/**
 * What a host's action (`actionProvider`) takes: no choice, which it would
 * not receive, and a lane only for a move (`movesField`), one its field
 * offers, still passed to the host as written.
 */
export function hostPressInput(
  movesField: string | undefined,
  actionId: string,
  args: { readonly choice: unknown; readonly moveToLane: string | undefined },
  fields: LaneFields,
  resolver: TextResolver,
): { readonly ok: true; readonly lane?: ChosenLane } | InputRefusal {
  if (args.choice !== undefined) {
    return refusedArgument(
      `Action "${actionId}" is the host's; it takes no choice.`,
      'Leave choice out; the host asks for what its action needs.',
    );
  }
  if (args.moveToLane === undefined) return { ok: true };
  if (movesField === undefined) {
    return refusedArgument(
      `Action "${actionId}" is the host's and moves no card; it takes no moveToLane.`,
      'Leave moveToLane out for a host action that declares no movesField.',
    );
  }
  return chooseLane(
    actionId,
    movesField,
    args.moveToLane,
    fields.find(entry => entry.name === movesField)?.options ?? [],
    resolver,
  );
}

/** The records the surface holds now, by key: the page, its lanes, the detail. */
export function collectLoadedRows(
  binding: RecordSurfaceBinding,
): Map<RecordKey, RecordRow> {
  const map = new Map<RecordKey, RecordRow>();
  const data = binding.runtime.getSnapshot().result?.data;
  if (data?.kind === 'record') {
    for (const row of data.view.rows) map.set(row.key, row);
    for (const lane of data.view.lanes ?? []) {
      for (const row of lane.rows) {
        if (!map.has(row.key)) map.set(row.key, row);
      }
    }
  }
  if (
    binding.detail?.openKey != null &&
    binding.detail.record &&
    !map.has(binding.detail.openKey)
  ) {
    map.set(binding.detail.openKey, {
      key: binding.detail.openKey,
      data: binding.detail.record,
    });
  }
  return map;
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

/** `{field}` and friends, as the surface's own words carry them. */
const PLACEHOLDER = /\{(\w+)\}/g;

/** The words a question is said in: the keys' own, and their language. */
export interface AskedWords {
  readonly resolver: TextResolver;
  readonly locale: ToolLocale;
}

/**
 * A question's words as its dialog says them: a key in the words in force,
 * in the plural form the language takes for `count` where they have one
 * (`<key>-one`), and each `{name}` said from `values`; one they do not hold
 * stays as written.
 */
function sayAsked(
  words: string,
  count: number,
  values: Readonly<Record<string, string>>,
  { resolver, locale }: AskedWords,
): string {
  const key = textKeyOf(words);
  const form = new Intl.PluralRules(locale).select(count);
  const template =
    key === null
      ? words
      : ((form === 'other' ? undefined : resolver(`${key}-${form}`)) ??
        say(words, resolver));
  return say(
    template.replace(PLACEHOLDER, (whole, name: string) =>
      Object.prototype.hasOwnProperty.call(values, name) ? values[name] : whole,
    ),
    resolver,
  );
}

/**
 * The question `action` asks of a press over `rows`, the records it would be
 * sent for, in words, as a plan's field: what the dialog would say, so the
 * reader who answers the assistant's prompt is told the same. `rowName` is
 * the field a record is named by (`RecordCapability.rowName`).
 */
export function askedBy(
  action: RecordAction,
  { input, chosen, lane }: PressInput,
  rows: readonly RecordRow[],
  rowName: string | undefined,
  words: AskedWords,
): {
  question?: { title: string; body?: string; tone?: 'default' | 'danger' };
} {
  const value = chosen?.label ?? lane?.label;
  const asked = confirmOf(
    action,
    // A form's question is asked over what the form opens with.
    { ...initialInput(action), ...input },
    rows,
  );
  if (!asked) return {};
  const count = rows.length;
  const values = {
    ...asked.values,
    count: new Intl.NumberFormat(words.locale).format(count),
    ...(count === 1 ? { record: rowNameOf(rows[0], rowName) } : {}),
    ...(value === undefined ? {} : { value }),
  };
  return {
    question: {
      title: sayAsked(asked.title, count, values, words),
      ...(asked.body === undefined
        ? {}
        : { body: sayAsked(asked.body, count, values, words) }),
      ...(asked.tone === undefined ? {} : { tone: asked.tone }),
    },
  };
}
