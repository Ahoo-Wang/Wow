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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import {
  isNamedError,
  type TextResolver,
  type ViewAudience,
  type ViewInstanceSummary,
  type ViewScope,
} from '../model/index.js';
import type { ViewEngine } from '../runtime/index.js';
import type {
  DashboardSurfaceBinding,
  SurfaceRegistrationEntry,
} from './types.js';
import { validateAudienceArg } from './manageViewExec.js';
import { stableFingerprint } from './snapshots.js';
import { resolveText } from './text.js';
import {
  manageViewWords,
  type ManageViewPromptFacts,
  type ToolLocale,
} from './titles.js';

/** A saved view as a `view_manage` confirmation shows it and binds it. */
interface ShownView {
  readonly id: string;
  readonly title: string;
  readonly scope: ViewScope;
  readonly definitionId: string;
  readonly revision: string;
}

/**
 * Everything a `view_manage` call does, resolved from its arguments and the
 * engine before the user is asked: the confirmation shows it, its snapshot
 * binds it, and `execute` runs it ({@link boundArguments}) only if it is
 * still the same.
 */
export interface ManageEffect {
  readonly action: string;
  /** The surface the action reads, or `null` when it reads none. */
  readonly targetId: string | null;
  /** The surface's runtime, its saved revision and its draft, for an action that saves it. */
  readonly runtime?: {
    readonly id: string;
    readonly title: string;
    readonly definitionId: string;
    readonly scope: ViewScope;
    /** The saved view it shows, or `null` for one not saved yet. */
    readonly savedId: string | null;
    readonly revision: string | null;
    readonly draft: string;
  };
  /** The saved view the action acts on (`null`: `set_default` clears the default). */
  readonly view?: ShownView | null;
  readonly newTitle?: string;
  readonly audience?: ViewAudience;
  readonly board?: ShownView;
  readonly panel?: { readonly id: string; readonly title: string };
  readonly definition?: { readonly id: string; readonly title: string };
  readonly write?: {
    readonly id: string;
    readonly action: string;
    readonly kind: string;
    readonly viewId: string | null;
  };
  readonly resolution?: string;
}

/** Why a `view_manage` call cannot be carried out, as its error says it. */
export interface ManageRefusal {
  readonly ok: false;
  readonly code: string;
  readonly message: string;
  readonly hint: string;
}

type Resolved<T> = { readonly ok: true; readonly value: T } | ManageRefusal;

const SURFACE_HINT =
  'Mount/focus a view surface or pass a valid targetId from view_inspect.';
const INSTANCE_HINT =
  'Call view_inspect(include: ["views"]) to list saved view IDs, then pass instanceId.';

function refusal(code: string, message: string, hint: string): ManageRefusal {
  return { ok: false, code, message, hint };
}

function stringArg(args: ToolJsonObject, key: string): string | undefined {
  const value = args[key];
  return typeof value === 'string' && value !== '' ? value : undefined;
}

function titleArg(args: ToolJsonObject): string {
  return typeof args.title === 'string' ? args.title.trim() : '';
}

function shown(
  summary: Pick<
    ViewInstanceSummary,
    'id' | 'title' | 'scope' | 'definitionId' | 'revision'
  >,
): ShownView {
  return {
    id: summary.id,
    title: summary.title,
    scope: summary.scope,
    definitionId: summary.definitionId,
    revision: summary.revision,
  };
}

/** The saved view `id` as the engine would write to it, or why it cannot be read. */
async function readView(
  engine: ViewEngine,
  id: string,
  signal: AbortSignal,
): Promise<Resolved<ShownView>> {
  try {
    return { ok: true, value: shown(await engine.instance(id, { signal })) };
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    const missing = isNamedError(error, 'ViewStoreError')
      ? (error as { code?: unknown }).code === 'NOT_FOUND'
      : false;
    return refusal(
      missing ? 'not_found' : 'failed',
      `Saved view "${id}" could not be read: ${message}`,
      INSTANCE_HINT,
    );
  }
}

function surfaceRuntime(entry: SurfaceRegistrationEntry) {
  const runtime = entry.binding.runtime;
  const snap = runtime.getSnapshot();
  return {
    id: runtime.id,
    title: snap.title,
    definitionId: runtime.definition.id,
    scope: snap.scope,
    savedId: snap.saved?.id ?? null,
    revision: snap.saved?.revision ?? null,
    draft: stableFingerprint(snap.draft),
  };
}

function audienceOf(args: ToolJsonObject): Resolved<ViewAudience> {
  const checked = validateAudienceArg(args.audience);
  return checked.ok
    ? { ok: true, value: checked.audience }
    : refusal(
        'invalid_arguments',
        checked.reason,
        'Pass audience "personal" or "shared".',
      );
}

function requireTitle(args: ToolJsonObject, action: string): Resolved<string> {
  const title = titleArg(args);
  return title !== ''
    ? { ok: true, value: title }
    : refusal(
        'invalid_arguments',
        `${action} requires a non-empty title.`,
        `Pass a non-empty title (e.g. view_manage(action: "${action}", title: "My View")).`,
      );
}

/** The saved view an id-addressed action acts on: `instanceId`, else the surface's saved view. */
async function addressedView(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  args: ToolJsonObject,
  action: string,
  signal: AbortSignal,
): Promise<Resolved<ShownView>> {
  const id =
    stringArg(args, 'instanceId') ??
    entry?.binding.runtime.getSnapshot().saved?.id;
  if (id === undefined) {
    return refusal(
      'invalid_arguments',
      `${action} requires instanceId.`,
      INSTANCE_HINT,
    );
  }
  return readView(engine, id, signal);
}

function panelOf(
  binding: DashboardSurfaceBinding,
  panelId: string,
): Resolved<{ readonly id: string; readonly title: string }> {
  const panel = binding.runtime
    .getSnapshot()
    .draft.panels.find(found => found.id === panelId);
  if (!panel) {
    return refusal(
      'not_found',
      `Panel "${panelId}" was not found on the dashboard.`,
      'Inspect dashboard panels via view_inspect(include: ["panels"]) to find the panelId.',
    );
  }
  return { ok: true, value: { id: panel.id, title: panel.title ?? '' } };
}

/** The pending write a `resolve_conflict` call settles: the one of the view it targets. */
function targetedWrite(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  args: ToolJsonObject,
): Resolved<NonNullable<ManageEffect['write']>> {
  const instanceId = stringArg(args, 'instanceId');
  const runtimeWrite = entry?.binding.runtime.getSnapshot().write ?? null;
  const candidates = [...engine.pendingWrites().entries()].filter(
    ([id, state]) =>
      instanceId !== undefined
        ? 'id' in state.payload && state.payload.id === instanceId
        : entry !== null
          ? runtimeWrite !== null && id === runtimeWrite.requestId
          : true,
  );
  if (candidates.length !== 1) {
    return candidates.length === 0
      ? refusal(
          'not_found',
          'The targeted view has no pending write to resolve.',
          'There is no pending conflict on this view; use action: "save" to persist normal view changes.',
        )
      : refusal(
          'ambiguous',
          `${candidates.length} pending writes match; resolve_conflict settles one view's write.`,
          'Pass the targetId of the surface whose write is pending, or the instanceId of the view it writes.',
        );
  }
  const [id, state] = candidates[0];
  return {
    ok: true,
    value: {
      id,
      action: state.payload.action,
      kind: state.kind,
      viewId: 'id' in state.payload ? state.payload.id : null,
    },
  };
}

const RESOLUTIONS = new Set(['reload', 'overwrite', 'retry', 'abandon']);

function needSurface(
  entry: SurfaceRegistrationEntry | null,
  action: string,
): Resolved<SurfaceRegistrationEntry> {
  return entry
    ? { ok: true, value: entry }
    : refusal(
        'not_found',
        `${action} requires an active view surface.`,
        SURFACE_HINT,
      );
}

/**
 * Resolves what a `view_manage` call would do: the views it reads from the
 * engine, the arguments that change its effect, the surface state it saves.
 */
export async function resolveManageEffect(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  args: ToolJsonObject,
  signal: AbortSignal,
): Promise<
  { readonly ok: true; readonly effect: ManageEffect } | ManageRefusal
> {
  const action = typeof args.action === 'string' ? args.action : '';
  const base = { action, targetId: entry?.targetId ?? null };
  const done = (more: Omit<ManageEffect, 'action' | 'targetId'>) => ({
    ok: true as const,
    effect: { ...base, ...more },
  });

  switch (action) {
    case 'save': {
      const surface = needSurface(entry, action);
      if (!surface.ok) return surface;
      const saved = surface.value.binding.runtime.getSnapshot().saved;
      return done({
        runtime: surfaceRuntime(surface.value),
        view: saved ? shown(saved) : null,
      });
    }
    case 'save_as': {
      const surface = needSurface(entry, action);
      if (!surface.ok) return surface;
      const title = requireTitle(args, action);
      if (!title.ok) return title;
      const audience = audienceOf(args);
      if (!audience.ok) return audience;
      return done({
        runtime: surfaceRuntime(surface.value),
        newTitle: title.value,
        audience: audience.value,
      });
    }
    case 'rename': {
      const view = await addressedView(engine, entry, args, action, signal);
      if (!view.ok) return view;
      const title = requireTitle(args, action);
      if (!title.ok) return title;
      return done({ view: view.value, newTitle: title.value });
    }
    case 'duplicate': {
      const audience = audienceOf(args);
      if (!audience.ok) return audience;
      const panelId = stringArg(args, 'panelId');
      if (entry?.binding.kind === 'dashboard' && panelId !== undefined) {
        const panel = panelOf(entry.binding, panelId);
        if (!panel.ok) return panel;
        return done({
          runtime: surfaceRuntime(entry),
          panel: panel.value,
          newTitle: titleArg(args),
          audience: audience.value,
        });
      }
      const id = stringArg(args, 'instanceId');
      if (id === undefined) {
        return refusal(
          'invalid_arguments',
          'duplicate requires instanceId (or dashboard panelId).',
          'Pass instanceId of a saved view (from view_inspect(include: ["views"])), or pass panelId when targeting a dashboard.',
        );
      }
      const view = await readView(engine, id, signal);
      if (!view.ok) return view;
      const title = titleArg(args);
      return done({
        view: view.value,
        newTitle: title !== '' ? title : `${view.value.title} (Copy)`,
        audience: audience.value,
      });
    }
    case 'change_audience': {
      const audience = audienceOf(args);
      if (!audience.ok) return audience;
      const view = await addressedView(engine, entry, args, action, signal);
      if (!view.ok) return view;
      return done({ view: view.value, audience: audience.value });
    }
    case 'publish_as_system':
    case 'delete': {
      const view =
        action === 'delete' && stringArg(args, 'instanceId') === undefined
          ? refusal(
              'invalid_arguments',
              'delete requires instanceId.',
              INSTANCE_HINT,
            )
          : await addressedView(engine, entry, args, action, signal);
      if (!view.ok) return view;
      return done({ view: view.value });
    }
    case 'set_default': {
      const definitionId =
        stringArg(args, 'definitionId') ?? entry?.binding.runtime.definition.id;
      const definition =
        definitionId === undefined
          ? undefined
          : engine.definitions.get(definitionId);
      if (!definition) {
        return refusal(
          definitionId === undefined ? 'invalid_arguments' : 'not_found',
          definitionId === undefined
            ? 'set_default requires definitionId.'
            : `View definition "${definitionId}" is not registered.`,
          'Pass definitionId (discoverable via catalog_discover or view_inspect) or target an active view surface.',
        );
      }
      const id = stringArg(args, 'instanceId');
      const view = id === undefined ? null : await readView(engine, id, signal);
      if (view !== null && !view.ok) return view;
      return done({
        definition: { id: definition.id, title: definition.title },
        view: view === null ? null : view.value,
      });
    }
    case 'add_to_dashboard': {
      const boardId =
        stringArg(args, 'dashboardId') ?? stringArg(args, 'boardId');
      const id =
        stringArg(args, 'instanceId') ??
        entry?.binding.runtime.getSnapshot().saved?.id;
      if (boardId === undefined || id === undefined) {
        return refusal(
          'invalid_arguments',
          'add_to_dashboard requires dashboardId and instanceId.',
          'Pass both dashboardId (target dashboard ID) and instanceId (saved view ID from view_inspect).',
        );
      }
      const board = await readView(engine, boardId, signal);
      if (!board.ok) return board;
      const view = await readView(engine, id, signal);
      if (!view.ok) return view;
      return done({ board: board.value, view: view.value });
    }
    case 'save_owned_view': {
      if (entry?.binding.kind !== 'dashboard') {
        return refusal(
          'kind_mismatch',
          'save_owned_view requires an active dashboard surface.',
          'Target an active dashboard surface via targetId (discoverable with view_inspect) to save an owned panel view.',
        );
      }
      const panelId = stringArg(args, 'panelId');
      const title = titleArg(args);
      if (panelId === undefined || title === '') {
        return refusal(
          'invalid_arguments',
          'save_owned_view requires panelId and title.',
          'Inspect dashboard panels via view_inspect(include: ["panels"]) to find the owned panelId, then pass panelId and a non-empty title.',
        );
      }
      const panel = panelOf(entry.binding, panelId);
      if (!panel.ok) return panel;
      const audience = audienceOf(args);
      if (!audience.ok) return audience;
      return done({
        runtime: surfaceRuntime(entry),
        panel: panel.value,
        newTitle: title,
        audience: audience.value,
      });
    }
    case 'resolve_conflict': {
      const resolution =
        typeof args.conflictResolution === 'string'
          ? args.conflictResolution
          : '';
      if (!RESOLUTIONS.has(resolution)) {
        return refusal(
          'invalid_arguments',
          'resolve_conflict requires conflictResolution ("reload" | "overwrite" | "retry" | "abandon").',
          'Pass conflictResolution as one of: "reload", "overwrite", "retry", or "abandon".',
        );
      }
      const write = targetedWrite(engine, entry, args);
      if (!write.ok) return write;
      return done({ write: write.value, resolution });
    }
    default:
      return refusal(
        'invalid_arguments',
        `Unsupported view_manage action "${action}".`,
        'Use one of: save, save_as, rename, duplicate, change_audience, publish_as_system, set_default, add_to_dashboard, save_owned_view, delete, resolve_conflict.',
      );
  }
}

/** The arguments {@link executeManageAction} runs with: those of the effect the user confirmed. */
export function boundArguments(effect: ManageEffect): ToolJsonObject {
  const out: Record<string, string> = { action: effect.action };
  if (effect.view) out.instanceId = effect.view.id;
  if (effect.board) out.dashboardId = effect.board.id;
  if (effect.panel) out.panelId = effect.panel.id;
  if (effect.definition) out.definitionId = effect.definition.id;
  if (effect.newTitle !== undefined) out.title = effect.newTitle;
  if (effect.audience !== undefined) out.audience = effect.audience;
  if (effect.write) out.writeId = effect.write.id;
  if (effect.resolution !== undefined)
    out.conflictResolution = effect.resolution;
  return out;
}

/** Whether the effect is one a prompt marks destructive. */
function isDanger(effect: ManageEffect): boolean {
  switch (effect.action) {
    case 'delete':
    case 'publish_as_system':
    case 'change_audience':
      return true;
    case 'resolve_conflict':
      return effect.resolution !== 'retry';
    default:
      return effect.audience === 'shared';
  }
}

/** The facts a confirmation shows of `effect`, in the user's words. */
export function promptFacts(
  effect: ManageEffect,
  resolver: TextResolver,
  locale: ToolLocale,
): ManageViewPromptFacts {
  const words = manageViewWords(locale);
  const say = (text: string) => resolveText(text, resolver);
  const named = (view: { readonly title: string; readonly id: string }) =>
    `${say(view.title)} (${view.id})`;
  const runtime = effect.runtime;
  const view =
    effect.view !== undefined && effect.view !== null
      ? named(effect.view)
      : runtime
        ? `${say(runtime.title)} (${runtime.savedId ?? words.unsaved})`
        : undefined;
  const scope = effect.view?.scope ?? effect.runtime?.scope;
  return {
    action: effect.action,
    ...(effect.action === 'set_default'
      ? {
          defaultView:
            effect.view === null || effect.view === undefined
              ? words.cleared
              : named(effect.view),
        }
      : view !== undefined
        ? { view }
        : {}),
    ...(scope !== undefined && effect.action !== 'set_default'
      ? { audience: words.audience(scope) }
      : {}),
    ...(effect.definition ? { definition: named(effect.definition) } : {}),
    ...(effect.panel ? { panel: named(effect.panel) } : {}),
    ...(effect.newTitle !== undefined ? { newTitle: effect.newTitle } : {}),
    ...(effect.audience !== undefined
      ? { newAudience: words.audience(effect.audience) }
      : {}),
    ...(effect.board ? { dashboard: named(effect.board) } : {}),
    ...(effect.write
      ? {
          pendingWrite: `${effect.write.action} (${effect.write.kind})${effect.write.viewId === null ? '' : ` — ${effect.write.viewId}`}`,
        }
      : {}),
    ...(effect.resolution !== undefined
      ? { resolution: effect.resolution }
      : {}),
    danger: isDanger(effect),
  };
}
