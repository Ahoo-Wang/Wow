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
  isNamedError,
  text,
  type FieldOption,
  type RecordKey,
} from '../model/index.js';
import type { RecordRow } from '../record/index.js';

/**
 * Declared actions (host-integration.md 5, D67): the host says **what** —
 * which commands a record takes, when, what a refusal says, whether to ask
 * first and what to ask for — and the engine decides **where and how**:
 * the row's inline button and its overflow menu, the selection's bar, the
 * record detail, the confirmation and the form, a selection partly able to
 * take a command, the run a few at a time with its progress, its stop and
 * its outcome, and the refresh after.
 *
 * Everything here is headless: the declarations, and the pure reading of
 * them the UI and `/testing`'s `actionHarness` share, so a host's unit test
 * asks the very rules the screen draws by.
 */

/** A record as an action is handed it: its key and its data. */
export type ActionRow = RecordRow;

/** Where a declared action is offered. */
export type ActionPlace = 'row' | 'bulk' | 'detail';

/** Every place, in order: what an action that names none is offered at. */
const ACTION_PLACES: readonly ActionPlace[] = ['row', 'bulk', 'detail'];

/** How much an action costs: `danger` draws it (and its confirmation) red. */
export type ActionTone = 'default' | 'danger';

/** What a form (or a choice) gave, by field name. */
export type ActionInput = Readonly<Record<string, unknown>>;

/**
 * What an action's rules are asked with: the time they are asked at — the
 * engine's clock, a harness's own in a test — and, where one is known, the
 * input the command would run with (a choice's option, a filled form).
 */
export interface ActionContext {
  /**
   * The moment the rules are asked at, read once, so every rule of one
   * asking sees the same time.
   */
  readonly now: Date;
  readonly input?: ActionInput;
}

/** `true`, or why not — a key (`text(…)`) or words, said where shown. */
export type Availability = true | string;

/**
 * Context passed to an action form field's `optionsFor` resolver: the clock
 * (`now`), current form input (`input`), and an `AbortSignal` that aborts when
 * the action dialog closes or the target records change.
 */
export interface ActionFormOptionsContext extends ActionContext {
  /** Aborted when the action dialog closes or its target selection changes. */
  readonly signal: AbortSignal;
}

/**
 * Resolves selectable options for an action form field against the target
 * record(s) — synchronously from the rows in hand, or asynchronously (for
 * example, loading a record's published versions directly in a list view
 * without switching into the detail view).
 *
 * Returning `undefined` falls back to the field's static `options` or typed
 * `input`; returning `[]` reports that no option is available to pick.
 */
export type ActionFieldOptionsResolver = (
  rows: readonly RecordRow[],
  context: ActionFormOptionsContext,
) =>
  | readonly FieldOption[]
  | undefined
  | Promise<readonly FieldOption[] | undefined>;

/**
 * One field of an action's form, drawn by the condition editor's own value
 * controls: a list of options, a number, a yes/no or a line of text.
 */
export interface ActionFormField {
  label: string;
  /** Options to pick one of; the field is then a choice. */
  options?: readonly FieldOption[];
  /**
   * Per-record options resolved when the form opens — synchronously from the
   * target row(s) or asynchronously (for example, selecting a target version
   * directly from a list view). Returning `undefined` falls back to `options`
   * or `input`; returning `[]` shows that no option is available.
   */
  optionsFor?: ActionFieldOptionsResolver;
  /** Without options: what is typed. `text` by default. */
  input?: 'text' | 'number' | 'boolean';
  /** Whether the command can run without it; `true` by default. */
  required?: boolean;
  /** What the form opens with. */
  initial?: string | number | boolean;
  /**
   * `true` when a value given can be sent, else why not — a key or words,
   * said under the field once an answer is pressed, which then stays unsent
   * (a blank field is `required`'s, never asked here). For what the
   * command's service would refuse anyway — a negative count, a duration it
   * cannot read — said before the dialog closes rather than after.
   */
  check?(value: unknown): Availability;
}

/** An action's form, by field name: what `run` receives as its input. */
export type ActionForm = Readonly<Record<string, ActionFormField>>;

/**
 * The question an action asks before it runs. Words are keys or text;
 * `{count}` is how many records it is for (with a `-one` form where a
 * language says one apart), `{value}` the option a choice picked, and any
 * other `{name}` what `values` holds for it.
 */
export interface ActionConfirm {
  title: string;
  body?: string;
  /**
   * Words of the question's own, by name: what the records it was asked over
   * say, which no key can (`{where}` in 'Skip {count} entries of {where}?').
   * Each is words or a key, said first; what is neither text nor a number is
   * left out, its `{name}` staying as written. Where the engine has a `{count}`,
   * `{value}` or `{record}` of its own, that one is said.
   */
  values?: Readonly<Record<string, string>>;
  /**
   * The confirming button, and the run's name on the outcome line; the
   * action's label by default.
   */
  action?: string;
  /** The action's tone by default. */
  tone?: ActionTone;
  /**
   * `always` (the default): one record asks too. `bulk`: only a selection
   * asks — a command safe for one record that the reader should count
   * before it goes to many. A selection always asks either way.
   */
  ask?: 'always' | 'bulk';
}

/** One declared command on a record. */
export interface RecordAction {
  /** Unique among the actions of one binding. */
  readonly id: string;
  readonly label: string;
  /** The one a reader presses most: a button in the row, not in the menu. */
  readonly primary?: boolean;
  readonly tone?: ActionTone;
  /** Where it is offered; every place by default. */
  readonly on?: readonly ActionPlace[];
  /**
   * Whether this record does not show the action at all — the reader may
   * not do it — as against `available`, which shows it disabled with why.
   */
  hidden?(row: RecordRow, context: ActionContext): boolean;
  /**
   * `true` when the record takes the command now, else why not. Asked with
   * the input where one is known, so a choice can refuse one option (the
   * value the record already holds) and offer the rest.
   */
  available?(row: RecordRow, context: ActionContext): Availability;
  /**
   * The fields of a record `run` sends as they are: its target's id, its
   * tenant. Where the source masks one or never hands it out, the record does
   * not say which target it names, and the action is refused with that reason.
   */
  readonly needs?: readonly string[];
  /**
   * When `available` next changes on its own — a prepared execution becomes
   * preparable once it times out — as the moment it changes; nothing when
   * only a new state changes it. The engine asks again then, so the host
   * keeps no timer.
   */
  changesAt?(row: RecordRow, context: ActionContext): Date | null | undefined;
  /**
   * Ask first; a function of the input and the records, where the words
   * depend on them. Its words are said with `{count}` (how many records),
   * `{value}` (a choice's option), `{record}` (the record's key, when it is
   * one record) and the question's own `values`.
   *
   * `rows` are the records the question counts, as they were pressed: over a
   * selection the ones that take the action, or all of them while none does;
   * a record the view does not hold is counted and not among them.
   * The engine always hands them; they are optional for a caller of the
   * host's own that has none.
   */
  readonly confirm?:
    | ActionConfirm
    | ((input: ActionInput, rows?: readonly RecordRow[]) => ActionConfirm);
  /**
   * What the command needs besides the record. A form of one field with
   * options is a choice: its options are offered in the menu, and the one
   * picked is the input.
   */
  readonly form?: ActionForm;
  /**
   * What the outcome line says of a record the command was done for, in
   * place of 「已完成」/"done" — a key or words, said with `{count}` (how
   * many, with a `-one` form) and `{record}` (the key, when it is one). For
   * a command whose `run` resolves once it is *requested* rather than
   * carried out — sent on to the service that runs it — "done" says more
   * than happened: `'{count} sent to the owning service'`.
   */
  readonly done?: string;
  /**
   * The record field this command sets, for a kanban laid out by it (D83):
   * a card dropped on another lane of that field runs the command with the
   * lane's value as its input, `{ [moves]: value }`. `available` is asked
   * with that input, so a rule can refuse one stage (a won deal does not go
   * back to a lead) and the lane it refuses is shut while the card is
   * dragged. Give it a form of that one field with the stages as options
   * and the card's menu offers the same move as a choice — the keyboard's
   * and a screen reader's way to move a card.
   */
  readonly moves?: string;
  /**
   * Sends the command for one record. It resolves once the read model
   * reflects it — a Wow command waits for `CommandStage.SNAPSHOT` (or the
   * stage the host's projection needs) — because the engine reads the view
   * again right after, and a refresh that ran ahead of the command would
   * show the old state. It throws when the command was refused; what it
   * throws is read for the source's own reason.
   *
   * A command is a write, so make it idempotent — a request id or an
   * idempotency key the service deduplicates by: a `run` that times out or
   * loses the network after sending has an outcome nobody knows, and the
   * reader, told to check, may press again.
   *
   * `row` is the record as it was pressed, also when the view has read it
   * again while the dialog was open: a version it carries is the one the
   * reader answered for.
   *
   * `options.signal` aborts when the engine stops waiting — past `timeout`,
   * or when the reader stops the run — so a command not yet sent can be
   * cancelled; one already sent has the outcome the server gives it.
   */
  run(
    row: RecordRow,
    input: ActionInput,
    options: { signal: AbortSignal },
  ): Promise<unknown>;
  /**
   * How long one record's `run` is waited for, in milliseconds. Past it the
   * engine stops waiting and reports the record's outcome as unknown — it
   * may have taken the command — rather than holding the surface busy.
   * No deadline by default.
   */
  readonly timeout?: number;
}

/** A binding's declared actions, as `actions()` hands them back. */
export type RecordActions = readonly RecordAction[];

/**
 * A binding's actions, checked: every one has an id no other has, a label
 * and a `run`. A mistake here is the host's code, so it throws at once.
 */
export function actions(list: readonly RecordAction[]): RecordActions {
  const ids = new Set<string>();
  for (const action of list) {
    if (typeof action.id !== 'string' || action.id === '')
      throw new Error('An action needs an id.');
    if (ids.has(action.id))
      throw new Error(`Two actions share the id "${action.id}".`);
    if (typeof action.run !== 'function')
      throw new Error(`Action "${action.id}" has no run.`);
    // A move's input is the field it sets; a form asking for anything else
    // would leave a drop's command short of what it needs.
    if (
      action.moves !== undefined &&
      action.form !== undefined &&
      (Object.keys(action.form).length !== 1 || !(action.moves in action.form))
    )
      throw new Error(
        `Action "${action.id}" moves ${action.moves}, so its form is that one field.`,
      );
    ids.add(action.id);
  }
  return Object.freeze([...list]);
}

/**
 * The command that moves a record to another lane of `field`, the
 * first declared with `moves: field`; `undefined` when none does, and the
 * kanban's cards then stay where they are.
 */
export function moveActionFor(
  list: RecordActions | undefined,
  field: string | undefined,
): RecordAction | undefined {
  if (field === undefined) return undefined;
  return list?.find(action => action.moves === field);
}

/** What a move runs with: the lane's value under the field it sets. */
export function moveInput(
  action: RecordAction,
  value: string | number,
): ActionInput {
  return action.moves === undefined ? {} : { [action.moves]: value };
}

/** The actions offered at `place`, in the order declared. */
export function offeredAt(
  list: RecordActions | undefined,
  place: ActionPlace,
): RecordAction[] {
  return (list ?? []).filter(action =>
    (action.on ?? ACTION_PLACES).includes(place),
  );
}

/** Why a record the engine does not hold is not sent: it is not on screen. */
const UNSEEN = text('label.action.unseen');
/** Why a record the action is hidden on is not sent. */
const NOT_OFFERED = text('label.action.not-offered');
/** What a refusal without words of the host's own says. */
export const UNAVAILABLE = text('label.action.unavailable');
/** What a failure whose error carries no words says. */
export const FAILED = text('label.action.failed');
/** Why a record's outcome is unknown: its `run` outlasted the action's `timeout`. */
export const TIMED_OUT = text('label.action.timed-out');
/** Why a record's outcome is unknown: the reader stopped waiting for it. */
export const ABANDONED = text('label.action.abandoned');

/** One action on one record: hidden, or available, or refused and why. */
export interface ActionState {
  hidden: boolean;
  available: boolean;
  /** Why not, as the host said it; `null` while it is available. */
  reason: string | null;
}

/**
 * What one action says about one record now. A rule that throws is the
 * host's bug, and it refuses rather than offering a command nobody checked.
 */
export function actionState(
  action: RecordAction,
  row: RecordRow,
  context: ActionContext,
): ActionState {
  try {
    if (action.hidden?.(row, context) === true)
      return { hidden: true, available: false, reason: NOT_OFFERED };
    const said: unknown = action.available?.(row, context) ?? true;
    if (said === true) return { hidden: false, available: true, reason: null };
    return {
      hidden: false,
      available: false,
      reason: typeof said === 'string' && said !== '' ? said : UNAVAILABLE,
    };
  } catch {
    return { hidden: false, available: false, reason: UNAVAILABLE };
  }
}

/** A form that is one field of options: offered as its options. */
export interface ActionChoice {
  name: string;
  field: ActionFormField;
  options: readonly FieldOption[];
}

/** The choice an action's form is, or `null` for a form to fill (or none). */
export function choiceOf(action: RecordAction): ActionChoice | null {
  const entries = Object.entries(action.form ?? {});
  if (entries.length !== 1) return null;
  const [name, field] = entries[0];
  if (field.optionsFor) return null;
  const options = field.options;
  return options && options.length > 0 ? { name, field, options } : null;
}

/** What a form opens with: each field's `initial`, where it has one. */
export function initialInput(action: RecordAction): ActionInput {
  const input: Record<string, unknown> = {};
  for (const [name, field] of Object.entries(action.form ?? {}))
    if (field.initial !== undefined) input[name] = field.initial;
  return input;
}

/** Whether a value says nothing yet. */
function blank(value: unknown): boolean {
  return (
    value === undefined ||
    value === null ||
    (typeof value === 'string' && value.trim() === '') ||
    (typeof value === 'number' && !Number.isFinite(value)) ||
    (Array.isArray(value) && value.length === 0)
  );
}

/** The required fields `input` leaves blank, by name, in the form's order. */
export function missingInput(
  action: RecordAction,
  input: ActionInput,
): string[] {
  return Object.entries(action.form ?? {})
    .filter(([name, field]) => field.required !== false && blank(input[name]))
    .map(([name]) => name);
}

/**
 * The fields whose given value their `check` refuses, by name, with why, in
 * the form's order. A blank field is left to `missingInput`; a `check` that
 * throws is the host's bug, and refuses nothing.
 */
export function invalidInput(
  action: RecordAction,
  input: ActionInput,
): Record<string, string> {
  const invalid: Record<string, string> = {};
  for (const [name, field] of Object.entries(action.form ?? {})) {
    if (!field.check || blank(input[name])) continue;
    let said: Availability = true;
    try {
      said = field.check(input[name]);
    } catch {
      // The host's code: the service keeps the last word.
    }
    if (said !== true) invalid[name] = said;
  }
  return invalid;
}

/**
 * A question whose `values` are words, whatever the host's code put there —
 * a column read as text that holds `null` — so every place that says it says
 * the same, and none is taken down by it.
 */
function worded(asked: ActionConfirm): ActionConfirm {
  if (asked.values === undefined) return asked;
  const values: Record<string, string> = {};
  for (const [name, value] of Object.entries(
    (asked.values ?? {}) as Readonly<Record<string, unknown>>,
  ))
    if (
      typeof value === 'string' ||
      typeof value === 'number' ||
      typeof value === 'bigint'
    )
      values[name] = String(value);
  return { ...asked, values };
}

/**
 * The question an action asks with this input over these records, or `null`.
 * A question the host computes and that throws is the host's bug: the action
 * is asked by its name rather than sent unasked or taking the surface down.
 */
export function confirmOf(
  action: RecordAction,
  input: ActionInput,
  rows?: readonly RecordRow[],
): ActionConfirm | null {
  const confirm = action.confirm;
  if (!confirm) return null;
  if (typeof confirm !== 'function') return worded(confirm);
  try {
    const asked: unknown = confirm(input, rows);
    if (
      typeof asked === 'object' &&
      asked !== null &&
      typeof (asked as ActionConfirm).title === 'string'
    )
      return worded(asked as ActionConfirm);
  } catch {
    // Asked by name, below.
  }
  return { title: action.label };
}

/**
 * Whether pressing the action at `place` opens a dialog before anything is
 * sent: a selection always does (how many, and which will not take it), a
 * form to fill does, and a record's own press does where the action asks
 * first. A choice's option is its input, so a choice alone asks nothing.
 */
export function asksFirst(
  action: RecordAction,
  place: ActionPlace,
  input: ActionInput,
  rows?: readonly RecordRow[],
): boolean {
  if (place === 'bulk') return true;
  if (action.form && !choiceOf(action)) return true;
  const confirm = confirmOf(action, input, rows);
  return confirm !== null && confirm.ask !== 'bulk';
}

/** One record the command will not be sent to, and why. */
export interface ActionRefusal {
  key: RecordKey;
  reason: string;
}

/** A selection split by what one action says of each record. */
export interface ActionSplit {
  /** The records that take it, in the order given. */
  able: RecordKey[];
  refused: ActionRefusal[];
}

/**
 * What one action says of a record a press names: asked of the record as it
 * was pressed, which is the one `run` is handed, and of the newest read of
 * it where the view holds another since. Either refuses it.
 */
function pressedState(
  action: RecordAction,
  row: RecordRow,
  newest: RecordRow | undefined,
  context: ActionContext,
): ActionState {
  // The newest read's reason where both refuse: it is the one that holds now.
  if (newest !== undefined && newest !== row) {
    const state = actionState(action, newest, context);
    if (!state.available) return state;
  }
  return actionState(action, row, context);
}

/**
 * `keys` split by whether each takes the action now — a record the engine
 * does not hold is refused (`UNSEEN`), since its state is not known and
 * `run` is handed the record. Where `rowOf` gives the records as they were
 * pressed, `newestOf` gives what the view has read of them since, and a
 * record either of the two refuses is refused.
 */
export function splitFor(
  action: RecordAction,
  keys: readonly RecordKey[],
  rowOf: (key: RecordKey) => RecordRow | undefined,
  context: ActionContext,
  newestOf: (key: RecordKey) => RecordRow | undefined = () => undefined,
): ActionSplit {
  const able: RecordKey[] = [];
  const refused: ActionRefusal[] = [];
  for (const key of keys) {
    const row = rowOf(key);
    if (!row) {
      refused.push({ key, reason: UNSEEN });
      continue;
    }
    const state = pressedState(action, row, newestOf(key), context);
    if (state.available) able.push(key);
    else refused.push({ key, reason: state.reason ?? UNAVAILABLE });
  }
  return { able, refused };
}

/**
 * The records a question is asked over, which its `{count}` counts: over a
 * selection the ones that take the action, or all of them while none does;
 * at a record, that record.
 */
export function askedOver(
  place: ActionPlace,
  keys: readonly RecordKey[],
  able: readonly RecordKey[],
): readonly RecordKey[] {
  return place === 'bulk' && able.length > 0 ? able : keys;
}

/** The refused, by reason, the commonest first; ties keep their order. */
export interface RefusalGroup {
  reason: string;
  keys: RecordKey[];
}

export function refusalsByReason(
  refused: readonly ActionRefusal[],
): RefusalGroup[] {
  const groups = new Map<string, RecordKey[]>();
  for (const { key, reason } of refused) {
    const keys = groups.get(reason);
    if (keys) keys.push(key);
    else groups.set(reason, [key]);
  }
  return [...groups]
    .map(([reason, keys]) => ({ reason, keys }))
    .sort((left, right) => right.keys.length - left.keys.length);
}

/**
 * The soonest time after `now` any of `rows` changes its availability on
 * its own (`changesAt`), or `null` when none will.
 */
export function nextChange(
  list: RecordActions | undefined,
  rows: readonly RecordRow[],
  now: Date,
): Date | null {
  let soonest: number | null = null;
  for (const action of list ?? []) {
    if (!action.changesAt) continue;
    for (const row of rows) {
      let at: unknown;
      try {
        at = action.changesAt(row, { now });
      } catch {
        at = null;
      }
      // Anything but a valid moment ahead is no change: a rule that answers
      // the past, an invalid date or another type is not asked again.
      const time = at instanceof Date ? at.getTime() : NaN;
      if (Number.isFinite(time) && time > now.getTime())
        soonest = soonest === null ? time : Math.min(soonest, time);
    }
  }
  return soonest === null ? null : new Date(soonest);
}

/**
 * A record the engine did not send the command to, because the action
 * refused it when it came to its turn. It carries the reason as the host
 * gave it (a key stays a key), where a thrown error is read for the
 * source's words.
 */
export class ActionRefusedError extends Error {
  readonly reason: string;
  constructor(reason: string) {
    super(reason);
    this.name = 'ActionRefusedError';
    this.reason = reason;
  }
}

/**
 * What an action's `run` throws when the source refused what the form gave
 * — a value it cannot read, a number past its range — rather than the
 * record. The form comes back over the records it was refused for, with
 * what was typed: each field `fields` names marked with its reason, which
 * holds while the field keeps the value refused, and `reason` said above
 * the fields where it names none of them. Any other failure closes the
 * form and is said on the outcome line.
 */
export class ActionInputError extends Error {
  /** The source's reason, in its own words. */
  readonly reason: string;
  /** Why each field it names was refused, by the form's field name. */
  readonly fields: Readonly<Record<string, string>>;
  constructor(reason: string, fields: Readonly<Record<string, string>> = {}) {
    super(reason);
    this.name = 'ActionInputError';
    this.reason = reason;
    this.fields = { ...fields };
  }
}

/**
 * By name and shape, as every guard of the engine's errors
 * (`isViewStoreError`): an `ActionInputError` a host's action throws from
 * another copy of this package, or one it builds itself, is the same
 * refusal of the form.
 */
export function isActionInputError(error: unknown): error is ActionInputError {
  if (!isNamedError(error, 'ActionInputError')) return false;
  const { reason, fields } = error as { reason?: unknown; fields?: unknown };
  return (
    typeof reason === 'string' &&
    typeof fields === 'object' &&
    fields !== null &&
    Object.values(fields).every(value => typeof value === 'string')
  );
}

/**
 * Sends one record the command as the engine does: asked again at the
 * moment it goes (the state may have changed since it was picked), and
 * refused with the reason rather than sent where it no longer takes it. `row`
 * is the record as it was pressed, the one `run` is handed; `newest` is what
 * the view has read of it since, asked as well but never sent in its place.
 */
export async function runOne(
  action: RecordAction,
  row: RecordRow | undefined,
  input: ActionInput,
  now: Date,
  options: { signal: AbortSignal },
  newest?: RecordRow,
): Promise<unknown> {
  if (!row) throw new ActionRefusedError(UNSEEN);
  const state = pressedState(action, row, newest, { now, input });
  if (!state.available)
    throw new ActionRefusedError(state.reason ?? UNAVAILABLE);
  return action.run(row, input, options);
}
