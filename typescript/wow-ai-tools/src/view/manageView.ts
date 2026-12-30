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

import { toolTitleOf, type ToolTitleOptions } from '../core/approval.js';
import type {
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
import { engineCallerOf } from './caller.js';
import type { ViewManagePolicy, ViewToolRegistry } from './types.js';
import {
  allowedAudiencesOf,
  executeManageAction,
  validateAudienceArg,
  VIEW_MANAGE_ACTIONS,
} from './manageViewExec.js';
import { stableFingerprint } from '../core/snapshots.js';
import { resolveManageEffect, type ManageEffect } from './manageViewConfirm.js';
import { promptFacts } from './manageViewFacts.js';
import { effectRefusal } from './manageViewPolicy.js';
import { ABORTED_HINT, buildTextResolver, toolError } from './text.js';
import {
  buildManageViewConfirmationPrompt,
  buildManageViewUnavailablePrompt,
  VIEW_TOOL_TITLES,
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

export interface ManageViewDeps extends ToolTitleOptions {
  readonly registry: ViewToolRegistry;
  readonly policy: ViewManagePolicy;
  readonly textWords?: TextWords;
  readonly now?: () => number;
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

type PolicyCheckDecision =
  | { readonly allowed: true }
  | { readonly allowed: false; readonly reason: string; readonly hint: string };

function invalidAudienceHint(
  allowedAudiences: readonly ViewAudience[],
  allowSystem: boolean,
): string {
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

function checkPolicyAndPermissions(
  deps: ManageViewDeps,
  args: ToolJsonObject,
): PolicyCheckDecision {
  const action = typeof args.action === 'string' ? args.action : '';
  const policy = deps.policy;
  const allowedAudiences = allowedAudiencesOf(policy);
  const allowPersonal = allowedAudiences.includes('personal');
  const allowShared = allowedAudiences.includes('shared');
  const allowSystem = policy.allowPublishSystem === true;
  const allowDelete = policy.allowDelete === true;
  const deny = (
    reason: string,
    hint = `Action "${action}" is blocked by policy or permissions; do not retry the same call and inform the user.`,
  ): PolicyCheckDecision => ({ allowed: false, reason, hint });
  const denySystem = (reason: string) =>
    deny(
      reason,
      allowedAudiences.length > 0
        ? `System view writes are disabled by policy (do not retry as system). Call view_manage(action: "save_as", title: "<new title>", audience: "${allowedAudiences[0]}") instead (allowed audiences: ${allowedAudiences.join(', ')}).`
        : `Action "${action}" is blocked by policy; do not retry and inform the user.`,
    );
  const denyShared = (reason: string, saving: boolean) =>
    deny(
      reason,
      allowPersonal
        ? saving
          ? 'Saving shared views is disabled by policy (do not retry action: "save" on a shared view). Call view_manage(action: "save_as", title: "<new title>", audience: "personal") instead (allowed audiences: personal).'
          : 'Shared views are disabled by policy (do not retry with audience: "shared"). Retry with audience: "personal" instead (allowed audiences: personal).'
        : `Action "${action}" is blocked by viewManagePolicy.allowSaveShared; do not retry and inform the user.`,
    );
  const denyPersonal = (reason: string, saving: boolean) =>
    deny(
      reason,
      allowShared
        ? saving
          ? 'Saving personal views is disabled by policy (do not retry action: "save" on a personal view). Retry with action: "save_as" and audience: "shared" (allowed audiences: shared).'
          : 'Personal views are disabled by policy (do not retry with audience: "personal"). Retry with audience: "shared" instead (allowed audiences: shared).'
        : undefined,
    );
  const targetId =
    typeof args.targetId === 'string' ? args.targetId : undefined;
  const { entry, engine } = findEngineAndSurface(deps.registry, targetId);

  if (!engine) {
    return deny(
      'No ViewEngine is registered.',
      'Register a ViewEngine in host context or mount a view surface before calling view_manage.',
    );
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
      return deny(
        'Deleting views is disabled by viewManagePolicy.allowDelete.',
      );
    }
    const id = typeof args.instanceId === 'string' ? args.instanceId : '';
    if (!id) {
      return deny(
        'delete requires instanceId.',
        'Call view_inspect(include: ["views"]) to list saved view IDs, then pass instanceId.',
      );
    }
    if (id.startsWith('system:')) {
      return deny('Code-declared system views cannot be deleted.');
    }
    return { allowed: true };
  }

  if (action === 'publish_as_system') {
    if (!allowSystem) {
      return denySystem(
        'Publishing system views is disabled by viewManagePolicy.allowPublishSystem.',
      );
    }
    return { allowed: true };
  }

  if (action === 'change_audience') {
    if (!audienceCheck.ok) {
      return deny(
        audienceCheck.reason,
        invalidAudienceHint(allowedAudiences, allowSystem),
      );
    }
    if (audience === 'shared' && !allowShared) {
      return denyShared(
        'Sharing views is disabled by viewManagePolicy.allowSaveShared.',
        false,
      );
    }
    if (audience === 'personal' && !allowPersonal) {
      return denyPersonal(
        'Personal view updates are disabled by viewManagePolicy.allowSavePersonal.',
        false,
      );
    }
    return { allowed: true };
  }

  if (action === 'save') {
    if (!entry) {
      return deny(
        'save requires an active view surface.',
        'Mount/focus a view surface or pass a valid targetId from view_inspect.',
      );
    }
    const snap = entry.binding.runtime.getSnapshot();
    if (snap.saved?.revision === CODE_REVISION) {
      const audienceArg = allowPersonal
        ? ', audience: "personal"'
        : allowShared
          ? ', audience: "shared"'
          : '';
      return deny(
        'Code-declared system views are read-only; use action="save_as" instead.',
        `Call view_manage(action: "save_as", title: "<new title>"${audienceArg}) to save a copy instead.`,
      );
    }
    if (snap.scope === 'system' && !allowSystem) {
      return denySystem('Saving stored system views is disabled by policy.');
    }
    if (snap.scope === 'shared' && !allowShared) {
      return denyShared(
        'Saving shared views is disabled by viewManagePolicy.allowSaveShared.',
        true,
      );
    }
    if (snap.scope === 'personal' && !allowPersonal) {
      return denyPersonal(
        'Saving personal views is disabled by viewManagePolicy.allowSavePersonal.',
        true,
      );
    }
    if (perms && !snap.saved) {
      const canCreate =
        snap.scope === 'shared' ? perms.createShared : perms.createPersonal;
      if (!canCreate) {
        return deny(
          `Current user lacks permission to create ${snap.scope} views.`,
        );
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
      return deny(
        audienceCheck.reason,
        invalidAudienceHint(allowedAudiences, allowSystem),
      );
    }
    if (audience === 'shared' && !allowShared) {
      return denyShared(
        'Creating shared views is disabled by viewManagePolicy.allowSaveShared.',
        false,
      );
    }
    if (audience === 'personal' && !allowPersonal) {
      return denyPersonal(
        'Creating personal views is disabled by viewManagePolicy.allowSavePersonal.',
        false,
      );
    }
    if (action === 'save_as' && perms) {
      const canCreate =
        audience === 'shared' ? perms.createShared : perms.createPersonal;
      if (!canCreate) {
        return deny(
          `Current user lacks permission to create ${audience} views.`,
        );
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
      return deny('View management writes are disabled by policy.');
    }
    return { allowed: true };
  }

  return deny(
    `Unsupported view_manage action "${action}".`,
    `Use one of the supported actions: ${VIEW_MANAGE_ACTIONS.join(', ')}.`,
  );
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
function unknownWrite(error: unknown): ToolJsonObject | null {
  if (isViewCommandError(error)) {
    if (error.issue.code !== 'view.write.unknown-pending') return null;
    // The write that is held: the engine refuses this one for it.
    const requestId = String(error.issue.params?.requestId);
    return toolError(
      'refused',
      'An earlier write to this view has an unknown outcome: nothing new was sent.',
      { requestId, hint: settleWith(requestId) },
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
    const resolved = await resolveManageEffect(
      engine,
      entry,
      args,
      signal,
      deps.registry.getHostContext(),
    );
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
    title: toolTitleOf(VIEW_TOOL_TITLES, 'view_manage', deps),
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
      if (!decision.allowed) {
        return { allowed: false, reason: decision.reason };
      }
      // What the call writes is read before the user is asked: the policy
      // holds the audience of the work it changes, not only its arguments.
      const signal = ctx?.signal ?? new AbortController().signal;
      const resolved = await resolve(args, signal);
      const refused = resolved.ok
        ? effectRefusal(resolved.plan.effect, deps.policy, resolved.plan.engine)
        : undefined;
      return refused ? { allowed: false, reason: refused.reason } : decision;
    },
    afterConfirmedAt: args => {
      const precheck = checkPolicyAndPermissions(deps, args);
      if (!precheck.allowed) {
        return toolError('forbidden', precheck.reason, {
          allowedAudiences: allowedAudiencesOf(deps.policy),
          hint: precheck.hint,
        });
      }
      return undefined;
    },
    plan: async (args, ctx, phase) => {
      const resolved = await resolve(args, ctx.signal);
      if (!resolved.ok) return resolved;
      if (phase === 'confirmation') {
        const refused = effectRefusal(
          resolved.plan.effect,
          deps.policy,
          resolved.plan.engine,
        );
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
    freeze: plan => plan.fingerprint,
    callerOf: args =>
      engineCallerOf(
        deps.registry,
        findEngineAndSurface(
          deps.registry,
          typeof args.targetId === 'string' ? args.targetId : undefined,
        ).engine,
      ),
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
      const refused = effectRefusal(plan.effect, deps.policy, plan.engine);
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
          plan.effect,
          plan.entry ?? undefined,
          plan.engine,
          ctx.signal,
        );
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        const unknown = unknownWrite(error);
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
