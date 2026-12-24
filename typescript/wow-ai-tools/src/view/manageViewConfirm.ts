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

import type { ToolJsonObject } from '../core/contract.js';
import { isViewPanel } from '@ahoo-wang/wow-view-engine/spi';
import { isNamedError } from '@ahoo-wang/wow-view-engine/spi';
import {
  isSystemInstanceId,
  type ViewAudience,
  type ViewInstanceSummary,
  type ViewScope,
} from '@ahoo-wang/wow-view-engine';
import type { ViewConfig, ViewEngine } from '@ahoo-wang/wow-view-engine';
import type {
  DashboardSurfaceBinding,
  SurfaceRegistrationEntry,
  ToolHostContext,
} from './types.js';
import {
  audienceOf,
  idArg,
  INSTANCE_HINT,
  refusal,
  stringArg,
  titleOf,
  type ManageRefusal,
  type Resolved,
} from './manageViewArgs.js';
import { stableFingerprint } from '../core/snapshots.js';
import { firstSaveTitle } from './manageViewExec.js';
import { shownWrite, type ShownWrite } from './manageViewWrite.js';
import { listedTitleWithheld, safeViewTitle } from './withheldTitles.js';
import { resolveText } from './text.js';
import { unknownDefinition } from './unknownDefinition.js';

export interface ShownPanel {
  readonly id: string;
  readonly title: string;
  readonly definitionId?: string;
}

/** A saved view as a `view_manage` confirmation shows it and binds it. */
export interface ShownView {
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
  readonly panel?: ShownPanel;
  readonly definition?: { readonly id: string; readonly title: string };
  readonly write?: ShownWrite;
  readonly resolution?: string;
}

const SURFACE_HINT =
  'Mount/focus a view surface or pass a valid targetId from view_inspect.';

/**
 * The saved view a confirmation names: its title as the assistant may read
 * it, its definition's where the title repeats a value the view's own
 * conditions (`config`) hold on a withheld field, or where none is at hand
 * (`listedTitleWithheld`).
 */
function shown(
  summary: Pick<
    ViewInstanceSummary,
    'id' | 'title' | 'scope' | 'definitionId' | 'revision'
  >,
  engine: ViewEngine,
  config: ViewConfig | undefined,
): ShownView {
  const definition = engine.definitions.get(summary.definitionId);
  const withheld =
    definition !== undefined &&
    listedTitleWithheld(
      resolveText(summary.title, undefined, undefined, engine),
      config,
      definition,
    );
  return {
    id: summary.id,
    // Judged as words, passed on as written: a text key stays a key, for
    // the reader's own words to say.
    title: withheld ? (definition.title as string) : summary.title,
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
  current = false,
): Promise<Resolved<ShownView>> {
  try {
    const found = await engine.instance(id, { signal });
    const declared = isSystemInstanceId(id);
    // The config the title is judged by: the definition's for a declared
    // view, the store's for a saved one (none where it cannot be read).
    const stored = declared
      ? undefined
      : current
        ? await engine.store.get(id, { signal })
        : await engine.store.get(id, { signal }).catch(() => undefined);
    const view = shown(
      found,
      engine,
      declared
        ? declaredConfig(engine, found.definitionId, id)
        : stored?.config,
    );
    // A write that reads the store itself (a publish, a copy) acts on what
    // the store holds now: shown from an older read, it is refused.
    if (current && stored) {
      if (stored.revision !== view.revision) {
        return refusal(
          'conflict',
          `Saved view "${id}" changed in the store since it was read here.`,
          'Call view_inspect(include: ["views"]) to read it again, then retry.',
        );
      }
    }
    return { ok: true, value: view };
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
  const title =
    entry.binding.kind === 'dashboard'
      ? snap.title
      : safeViewTitle(entry.binding.runtime, entry.binding.engine);
  return {
    id: runtime.id,
    title,
    definitionId: runtime.definition.id,
    scope: snap.scope,
    savedId: snap.saved?.id ?? null,
    revision: snap.saved?.revision ?? null,
    draft: stableFingerprint(snap.draft),
  };
}

/** The saved view an id-addressed action acts on: `instanceId`, else the surface's saved view. */
async function addressedView(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  args: ToolJsonObject,
  action: string,
  signal: AbortSignal,
  current = false,
): Promise<Resolved<ShownView>> {
  const given = idArg(args, 'instanceId');
  if (!given.ok) return given;
  const id = given.value ?? entry?.binding.runtime.getSnapshot().saved?.id;
  if (id === undefined) {
    return refusal(
      'invalid_arguments',
      `${action} requires instanceId.`,
      INSTANCE_HINT,
    );
  }
  return readView(engine, id, signal, current);
}

function panelOf(
  binding: DashboardSurfaceBinding,
  panelId: string,
): Resolved<ShownPanel> {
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
  const definitionId =
    (isViewPanel(panel) ? panel.owned?.definitionId : undefined) ??
    binding.runtime.panelRuntime(panelId)?.definition.id;
  return {
    ok: true,
    value: {
      id: panel.id,
      title: panel.title ?? '',
      ...(definitionId !== undefined ? { definitionId } : {}),
    },
  };
}

/** The saved view a board panel shows, as a copy of the panel copies it (`copyPanelView`). */
function panelView(
  binding: DashboardSurfaceBinding,
  panelId: string,
): Resolved<ShownView> {
  const panel = binding.runtime
    .getSnapshot()
    .draft.panels.find(found => found.id === panelId);
  const saved = binding.runtime.panelRuntime(panelId)?.getSnapshot().saved;
  return isViewPanel(panel) &&
    panel.owned === undefined &&
    saved?.id === panel.instanceId
    ? { ok: true, value: shown(saved, binding.engine, saved.config) }
    : refusal(
        'refused',
        `Panel "${panelId}" does not show a saved view to copy.`,
        'Copy a panel that shows a saved view, or save a panel the board owns with action: "save_owned_view".',
      );
}

/** The pending write a `resolve_conflict` call settles: the one it names, else the one of the view it targets. */
function targetedWrite(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  args: ToolJsonObject,
): Resolved<ShownWrite> {
  const given = idArg(args, 'instanceId');
  if (!given.ok) return given;
  const instanceId = given.value;
  const writeId = idArg(args, 'writeId');
  if (!writeId.ok) return writeId;
  const runtimeWrite = entry?.binding.runtime.getSnapshot().write ?? null;
  const candidates = [...engine.pendingWrites().entries()].filter(
    ([id, state]) =>
      writeId.value !== undefined
        ? id === writeId.value
        : instanceId !== undefined
          ? 'id' in state.payload && state.payload.id === instanceId
          : entry !== null
            ? runtimeWrite !== null && id === runtimeWrite.requestId
            : true,
  );
  if (writeId.value !== undefined && candidates.length === 0)
    return refusal(
      'not_found',
      `No write is pending under "${writeId.value}": it was sent again or given up meanwhile, or this page never sent it.`,
      'Look with view_inspect(include: ["views"]) at what the view holds now; make the change again only if it does not show, since that is a new write.',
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
  return { ok: true, value: shownWrite(id, state) };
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

type EffectParts = Omit<ManageEffect, 'action' | 'targetId'>;

/** What `duplicate` does: a copy of a saved view, or of what a board panel shows. */
/** The config a declared view `id` of `definitionId` holds. */
function declaredConfig(
  engine: ViewEngine,
  definitionId: string,
  id: string,
): ViewConfig | undefined {
  const definition = engine.definitions.get(definitionId);
  return (definition?.views ?? []).find(
    view => `system:${definitionId}:${view.id}` === id,
  )?.config;
}

/** The title a copy of `view` is offered under: its judged title, as written, " (Copy)". */
function copyOf(view: ShownView): string {
  return `${view.title} (Copy)`;
}

async function duplicateEffect(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  args: ToolJsonObject,
  signal: AbortSignal,
): Promise<Resolved<EffectParts>> {
  const action = 'duplicate';
  const ok = (value: EffectParts) => ({ ok: true as const, value });
  const audience = audienceOf(args);
  if (!audience.ok) return audience;
  const title = titleOf(args, action, false);
  if (!title.ok) return title;
  const panelId = stringArg(args, 'panelId');
  if (entry?.binding.kind === 'dashboard' && panelId !== undefined) {
    const panel = panelOf(entry.binding, panelId);
    if (!panel.ok) return panel;
    const view = panelView(entry.binding, panelId);
    if (!view.ok) return view;
    return ok({
      runtime: surfaceRuntime(entry),
      panel: panel.value,
      view: view.value,
      newTitle: title.value || copyOf(view.value),
      audience: audience.value,
    });
  }
  const given = idArg(args, 'instanceId');
  if (!given.ok) return given;
  if (given.value === undefined) {
    return refusal(
      'invalid_arguments',
      'duplicate requires instanceId (or dashboard panelId).',
      'Pass instanceId of a saved view (from view_inspect(include: ["views"])), or pass panelId when targeting a dashboard.',
    );
  }
  const view = await readView(engine, given.value, signal, true);
  if (!view.ok) return view;
  return ok({
    view: view.value,
    newTitle: title.value || copyOf(view.value),
    audience: audience.value,
  });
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
  host: ToolHostContext,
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
      const named = firstSaveTitle(surface.value);
      return done({
        runtime: surfaceRuntime(surface.value),
        view: saved
          ? shown(saved, surface.value.binding.engine, saved.config)
          : null,
        ...(named === undefined ? {} : { newTitle: named }),
      });
    }
    case 'save_as': {
      const surface = needSurface(entry, action);
      if (!surface.ok) return surface;
      const title = titleOf(args, action, true);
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
      const title = titleOf(args, action, true);
      if (!title.ok) return title;
      return done({ view: view.value, newTitle: title.value });
    }
    case 'duplicate': {
      const more = await duplicateEffect(engine, entry, args, signal);
      return more.ok ? done(more.value) : more;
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
        action === 'delete' && args.instanceId === undefined
          ? refusal(
              'invalid_arguments',
              'delete requires instanceId.',
              INSTANCE_HINT,
            )
          : await addressedView(
              engine,
              entry,
              args,
              action,
              signal,
              action === 'publish_as_system',
            );
      if (!view.ok) return view;
      return done({ view: view.value });
    }
    case 'set_default': {
      const definitionId =
        stringArg(args, 'definitionId') ?? entry?.binding.runtime.definition.id;
      const hint =
        'Pass definitionId (discoverable via catalog_discover or view_inspect) or target an active view surface.';
      if (definitionId === undefined)
        return refusal(
          'invalid_arguments',
          'set_default requires definitionId.',
          hint,
        );
      const definition = engine.definitions.get(definitionId);
      if (!definition)
        return unknownDefinition(
          host,
          definitionId,
          `View definition "${definitionId}" is not registered.`,
          { hint },
        );
      const given = idArg(args, 'instanceId');
      if (!given.ok) return given;
      const id = given.value;
      const view = id === undefined ? null : await readView(engine, id, signal);
      if (view !== null && !view.ok) return view;
      return done({
        definition: { id: definition.id, title: definition.title },
        view: view === null ? null : view.value,
      });
    }
    case 'add_to_dashboard': {
      const dashboardId = stringArg(args, 'dashboardId');
      const given = idArg(args, 'instanceId');
      if (!given.ok) return given;
      const id = given.value ?? entry?.binding.runtime.getSnapshot().saved?.id;
      if (dashboardId === undefined || id === undefined) {
        return refusal(
          'invalid_arguments',
          'add_to_dashboard requires dashboardId and instanceId.',
          'Pass both dashboardId (target dashboard ID) and instanceId (saved view ID from view_inspect).',
        );
      }
      const board = await readView(engine, dashboardId, signal);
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
      const title = titleOf(args, action, false);
      if (!title.ok) return title;
      if (panelId === undefined || title.value === '') {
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
        newTitle: title.value,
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
      // The view the write is to, as it is stored now, when it still is.
      const view =
        write.value.viewId === null
          ? null
          : await readView(engine, write.value.viewId, signal);
      // A view gone from the store is shown as gone; one that could not be
      // read now is not guessed at: its audience decides the gate.
      if (view !== null && !view.ok && view.code !== 'not_found') return view;
      return done({
        write: write.value,
        ...(view?.ok === true ? { view: view.value } : {}),
        resolution,
      });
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
