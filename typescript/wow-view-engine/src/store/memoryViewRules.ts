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
 * The view store service's refusals as `MemoryViewStore` answers them
 * (internal): the checks the service makes of a view's definition id,
 * title, config and preferences before a write reaches its aggregate
 * (`ViewConfigs`, `ViewPreferences.problemOf` of `platform/view-store`), in
 * its words, each as an `INVALID` `ViewStoreError`, which panels the
 * service reads as showing a view, the refusals `WowViewStore` answers
 * itself (an id the service never issues, a call whose signal is aborted),
 * and the store's own reading of its list cursors and revisions.
 */

import {
  configBytes,
  isSystemInstanceId,
  isSystemScope,
  MAX_VIEW_CONFIG_BYTES,
  MAX_VIEW_TITLE_LENGTH,
  titleProblem,
  VIEW_KINDS,
  ViewStoreError,
  type ViewConfig,
  type ViewInstance,
  type ViewPreferences,
} from '../model/index.js';

/**
 * The longest definition id, panel reference and preferences id: the
 * service's `ViewConfigs.MAX_ID_LENGTH`, which every store indexes whole.
 */
export const MAX_VIEW_ID_LENGTH = 256;

/** The most panels a config holds: the service's `ViewConfigs.MAX_PANELS`. */
export const MAX_VIEW_PANELS = 1000;

/** The most entries a preferences' `order` or `lastTabs` holds, as the service's. */
const MAX_PREFERENCE_ENTRIES = 1000;

/** Where a panel references a saved view: the service's `ViewConfigs.PANEL_REFERENCES`. */
const PANEL_REFERENCES = ['instanceId', 'opens', 'click.instanceId'] as const;

function invalid(message: string): ViewStoreError {
  return new ViewStoreError('INVALID', message);
}

/**
 * The refusal of a call whose signal is aborted, read or write, before it
 * does anything. `WowViewStore` hands the signal to fetch, so such a call
 * never reaches the service, and answers it as it answers any request that
 * reached nothing: `UNAVAILABLE`, the outcome unknown. Its `cause` here is
 * the signal's reason; `WowViewStore`'s is what its request threw, which
 * the port does not promise. A replayed `requestId` is refused alike: it
 * was never sent.
 */
export function abortRefusal(
  signal: AbortSignal | undefined,
): ViewStoreError | undefined {
  if (signal?.aborted !== true) return undefined;
  const reason: unknown = signal.reason;
  return new ViewStoreError(
    'UNAVAILABLE',
    `The view store could not be reached: ${reasonOf(reason)}`,
    { cause: reason },
  );
}

/**
 * The refusal of an id the service never issues, which `WowViewStore`
 * answers before it sends anything, whatever the signal: one in the
 * reserved `system:` namespace (a view a host declares in code), and an
 * empty id, `.` or `..`, which a path cannot carry (#6889).
 */
export function unservedRefusal(id: string): ViewStoreError | undefined {
  return isSystemInstanceId(id) || id === '' || id === '.' || id === '..'
    ? new ViewStoreError('NOT_FOUND', `No such view: ${id}`)
    : undefined;
}

/** Why no view can be created under `id`: the namespace of system views. */
export function reservedRefusal(id: string): ViewStoreError | undefined {
  return isSystemInstanceId(id)
    ? invalid(`Reserved id namespace: ${id}`)
    : undefined;
}

/** What a refusal said — a `DOMException` is an `Error` only in some realms. */
export function reasonOf(error: unknown): string {
  if (typeof error === 'object' && error !== null) {
    const { name, message } = error as { name?: unknown; message?: unknown };
    if (typeof message === 'string')
      return typeof name === 'string' ? `${name}: ${message}` : message;
  }
  return String(error);
}

/**
 * Whether a stored panel references the saved view `id`, by any of the
 * three members the server reads (`ViewConfigs.PANEL_REFERENCES`, and
 * `DashboardPanel`): the view it shows (`instanceId`, unless the board owns
 * the view, `owned`), the view 「在工作台中打开」 opens (`opens`), and the
 * one a press opens (`click.instanceId`).
 */
export function shows(panel: unknown, id: string): boolean {
  if (typeof panel !== 'object' || panel === null) return false;
  const { instanceId, owned, opens, click } = panel as {
    instanceId?: unknown;
    owned?: unknown;
    opens?: unknown;
    click?: unknown;
  };
  if (owned === undefined && instanceId === id) return true;
  if (opens === id) return true;
  return (
    typeof click === 'object' &&
    click !== null &&
    (click as { instanceId?: unknown }).instanceId === id
  );
}

/** A definition id the service refuses (`ViewConfigs.definitionProblem`). */
export function definitionRefusal(
  definitionId: string,
): ViewStoreError | undefined {
  if (definitionId.trim() === '')
    return invalid("A view's definitionId must not be blank.");
  return definitionId.length > MAX_VIEW_ID_LENGTH
    ? invalid(
        `A view's definitionId is longer than ${MAX_VIEW_ID_LENGTH} characters.`,
      )
    : undefined;
}

/** A title the service refuses (`ViewConfigs.titleProblem`). */
export function titleRefusal(title: string): ViewStoreError | undefined {
  switch (titleProblem(title)) {
    case 'empty':
      return invalid("A view's title must not be blank.");
    case 'too-long':
      return invalid(
        `A view's title is longer than ${MAX_VIEW_TITLE_LENGTH} characters.`,
      );
    default:
      return undefined;
  }
}

/** Whether `config` is a non-null plain object whose `kind` names a view kind. */
export function isConfigObject(config: unknown): config is ViewConfig {
  if (typeof config !== 'object' || config === null || Array.isArray(config))
    return false;
  const kind: unknown = (config as { kind?: unknown }).kind;
  return (VIEW_KINDS as readonly unknown[]).includes(kind);
}

/**
 * A config the service refuses (`ViewConfigs.problemOf`): one whose `kind`
 * names no view kind, one larger than it keeps, and one whose panels it
 * cannot index (not an array of at most `MAX_VIEW_PANELS` objects, or a
 * reference that is no string of at most `MAX_VIEW_ID_LENGTH` characters).
 */
export function configRefusal(config: ViewConfig): ViewStoreError | undefined {
  if (!isConfigObject(config))
    return invalid(
      `A view's config kind must be one of [${VIEW_KINDS.join(', ')}].`,
    );
  const bytes = configBytes(config);
  if (bytes > MAX_VIEW_CONFIG_BYTES)
    return invalid(
      `A view's config is ${bytes} bytes; the limit is ${MAX_VIEW_CONFIG_BYTES}.`,
    );
  return panelsRefusal((config as { panels?: unknown }).panels);
}

function panelsRefusal(panels: unknown): ViewStoreError | undefined {
  if (panels === undefined || panels === null) return undefined;
  if (!Array.isArray(panels))
    return invalid("A view's config panels must be an array.");
  if (panels.length > MAX_VIEW_PANELS)
    return invalid(
      `A view's config holds ${panels.length} panels; the limit is ${MAX_VIEW_PANELS}.`,
    );
  for (const panel of panels as unknown[]) {
    if (typeof panel !== 'object' || panel === null || Array.isArray(panel))
      return invalid("Each of a view's config panels must be an object.");
    for (const path of PANEL_REFERENCES) {
      const refused = referenceRefusal(panel, path);
      if (refused) return refused;
    }
  }
  return undefined;
}

function referenceRefusal(
  panel: object,
  path: string,
): ViewStoreError | undefined {
  let node: unknown = panel;
  const segments = path.split('.');
  for (const [index, segment] of segments.entries()) {
    const value: unknown = (node as Record<string, unknown>)[segment];
    if (value === undefined || value === null) return undefined;
    if (index === segments.length - 1) {
      return typeof value !== 'string' || value.length > MAX_VIEW_ID_LENGTH
        ? invalid(
            `A panel's ${path} must be a string of at most ${MAX_VIEW_ID_LENGTH} characters.`,
          )
        : undefined;
    }
    if (typeof value !== 'object' || Array.isArray(value))
      return invalid(`A panel's ${segment} must be an object.`);
    node = value;
  }
  return undefined;
}

/**
 * Preferences the service refuses (`ViewPreferences.problemOf`): an id of
 * theirs that is blank or longer than it indexes, an order that repeats one,
 * or more entries than it keeps.
 */
export function preferencesRefusal(
  definitionId: string,
  preferences: ViewPreferences,
): ViewStoreError | undefined {
  const { order, defaultInstanceId, lastTabs } = preferences;
  const problem =
    idProblem('definitionId', definitionId) ??
    orderProblem(order) ??
    (defaultInstanceId === null
      ? undefined
      : idProblem('defaultInstanceId', defaultInstanceId)) ??
    lastTabsProblem(lastTabs ?? {});
  return problem === undefined
    ? undefined
    : invalid(`The preferences' ${problem}`);
}

function idProblem(name: string, id: string): string | undefined {
  if (isBlank(id)) return `${name} must not be blank.`;
  return isTooLong(id)
    ? `${name} holds an id longer than ${MAX_VIEW_ID_LENGTH} characters.`
    : undefined;
}

function orderProblem(order: readonly string[]): string | undefined {
  if (order.length > MAX_PREFERENCE_ENTRIES)
    return `order holds ${order.length} entries; the limit is ${MAX_PREFERENCE_ENTRIES}.`;
  if (order.some(isBlank)) return 'order must not hold a blank id.';
  if (order.some(isTooLong))
    return `order holds an id longer than ${MAX_VIEW_ID_LENGTH} characters.`;
  return new Set(order).size === order.length
    ? undefined
    : 'order must not hold duplicate ids.';
}

function lastTabsProblem(
  lastTabs: Readonly<Record<string, string>>,
): string | undefined {
  const keys = Object.keys(lastTabs);
  if (keys.length > MAX_PREFERENCE_ENTRIES)
    return `lastTabs holds ${keys.length} entries; the limit is ${MAX_PREFERENCE_ENTRIES}.`;
  if (keys.some(isBlank)) return 'lastTabs must not hold a blank key.';
  if (keys.some(isTooLong))
    return `lastTabs holds a key longer than ${MAX_VIEW_ID_LENGTH} characters.`;
  const values = Object.values(lastTabs);
  if (values.some(isBlank)) return 'lastTabs must not hold a blank value.';
  return values.some(isTooLong)
    ? `lastTabs holds a value longer than ${MAX_VIEW_ID_LENGTH} characters.`
    : undefined;
}

/** Whether `value` names nothing: what a caller hands in may be no string. */
function isBlank(value: unknown): boolean {
  return typeof value !== 'string' || value.trim() === '';
}

function isTooLong(value: string): boolean {
  return value.length > MAX_VIEW_ID_LENGTH;
}

/**
 * Whether `asked` sets nothing `held` does not hold already: the service
 * records no event for it (`ViewPreferences.onSet`), so its revision stays.
 */
export function samePreferences(
  held: ViewPreferences,
  asked: ViewPreferences,
): boolean {
  return (
    held.order.length === asked.order.length &&
    held.order.every((id, at) => id === asked.order[at]) &&
    held.defaultInstanceId === asked.defaultInstanceId &&
    (held.autoRun ?? null) === (asked.autoRun ?? null) &&
    sameTabs(held.lastTabs, asked.lastTabs)
  );
}

/** None and an empty record say the same: no tab is remembered. */
function sameTabs(
  held: Record<string, string> | undefined,
  asked: Record<string, string> | undefined,
): boolean {
  const before = held ?? {};
  const after = asked ?? {};
  const keys = Object.keys(before);
  return (
    keys.length === Object.keys(after).length &&
    keys.every(
      key =>
        Object.prototype.hasOwnProperty.call(after, key) &&
        before[key] === after[key],
    )
  );
}

/** System views first, then shared, then personal: the port's list order. */
export const AUDIENCE_RANK: Readonly<Record<ViewInstance['scope'], number>> = {
  system: 0,
  shared: 1,
  personal: 2,
};

/**
 * Where a list cursor says the last page ended; none for the first page. A
 * cursor this store did not issue, `<rank>:<place>`, is answered as the
 * `INVALID` refusal `WowViewStore` and the service give one (D482 ⑧).
 */
export function readCursor(
  cursor: string | null | undefined,
): { rank: number; place: number } | ViewStoreError | undefined {
  if (cursor === undefined || cursor === null) return undefined;
  const match = /^([0-2]):([1-9]\d{0,14})$/.exec(cursor);
  return match
    ? { rank: Number(match[1]), place: Number(match[2]) }
    : invalid(`Not a list cursor of this store: ${cursor}`);
}

/**
 * A revision this store counts, as it writes them: `'0'`, `'1'`, … — no
 * sign, no leading zero, a safe integer. A personal or shared view's
 * revision and a preferences revision are always one, as `WowViewStore`'s
 * are the aggregate's version (D486 ④).
 */
const COUNT = /^(0|[1-9]\d{0,14})$/;

/**
 * The revision after `current`. A count goes on counting. A stored system
 * view may hold a revision of its own, as the service's is its content's
 * hash: one this store did not write as a count (`'ops-1'`) starts the
 * count again at `'1'`, which it can never have been, so a write against
 * it still conflicts.
 */
export function nextRevision(current: string): string {
  return COUNT.test(current) ? String(Number(current) + 1) : '1';
}

/** A revision no store issued: refused as `INVALID`, malformed, not stale. */
function unissued(revision: string): ViewStoreError {
  return invalid(`Not a revision of this store: ${revision}`);
}

/**
 * The refusal of a write of `current` at `revision`. A personal or shared
 * view's revision is a count, so any other string is a request no store
 * issued (`INVALID`, carrying nothing); a stored system view's stays
 * opaque, so another string there is stale. A stale revision is
 * `CONFLICT`, carrying the view as it is.
 */
export function revisionRefusal(
  current: ViewInstance,
  revision: string,
): ViewStoreError | undefined {
  if (current.revision === revision) return undefined;
  if (!isSystemScope(current.scope) && !COUNT.test(revision))
    return unissued(revision);
  return new ViewStoreError(
    'CONFLICT',
    `View ${current.id} moved to revision ${current.revision}`,
    { instance: current },
  );
}

/** The refusal of preferences written at `revision`, when it is no count. */
export function preferencesRevisionRefusal(
  revision: string,
): ViewStoreError | undefined {
  return COUNT.test(revision) ? undefined : unissued(revision);
}

/**
 * Refuses, with a `RangeError` naming it, a seed this store could never
 * have written: a personal or shared view, or preferences, at a revision
 * that is no count, or a view whose config is not an object carrying a known
 * `kind`. A stored or configured system view keeps any revision string.
 */
export function checkSeeds(
  instances: readonly ViewInstance[],
  preferences: Readonly<Record<string, ViewPreferences>>,
): void {
  for (const instance of instances) {
    if (!isSystemScope(instance.scope) && !COUNT.test(instance.revision))
      throw new RangeError(
        `A ${instance.scope} view is seeded at a count ('0', '1', …): ${instance.id} is at ${instance.revision}.`,
      );
    if (!isConfigObject(instance.config))
      throw new RangeError(
        `A view is seeded with a config whose kind is one of [${VIEW_KINDS.join(', ')}]: ${instance.id} has an invalid config.`,
      );
  }
  for (const [definitionId, held] of Object.entries(preferences))
    if (!COUNT.test(held.revision))
      throw new RangeError(
        `Preferences are seeded at a count ('0', '1', …): those of ${definitionId} are at ${held.revision}.`,
      );
}

/** Most recent write outcomes kept per replay map for idempotent retries (#9931). */
const MAX_REPLAY_OUTCOMES = 512;

/** Records a write outcome under `requestId`, evicting the oldest entry past the cap. */
export function rememberOutcome<T>(
  map: Map<string, T>,
  requestId: string,
  outcome: T,
): void {
  map.delete(requestId);
  map.set(requestId, outcome);
  if (map.size > MAX_REPLAY_OUTCOMES) {
    const oldest = map.keys().next().value;
    if (oldest !== undefined) map.delete(oldest);
  }
}
