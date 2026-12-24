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

import type {
  DataViewDefinition,
  FieldOption,
  RecordKey,
} from '../model/index.js';
import { actionsOver } from '../runtime/actionNeeds.js';
import {
  actionState,
  choiceOf,
  confirmOf,
  askedOver,
  asksFirst,
  initialInput,
  missingInput,
  nextChange,
  offeredAt,
  refusalsByReason,
  runOne,
  splitFor,
  type ActionConfirm,
  type ActionInput,
  type ActionPlace,
  type ActionRefusal,
  type ActionRow as RecordRow,
  type RecordAction,
  type RecordActions,
} from '../runtime/actions.js';

/** @experimental */
export interface ActionHarnessOptions {
  /**
   * The clock the rules are asked by, read at each question, as
   * `RuntimeEnvironment.now()` is; the current time when left out. A test
   * fixes the moment with `() => new Date(at)`.
   */
  now?: () => Date;
  /**
   * The view the records are read from, as the surface is given it: an
   * action that `needs` a field is refused where its definition masks that
   * field or never hands it out (`actionsOver`), so the harness says what
   * the screen does.
   */
  runtime?: { readonly definition: DataViewDefinition } | null;
}

/**
 * One action on one record, as the row, the menu and the detail draw it.
 * @experimental
 */
export interface HarnessState {
  hidden: boolean;
  available: boolean;
  /** Why not, as the host wrote it (a key stays a key); `null` when able. */
  reason: string | null;
}

/**
 * One action over a selection, as the selection's bar and its dialog read it.
 * @experimental
 */
export interface HarnessBulk {
  able: RecordKey[];
  refused: ActionRefusal[];
  /** The refused by reason, the commonest first: what the dialog lists. */
  reasons: { reason: string; count: number; keys: RecordKey[] }[];
}

/**
 * One field of an action's form, as the dialog draws it.
 * @experimental
 */
export interface HarnessField {
  name: string;
  label: string;
  input: 'select' | 'text' | 'number' | 'boolean';
  options: readonly FieldOption[] | null;
  required: boolean;
}

/**
 * A host's declared actions over some records, without a screen
 * (host-integration.md 6): the engine's own reading of them — which place
 * offers which, whether a record takes one now and why not, how a
 * selection splits, what the confirmation and the form ask, when the rules
 * change on their own — so a host's unit test pins its business rules in a
 * line each.
 * @experimental
 */
export interface ActionHarness {
  /** Every action's id, in the order declared. */
  readonly ids: readonly string[];
  /** The ids offered at a place, in order. */
  at(place: ActionPlace): string[];
  /**
   * One record's state; with an input, asked as a pressed action is — the
   * form's `initial` under it.
   */
  state(id: string, key: RecordKey, input?: ActionInput): HarnessState;
  bulk(
    id: string,
    keys?: readonly RecordKey[],
    input?: ActionInput,
  ): HarnessBulk;
  /**
   * Whether pressing it at `place` asks before sending — a selection
   * always does — and what it asks: the declared question, or `null` when
   * the engine asks with its own words (a selection with no `confirm`).
   * Asked as the screen asks it: the form's `initial` under `input`, over
   * the records `keys` names — those of them that take it, over a selection
   * — or, left out, over every record at `bulk` and over none elsewhere.
   */
  asks(
    id: string,
    place: ActionPlace,
    input?: ActionInput,
    keys?: readonly RecordKey[],
  ): { asks: boolean; confirm: ActionConfirm | null };
  /** The form's fields, or `null` without one; a choice is one `select`. */
  form(id: string): HarnessField[] | null;
  /**
   * Resolves the form's fields for the given record(s), running any field's
   * `optionsFor` resolver (synchronous or asynchronous) against those rows.
   * Returns `null` when the action has no form.
   */
  formFor(
    id: string,
    keys: readonly RecordKey[],
    input?: ActionInput,
    options?: { signal?: AbortSignal },
  ): Promise<HarnessField[] | null>;
  /** Whether it is a choice: a form of one field of options, offered as them. */
  choice(id: string): readonly FieldOption[] | null;
  /** The required fields `input` leaves blank, the form's `initial` under it. */
  missing(id: string, input: ActionInput): string[];
  /** The soonest time after `now` a record's availability flips on its own. */
  changesAt(key?: RecordKey): Date | null;
  /**
   * Sends one record the command as the engine would — with the form's
   * `initial` under `input` — refused with the reason (`ActionRefusedError`)
   * where it does not take it, else the host's `run` itself.
   */
  run(
    id: string,
    key: RecordKey,
    input?: ActionInput,
    options?: { signal?: AbortSignal },
  ): Promise<unknown>;
}

/** @experimental */
export function actionHarness(
  list: RecordActions,
  rows: readonly RecordRow[],
  { now: clock = () => new Date(), runtime = null }: ActionHarnessOptions = {},
): ActionHarness {
  const rules = actionsOver(list, runtime) ?? list;
  const byKey = new Map(rows.map(row => [row.key, row]));
  const find = (id: string): RecordAction => {
    const action = rules.find(each => each.id === id);
    if (!action) throw new Error(`No action "${id}".`);
    return action;
  };
  // What a press starts from: the form's `initial`, the given input over it.
  const pressed = (action: RecordAction, input: ActionInput = {}) => ({
    ...initialInput(action),
    ...input,
  });
  const rowOf = (key: RecordKey): RecordRow => {
    const row = byKey.get(key);
    if (!row) throw new Error(`No record "${String(key)}".`);
    return row;
  };
  return {
    ids: rules.map(action => action.id),
    at: place => offeredAt(rules, place).map(action => action.id),
    state: (id, key, input) => {
      const action = find(id);
      const now = clock();
      return actionState(
        action,
        rowOf(key),
        input ? { now, input: pressed(action, input) } : { now },
      );
    },
    bulk(id, keys = rows.map(row => row.key), input) {
      const action = find(id);
      const now = clock();
      const split = splitFor(
        action,
        keys,
        key => byKey.get(key),
        input ? { now, input: pressed(action, input) } : { now },
      );
      return {
        ...split,
        reasons: refusalsByReason(split.refused).map(({ reason, keys }) => ({
          reason,
          count: keys.length,
          keys,
        })),
      };
    },
    asks(
      id,
      place,
      input,
      keys = place === 'bulk' ? rows.map(row => row.key) : undefined,
    ) {
      const action = find(id);
      const given = pressed(action, input);
      const context = { now: clock(), input: given };
      const over =
        keys &&
        askedOver(place, keys, splitFor(action, keys, rowOf, context).able).map(
          rowOf,
        );
      return {
        asks: asksFirst(action, place, given, over),
        confirm: confirmOf(action, given, over),
      };
    },
    form(id) {
      const form = find(id).form;
      if (!form) return null;
      return Object.entries(form).map(([name, field]) => ({
        name,
        label: field.label,
        input: field.options ? 'select' : (field.input ?? 'text'),
        options: field.options ?? null,
        required: field.required !== false,
      }));
    },
    async formFor(id, keys, input, options = {}) {
      const action = find(id);
      const form = action.form;
      if (!form) return null;
      const targetRows = keys.map(rowOf);
      const now = clock();
      const signal = options.signal ?? new AbortController().signal;
      const given = pressed(action, input);
      return Promise.all(
        Object.entries(form).map(
          async ([name, field]): Promise<HarnessField> => {
            const resolved = field.optionsFor
              ? await field.optionsFor(targetRows, {
                  now,
                  input: given,
                  signal,
                })
              : undefined;
            const optionsList = resolved ?? field.options ?? null;
            return {
              name,
              label: field.label,
              input: optionsList !== null ? 'select' : (field.input ?? 'text'),
              options: optionsList,
              required: field.required !== false,
            };
          },
        ),
      );
    },
    choice: id => choiceOf(find(id))?.options ?? null,
    missing: (id, input) => {
      const action = find(id);
      return missingInput(action, pressed(action, input));
    },
    changesAt: key =>
      nextChange(rules, key === undefined ? rows : [rowOf(key)], clock()),
    run: (id, key, input, options = {}) => {
      const action = find(id);
      return runOne(action, byKey.get(key), pressed(action, input), clock(), {
        signal: options.signal ?? new AbortController().signal,
      });
    },
  };
}
