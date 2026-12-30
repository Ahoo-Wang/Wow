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

import { toolTitleOf } from '../core/approval.js';
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import type {
  ActionInput,
  RecordKey,
  RecordRow,
} from '@ahoo-wang/wow-view-engine';
import { runOne, settleAction } from '@ahoo-wang/wow-view-engine/spi';
import {
  buildActionPlan,
  type ResolvedActionPlan,
  type RunActionDeps,
} from './actionPlan.js';
import {
  type CallerMark,
  type ConfirmedPlanOutcome,
  defineConfirmedTool,
  sameCaller,
} from '../core/confirmedTool.js';
import { stableFingerprint } from '../core/snapshots.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  CHECK_UNKNOWN_HINT,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';
import { collectLoadedRows } from './actionInput.js';
import { engineCallerOf, surfaceCallerOf } from './caller.js';
import type { WorkbenchActionRunResult } from './types.js';
import {
  buildActionUnavailableConfirmationPrompt,
  buildViewActionConfirmationPrompt,
  type ToolLocale,
  VIEW_TOOL_TITLES,
} from './titles.js';

const VIEW_RUN_ACTION_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['actionId'],
  properties: {
    targetId: { type: 'string' },
    actionId: {
      type: 'string',
      description: 'Declared or host-provided action ID to invoke.',
    },
    place: {
      type: 'string',
      enum: ['global', 'bulk', 'row', 'detail'],
      description: 'Placement from which the action runs.',
    },
    rowKeys: {
      type: 'array',
      items: { type: ['string', 'number'] },
      description: 'Target record keys for row, detail, or bulk actions.',
    },
    moveToLane: {
      type: 'string',
      description: 'Target lane value when invoking a kanban move action.',
    },
    choice: {
      type: ['string', 'number'],
      description:
        'For an action that is a choice (its form is one field of options): the value of the option to run it with.',
    },
  },
};

interface FrozenActionSnapshot {
  readonly targetId: string;
  readonly runtimeId: string;
  readonly actionId: string;
  readonly place: string;
  readonly resolvedRowKeys: readonly RecordKey[];
  /** The records as the prompt was shown over them: the ones `run` is handed. */
  readonly rowByKey: ReadonlyMap<RecordKey, RecordRow>;
  readonly moveToLane?: string;
  readonly choice?: string | number;
}

function buildActionConfirmationPrompt(
  plan: ResolvedActionPlan,
  locale: ToolLocale,
): ToolConfirmationPrompt {
  return buildViewActionConfirmationPrompt(locale, {
    label: plan.label,
    actionId: plan.actionId,
    definitionId: plan.definitionId,
    place: plan.place,
    rowKeys: plan.resolvedRowKeys,
    moveToLane: plan.moveToLane,
    ...(plan.lane !== undefined ? { lane: plan.lane } : {}),
    ...(plan.choice !== undefined ? { choice: plan.choice } : {}),
    ...(plan.question !== undefined ? { question: plan.question } : {}),
    hasForm: plan.hasForm,
    // Drawn in the question's tone where it has one, never lighter than the
    // action's own: a danger action asks as one whatever its question says.
    tone:
      plan.tone === 'danger' || plan.question?.tone === 'danger'
        ? 'danger'
        : 'default',
  });
}

const CALLER_CHANGED_MESSAGE =
  'Who is signed in changed, or could no longer be read, while the action ran: the records in "notStarted" were not sent.';

const CALLER_CHANGED_HINT =
  'Tell the user which records were done and which were not started. Run the action for "notStarted" only if the user signed in now asks for it, and never again for "succeededKeys".';

/**
 * Whose records `plan` runs over now: by the engine its surface has at
 * present, or by the one it was planned on where the surface was closed, with
 * the host's beside it.
 */
function callerOfRun(
  deps: RunActionDeps,
  plan: ResolvedActionPlan,
): CallerMark | null | undefined {
  const found = deps.registry.resolveSurface(plan.targetId);
  const { engine } = found.status === 'ok' ? found.entry.binding : plan.binding;
  return engineCallerOf(deps.registry, engine);
}

/**
 * Asks, before each record of `plan`, whether who is signed in is still who
 * confirmed it. Who it was as the run began is held to as well: a host that
 * gave no engine at the confirmation may have given one since.
 */
function callerKept(
  deps: RunActionDeps,
  plan: ResolvedActionPlan,
  confirmedBy: CallerMark | null | undefined,
) {
  const began = callerOfRun(deps, plan);
  return (): boolean => {
    const caller = callerOfRun(deps, plan);
    return sameCaller(confirmedBy, caller) && sameCaller(began, caller);
  };
}

/**
 * Runs `plan` over the records as they were confirmed (`confirmedRows`), for
 * who confirmed them (`confirmedBy`); what the view has read of them since is
 * asked as well, and never sent in their place. A host's own runner is handed
 * the keys.
 */
async function runResolvedActionPlan(
  deps: RunActionDeps,
  plan: ResolvedActionPlan,
  confirmedRows: ReadonlyMap<RecordKey, RecordRow>,
  confirmedBy: CallerMark | null | undefined,
  nowDate: Date,
  ctx: ToolCallContext,
): Promise<ToolJsonObject> {
  const resolver = buildTextResolver(
    plan.binding.textWords ?? deps.textWords,
    deps.registry.getHostContext().textWords,
    plan.binding.engine,
  );
  const providerRunAction = plan.binding.actionProvider?.runAction;
  if (
    providerRunAction !== undefined &&
    (plan.declaredAction === undefined || plan.hasForm)
  ) {
    let result: WorkbenchActionRunResult;
    try {
      result = await providerRunAction({
        actionId: plan.actionId,
        place: plan.place,
        ...(plan.resolvedRowKeys.length > 0
          ? { rowKeys: plan.resolvedRowKeys }
          : {}),
        ...(plan.moveToLane !== undefined
          ? { moveToLane: plan.moveToLane }
          : {}),
        signal: ctx.signal,
      });
    } catch (error) {
      const settled = await settleAction(() => Promise.reject(error as Error), {
        signal: ctx.signal,
      });
      // Stopped with a reason of the host's own, it is thrown as that reason.
      const lost =
        settled.kind === 'unknown' ||
        (ctx.signal.aborted && error === ctx.signal.reason);
      // An action with a form only opens it here, which sends nothing.
      if (!lost || settled.kind === 'done' || plan.hasForm) throw error;
      return toolError(
        'outcome_unknown',
        resolveText(settled.reason, resolver),
        { hint: CHECK_UNKNOWN_HINT },
      );
    }
    if (!result.ok) {
      const hintMap: Record<typeof result.code, string> = {
        not_found:
          'Call view_inspect(include: ["actions"]) to verify the actionId and place before retrying.',
        disabled:
          'Action is currently disabled for the target row(s); check eligibility via view_inspect(include: ["actions"]).',
        refused:
          'Action was refused by business rules; review the message and do not retry unchanged.',
        failed:
          'Action execution failed; inspect the error message and refresh view state via view_inspect before retrying.',
        outcome_unknown: CHECK_UNKNOWN_HINT,
      };
      return toolError(result.code, result.message, {
        hint: hintMap[result.code],
      });
    }
    if (result.kind === 'opened_form') {
      return toToolJsonObject({
        ok: true,
        kind: 'opened_form',
        actionId: plan.actionId,
        formId: result.formId,
        title: result.title,
        ...(result.message !== undefined ? { message: result.message } : {}),
      });
    }
    const askedCount = plan.resolvedRowKeys.length;
    const succeededCount = result.succeededKeys?.length ?? 0;
    const failed = result.failed ?? [];
    const unknown = result.unknown ?? [];
    const providerRecords = {
      ...(result.message !== undefined ? { message: result.message } : {}),
      ...(result.succeededKeys !== undefined
        ? { succeededKeys: result.succeededKeys }
        : {}),
      ...(result.failed !== undefined ? { failed: result.failed } : {}),
      ...(result.unknown !== undefined ? { unknown: result.unknown } : {}),
    };
    if (
      askedCount > 0 &&
      succeededCount === 0 &&
      failed.length + unknown.length >= askedCount
    ) {
      if (unknown.length > 0) {
        return toolError('outcome_unknown', unknown[0].reason, {
          ...providerRecords,
          hint: CHECK_UNKNOWN_HINT,
        });
      }
      return toolError('failed', failed[0].reason, {
        ...providerRecords,
        hint: 'Inspect the per-row reasons in "failed" and verify row state with view_inspect before retrying.',
      });
    }
    const providerWarnings = partlyDone(
      succeededCount,
      failed.length,
      unknown.length,
    );
    return toToolJsonObject({
      ok: true,
      kind: 'completed',
      actionId: plan.actionId,
      ...providerRecords,
      ...(providerWarnings.length > 0 ? { warnings: providerWarnings } : {}),
    });
  }

  const declared = plan.declaredAction;
  if (!declared) {
    return toolError(
      'unsupported',
      `Action "${plan.actionId}" has no executable runner.`,
      {
        hint: 'This action requires a host actionProvider.runAction runner and cannot be executed automatically.',
      },
    );
  }
  if (plan.hasForm) {
    return toolError(
      'unsupported',
      `Action "${plan.actionId}" requires opening a form; provide an actionProvider to open its dialog.`,
      {
        hint: 'Ask the user to invoke this form-backed action in the UI (or wire an actionProvider that opens its dialog).',
      },
    );
  }

  const input: ActionInput = plan.input;

  const succeededKeys: RecordKey[] = [];
  const failed: { key: RecordKey; reason: string }[] = [];
  const unknown: { key: RecordKey; reason: string }[] = [];
  const keys = plan.resolvedRowKeys;
  // The records are still those of whoever confirmed: `defineConfirmedTool`
  // has compared their caller right before.
  const sameCallerStill = callerKept(deps, plan, confirmedBy);
  let callerChanged = false;
  let started = 0;
  while (started < keys.length && !ctx.signal.aborted) {
    // The next record would be sent as whoever is signed in by now.
    callerChanged = !sameCallerStill();
    if (callerChanged) break;
    const key = keys[started];
    started += 1;
    const settled = await settleAction(
      options =>
        runOne(
          declared,
          confirmedRows.get(key),
          input,
          nowDate,
          options,
          // Read at the record's turn: the view may be read again meanwhile.
          collectLoadedRows(plan.binding).get(key),
        ),
      { timeout: declared.timeout, signal: ctx.signal },
    );
    if (settled.kind === 'done') succeededKeys.push(key);
    else
      (settled.kind === 'unknown' ? unknown : failed).push({
        key,
        reason: resolveText(settled.reason, resolver),
      });
  }

  if (succeededKeys.length > 0 || unknown.length > 0) {
    plan.binding.runtime.refresh();
  }
  const notStarted = keys.slice(started);
  const records = {
    succeededKeys,
    ...(failed.length > 0 ? { failed } : {}),
    ...(unknown.length > 0 ? { unknown } : {}),
    ...(notStarted.length > 0 ? { notStarted } : {}),
  };
  if (
    unknown.length > 0 &&
    (succeededKeys.length === 0 || notStarted.length > 0)
  ) {
    return toolError('outcome_unknown', unknown[0].reason, {
      ...records,
      hint: callerChanged
        ? `${CALLER_CHANGED_MESSAGE} ${CHECK_UNKNOWN_HINT}`
        : CHECK_UNKNOWN_HINT,
    });
  }
  if (callerChanged) {
    return toolError('aborted', CALLER_CHANGED_MESSAGE, {
      ...records,
      hint: CALLER_CHANGED_HINT,
    });
  }
  if (notStarted.length > 0) {
    return toolError('aborted', 'Action execution was aborted.', {
      ...records,
      hint: 'Execution was cancelled; check succeededKeys/failed before deciding whether to run the action for "notStarted".',
    });
  }
  if (succeededKeys.length === 0 && failed.length > 0) {
    return toolError('failed', failed[0].reason, {
      ...records,
      hint: 'Inspect the per-row reasons in "failed" and verify row state with view_inspect before retrying.',
    });
  }
  const warnings = partlyDone(
    succeededKeys.length,
    failed.length,
    unknown.length,
  );
  return toToolJsonObject({
    ok: true,
    kind: 'completed',
    actionId: plan.actionId,
    ...records,
    ...(warnings.length > 0 ? { warnings } : {}),
  });
}

/** What a run that was not done for every record says beside its lists. */
function partlyDone(
  succeeded: number,
  failed: number,
  unknown: number,
): string[] {
  const warnings: string[] = [];
  if (failed > 0)
    warnings.push(
      `Action completed partially: ${succeeded} row(s) succeeded, ${failed} failed. Inspect "failed" for per-row reasons.`,
    );
  if (unknown > 0)
    warnings.push(
      `${unknown} row(s) of "unknown" were sent, and what came of them is not known. ${CHECK_UNKNOWN_HINT}`,
    );
  return warnings;
}

/** Creates the fail-closed `view_run_action` write tool with policy whitelisting and anti-TOCTOU confirmation. */
export function createViewRunActionTool(deps: RunActionDeps): WowTool {
  const now = deps.now ?? Date.now;
  const locale: ToolLocale = deps.locale ?? 'en';

  return defineConfirmedTool<
    ToolJsonObject,
    ResolvedActionPlan,
    FrozenActionSnapshot
  >({
    name: 'view_run_action',
    title: toolTitleOf(VIEW_TOOL_TITLES, 'view_run_action', deps),
    description:
      'Invoke a whitelisted record action (global, row, detail, bulk, or kanban lane move) after explicit user confirmation. Enforces actionPolicy whitelists, blocks danger actions by default, caps bulk count, and verifies target rows against stale confirmations.',
    domain: 'view',
    risk: 'confirm',
    parameters: VIEW_RUN_ACTION_SCHEMA,
    now,
    abortedMessage: 'Action execution was aborted.',
    abortedHint: ABORTED_HINT,
    staleMissingMessage:
      'Confirmation snapshot is missing or expired. Please confirm again before running the action.',
    staleChangedMessage:
      'Target view or row selection changed after confirmation was displayed. Please re-inspect and confirm again.',
    staleHint:
      'Call view_inspect to verify the active view and row selection, then request fresh user confirmation.',
    beforeExecute: () =>
      deps.policy.enabled
        ? undefined
        : toolError(
            'forbidden',
            'Record action execution is disabled by actionPolicy.',
            {
              hint: 'Action execution is disabled by host policy; do not retry and inform the user.',
            },
          ),
    plan: (args): ConfirmedPlanOutcome<ResolvedActionPlan> =>
      buildActionPlan(deps, args, new Date(now())),
    freeze: plan => ({
      targetId: plan.targetId,
      runtimeId: plan.runtimeId,
      actionId: plan.actionId,
      place: plan.place,
      resolvedRowKeys: [...plan.resolvedRowKeys],
      rowByKey: new Map(
        plan.resolvedRowKeys.flatMap(rowKey => {
          const row = plan.rowByKey.get(rowKey);
          return row ? [[rowKey, row] as const] : [];
        }),
      ),
      ...(plan.moveToLane !== undefined ? { moveToLane: plan.moveToLane } : {}),
      ...(plan.choice !== undefined ? { choice: plan.choice.value } : {}),
    }),
    callerOf: args => surfaceCallerOf(deps.registry, args.targetId, ['record']),
    prompt: plan => buildActionConfirmationPrompt(plan, locale),
    unavailablePrompt: reason =>
      buildActionUnavailableConfirmationPrompt(locale, reason),
    matches: (frozen, plan) =>
      frozen.targetId === plan.targetId &&
      frozen.runtimeId === plan.runtimeId &&
      frozen.actionId === plan.actionId &&
      frozen.place === plan.place &&
      frozen.moveToLane === plan.moveToLane &&
      frozen.choice === plan.choice?.value &&
      stableFingerprint(frozen.resolvedRowKeys) ===
        stableFingerprint(plan.resolvedRowKeys),
    execute: (_args, ctx, plan, frozen, confirmedBy) =>
      runResolvedActionPlan(
        deps,
        plan,
        frozen.rowByKey,
        confirmedBy,
        new Date(now()),
        ctx,
      ),
  });
}
