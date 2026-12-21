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
import type { ViewAudience, ViewScope } from '@ahoo-wang/wow-view-engine';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { sameCaller } from '@ahoo-wang/wow-view-engine/spi';
import type { WriteHandle } from '@ahoo-wang/wow-view-engine';
import type { SurfaceRegistrationEntry, ViewManagePolicy } from './types.js';
import {
  formatUnknownArg,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';
import { listedTitleWithheld, safeViewTitle } from './withheldTitles.js';

/** Supported `view_manage` action names. */
export const VIEW_MANAGE_ACTIONS = [
  'save',
  'save_as',
  'rename',
  'duplicate',
  'change_audience',
  'publish_as_system',
  'set_default',
  'add_to_dashboard',
  'save_owned_view',
  'delete',
  'resolve_conflict',
] as const;

/** Lists audiences enabled by `viewManagePolicy`. */
export function allowedAudiencesOf(
  policy: ViewManagePolicy,
): readonly ViewAudience[] {
  const allowed: ViewAudience[] = [];
  if (policy.allowSavePersonal !== false) allowed.push('personal');
  if (policy.allowSaveShared === true) allowed.push('shared');
  return allowed;
}

/** Validates an optional `audience` argument for `view_manage`. */
export function validateAudienceArg(
  rawAudience: unknown,
):
  | { readonly ok: true; readonly audience: ViewAudience }
  | { readonly ok: false; readonly reason: string } {
  if (rawAudience === undefined) return { ok: true, audience: 'personal' };
  if (rawAudience === 'personal' || rawAudience === 'shared') {
    return { ok: true, audience: rawAudience };
  }
  if (rawAudience === 'system') {
    return {
      ok: false,
      reason:
        'audience="system" is not allowed on this action; use audience "personal" or "shared", or action "publish_as_system".',
    };
  }
  return {
    ok: false,
    reason: `Invalid audience "${formatUnknownArg(rawAudience)}"; expected "personal" or "shared".`,
  };
}

/** Builds an actionable 1-step hint for a `view_manage` precheck denial. */
export function hintForManagePrecheckDenial(
  action: string,
  reason: string,
  policy: ViewManagePolicy,
): string {
  const allowedAudiences = allowedAudiencesOf(policy);
  const allowPersonal = allowedAudiences.includes('personal');
  const allowShared = allowedAudiences.includes('shared');
  const allowSystem = policy.allowPublishSystem === true;

  if (reason.includes('save_as')) {
    const audienceArg = allowPersonal
      ? ', audience: "personal"'
      : allowShared
        ? ', audience: "shared"'
        : '';
    return `Call view_manage(action: "save_as", title: "<new title>"${audienceArg}) to save a copy instead.`;
  }
  if (
    reason.includes('audience="system"') ||
    reason.includes('Invalid audience')
  ) {
    const parts: string[] = [];
    if (allowedAudiences.length > 0) {
      parts.push(
        `Retry with audience: "${allowedAudiences[0]}" (allowed audiences: ${allowedAudiences.join(', ')}).`,
      );
    }
    if (allowSystem) {
      parts.push('To publish a system view, use action: "publish_as_system".');
    }
    return (
      parts.join(' ') ||
      'No view audiences are enabled by viewManagePolicy; do not retry and inform the user.'
    );
  }
  if (reason.includes('allowSaveShared')) {
    if (allowPersonal) {
      return action === 'save'
        ? 'Saving shared views is disabled by policy (do not retry action: "save" on a shared view). Call view_manage(action: "save_as", title: "<new title>", audience: "personal") instead (allowed audiences: personal).'
        : 'Shared views are disabled by policy (do not retry with audience: "shared"). Retry with audience: "personal" instead (allowed audiences: personal).';
    }
    return `Action "${action}" is blocked by viewManagePolicy.allowSaveShared; do not retry and inform the user.`;
  }
  if (
    reason.includes('allowPublishSystem') ||
    reason.includes('Saving stored system views')
  ) {
    if (allowedAudiences.length > 0) {
      return `System view writes are disabled by policy (do not retry as system). Call view_manage(action: "save_as", title: "<new title>", audience: "${allowedAudiences[0]}") instead (allowed audiences: ${allowedAudiences.join(', ')}).`;
    }
    return `Action "${action}" is blocked by policy; do not retry and inform the user.`;
  }
  if (reason.includes('allowSavePersonal') && allowShared) {
    return action === 'save'
      ? 'Saving personal views is disabled by policy (do not retry action: "save" on a personal view). Retry with action: "save_as" and audience: "shared" (allowed audiences: shared).'
      : 'Personal views are disabled by policy (do not retry with audience: "personal"). Retry with audience: "shared" instead (allowed audiences: shared).';
  }
  if (reason.includes('requires instanceId')) {
    return 'Call view_inspect(include: ["views"]) to list saved view IDs, then pass instanceId.';
  }
  if (reason.includes('Unsupported view_manage action')) {
    return `Use one of the supported actions: ${VIEW_MANAGE_ACTIONS.join(', ')}.`;
  }
  if (reason.includes('requires an active view surface')) {
    return 'Mount/focus a view surface or pass a valid targetId from view_inspect.';
  }
  if (reason.includes('No ViewEngine')) {
    return 'Register a ViewEngine in host context or mount a view surface before calling view_manage.';
  }
  return `Action "${action}" is blocked by policy or permissions; do not retry the same call and inform the user.`;
}

function resolveDashboardId(args: ToolJsonObject): string | undefined {
  if (typeof args.dashboardId === 'string' && args.dashboardId) {
    return args.dashboardId;
  }
  if (typeof args.boardId === 'string' && args.boardId) {
    return args.boardId;
  }
  return undefined;
}

/**
 * Returns the sanitized title to save an unsaved view under when its in-memory
 * title may include a withheld group value; `undefined` when the existing
 * title is safe or the view is already saved.
 */
export function firstSaveTitle(
  entry: SurfaceRegistrationEntry,
): string | undefined {
  if (entry.binding.kind === 'dashboard') return undefined;
  const { runtime } = entry.binding;
  const snap = runtime.getSnapshot();
  if (snap.saved !== null) return undefined;
  const title = safeViewTitle(runtime, entry.binding.engine);
  return title === snap.title ? undefined : title;
}

async function executeSaveAndCopyActions(
  action: string,
  args: ToolJsonObject,
  entry: SurfaceRegistrationEntry | undefined,
  engine: ViewEngine,
  signal: AbortSignal,
): Promise<ToolJsonObject | null> {
  if (action === 'save') {
    if (!entry) {
      return toolError('not_found', 'No active view surface.', {
        hint: 'Mount/focus a view surface or pass a valid targetId from view_inspect.',
      });
    }
    const safeTitle = firstSaveTitle(entry);
    const { runtime } = entry.binding;
    const saved =
      safeTitle !== undefined
        ? await engine.saveAs(runtime, {
            title: safeTitle,
            scope: runtime.getSnapshot().scope,
          })
        : await engine.save(runtime);
    return toToolJsonObject({
      ok: true,
      action,
      instanceId: saved.id,
      title:
        entry.binding.kind === 'dashboard'
          ? saved.title
          : (safeTitle ?? safeViewTitle(entry.binding.runtime, engine)),
      scope: saved.scope,
      revision: saved.revision,
    });
  }

  if (action === 'save_as') {
    if (!entry) {
      return toolError('not_found', 'No active view surface.', {
        hint: 'Mount/focus a view surface or pass a valid targetId from view_inspect.',
      });
    }
    const title = typeof args.title === 'string' ? args.title.trim() : '';
    if (!title) {
      return toolError(
        'invalid_arguments',
        'save_as requires a non-empty title.',
        {
          hint: 'Pass a non-empty title (e.g. view_manage(action: "save_as", title: "My View", audience: "personal")).',
        },
      );
    }
    const scope: ViewScope = args.audience === 'shared' ? 'shared' : 'personal';
    const saved = await engine.saveAs(entry.binding.runtime, {
      title,
      scope,
    });
    return toToolJsonObject({
      ok: true,
      action,
      instanceId: saved.id,
      title: saved.title,
      scope: saved.scope,
      revision: saved.revision,
    });
  }

  if (action === 'rename') {
    const instanceId =
      (typeof args.instanceId === 'string' ? args.instanceId : undefined) ??
      entry?.binding.runtime.getSnapshot().saved?.id;
    const title = typeof args.title === 'string' ? args.title.trim() : '';
    if (!instanceId || !title) {
      return toolError(
        'invalid_arguments',
        'rename requires instanceId and title.',
        {
          hint: 'Pass both instanceId (from view_inspect(include: ["views"])) and a non-empty title.',
        },
      );
    }
    const saved = await engine.rename(instanceId, title);
    return toToolJsonObject({
      ok: true,
      action,
      instanceId: saved.id,
      title: saved.title,
      revision: saved.revision,
    });
  }

  if (action === 'duplicate') {
    const scope: ViewScope = args.audience === 'shared' ? 'shared' : 'personal';
    const title = typeof args.title === 'string' ? args.title : '';
    if (
      entry?.binding.kind === 'dashboard' &&
      typeof args.panelId === 'string'
    ) {
      const copied = await engine.copyPanelView(
        entry.binding.runtime,
        args.panelId,
        { title, scope },
      );
      return toToolJsonObject({
        ok: true,
        action,
        instanceId: copied.id,
        title: copied.title,
        scope: copied.scope,
      });
    }
    const sourceId = typeof args.instanceId === 'string' ? args.instanceId : '';
    if (!sourceId) {
      return toolError(
        'invalid_arguments',
        'duplicate requires instanceId (or dashboard panelId).',
        {
          hint: 'Pass instanceId of a saved view (from view_inspect(include: ["views"])), or pass panelId when targeting a dashboard.',
        },
      );
    }
    const stillAsked = sameCaller(engine);
    const opened = await engine.open(sourceId, { signal });
    try {
      stillAsked();
      const copyTitle = title || `${opened.getSnapshot().title} (Copy)`;
      const saved = await engine.saveAs(opened, {
        title: copyTitle,
        scope,
      });
      return toToolJsonObject({
        ok: true,
        action,
        instanceId: saved.id,
        title: listedTitleWithheld(
          resolveText(saved.title, undefined, undefined, engine),
          saved.config,
          opened.definition,
        )
          ? opened.definition.title
          : saved.title,
        scope: saved.scope,
      });
    } finally {
      engine.close(opened);
    }
  }

  return null;
}

/** Dispatches confirmed `view_manage` mutations against `ViewEngine`. */
export async function executeManageAction(
  action: string,
  args: ToolJsonObject,
  entry: SurfaceRegistrationEntry | undefined,
  engine: ViewEngine,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const handled = await executeSaveAndCopyActions(
    action,
    args,
    entry,
    engine,
    signal,
  );
  if (handled) return handled;

  if (action === 'change_audience') {
    const instanceId =
      (typeof args.instanceId === 'string' ? args.instanceId : undefined) ??
      entry?.binding.runtime.getSnapshot().saved?.id;
    const audience: ViewAudience =
      args.audience === 'shared' ? 'shared' : 'personal';
    if (!instanceId) {
      return toolError(
        'invalid_arguments',
        'change_audience requires instanceId.',
        {
          hint: 'Pass instanceId of a saved view (from view_inspect(include: ["views"])) or target an active saved view.',
        },
      );
    }
    const saved = await engine.changeAudience(instanceId, audience);
    return toToolJsonObject({
      ok: true,
      action,
      instanceId: saved.id,
      scope: saved.scope,
    });
  }

  if (action === 'publish_as_system') {
    const instanceId =
      (typeof args.instanceId === 'string' ? args.instanceId : undefined) ??
      entry?.binding.runtime.getSnapshot().saved?.id;
    if (!instanceId) {
      return toolError(
        'invalid_arguments',
        'publish_as_system requires instanceId.',
        {
          hint: 'Pass instanceId of a saved view (from view_inspect(include: ["views"])) or target an active saved view.',
        },
      );
    }
    const saved = await engine.publishAsSystem(instanceId);
    return toToolJsonObject({
      ok: true,
      action,
      instanceId: saved.id,
      scope: saved.scope,
    });
  }

  if (action === 'set_default') {
    const defId =
      (typeof args.definitionId === 'string' ? args.definitionId : undefined) ??
      entry?.binding.runtime.definition.id;
    if (!defId) {
      return toolError(
        'invalid_arguments',
        'set_default requires definitionId.',
        {
          hint: 'Pass definitionId (discoverable via catalog_discover or view_inspect) or target an active view surface.',
        },
      );
    }
    const instanceId =
      typeof args.instanceId === 'string' ? args.instanceId : null;
    const prefs = await engine.setDefault(defId, instanceId);
    return toToolJsonObject({
      ok: true,
      action,
      definitionId: defId,
      defaultInstanceId: prefs.defaultInstanceId,
    });
  }

  if (action === 'add_to_dashboard') {
    const dashboardId = resolveDashboardId(args);
    const instanceId =
      (typeof args.instanceId === 'string' ? args.instanceId : undefined) ??
      entry?.binding.runtime.getSnapshot().saved?.id;
    if (!dashboardId || !instanceId) {
      return toolError(
        'invalid_arguments',
        'add_to_dashboard requires dashboardId and instanceId.',
        {
          hint: 'Pass both dashboardId (target dashboard ID) and instanceId (saved view ID from view_inspect).',
        },
      );
    }
    const updated = await engine.addToDashboard(dashboardId, instanceId);
    return toToolJsonObject({
      ok: true,
      action,
      dashboardId: updated.id,
      instanceId,
    });
  }

  if (action === 'save_owned_view') {
    if (entry?.binding.kind !== 'dashboard') {
      return toolError(
        'kind_mismatch',
        'save_owned_view requires an active dashboard surface.',
        {
          hint: 'Target an active dashboard surface via targetId (discoverable with view_inspect) to save an owned panel view.',
        },
      );
    }
    const panelId = typeof args.panelId === 'string' ? args.panelId : '';
    const title = typeof args.title === 'string' ? args.title.trim() : '';
    if (!panelId || !title) {
      return toolError(
        'invalid_arguments',
        'save_owned_view requires panelId and title.',
        {
          hint: 'Inspect dashboard panels via view_inspect(include: ["panels"]) to find the owned panelId, then pass panelId and a non-empty title.',
        },
      );
    }
    const scope: ViewScope = args.audience === 'shared' ? 'shared' : 'personal';
    const saved = await engine.saveOwnedView(entry.binding.runtime, panelId, {
      title,
      scope,
    });
    return toToolJsonObject({
      ok: true,
      action,
      panelId,
      instanceId: saved.id,
      title: saved.title,
      scope: saved.scope,
    });
  }

  if (action === 'delete') {
    const instanceId =
      typeof args.instanceId === 'string' ? args.instanceId : '';
    if (!instanceId) {
      return toolError('invalid_arguments', 'delete requires instanceId.', {
        hint: 'Pass instanceId of a non-system saved view (from view_inspect(include: ["views"])).',
      });
    }
    await engine.delete(instanceId);
    return toToolJsonObject({ ok: true, action, deletedId: instanceId });
  }

  if (action === 'resolve_conflict') {
    const resolution =
      typeof args.conflictResolution === 'string'
        ? args.conflictResolution
        : '';
    // The write the confirmation named (`writeId`), never whichever the
    // engine lists first.
    const pendingId = typeof args.writeId === 'string' ? args.writeId : '';
    if (!engine.pendingWrites().has(pendingId)) {
      return toolError('not_found', 'No pending write conflict exists.', {
        hint: 'There is no pending conflict to resolve; use action: "save" to persist normal view changes.',
      });
    }
    const handle: WriteHandle = { id: pendingId };
    if (resolution === 'retry') {
      await engine.retryWrite(handle);
    } else if (resolution === 'abandon') {
      engine.abandonWrite(handle);
    } else if (resolution === 'reload' || resolution === 'overwrite') {
      await engine.resolveConflict(handle, resolution);
    } else {
      return toolError(
        'invalid_arguments',
        'resolve_conflict requires conflictResolution ("reload" | "overwrite" | "retry" | "abandon").',
        {
          hint: 'Pass conflictResolution as one of: "reload", "overwrite", "retry", or "abandon".',
        },
      );
    }
    return toToolJsonObject({ ok: true, action, resolution });
  }

  return toolError(
    'invalid_arguments',
    `Unsupported view_manage action "${action}".`,
    {
      hint: 'Use one of: save, save_as, rename, duplicate, change_audience, publish_as_system, set_default, add_to_dashboard, save_owned_view, delete, resolve_conflict.',
    },
  );
}
