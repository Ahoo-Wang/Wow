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

/*
 * The server's shapes, as far as the store reads them, and their reading as
 * the port's. The server stores the engine's `ViewConfig` whole and never
 * reads its meaning, so a config comes back exactly as it was saved.
 */

import type {
  SystemViewList,
  ViewAudience as WireViewAudience,
  ViewEntry,
  ViewKind as WireViewKind,
  ViewPreferencesState,
  ViewState,
} from './generated/view-store/types.js';
import {
  ViewStoreError,
  type ViewConfig,
  type ViewInstance,
  type ViewInstanceSummary,
  type ViewKind,
  type ViewPreferences,
  type ViewScope,
} from '@ahoo-wang/wow-view-engine';
import type { ListAt } from './cursors.js';
import type { ViewRecord } from './wire.js';

/** One system view entry of `GET /view-store/system-views`. */
export type SystemView = SystemViewList['views'][number];

/**
 * Whether the server stores system view `view` (else it configures it; a
 * saved view has no source). A stored one carries the port's
 * `stored: true`, the views an `editSystem` permission may write;
 * configured and code system views carry none.
 */
export function isStored(view: SystemView | ViewEntry): boolean {
  return view.source === 'stored' && typeof view.version === 'number';
}

/**
 * One owner's preferences in one definition: the generated
 * `ViewPreferencesState`, and the aggregate version they were read at.
 */
export type PreferencesBody = Pick<
  ViewPreferencesState,
  'definitionId' | 'order' | 'defaultInstanceId' | 'autoRun' | 'lastTabs'
> & { version: number };

/** A snapshot's revision: the aggregate's version, compared as a string. */
export function revisionOf(version: number): string {
  return String(version);
}

/**
 * Maps a wire audience to the engine's scope: `'unknown'` (from a newer server)
 * degrades to `'shared'`, matching `wow-view-engine`.
 */
export function toViewScope(audience: WireViewAudience): ViewScope {
  return audience === 'personal' || audience === 'system' ? audience : 'shared';
}

/**
 * Maps a wire kind to the engine's kind: `'unknown'` (from a newer server)
 * degrades to `'analysis'`, matching `wow-view-engine`.
 */
export function toViewKind(kind: WireViewKind): ViewKind {
  return kind === 'record' || kind === 'dashboard' ? kind : 'analysis';
}

/**
 * A view read by id as the port's: a saved view's revision is its version as
 * text, a system view's its content hash, either as the server answers it.
 */
export function viewInstance(view: ViewEntry): ViewInstance {
  return {
    id: view.id,
    definitionId: view.definitionId,
    title: view.title,
    scope: toViewScope(view.scope),
    revision: view.revision,
    config: view.config as unknown as ViewConfig,
    ...(isStored(view) ? { stored: true as const } : {}),
  };
}

export function systemSummary(view: SystemView): ViewInstanceSummary {
  return {
    id: view.id,
    definitionId: view.definitionId,
    title: view.title,
    scope: 'system',
    kind: toViewKind(view.kind),
    revision: view.revision,
    ...(isStored(view) ? { stored: true as const } : {}),
  };
}

/**
 * The port's preferences. A member the server holds as `null` is one never
 * set: `defaultInstanceId` reads as `null`, and `autoRun` and `lastTabs` are
 * left out, as the port's own `emptyPreferences()` leaves them. A `lastTabs`
 * stored empty remembers no tab, and is left out alike (`preferencesInput`).
 */
export function toPreferences(body: PreferencesBody): ViewPreferences {
  return preferencesAt(
    {
      order: body.order,
      defaultInstanceId: body.defaultInstanceId ?? null,
      autoRun: body.autoRun ?? undefined,
      lastTabs: body.lastTabs ?? undefined,
    },
    body.version,
  );
}

/**
 * What a preferences write sends: everything but the revision, and no
 * `lastTabs` when it remembers no tab, as the service keeps none.
 */
export function preferencesInput(
  preferences: Omit<ViewPreferences, 'revision'>,
): Omit<ViewPreferences, 'revision'> {
  const { order, defaultInstanceId, autoRun, lastTabs } = preferences;
  return {
    order: [...order],
    defaultInstanceId: defaultInstanceId ?? null,
    ...(autoRun === undefined ? {} : { autoRun }),
    ...(Object.keys(lastTabs ?? {}).length === 0
      ? {}
      : { lastTabs: { ...lastTabs } }),
  };
}

/** `preferences` as written at `version`, in the port's shape. */
export function preferencesAt(
  preferences: Omit<ViewPreferences, 'revision'>,
  version: number,
): ViewPreferences {
  return { ...preferencesInput(preferences), revision: revisionOf(version) };
}

/**
 * Slices whole system views after `after` so an unpublish between pages hides
 * none; if that id is gone, starts from the front (`storedSummaries` drops
 * already-seen ids; #10789).
 */
export function sliceSystemViews(
  system: readonly SystemView[],
  after: string | null,
  size: number,
): { items: ViewInstanceSummary[]; next: ListAt } {
  const start =
    after === null ? 0 : system.findIndex(view => view.id === after) + 1;
  const slice = system.slice(start, start + size);
  return {
    items: slice.map(systemSummary),
    next:
      start + slice.length < system.length
        ? { audience: 'system', after: slice[slice.length - 1]!.id }
        : { audience: 'shared', cursor: null },
  };
}

/** A snapshot record as the store reads it. */
export function recordOf(record: {
  aggregateId: string;
  version: number;
  state: unknown;
}): ViewRecord {
  return {
    id: record.aggregateId,
    version: record.version,
    state: record.state as ViewState,
  };
}

/** A config as a command body holds it: free-form, the service stores it whole. */
export function bodyOf(config: ViewConfig): Record<string, unknown> {
  return config as unknown as Record<string, unknown>;
}

export function revisionKey(id: string, revision: string): string {
  return `${id}\u0000${revision}`;
}

/** Refuses a write to a system view the server or the code declares. */
export function readOnly(message: string): never {
  throw new ViewStoreError('FORBIDDEN', message);
}
