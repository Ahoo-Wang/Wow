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

import { useCallback, useMemo, useState } from 'react';
import type {
  DataViewDefinition,
  FieldDefinition,
  FieldOption,
  RecordKey,
} from '../model/index.js';
import type { RecordRow } from '../record/index.js';
import {
  type ActionInputError,
  actionState,
  askedOver,
  asksFirst,
  choiceOf,
  confirmOf,
  initialInput,
  invalidInput,
  isActionInputError,
  missingInput,
  offeredAt,
  refusalsByReason,
  runOne,
  splitFor,
  type ActionConfirm,
  type ActionInput,
  type ActionPlace,
  type RecordAction,
  type RecordActions,
  type RefusalGroup,
} from '../runtime/actions.js';
import {
  useActionRunner,
  type ActionFailureContext,
  type ActionRunner,
  type BulkRun,
  type BulkSelection,
  type KeyedActionRunner,
} from './actionRunner.js';
import type { RuntimeEnvironment } from '../runtime/environment.js';
import { actionsOver } from '../runtime/actionNeeds.js';
import { actionValueOf } from './actionValue.js';
import {
  useActionFieldOptions,
  type PendingFieldOptions,
} from './actionFieldOptions.js';
import {
  answerValues,
  namesOf,
  pressedRowOf,
  rowsHeld,
  useNewestRecords,
  type RowOf,
} from './pressedRecords.js';
import { useInputWriters } from './readerInput.js';
import { SYSTEM_CLOCK, useAskedAt, useRulesClock } from './rulesClock.js';

/** What of a record table the actions read and act on. @experimental */
export interface RecordActionTable {
  rows: readonly RecordRow[];
  selection: readonly RecordKey[];
  selectedRows: readonly RecordRow[];
  select(keys: readonly RecordKey[]): void;
  refresh(): void;
  /**
   * The field a reader names a row by (`RecordCapability.rowName`), which
   * the dialog and the outcome line say a record as; its key where absent.
   */
  rowName?: string;
}

/** @experimental */
export interface RecordActionsOptions {
  /** The declared actions (`actions()`); none leaves only the runner. */
  actions?: RecordActions;
  table: RecordActionTable;
  /**
   * What reading the view again after a command means here: the table's
   * own by default; a board's record panel reads the whole board again.
   */
  refresh?(): void;
  /**
   * Records shown beyond the table's page — the record detail's, opened by
   * a link — whose actions are drawn and whose availability can change on
   * its own as well.
   */
  also?: readonly RecordRow[];
  /** How many records are in flight at once; a handful by default. */
  concurrency?: number;
  /**
   * Whose clock (`now`) the rules are asked at: the engine's
   * (`runtime.environment`), so a pinned environment pins the actions too.
   * The current time when left out. A different object is a different
   * clock, read at once.
   */
  environment?: Pick<RuntimeEnvironment, 'now'>;
  /**
   * Told of what a command threw on a record, as it was thrown — not of an
   * action's own refusal, nor of an abort (`ActionRunnerOptions.onError`).
   * Also told when an `ActionFormField.optionsFor` resolver fails (`operation`:
   * `<action id>.optionsFor.<field>`, `key`: the first target record).
   */
  onError?(error: unknown, context: ActionFailureContext): void;
  /**
   * The view the records are read from (`actionsOver`): an action that
   * `needs` a field is refused, with the reason, where the view's definition
   * as it reads now masks that field or never hands it out. Without it the
   * actions are taken as declared.
   */
  runtime?: { readonly definition: DataViewDefinition } | null;
}

/** One action as a record's row, menu or detail draws it. @experimental */
export interface RowActionView {
  action: RecordAction;
  available: boolean;
  /** Why not, as the host wrote it (a key stays a key); `null` when able. */
  reason: string | null;
  /**
   * A choice's options, each with whether this record takes it — the value
   * it already holds is refused by the host's rule and not offered again.
   * `null` for an action that is not a choice.
   */
  choices: readonly { option: FieldOption; available: boolean }[] | null;
}

/** One action as the selection's bar draws it. @experimental */
export interface BulkActionView {
  action: RecordAction;
  /** How many records are picked: what the primary action's button counts. */
  count: number;
  /**
   * How many of them take it now, before any input — 「催发货 2/4 条」; the
   * dialog says which do not and why.
   */
  able: number;
  /**
   * Why none of them takes it, the commonest reason as the host wrote it;
   * `null` while one does.
   */
  reason: string | null;
  /** A choice's options, or `null`. */
  choices: readonly FieldOption[] | null;
}

/** An action pressed and waiting on the reader: its question, its form. @experimental */
export interface PendingAction {
  action: RecordAction;
  place: ActionPlace;
  /** What it runs over: the record, or the selection. */
  keys: readonly RecordKey[];
  input: ActionInput;
  /** The declared question for this input, or `null` for the engine's own. */
  confirm: ActionConfirm | null;
  /** Whether it has a form to fill (a choice is filled by its option). */
  form: boolean;
  /** The records that take it now. */
  able: readonly RecordKey[];
  /** The ones that will not be sent, by reason, the commonest first. */
  refused: readonly RefusalGroup[];
  /** Required fields still blank, by name. */
  missing: readonly string[];
  /**
   * Fields whose value their `check` refuses, by name, with why — and,
   * on a form that came back, those the source refused while they keep the
   * value it was sent.
   */
  invalid: Readonly<Record<string, string>>;
  /** The option a choice picked, as the words `{value}` is said with. */
  value: string | null;
  /**
   * Set on a form that came back because the source refused what was typed
   * (`ActionInputError`): its `reason` where it named none of the form's
   * fields, said above them, else `null`, the reasons standing under the
   * fields it named (`invalid`).
   */
  returned?: { reason: string | null };
  /**
   * What each record is called, where the definition names rows
   * (`RecordCapability.rowName`); the key where absent.
   */
  names?: ReadonlyMap<RecordKey, string>;
  /**
   * Resolution state of form fields declaring `optionsFor`, keyed by field
   * name. Absent when no field on the form uses `optionsFor`.
   */
  fieldOptions?: Readonly<Record<string, PendingFieldOptions>>;
  /** The fields the reader changed through `setInput`, not `fillInput`. */
  edited?: readonly string[];
}

/**
 * The declared actions of one record surface (host-integration.md 5): what
 * each record and the selection are offered, the press that asks first or
 * runs, the question or form waiting on the reader, and the one runner every
 * command on the surface goes through — a few at a time, its progress, its
 * stop, its outcome, the refresh after.
 *
 * Availability is asked at the engine's clock, which moves on by itself when
 * a record's rule says it will change (`changesAt`): the host keeps no timer. @experimental
 */
export interface RecordActionsController extends Pick<
  ActionRunner,
  'running' | 'outcome' | 'stop' | 'dismiss'
> {
  /**
   * The moment the rules are asked at, moved on when a record's rule says it
   * changes.
   */
  now: Date;
  /** A command is running: nothing else starts until it settles. */
  busy: boolean;
  /** The actions offered on a record at `row` or `detail`, hidden ones left out. */
  forRow(row: RecordRow, place: 'row' | 'detail'): readonly RowActionView[];
  /** The actions offered on the selection, left out where hidden on all of it. */
  forSelection(): readonly BulkActionView[];
  /**
   * Presses an action: on `row`, at `row` or `detail`; on the selection at
   * `bulk`. With a question or a form it waits (`pending`), otherwise it
   * runs. A choice's option comes as the input. `row` is the record as the
   * reader saw it, whole: the action's `run` is handed that very object.
   */
  start(
    id: string,
    place: ActionPlace,
    row?: RecordRow,
    input?: ActionInput,
  ): void;
  pending: PendingAction | null;
  /** The reader's own entry into a field: the field counts as `edited`. */
  setInput(name: string, value: unknown): void;
  /** Fills a field the reader has not edited (an assistant's prefill). */
  fillInput?(name: string, value: unknown): void;
  /** Re-runs `optionsFor` for a form field whose dynamic options failed to load. */
  retryOptions?(name: string): void;
  /** Picks only the records that take it — 「只选能做的」. */
  onlyAble(): void;
  /** Runs what is pending; the refused are reported, not sent. */
  confirm(): void;
  cancel(): void;
  /** Runs a host's own command (a slot's) on this surface's runner. */
  runCommand(selection: BulkSelection, command: BulkRun): void;
}

interface Pressed {
  action: RecordAction;
  place: ActionPlace;
  keys: readonly RecordKey[];
  input: ActionInput;
  /**
   * The records as they were pressed: what the dialog is over and what `run`
   * is handed, whatever the view has read of them since.
   */
  rows: readonly RecordRow[];
  /** What the source refused of the input this form was sent with. */
  returned?: Returned;
  /** The fields the reader changed through `setInput`, first changed first. */
  edited?: readonly string[];
}

/** A form handed back: the source's refusal of the input it was sent. */
interface Returned {
  reason: string;
  /** The form's fields it named, with why. */
  fields: Readonly<Record<string, string>>;
  /** The input it refused, which a field's reason holds for. */
  input: ActionInput;
}

const NO_ROWS: readonly RecordRow[] = [];

/**
 * The form a run hands back: the records whose input the source refused,
 * in the order they were pressed, and why — the first refusal's reason, and
 * each field of the form any of them named. Nothing where none was, or
 * where the action draws no form to come back to (a choice).
 */
function handBack(
  pressed: Pressed,
  refusals: ReadonlyMap<RecordKey, ActionInputError>,
): Pressed | null {
  const { action, keys, rows, input } = pressed;
  const [first] = refusals.values();
  if (!first || !action.form || choiceOf(action)) return null;
  const fields: Record<string, string> = {};
  for (const refusal of refusals.values())
    for (const [name, reason] of Object.entries(refusal.fields))
      if (name in action.form && !(name in fields)) fields[name] = reason;
  return {
    ...pressed,
    keys: keys.filter(key => refusals.has(key)),
    rows: rows.filter(row => refusals.has(row.key)),
    returned: { reason: first.reason, fields, input },
  };
}

/** The fields the source refused that still hold the value it was sent. */
function stillRefused(
  returned: Returned | undefined,
  input: ActionInput,
): Record<string, string> {
  const refused: Record<string, string> = {};
  if (!returned) return refused;
  for (const [name, reason] of Object.entries(returned.fields))
    if (Object.is(input[name], returned.input[name])) refused[name] = reason;
  return refused;
}

/**
 * What a record and the selection are offered at the moment the rules are
 * asked at: each record's actions with whether it takes them and why not,
 * a choice's options each asked with its value; the selection's, counted
 * by how many take them.
 */
function useActionViews(
  actions: RecordActions | undefined,
  now: Date,
  selection: readonly RecordKey[],
  selectedRows: readonly RecordRow[],
  rowOf: (key: RecordKey) => RecordRow | undefined,
): Pick<RecordActionsController, 'forRow' | 'forSelection'> {
  const forRow = useCallback(
    (row: RecordRow, place: 'row' | 'detail'): RowActionView[] =>
      offeredAt(actions, place).flatMap(action => {
        const state = actionState(action, row, { now });
        if (state.hidden) return [];
        const choice = choiceOf(action);
        return [
          {
            action,
            available: state.available,
            reason: state.reason,
            choices: choice
              ? choice.options.map(option => ({
                  option,
                  available:
                    state.available &&
                    actionState(action, row, {
                      now,
                      input: { [choice.name]: option.value },
                    }).available,
                }))
              : null,
          },
        ];
      }),
    [actions, now],
  );

  const forSelection = useCallback(
    (): BulkActionView[] =>
      offeredAt(actions, 'bulk')
        .filter(
          action =>
            // Keys whose record is not in hand are shown the action, and
            // refused in the dialog with why.
            selectedRows.length < selection.length ||
            selectedRows.some(row => !actionState(action, row, { now }).hidden),
        )
        .map(action => {
          const split = splitFor(action, selection, rowOf, { now });
          return {
            action,
            count: selection.length,
            able: split.able.length,
            reason:
              split.able.length === 0
                ? (refusalsByReason(split.refused)[0]?.reason ?? null)
                : null,
            choices: choiceOf(action)?.options ?? null,
          };
        }),
    [actions, selectedRows, selection, rowOf, now],
  );
  return { forRow, forSelection };
}

/** The engine's own record actions, with `KeyedActionRunner.isFor` (internal). */
export interface KeyedRecordActions
  extends RecordActionsController, Pick<KeyedActionRunner, 'isFor'> {}

/** @experimental */
export function useRecordActions(
  input: RecordActionsOptions,
): RecordActionsController {
  const { actions, runtime = null } = input;
  const rules = useMemo(
    () => actionsOver(actions, runtime),
    [actions, runtime],
  );
  return useKeyedRecordActions(rules ? { ...input, actions: rules } : input);
}

/**
 * Assembles the `PendingAction` view from a pressed action and current state:
 * over the records as they were pressed, less what the newest read refuses.
 */
function buildPendingAction(
  pressed: Pressed,
  newestOf: RowOf,
  rowName: string | undefined,
  now: Date,
  fieldOptions: Readonly<Record<string, PendingFieldOptions>> | undefined,
  fields: readonly FieldDefinition[] | undefined,
): PendingAction {
  const { action, place, keys, input, returned, edited } = pressed;
  const rowOf = pressedRowOf(pressed.rows);
  const split = splitFor(action, keys, rowOf, { now, input }, newestOf);
  const choice = choiceOf(action);
  const names = namesOf(keys, rowOf, rowName);
  return {
    action,
    place,
    keys,
    input,
    confirm: confirmOf(
      action,
      input,
      rowsHeld(askedOver(place, keys, split.able), rowOf),
    ),
    form: action.form !== undefined && choice === null,
    able: split.able,
    refused: refusalsByReason(split.refused),
    missing: missingInput(action, input),
    invalid: {
      ...stillRefused(returned, input),
      ...invalidInput(action, input),
    },
    value: actionValueOf(action, input, fieldOptions, fields),
    ...(names ? { names } : {}),
    ...(fieldOptions ? { fieldOptions } : {}),
    ...(edited ? { edited } : {}),
    ...(returned
      ? {
          returned: {
            reason:
              Object.keys(returned.fields).length > 0 ? null : returned.reason,
          },
        }
      : {}),
  };
}

/** `last` with a choice no longer among a field's options taken out. */
function withoutStale(
  last: Pressed | null,
  name: string,
  options: readonly FieldOption[],
): Pressed | null {
  const current = last?.input[name];
  if (!last || current === undefined || current === null) return last;
  if (options.some(option => Object.is(option.value, current))) return last;
  const input: Record<string, unknown> = { ...last.input };
  delete input[name];
  return { ...last, input };
}

/** `useRecordActions`, with the records its command is for. */
export function useKeyedRecordActions({
  actions,
  table,
  refresh,
  also = NO_ROWS,
  concurrency,
  onError,
  environment: clock = SYSTEM_CLOCK,
  runtime,
}: RecordActionsOptions): KeyedRecordActions {
  // What a kanban move's `{value}` names its lane by (`actionValueOf`).
  const lanes = runtime?.definition.fields;
  const runner = useActionRunner({
    ...(concurrency === undefined ? {} : { concurrency }),
    ...(onError ? { onError } : {}),
  });
  const [now, setNow] = useAskedAt(clock);
  const [pressed, setPressed] = useState<Pressed | null>(null);
  const reread = refresh ?? table.refresh;
  const { rows, selection, selectedRows, select, rowName } = table;

  // A dialog's rules are asked of the records as they were pressed as well.
  const asked = useMemo(
    () => (pressed ? [...also, ...pressed.rows] : also),
    [also, pressed],
  );
  useRulesClock(actions, rows, asked, now, clock, setNow);

  const { rowOf, newestAt, newest } = useNewestRecords(
    pressed?.rows ?? NO_ROWS,
    also,
    rows,
  );

  const targetRows = useMemo(
    () =>
      pressed ? rowsHeld(pressed.keys, pressedRowOf(pressed.rows)) : NO_ROWS,
    [pressed],
  );

  const pruneStaleSelection = useCallback(
    (name: string, options: readonly FieldOption[]) =>
      setPressed(last => withoutStale(last, name, options)),
    [],
  );

  const { fieldOptions, retryOptions } = useActionFieldOptions(
    pressed,
    targetRows,
    now,
    pruneStaleSelection,
    onError,
  );

  const busy = runner.running !== null;
  const { run } = runner;

  const execute = useCallback(
    (
      pressed: Pressed,
      /** The question as it was answered, or the one that was not asked. */
      confirm: ActionConfirm | null,
      /** The records it counted. */
      answered: readonly RecordKey[],
      resolvedOptions?: Readonly<Record<string, PendingFieldOptions>>,
    ) => {
      const { action, place, keys, input } = pressed;
      const pressedOf = pressedRowOf(pressed.rows);
      const names = namesOf(keys, pressedOf, rowName);
      const value = actionValueOf(action, input, resolvedOptions, lanes);
      const values = answerValues(confirm, answered, names, value);
      // The records whose input the source refused, which the form comes
      // back over once the run has settled — the runner's refresh.
      const refusals = new Map<RecordKey, ActionInputError>();
      run(
        {
          keys,
          // A record's own command leaves the selection as it found it.
          ...(place === 'bulk' ? { select } : {}),
          refresh: () => {
            reread();
            const back = handBack(pressed, refusals);
            if (back) setPressed(back);
          },
        },
        {
          title: confirm?.action ?? action.label,
          ...(Object.keys(values).length > 0 ? { values } : {}),
          operation: action.id,
          ...(action.timeout === undefined ? {} : { timeout: action.timeout }),
          ...(action.done === undefined ? {} : { done: action.done }),
          ...(names ? { names } : {}),
          each: async (key, options) => {
            try {
              return await runOne(
                action,
                pressedOf(key),
                input,
                clock.now(),
                options,
                newest.current(place)(key),
              );
            } catch (error) {
              if (isActionInputError(error)) refusals.set(key, error);
              throw error;
            }
          },
        },
      );
    },
    [run, select, reread, newest, rowName, clock, lanes],
  );

  const start = useCallback(
    (id: string, place: ActionPlace, row?: RecordRow, given?: ActionInput) => {
      if (busy) return;
      const action = actions?.find(each => each.id === id);
      if (!action) return;
      if (place !== 'bulk' && !row) return;
      const input = { ...initialInput(action), ...given };
      const target: Pressed = {
        action,
        place,
        keys: place === 'bulk' ? [...selection] : [row!.key],
        input,
        rows:
          place === 'bulk'
            ? [...rowsHeld(selection, rowOf), ...selectedRows]
            : [row!],
      };
      if (target.keys.length === 0) return;
      setNow(clock.now());
      if (asksFirst(action, place, input, target.rows)) setPressed(target);
      else execute(target, confirmOf(action, input, target.rows), target.keys);
    },
    [actions, busy, selection, selectedRows, rowOf, execute, clock, setNow],
  );

  const pending = useMemo<PendingAction | null>(
    () =>
      pressed
        ? buildPendingAction(
            pressed,
            newestAt(pressed.place),
            rowName,
            now,
            fieldOptions,
            lanes,
          )
        : null,
    [pressed, newestAt, rowName, now, fieldOptions, lanes],
  );

  const { forRow, forSelection } = useActionViews(
    actions,
    now,
    selection,
    selectedRows,
    rowOf,
  );

  const { setInput, fillInput } = useInputWriters(setPressed);

  const onlyAble = useCallback(() => {
    if (!pending || !pressed) return;
    const able = [...pending.able];
    if (pressed.place === 'bulk') select(able);
    setPressed({ ...pressed, keys: able });
  }, [pending, pressed, select]);

  const confirm = useCallback(() => {
    if (!pressed || !pending) return;
    const optionsBlocked = Object.values(pending.fieldOptions ?? {}).some(
      entry => entry.status === 'loading' || entry.status === 'error',
    );
    if (
      optionsBlocked ||
      pending.missing.length > 0 ||
      Object.keys(pending.invalid).length > 0 ||
      pending.able.length === 0
    )
      return;
    setPressed(null);
    execute(
      pressed,
      pending.confirm,
      askedOver(pending.place, pending.keys, pending.able),
      pending.fieldOptions,
    );
  }, [pressed, pending, execute]);

  const cancel = useCallback(() => setPressed(null), []);

  return {
    now,
    busy,
    forRow,
    forSelection,
    start,
    pending,
    setInput,
    fillInput,
    retryOptions,
    onlyAble,
    confirm,
    cancel,
    runCommand: run,
    running: runner.running,
    outcome: runner.outcome,
    stop: runner.stop,
    dismiss: runner.dismiss,
    isFor: runner.isFor,
  };
}
