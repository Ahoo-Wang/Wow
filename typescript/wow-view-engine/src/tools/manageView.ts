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
  ToolConfirmDecision,
  ToolConfirmationPrompt,
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import {
  CODE_REVISION,
  MAX_VIEW_TITLE_LENGTH,
  type TextWords,
  type ViewAudience,
} from '../model/index.js';
import type { ViewEngine } from '../runtime/index.js';
import type { ViewManagePolicy, ViewToolRegistry } from './types.js';
import { executeManageAction } from './manageViewExec.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from './snapshots.js';
import { buildTextResolver, resolveText, toolError } from './text.js';
import {
  buildManageViewConfirmationPrompt,
  type ToolLocale,
} from './titles.js';

const VIEW_MANAGE_ACTIONS = [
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

const VIEW_MANAGE_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: [...VIEW_MANAGE_ACTIONS],
    },
    targetId: { type: 'string' },
    definitionId: { type: 'string' },
    instanceId: { type: 'string' },
    panelId: { type: 'string' },
    dashboardId: { type: 'string' },
    boardId: { type: 'string' },
    title: { type: 'string', maxLength: MAX_VIEW_TITLE_LENGTH },
    audience: { type: 'string', enum: ['personal', 'shared'] },
    conflictResolution: {
      type: 'string',
      enum: ['reload', 'overwrite', 'retry', 'abandon'],
    },
  },
};

export interface ManageViewDeps {
  readonly registry: ViewToolRegistry;
  readonly policy: ViewManagePolicy;
  readonly textWords?: TextWords;
  readonly now?: () => number;
  readonly locale?: ToolLocale;
}

interface ManageSnapshot {
  readonly action: string;
  readonly targetId: string | null;
  readonly instanceId: string | null;
  readonly revision: string | null;
  readonly draftFingerprint: string;
  readonly shownAt: number;
}

function findEngineAndSurface(
  registry: ViewToolRegistry,
  targetId: string | undefined,
) {
  const surface = registry.resolveSurface(targetId);
  const entry = surface.status === 'ok' ? surface.entry : null;
  const engine: ViewEngine | undefined =
    entry?.binding.engine ?? registry.getHostContext().engine;
  return { entry, engine };
}

function resolveDashboardId(args: ToolJsonObject): string {
  if (typeof args.dashboardId === 'string' && args.dashboardId !== '')
    return args.dashboardId;
  if (typeof args.boardId === 'string' && args.boardId !== '')
    return args.boardId;
  return '';
}

function hintForManagePrecheckDenial(action: string, reason: string): string {
  if (reason.includes('save_as')) {
    return 'Call view_manage(action: "save_as", title: "<new title>") to save a personal or shared copy instead.';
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

function checkPolicyAndPermissions(
  deps: ManageViewDeps,
  args: ToolJsonObject,
): ToolConfirmDecision {
  const action = typeof args.action === 'string' ? args.action : '';
  const policy = deps.policy;
  const allowPersonal = policy.allowSavePersonal !== false;
  const allowShared = policy.allowSaveShared === true;
  const allowSystem = policy.allowPublishSystem === true;
  const allowDelete = policy.allowDelete === true;
  const targetId =
    typeof args.targetId === 'string' ? args.targetId : undefined;
  const { entry, engine } = findEngineAndSurface(deps.registry, targetId);

  if (!engine) {
    return { allowed: false, reason: 'No ViewEngine is registered.' };
  }

  const defId =
    (typeof args.definitionId === 'string' ? args.definitionId : undefined) ??
    entry?.binding.runtime.definition.id;
  const perms = defId ? engine.permissions(defId) : undefined;
  const audience: ViewAudience =
    args.audience === 'shared' ? 'shared' : 'personal';

  if (action === 'delete') {
    if (!allowDelete) {
      return {
        allowed: false,
        reason: 'Deleting views is disabled by viewManagePolicy.allowDelete.',
      };
    }
    const id = typeof args.instanceId === 'string' ? args.instanceId : '';
    if (!id) return { allowed: false, reason: 'delete requires instanceId.' };
    if (id.startsWith('system:')) {
      return {
        allowed: false,
        reason: 'Code-declared system views cannot be deleted.',
      };
    }
    return { allowed: true };
  }

  if (action === 'publish_as_system') {
    if (!allowSystem) {
      return {
        allowed: false,
        reason:
          'Publishing system views is disabled by viewManagePolicy.allowPublishSystem.',
      };
    }
    if (perms && !perms.editSystem) {
      return {
        allowed: false,
        reason: 'Current user lacks editSystem permission.',
      };
    }
    return { allowed: true };
  }

  if (action === 'change_audience') {
    if (audience === 'shared' && !allowShared) {
      return {
        allowed: false,
        reason:
          'Sharing views is disabled by viewManagePolicy.allowSaveShared.',
      };
    }
    if (audience === 'personal' && !allowPersonal) {
      return {
        allowed: false,
        reason:
          'Personal view updates are disabled by viewManagePolicy.allowSavePersonal.',
      };
    }
    return { allowed: true };
  }

  if (action === 'save') {
    if (!entry) {
      return {
        allowed: false,
        reason: 'save requires an active view surface.',
      };
    }
    const snap = entry.binding.runtime.getSnapshot();
    if (snap.saved?.revision === CODE_REVISION) {
      return {
        allowed: false,
        reason:
          'Code-declared system views are read-only; use action="save_as" instead.',
      };
    }
    if (snap.scope === 'system' && !allowSystem) {
      return {
        allowed: false,
        reason: 'Saving stored system views is disabled by policy.',
      };
    }
    if (snap.scope === 'shared' && !allowShared) {
      return {
        allowed: false,
        reason:
          'Saving shared views is disabled by viewManagePolicy.allowSaveShared.',
      };
    }
    if (snap.scope === 'personal' && !allowPersonal) {
      return {
        allowed: false,
        reason:
          'Saving personal views is disabled by viewManagePolicy.allowSavePersonal.',
      };
    }
    if (perms && !snap.saved) {
      const canCreate =
        snap.scope === 'shared' ? perms.createShared : perms.createPersonal;
      if (!canCreate) {
        return {
          allowed: false,
          reason: `Current user lacks permission to create ${snap.scope} views.`,
        };
      }
    }
    return { allowed: true };
  }

  if (
    action === 'save_as' ||
    action === 'duplicate' ||
    action === 'save_owned_view'
  ) {
    if (audience === 'shared' && !allowShared) {
      return {
        allowed: false,
        reason:
          'Creating shared views is disabled by viewManagePolicy.allowSaveShared.',
      };
    }
    if (audience === 'personal' && !allowPersonal) {
      return {
        allowed: false,
        reason:
          'Creating personal views is disabled by viewManagePolicy.allowSavePersonal.',
      };
    }
    if (perms) {
      const canCreate =
        audience === 'shared' ? perms.createShared : perms.createPersonal;
      if (!canCreate) {
        return {
          allowed: false,
          reason: `Current user lacks permission to create ${audience} views.`,
        };
      }
    }
    return { allowed: true };
  }

  if (
    action === 'rename' ||
    action === 'set_default' ||
    action === 'add_to_dashboard' ||
    action === 'resolve_conflict'
  ) {
    if (!allowPersonal && !allowShared) {
      return {
        allowed: false,
        reason: 'View management writes are disabled by policy.',
      };
    }
    return { allowed: true };
  }

  return {
    allowed: false,
    reason: `Unsupported view_manage action "${action}".`,
  };
}

/** Creates the fail-closed P2 `view_manage` tool with static user confirmation and anti-TOCTOU verification. */
export function createViewManageTool(deps: ManageViewDeps): WowTool {
  const snapshots = new ConfirmationSnapshotStore<ManageSnapshot>({
    now: deps.now,
  });

  const captureState = (args: ToolJsonObject): ManageSnapshot => {
    const targetId =
      typeof args.targetId === 'string' ? args.targetId : undefined;
    const { entry } = findEngineAndSurface(deps.registry, targetId);
    const snap = entry?.binding.runtime.getSnapshot();
    return {
      action: typeof args.action === 'string' ? args.action : '',
      targetId: entry?.targetId ?? null,
      instanceId:
        (typeof args.instanceId === 'string' ? args.instanceId : null) ??
        snap?.saved?.id ??
        null,
      revision: snap?.saved?.revision ?? null,
      draftFingerprint: snap ? stableFingerprint(snap.draft) : 'none',
      shownAt: (deps.now ?? Date.now)(),
    };
  };

  return {
    name: 'view_manage',
    title: 'Manage Saved Views & Dashboards',
    description:
      'Persist view and dashboard changes (save, save_as, rename, duplicate, change_audience, publish_as_system, set_default, add_to_dashboard, save_owned_view, delete, resolve_conflict). Always requires user confirmation.',
    domain: 'view',
    safety: 'write',
    risk: 'confirm',
    confirm: 'user',
    parameters: VIEW_MANAGE_SCHEMA,
    precheck: args => checkPolicyAndPermissions(deps, args),
    confirmation: (args, ctx): ToolConfirmationPrompt => {
      const action = typeof args.action === 'string' ? args.action : '';
      const state = captureState(args);
      const key =
        snapshotKeyOf(ctx) ??
        `${action}:${state.targetId ?? state.instanceId ?? 'default'}`;
      snapshots.set(key, state, ctx.signal);

      const { entry, engine } = findEngineAndSurface(
        deps.registry,
        typeof args.targetId === 'string' ? args.targetId : undefined,
      );
      const resolver = buildTextResolver(
        entry?.binding.textWords ?? deps.textWords,
        deps.registry.getHostContext().textWords,
        engine,
      );
      const titleText =
        typeof args.title === 'string'
          ? args.title
          : entry
            ? resolveText(entry.binding.runtime.getSnapshot().title, resolver)
            : (state.instanceId ?? undefined);
      const dashId = resolveDashboardId(args);
      const danger =
        action === 'delete' ||
        action === 'publish_as_system' ||
        args.audience === 'shared';

      return buildManageViewConfirmationPrompt(deps.locale ?? 'en', {
        action,
        viewTitle: titleText,
        audience: typeof args.audience === 'string' ? args.audience : undefined,
        dashboardId: dashId,
        danger,
      });
    },
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'View management operation was aborted.', {
          hint: 'The operation was cancelled; only retry if the user asks again.',
        });
      }
      if (ctx.confirmedAt === undefined) {
        return toolError(
          'confirmation_required',
          'view_manage requires explicit user confirmation (confirmedAt).',
          {
            hint: 'Present the confirmation prompt to the user first and execute only after confirmation.',
          },
        );
      }

      const precheck = checkPolicyAndPermissions(deps, args);
      if (
        precheck === false ||
        (typeof precheck === 'object' && !precheck.allowed)
      ) {
        const actionName = typeof args.action === 'string' ? args.action : '';
        const reason =
          typeof precheck === 'object' && precheck.reason
            ? precheck.reason
            : 'Operation denied by policy.';
        return toolError('forbidden', reason, {
          hint: hintForManagePrecheckDenial(actionName, reason),
        });
      }

      const action = typeof args.action === 'string' ? args.action : '';
      const current = captureState(args);
      const key =
        snapshotKeyOf(ctx) ??
        `${action}:${current.targetId ?? current.instanceId ?? 'default'}`;
      const frozen = snapshots.take(key);
      if (
        !frozen ||
        ctx.confirmedAt < frozen.shownAt ||
        frozen.action !== current.action ||
        frozen.targetId !== current.targetId ||
        frozen.instanceId !== current.instanceId ||
        frozen.revision !== current.revision ||
        frozen.draftFingerprint !== current.draftFingerprint
      ) {
        return toolError(
          'stale_confirmation',
          !frozen
            ? 'Confirmation snapshot is missing or expired. Please confirm again before persisting view changes.'
            : 'View state changed after the confirmation prompt was shown; please re-inspect and confirm again.',
          {
            hint: 'Call view_inspect to inspect the latest view state and request fresh user confirmation before retrying.',
          },
        );
      }

      const { entry, engine } = findEngineAndSurface(
        deps.registry,
        typeof args.targetId === 'string' ? args.targetId : undefined,
      );
      if (!engine) {
        return toolError('not_found', 'No ViewEngine is registered.', {
          hint: 'Register a ViewEngine in host context or mount a view surface before calling view_manage.',
        });
      }

      try {
        return await executeManageAction(
          action,
          args,
          entry ?? undefined,
          engine,
          ctx.signal,
        );
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        return toolError('failed', message, {
          hint: /conflict|revision/i.test(message)
            ? 'A save conflict occurred. Use view_manage(action: "resolve_conflict", conflictResolution: "reload" | "overwrite" | "retry" | "abandon") to resolve it.'
            : 'Inspect the error message and current view state via view_inspect before retrying.',
        });
      }
    },
  };
}
