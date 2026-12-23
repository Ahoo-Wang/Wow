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
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import {
  defineConfirmedTool,
  type ConfirmedPlanOutcome,
} from '../core/confirmedTool.js';
import { CODE_REVISION, type TextWords } from '@ahoo-wang/wow-view-engine/spi';
import {
  MAX_VIEW_TITLE_LENGTH,
  type ViewAudience,
} from '@ahoo-wang/wow-view-engine';
import {
  isViewCommandError,
  isViewWriteError,
  type ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import type { ViewManagePolicy, ViewToolRegistry } from './types.js';
import {
  allowedAudiencesOf,
  executeManageAction,
  hintForManagePrecheckDenial,
  validateAudienceArg,
  VIEW_MANAGE_ACTIONS,
} from './manageViewExec.js';
import { stableFingerprint } from '../core/snapshots.js';
import {
  boundArguments,
  resolveManageEffect,
  type ManageEffect,
} from './manageViewConfirm.js';
import { promptFacts } from './manageViewFacts.js';
import { effectRefusal } from './manageViewPolicy.js';
import { shownWrite } from './manageViewWrite.js';
import { ABORTED_HINT, buildTextResolver, toolError } from './text.js';
import {
  buildManageViewConfirmationPrompt,
  buildManageViewUnavailablePrompt,
  type ToolLocale,
} from './titles.js';

const VIEW_MANAGE_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: [...VIEW_MANAGE_ACTIONS],
      description:
        'View lifecycle action: save, save_as (requires title), rename (requires instanceId + title), duplicate (requires instanceId or panelId), change_audience (requires instanceId + audience), publish_as_system (requires instanceId), set_default (requires definitionId), add_to_dashboard (requires dashboardId + instanceId), save_owned_view (requires panelId + title), delete (requires instanceId), or resolve_conflict (requires conflictResolution).',
    },
    targetId: {
      type: 'string',
      description: 'Optional mounted surface targetId.',
    },
    definitionId: {
      type: 'string',
      description: 'Target view definition ID (used by set_default).',
    },
    instanceId: {
      type: 'string',
      description:
        'Saved view instance ID (discoverable via view_inspect(include: ["views"])).',
    },
    panelId: {
      type: 'string',
      description:
        'Dashboard panel ID (used by duplicate and save_owned_view).',
    },
    dashboardId: {
      type: 'string',
      description: 'Target dashboard ID (used by add_to_dashboard).',
    },
    boardId: {
      type: 'string',
      description: 'Alias for dashboardId.',
    },
    title: {
      type: 'string',
      maxLength: MAX_VIEW_TITLE_LENGTH,
      description:
        'Non-empty view title (required by save_as, rename, and save_owned_view).',
    },
    audience: {
      type: 'string',
      enum: ['personal', 'shared'],
      description:
        'Target audience scope ("personal" or "shared"; defaults to "personal"). System views use action="publish_as_system".',
    },
    conflictResolution: {
      type: 'string',
      enum: ['reload', 'overwrite', 'retry', 'abandon'],
      description: 'Resolution strategy when action="resolve_conflict".',
    },
    writeId: {
      type: 'string',
      description:
        'For action="resolve_conflict": the requestId an answer with an unknown outcome gave, to settle that write. Left out, the pending write of the targeted view.',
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
  const audienceCheck = validateAudienceArg(args.audience);
  const audience: ViewAudience = audienceCheck.ok
    ? audienceCheck.audience
    : 'personal';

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
    if (!audienceCheck.ok) {
      return { allowed: false, reason: audienceCheck.reason };
    }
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
    if (!audienceCheck.ok) {
      return { allowed: false, reason: audienceCheck.reason };
    }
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

interface ResolvedManagePlan {
  readonly effect: ManageEffect;
  readonly fingerprint: string;
  readonly entry: ReturnType<typeof findEngineAndSurface>['entry'];
  readonly engine: ViewEngine;
}

/**
 * What a write the store gave no answer to tells the assistant, or `null` for
 * any other failure. The engine holds such a write and sends it again under
 * its own request id. It refuses the same change meanwhile; a copy asked for
 * under another title is another write, which only the words here prevent.
 */
function unknownWrite(
  error: unknown,
  { engine, effect }: ResolvedManagePlan,
): ToolJsonObject | null {
  if (isViewCommandError(error)) {
    if (error.issue.code !== 'view.write.unknown-pending') return null;
    const { action } = error.issue.params ?? {};
    const definitionId =
      effect.definition?.id ??
      effect.runtime?.definitionId ??
      effect.view?.definitionId;
    const [held] = [...engine.pendingWrites()]
      .map(([id, state]) => shownWrite(id, state))
      .filter(
        write =>
          write.kind === 'unknown' &&
          write.action === action &&
          (write.viewId === null
            ? write.definitionId === definitionId
            : write.viewId === effect.view?.id),
      );
    return toolError(
      'refused',
      'An earlier write to this view has an unknown outcome: nothing new was sent.',
      held === undefined
        ? {}
        : { requestId: held.id, hint: settleWith(held.id) },
    );
  }
  if (!isViewWriteError(error) || error.state.kind !== 'unknown') return null;
  const { requestId, issue } = error.state;
  const reason = issue?.params?.reason;
  const said = typeof reason === 'string' ? ` (${reason})` : '';
  // The browser's own storage that is full, or off, says so: nothing is kept.
  return issue?.code === 'view.write.storage'
    ? toolError('failed', `The browser did not keep this write${said}.`, {
        requestId,
        hint: `Nothing was saved: tell the user. ${settleWith(requestId)}`,
      })
    : toolError(
        'outcome_unknown',
        `The view store did not say what came of this write${said}: whether it was saved is unknown.`,
        {
          requestId,
          hint: `Check first with view_inspect(include: ["views"]); do not repeat the action itself, which would be a new write. ${settleWith(requestId)}`,
        },
      );
}

/** How the write held under `writeId` is sent again, or given up. */
function settleWith(writeId: string): string {
  return `To send the same write again under its request id, call view_manage(action: "resolve_conflict", conflictResolution: "retry", writeId: "${writeId}"); to give it up, conflictResolution: "abandon".`;
}

/** Creates the fail-closed P2 `view_manage` tool with static user confirmation and anti-TOCTOU verification. */
export function createViewManageTool(deps: ManageViewDeps): WowTool {
  const locale = deps.locale ?? 'en';

  const resolve = async (
    args: ToolJsonObject,
    signal: AbortSignal,
  ): Promise<ConfirmedPlanOutcome<ResolvedManagePlan>> => {
    const { entry, engine } = findEngineAndSurface(
      deps.registry,
      typeof args.targetId === 'string' ? args.targetId : undefined,
    );
    if (!engine) {
      return {
        ok: false,
        code: 'not_found',
        message: 'No ViewEngine is registered.',
        hint: 'Register a ViewEngine in host context or mount a view surface before calling view_manage.',
      };
    }
    const resolved = await resolveManageEffect(engine, entry, args, signal);
    if (!resolved.ok) return resolved;
    return {
      ok: true,
      plan: {
        effect: resolved.effect,
        fingerprint: stableFingerprint(resolved.effect),
        entry,
        engine,
      },
    };
  };

  return defineConfirmedTool<ToolJsonObject, ResolvedManagePlan, string>({
    name: 'view_manage',
    title: 'Manage Saved Views & Dashboards',
    description:
      'Persist view and dashboard changes (save, save_as, rename, duplicate, change_audience, publish_as_system, set_default, add_to_dashboard, save_owned_view, delete, resolve_conflict). Always requires user confirmation; the confirmation names the saved view acted on as it is stored, and the call runs only as confirmed.',
    domain: 'view',
    risk: 'confirm',
    parameters: VIEW_MANAGE_SCHEMA,
    ...(deps.now !== undefined ? { now: deps.now } : {}),
    abortedMessage: 'View management operation was aborted.',
    abortedHint: ABORTED_HINT,
    confirmationRequiredMessage:
      'view_manage requires explicit user confirmation (confirmedAt).',
    staleMissingMessage:
      'Confirmation snapshot is missing or expired. Please confirm again before persisting view changes.',
    staleChangedMessage:
      'The view, the call or who is signed in changed after the confirmation prompt was shown; please re-inspect and confirm again.',
    staleHint:
      'Call view_inspect to inspect the latest view state and request fresh user confirmation before retrying.',
    precheck: async (args, ctx) => {
      const decision = checkPolicyAndPermissions(deps, args);
      if (typeof decision === 'object' && !decision.allowed) return decision;
      // What the call writes is read before the user is asked: the policy
      // holds the audience of the work it changes, not only its arguments.
      const signal = ctx?.signal ?? new AbortController().signal;
      const resolved = await resolve(args, signal);
      const refused = resolved.ok
        ? effectRefusal(resolved.plan.effect, deps.policy)
        : undefined;
      return refused ? { allowed: false, reason: refused.reason } : decision;
    },
    afterConfirmedAt: args => {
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
          allowedAudiences: allowedAudiencesOf(deps.policy),
          hint: hintForManagePrecheckDenial(actionName, reason, deps.policy),
        });
      }
      return undefined;
    },
    plan: async (args, ctx, phase) => {
      const resolved = await resolve(args, ctx.signal);
      if (!resolved.ok) return resolved;
      if (phase === 'confirmation') {
        const refused = effectRefusal(resolved.plan.effect, deps.policy);
        if (refused) {
          return {
            ok: false,
            code: 'forbidden',
            message: refused.reason,
          };
        }
      }
      return resolved;
    },
    fallbackKey: (_args, plan) => `effect#${plan.fingerprint}`,
    freeze: plan => plan.fingerprint,
    callerEpochOf: plan =>
      typeof plan.engine.callerEpoch === 'number'
        ? plan.engine.callerEpoch
        : undefined,
    prompt: plan => {
      const resolver = buildTextResolver(
        plan.entry?.binding.textWords ?? deps.textWords,
        deps.registry.getHostContext().textWords,
        plan.engine,
      );
      return buildManageViewConfirmationPrompt(
        locale,
        promptFacts(plan.effect, resolver, locale),
      );
    },
    unavailablePrompt: reason =>
      buildManageViewUnavailablePrompt(locale, reason),
    afterTake: plan => {
      const refused = effectRefusal(plan.effect, deps.policy);
      return refused
        ? toolError('forbidden', refused.reason, {
            allowedAudiences: allowedAudiencesOf(deps.policy),
            hint: refused.hint,
          })
        : undefined;
    },
    matches: (frozenFingerprint, plan) =>
      frozenFingerprint === plan.fingerprint,
    execute: async (_args, ctx, plan) => {
      try {
        return await executeManageAction(
          plan.effect.action,
          boundArguments(plan.effect),
          plan.entry ?? undefined,
          plan.engine,
          ctx.signal,
        );
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        const unknown = unknownWrite(error, plan);
        if (unknown) return unknown;
        return toolError('failed', message, {
          hint: /conflict|revision/i.test(message)
            ? 'A save conflict occurred. Use view_manage(action: "resolve_conflict", conflictResolution: "reload" | "overwrite" | "retry" | "abandon") to resolve it.'
            : 'Inspect the error message and current view state via view_inspect before retrying.',
        });
      }
    },
  });
}
