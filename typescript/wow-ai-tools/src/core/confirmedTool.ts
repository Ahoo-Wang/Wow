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
  ToolConfirmDecision,
  ToolConfirmationPrompt,
  ToolJsonObject,
  ToolPrecheckContext,
  ToolSchemaObject,
  WowTool,
  WowToolErrorCode,
} from './contract.js';
import {
  ConfirmationSnapshotStore,
  DEFAULT_MAX_SNAPSHOTS,
  optionalSnapshotKeyOf,
  stableFingerprint,
} from './snapshots.js';

/** Outcome returned by a confirmed tool's planning stage. */
export type ConfirmedPlanOutcome<Plan> =
  | { readonly ok: true; readonly plan: Plan }
  | {
      readonly ok: false;
      readonly code: WowToolErrorCode;
      readonly message: string;
      readonly hint?: string;
      readonly details?: Readonly<Record<string, unknown>>;
      readonly error?: ToolJsonObject;
      readonly unavailableReason?: string;
    };

interface StoredConfirmation<Frozen> {
  readonly frozen: Frozen;
  readonly shownAt: number;
  readonly callerEpoch?: number;
}

/** Declarative specification for a fail-closed, anti-TOCTOU confirmed write tool. */
export interface ConfirmedToolSpec<
  Args extends ToolJsonObject,
  Plan,
  Frozen = Plan,
> {
  readonly name: string;
  readonly title: string;
  readonly description: string;
  readonly domain: WowTool<Args>['domain'];
  readonly risk: 'confirm' | 'destructive';
  readonly parameters: ToolSchemaObject;
  readonly now?: () => number;
  readonly ttlMs?: number;
  readonly requireConfirmedAt?: boolean;
  readonly replanOnExecute?: boolean;
  readonly takeByCallBeforePlan?: boolean;
  readonly abortedMessage: string;
  readonly abortedHint?: string;
  readonly confirmationRequiredMessage?: string;
  readonly confirmationRequiredHint?: string;
  readonly staleMissingMessage: string;
  readonly staleMissingHint?: string;
  readonly staleChangedMessage: string;
  readonly staleHint: string;

  /** Optional custom precheck; defaults to running `plan` and converting `!ok` to `{ allowed: false }`. */
  readonly precheck?: (
    args: Args,
    ctx?: ToolPrecheckContext,
  ) => ToolConfirmDecision | Promise<ToolConfirmDecision>;

  /** Optional guard run before `confirmedAt` verification (e.g. policy enabled check). */
  readonly beforeExecute?: (
    args: Args,
    ctx: ToolCallContext,
  ) => ToolJsonObject | undefined;

  /** Optional guard run after `confirmedAt` verification and before planning. */
  readonly afterConfirmedAt?: (
    args: Args,
    ctx: ToolCallContext,
  ) => ToolJsonObject | undefined;

  /** Optional guard run after taking the stored snapshot and before stale comparison. */
  readonly afterTake?: (
    plan: Plan,
    ctx: ToolCallContext,
  ) => ToolJsonObject | undefined | Promise<ToolJsonObject | undefined>;

  /** Resolves live state into a deterministic plan. */
  readonly plan: (
    args: Args,
    ctx: ToolCallContext,
    phase: 'precheck' | 'confirmation' | 'execute',
    byCall?: Frozen,
  ) => ConfirmedPlanOutcome<Plan> | Promise<ConfirmedPlanOutcome<Plan>>;

  /** Fallback snapshot key used when the host omits `ctx.callId`. */
  readonly fallbackKey: (
    args: Args,
    plan: Plan,
    ctx: ToolCallContext,
  ) => string;

  /** Fallback key used when `replanOnExecute` is `false`. */
  readonly fallbackKeyWithoutPlan?: (
    args: Args,
    ctx: ToolCallContext,
  ) => string;

  /** Captures the anti-TOCTOU snapshot stored when the confirmation prompt is shown. */
  readonly freeze: (plan: Plan) => Frozen;

  /** Optional monotonic caller epoch (e.g. `ViewEngine.callerEpoch`) to detect user/space switches. */
  readonly callerEpochOf?: (plan: Plan) => number | undefined;

  /** Optional live caller epoch lookup when `replanOnExecute` is `false`. */
  readonly liveCallerEpoch?: (args: Args) => number | undefined;

  /** Builds the user-facing confirmation prompt for a valid plan. */
  readonly prompt: (plan: Plan, args: Args) => ToolConfirmationPrompt;

  /** Builds the refusal/unavailable prompt when planning fails during `confirmation()`. */
  readonly unavailablePrompt: (
    reason: string,
    args: Args,
    details?: Readonly<Record<string, unknown>>,
  ) => ToolConfirmationPrompt;

  /** Verifies that the snapshot frozen at confirmation time still matches the live plan. */
  readonly matches?: (frozen: Frozen, plan: Plan) => boolean;

  /** Executes the confirmed side effect. */
  readonly execute: (
    args: Args,
    ctx: ToolCallContext,
    plan: Plan,
    frozen: Frozen,
  ) => ToolJsonObject | Promise<ToolJsonObject>;
}

function errorResult(
  code: WowToolErrorCode,
  message: string,
  extra?: Readonly<Record<string, unknown>>,
): ToolJsonObject {
  const merged: Record<string, unknown> = {
    ok: false,
    code,
    message,
    ...extra,
  };
  const hint =
    typeof extra?.hint === 'string' && extra.hint.trim() !== ''
      ? extra.hint
      : undefined;
  if (hint !== undefined && merged.hints === undefined) {
    merged.hints = [hint];
  }
  return merged as ToolJsonObject;
}

function isPromiseLike<T>(value: T | Promise<T>): value is Promise<T> {
  return (
    typeof value === 'object' &&
    value !== null &&
    'then' in value &&
    typeof (value as PromiseLike<T>).then === 'function'
  );
}

function formatPlanFailure<Plan>(
  outcome: Extract<ConfirmedPlanOutcome<Plan>, { readonly ok: false }>,
): ToolJsonObject {
  if (outcome.error) return outcome.error;
  return errorResult(outcome.code, outcome.message, {
    ...(outcome.hint !== undefined ? { hint: outcome.hint } : {}),
    ...(outcome.details ?? {}),
  });
}

/**
 * Builds a fail-closed confirmed write {@link WowTool} backed by a single
 * bounded anti-TOCTOU {@link ConfirmationSnapshotStore}, uniform `AbortSignal`
 * cleanup, `confirmedAt < shownAt` checks, no-`callId` fallback eviction, and
 * optional monotonic `callerEpoch` invalidation.
 */
export function defineConfirmedTool<
  Args extends ToolJsonObject,
  Plan,
  Frozen = Plan,
>(spec: ConfirmedToolSpec<Args, Plan, Frozen>): WowTool<Args> {
  const now = spec.now ?? Date.now;
  const snapshots = new ConfirmationSnapshotStore<StoredConfirmation<Frozen>>({
    ...(spec.ttlMs !== undefined ? { ttlMs: spec.ttlMs } : {}),
    now,
  });
  const shownByArgs = new Map<string, Set<string>>();

  const trackNoCallKey = (args: Args, key: string): void => {
    const argsKey = stableFingerprint(args);
    const keys = shownByArgs.get(argsKey) ?? new Set<string>();
    shownByArgs.delete(argsKey);
    shownByArgs.set(argsKey, keys.add(key));
    if (shownByArgs.size > DEFAULT_MAX_SNAPSHOTS) {
      const oldest = shownByArgs.keys().next().value;
      if (oldest !== undefined) shownByArgs.delete(oldest);
    }
  };

  return {
    name: spec.name,
    title: spec.title,
    description: spec.description,
    domain: spec.domain,
    safety: 'write',
    risk: spec.risk,
    confirm: 'user',
    parameters: spec.parameters,
    precheck: (args, ctx) => {
      if (spec.precheck) return spec.precheck(args, ctx);
      const signal = ctx?.signal ?? new AbortController().signal;
      const toDecision = (
        outcome: ConfirmedPlanOutcome<Plan>,
      ): ToolConfirmDecision =>
        outcome.ok
          ? { allowed: true }
          : { allowed: false, reason: outcome.message };
      const planned = spec.plan(args, { signal }, 'precheck');
      return isPromiseLike(planned)
        ? planned.then(toDecision)
        : toDecision(planned);
    },
    confirmation: (args, ctx) => {
      const finish = (
        outcome: ConfirmedPlanOutcome<Plan>,
      ): ToolConfirmationPrompt => {
        if (!outcome.ok) {
          return spec.unavailablePrompt(
            outcome.unavailableReason ?? outcome.message,
            args,
            outcome.details,
          );
        }
        const callKey = optionalSnapshotKeyOf(ctx);
        const key = callKey ?? spec.fallbackKey(args, outcome.plan, ctx);
        if (callKey === undefined) trackNoCallKey(args, key);
        const epoch = spec.callerEpochOf?.(outcome.plan);
        snapshots.put(
          key,
          {
            frozen: spec.freeze(outcome.plan),
            shownAt: now(),
            ...(epoch !== undefined ? { callerEpoch: epoch } : {}),
          },
          ctx.signal,
        );
        return spec.prompt(outcome.plan, args);
      };
      const planned = spec.plan(args, ctx, 'confirmation');
      return isPromiseLike(planned) ? planned.then(finish) : finish(planned);
    },
    discardConfirmation: (args, ctx) => {
      const callKey = optionalSnapshotKeyOf(ctx);
      if (callKey !== undefined) {
        snapshots.delete(callKey);
        return;
      }
      const argsKey = stableFingerprint(args);
      for (const shown of shownByArgs.get(argsKey) ?? []) {
        snapshots.delete(shown);
      }
      shownByArgs.delete(argsKey);
      if (spec.fallbackKeyWithoutPlan) {
        snapshots.delete(spec.fallbackKeyWithoutPlan(args, ctx));
      }
    },
    execute: async (args, ctx): Promise<ToolJsonObject> => {
      if (ctx.signal.aborted) {
        return errorResult('aborted', spec.abortedMessage, {
          ...(spec.abortedHint !== undefined ? { hint: spec.abortedHint } : {}),
        });
      }
      const beforeError = spec.beforeExecute?.(args, ctx);
      if (beforeError) return beforeError;

      if (spec.requireConfirmedAt !== false && ctx.confirmedAt === undefined) {
        return errorResult(
          'confirmation_required',
          spec.confirmationRequiredMessage ??
            `${spec.name} requires explicit user confirmation before executing.`,
          {
            hint:
              spec.confirmationRequiredHint ??
              'Present the confirmation prompt to the user first and execute only after confirmation.',
          },
        );
      }
      const afterError = spec.afterConfirmedAt?.(args, ctx);
      if (afterError) return afterError;

      const callKey = optionalSnapshotKeyOf(ctx);
      if (spec.replanOnExecute === false) {
        const key = callKey ?? spec.fallbackKeyWithoutPlan!(args, ctx);
        const stored = snapshots.take(key);
        const stale =
          !stored ||
          (ctx.confirmedAt !== undefined && ctx.confirmedAt < stored.shownAt) ||
          (stored.callerEpoch !== undefined &&
            spec.liveCallerEpoch?.(args) !== stored.callerEpoch);
        if (stale) {
          return errorResult(
            'stale_confirmation',
            !stored ? spec.staleMissingMessage : spec.staleChangedMessage,
            {
              hint: !stored
                ? (spec.staleMissingHint ?? spec.staleHint)
                : spec.staleHint,
            },
          );
        }
        return spec.execute(
          args,
          ctx,
          undefined as unknown as Plan,
          stored.frozen,
        );
      }

      const byCall =
        spec.takeByCallBeforePlan && callKey !== undefined
          ? snapshots.take(callKey)
          : undefined;
      const outcome = await spec.plan(args, ctx, 'execute', byCall?.frozen);
      if (!outcome.ok) return formatPlanFailure(outcome);

      const stored =
        spec.takeByCallBeforePlan && callKey !== undefined
          ? byCall
          : snapshots.take(
              callKey ?? spec.fallbackKey(args, outcome.plan, ctx),
            );
      const afterTakeError = await spec.afterTake?.(outcome.plan, ctx);
      if (afterTakeError) return afterTakeError;

      const epochChanged =
        stored !== undefined &&
        stored.callerEpoch !== undefined &&
        spec.callerEpochOf?.(outcome.plan) !== stored.callerEpoch;
      const stale =
        !stored ||
        (ctx.confirmedAt !== undefined && ctx.confirmedAt < stored.shownAt) ||
        epochChanged ||
        (spec.matches !== undefined &&
          !spec.matches(stored.frozen, outcome.plan));
      if (stale) {
        return errorResult(
          'stale_confirmation',
          !stored ? spec.staleMissingMessage : spec.staleChangedMessage,
          {
            hint: !stored
              ? (spec.staleMissingHint ?? spec.staleHint)
              : spec.staleHint,
          },
        );
      }
      return spec.execute(args, ctx, outcome.plan, stored.frozen);
    },
  };
}
