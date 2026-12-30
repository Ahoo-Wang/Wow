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
import type { AnyViewRuntime, ViewAudience } from '@ahoo-wang/wow-view-engine';
import type { ViewEngine, WriteHandle } from '@ahoo-wang/wow-view-engine';
import { sameCaller } from '@ahoo-wang/wow-view-engine/spi';
import type { ManageEffect } from './manageViewConfirm.js';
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

/** Dispatches a resolved, confirmed `view_manage` effect against `ViewEngine`. */
export async function executeManageAction(
  effect: ManageEffect,
  entry: SurfaceRegistrationEntry | undefined,
  engine: ViewEngine,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  switch (effect.action) {
    case 'save': {
      const surface = entry!;
      const safeTitle = effect.newTitle ?? firstSaveTitle(surface);
      const { runtime } = surface.binding;
      const saved =
        safeTitle !== undefined
          ? await engine.saveAs(runtime, {
              title: safeTitle,
              scope: runtime.getSnapshot().scope,
            })
          : await engine.save(runtime);
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        instanceId: saved.id,
        title:
          surface.binding.kind === 'dashboard'
            ? saved.title
            : (safeTitle ?? safeViewTitle(surface.binding.runtime, engine)),
        scope: saved.scope,
        revision: saved.revision,
      });
    }
    case 'save_as': {
      const saved = await engine.saveAs(entry!.binding.runtime, {
        title: effect.newTitle,
        scope: effect.audience,
      });
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        instanceId: saved.id,
        title: saved.title,
        scope: saved.scope,
        revision: saved.revision,
      });
    }
    case 'rename': {
      const saved = await engine.rename(effect.view.id, effect.newTitle);
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        instanceId: saved.id,
        title: saved.title,
        revision: saved.revision,
      });
    }
    case 'duplicate': {
      if (effect.panel && entry?.binding.kind === 'dashboard') {
        const copied = await engine.copyPanelView(
          entry.binding.runtime,
          effect.panel.id,
          { title: effect.newTitle, scope: effect.audience },
        );
        return toToolJsonObject({
          ok: true,
          action: effect.action,
          instanceId: copied.id,
          title: copied.title,
          scope: copied.scope,
        });
      }
      const stillAsked = sameCaller(engine);
      let opened: AnyViewRuntime;
      try {
        opened = await engine.open(effect.view.id, { signal });
      } catch (error) {
        // The engine ends an open whose caller changed as an abort nobody
        // here asked for: refused as every other write of theirs is.
        if (!signal.aborted) stillAsked();
        throw error;
      }
      try {
        stillAsked();
        const saved = await engine.saveAs(opened, {
          title: effect.newTitle || `${opened.getSnapshot().title} (Copy)`,
          scope: effect.audience,
        });
        return toToolJsonObject({
          ok: true,
          action: effect.action,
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
    case 'change_audience': {
      const saved = await engine.changeAudience(
        effect.view.id,
        effect.audience,
      );
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        instanceId: saved.id,
        scope: saved.scope,
      });
    }
    case 'publish_as_system': {
      const saved = await engine.publishAsSystem(effect.view.id);
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        instanceId: saved.id,
        scope: saved.scope,
      });
    }
    case 'set_default': {
      const prefs = await engine.setDefault(
        effect.definition.id,
        effect.view?.id ?? null,
      );
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        definitionId: effect.definition.id,
        defaultInstanceId: prefs.defaultInstanceId,
      });
    }
    case 'add_to_dashboard': {
      const updated = await engine.addToDashboard(
        effect.board.id,
        effect.view.id,
      );
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        dashboardId: updated.id,
        instanceId: effect.view.id,
      });
    }
    case 'save_owned_view': {
      const dashboard = entry!.binding;
      if (dashboard.kind !== 'dashboard') {
        throw new Error('save_owned_view requires a dashboard surface.');
      }
      const saved = await engine.saveOwnedView(
        dashboard.runtime,
        effect.panel.id,
        { title: effect.newTitle, scope: effect.audience },
      );
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        panelId: effect.panel.id,
        instanceId: saved.id,
        title: saved.title,
        scope: saved.scope,
      });
    }
    case 'delete': {
      await engine.delete(effect.view.id);
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        deletedId: effect.view.id,
      });
    }
    case 'resolve_conflict': {
      // The write the confirmation named, never whichever the engine lists first.
      if (!engine.pendingWrites().has(effect.write.id)) {
        return toolError('not_found', 'No pending write conflict exists.', {
          hint: 'There is no pending conflict to resolve; use action: "save" to persist normal view changes.',
        });
      }
      const handle: WriteHandle = { id: effect.write.id };
      if (effect.resolution === 'retry') {
        const retried = await engine.retryWrite(handle);
        // A retried create answers with no view where the one it had created
        // was deleted meanwhile: the write is settled, and nothing is saved.
        if (effect.write.action === 'create' && retried === undefined) {
          return toToolJsonObject({
            ok: true,
            action: effect.action,
            resolution: effect.resolution,
            saved: false,
            warnings: [
              'The created view was deleted after the original attempt, so nothing is saved; run save or save_as to create a new view.',
            ],
          });
        }
      } else if (effect.resolution === 'abandon') {
        engine.abandonWrite(handle);
      } else {
        await engine.resolveConflict(handle, effect.resolution);
      }
      return toToolJsonObject({
        ok: true,
        action: effect.action,
        resolution: effect.resolution,
      });
    }
  }
}
