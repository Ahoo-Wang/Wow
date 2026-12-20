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
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
  WowToolErrorCode,
} from '../core/contract.js';
import type {
  ActionInput,
  RecordKey,
  RecordRow,
} from '@ahoo-wang/wow-view-engine';
import { isNamedError, runOne } from '@ahoo-wang/wow-view-engine/spi';
import type { WorkbenchActionPlace } from './types.js';
import {
  buildActionPlan,
  type ResolvedActionPlan,
  type RunActionDeps,
} from './actionPlan.js';
import {
  ConfirmationSnapshotStore,
  optionalSnapshotKeyOf as snapshotKeyOf,
  stableFingerprint,
} from '../core/snapshots.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';
import { collectLoadedRows } from './actionInput.js';
import {
  buildActionUnavailableConfirmationPrompt,
  buildViewActionConfirmationPrompt,
  type ToolLocale,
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

interface PendingActionSnapshot {
  readonly targetId: string;
  readonly runtimeId: string;
  readonly definitionId: string;
  readonly actionId: string;
  readonly place: WorkbenchActionPlace;
  readonly resolvedRowKeys: readonly RecordKey[];
  /** The records as the prompt was shown over them: the ones `run` is handed. */
  readonly rowByKey: ReadonlyMap<RecordKey, RecordRow>;
  readonly moveToLane?: string;
  readonly choice?: string | number;
  readonly shownAt: number;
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

/**
 * Runs `plan` over the records as they were confirmed (`confirmedRows`); what
 * the view has read of them since is asked as well, and never sent in their
 * place. A host's own runner is handed the keys.
 */
async function runResolvedActionPlan(
  deps: RunActionDeps,
  plan: ResolvedActionPlan,
  confirmedRows: ReadonlyMap<RecordKey, RecordRow>,
  nowDate: Date,
  ctx: ToolCallContext,
): Promise<ToolJsonObject> {
  const providerRunAction = plan.binding.actionProvider?.runAction;
  if (
    providerRunAction !== undefined &&
    (plan.declaredAction === undefined || plan.hasForm)
  ) {
    const result = await providerRunAction({
      actionId: plan.actionId,
      place: plan.place,
      ...(plan.resolvedRowKeys.length > 0
        ? { rowKeys: plan.resolvedRowKeys }
        : {}),
      ...(plan.moveToLane !== undefined ? { moveToLane: plan.moveToLane } : {}),
      signal: ctx.signal,
    });
    if (!result.ok) {
      const codeMap: Record<typeof result.code, WowToolErrorCode> = {
        not_found: 'not_found',
        disabled: 'disabled',
        refused: 'refused',
        failed: 'failed',
      };
      const hintMap: Record<typeof result.code, string> = {
        not_found:
          'Call view_inspect(include: ["actions"]) to verify the actionId and place before retrying.',
        disabled:
          'Action is currently disabled for the target row(s); check eligibility via view_inspect(include: ["actions"]).',
        refused:
          'Action was refused by business rules; review the message and do not retry unchanged.',
        failed:
          'Action execution failed; inspect the error message and refresh view state via view_inspect before retrying.',
      };
      return toolError(codeMap[result.code], result.message, {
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
    const providerWarnings =
      result.failed && result.failed.length > 0
        ? [
            `Action completed partially: ${result.succeededKeys?.length ?? 0} succeeded, ${result.failed.length} failed. Inspect "failed" for per-row reasons.`,
          ]
        : [];
    return toToolJsonObject({
      ok: true,
      kind: 'completed',
      actionId: plan.actionId,
      ...(result.message !== undefined ? { message: result.message } : {}),
      ...(result.succeededKeys !== undefined
        ? { succeededKeys: result.succeededKeys }
        : {}),
      ...(result.failed !== undefined ? { failed: result.failed } : {}),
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

  const resolver = buildTextResolver(
    plan.binding.textWords ?? deps.textWords,
    deps.registry.getHostContext().textWords,
    plan.binding.engine,
  );
  const input: ActionInput = plan.input;

  const succeededKeys: RecordKey[] = [];
  const failed: { key: RecordKey; reason: string }[] = [];
  for (const key of plan.resolvedRowKeys) {
    if (ctx.signal.aborted) {
      return toolError('aborted', 'Action execution was aborted.', {
        succeededKeys,
        failed,
        hint: 'Execution was cancelled; check succeededKeys/failed before deciding whether to retry remaining rows.',
      });
    }
    try {
      await runOne(
        declared,
        confirmedRows.get(key),
        input,
        nowDate,
        { signal: ctx.signal },
        // Read at the record's turn: the view may be read again meanwhile.
        collectLoadedRows(plan.binding).get(key),
      );
      succeededKeys.push(key);
    } catch (error) {
      const reason =
        isNamedError(error, 'ActionRefusedError') &&
        typeof (error as { readonly reason?: unknown }).reason === 'string'
          ? resolveText((error as { readonly reason: string }).reason, resolver)
          : error instanceof Error
            ? error.message
            : String(error);
      failed.push({ key, reason });
    }
  }

  if (succeededKeys.length > 0) {
    plan.binding.runtime.refresh();
  }
  if (succeededKeys.length === 0 && failed.length > 0) {
    return toolError('failed', failed[0].reason, {
      succeededKeys,
      failed,
      hint: 'Inspect the per-row reasons in "failed" and verify row state with view_inspect before retrying.',
    });
  }
  const warnings =
    failed.length > 0
      ? [
          `Action completed partially: ${succeededKeys.length} row(s) succeeded, ${failed.length} failed. Inspect "failed" for per-row reasons.`,
        ]
      : [];
  return toToolJsonObject({
    ok: true,
    kind: 'completed',
    actionId: plan.actionId,
    succeededKeys,
    ...(failed.length > 0 ? { failed } : {}),
    ...(warnings.length > 0 ? { warnings } : {}),
  });
}

/** How many callId-less prompts' arguments a discard can still find. */
const MAX_SHOWN_BY_ARGS = 256;

/**
 * The key a confirmation's snapshot is kept under: the call's, or, for a
 * host that passes no `callId`, everything the prompt showed, so an execute
 * finds only the snapshot of the run it would make.
 */
function snapshotKey(ctx: ToolCallContext, plan: ResolvedActionPlan): string {
  return (
    snapshotKeyOf(ctx) ??
    `effect#${stableFingerprint({
      targetId: plan.targetId,
      runtimeId: plan.runtimeId,
      actionId: plan.actionId,
      place: plan.place,
      rowKeys: plan.resolvedRowKeys,
      moveToLane: plan.moveToLane ?? null,
      choice: plan.choice?.value ?? null,
    })}`
  );
}

/** Creates the fail-closed `view_run_action` write tool with policy whitelisting and anti-TOCTOU confirmation. */
export function createViewRunActionTool(deps: RunActionDeps): WowTool {
  const now = deps.now ?? Date.now;
  const locale: ToolLocale = deps.locale ?? 'en';
  const snapshots = new ConfirmationSnapshotStore<PendingActionSnapshot>({
    now,
  });
  // For a host that passes no callId: every snapshot key a call's arguments
  // were shown under, so a discard finds them even when the screen moved
  // since the prompt and its plan is another (or none).
  const shownByArgs = new Map<string, Set<string>>();

  return {
    name: 'view_run_action',
    title: 'Run Record Action',
    description:
      'Invoke a whitelisted record action (global, row, detail, bulk, or kanban lane move) after explicit user confirmation. Enforces actionPolicy whitelists, blocks danger actions by default, caps bulk count, and verifies target rows against stale confirmations.',
    domain: 'view',
    safety: 'write',
    risk: 'confirm',
    confirm: 'user',
    parameters: VIEW_RUN_ACTION_SCHEMA,
    precheck: args => {
      const outcome = buildActionPlan(deps, args, new Date(now()));
      if (!outcome.ok) {
        return { allowed: false, reason: outcome.message };
      }
      return { allowed: true };
    },
    confirmation: (args, ctx): ToolConfirmationPrompt => {
      const outcome = buildActionPlan(deps, args, new Date(now()));
      if (!outcome.ok) {
        return buildActionUnavailableConfirmationPrompt(
          locale,
          outcome.message,
        );
      }
      const { plan } = outcome;
      const key = snapshotKey(ctx, plan);
      if (snapshotKeyOf(ctx) === undefined) {
        const argsKey = stableFingerprint(args);
        const keys = shownByArgs.get(argsKey) ?? new Set<string>();
        shownByArgs.delete(argsKey);
        shownByArgs.set(argsKey, keys.add(key));
        // Bounded like the snapshots: the oldest arguments go first.
        if (shownByArgs.size > MAX_SHOWN_BY_ARGS) {
          shownByArgs.delete(shownByArgs.keys().next().value!);
        }
      }
      snapshots.set(
        key,
        {
          targetId: plan.targetId,
          runtimeId: plan.runtimeId,
          definitionId: plan.definitionId,
          actionId: plan.actionId,
          place: plan.place,
          resolvedRowKeys: [...plan.resolvedRowKeys],
          rowByKey: new Map(
            plan.resolvedRowKeys.flatMap(rowKey => {
              const row = plan.rowByKey.get(rowKey);
              return row ? [[rowKey, row] as const] : [];
            }),
          ),
          ...(plan.moveToLane !== undefined
            ? { moveToLane: plan.moveToLane }
            : {}),
          ...(plan.choice !== undefined ? { choice: plan.choice.value } : {}),
          shownAt: now(),
        },
        ctx.signal,
      );
      return buildActionConfirmationPrompt(plan, locale);
    },
    discardConfirmation: (args, ctx) => {
      const callKey = snapshotKeyOf(ctx);
      if (callKey !== undefined) {
        snapshots.delete(callKey);
        return;
      }
      for (const shown of shownByArgs.get(stableFingerprint(args)) ?? []) {
        snapshots.delete(shown);
      }
      shownByArgs.delete(stableFingerprint(args));
      const outcome = buildActionPlan(deps, args, new Date(now()));
      if (outcome.ok) snapshots.delete(snapshotKey(ctx, outcome.plan));
    },
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Action execution was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      if (!deps.policy.enabled) {
        return toolError(
          'forbidden',
          'Record action execution is disabled by actionPolicy.',
          {
            hint: 'Action execution is disabled by host policy; do not retry and inform the user.',
          },
        );
      }
      if (ctx.confirmedAt === undefined) {
        return toolError(
          'confirmation_required',
          'view_run_action requires explicit user confirmation before executing.',
          {
            hint: 'Present the confirmation prompt to the user first and execute only after confirmation.',
          },
        );
      }

      const nowDate = new Date(now());
      const outcome = buildActionPlan(deps, args, nowDate);
      if (!outcome.ok) {
        return (
          outcome.error ??
          toolError(outcome.code, outcome.message, {
            ...(outcome.hint ? { hint: outcome.hint } : {}),
            ...(outcome.details ?? {}),
          })
        );
      }
      const { plan } = outcome;

      const frozen = snapshots.take(snapshotKey(ctx, plan));

      if (
        !frozen ||
        ctx.confirmedAt < frozen.shownAt ||
        frozen.targetId !== plan.targetId ||
        frozen.runtimeId !== plan.runtimeId ||
        frozen.actionId !== plan.actionId ||
        frozen.place !== plan.place ||
        frozen.moveToLane !== plan.moveToLane ||
        frozen.choice !== plan.choice?.value ||
        stableFingerprint(frozen.resolvedRowKeys) !==
          stableFingerprint(plan.resolvedRowKeys)
      ) {
        return toolError(
          'stale_confirmation',
          !frozen
            ? 'Confirmation snapshot is missing or expired. Please confirm again before running the action.'
            : 'Target view or row selection changed after confirmation was displayed. Please re-inspect and confirm again.',
          {
            hint: 'Call view_inspect to verify the active view and row selection, then request fresh user confirmation.',
          },
        );
      }

      return runResolvedActionPlan(deps, plan, frozen.rowByKey, nowDate, ctx);
    },
  };
}
