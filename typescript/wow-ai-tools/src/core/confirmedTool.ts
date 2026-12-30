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
  snapshotKeyOf,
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

/** Whose data a call works on: what reads it, and its count of callers so far. */
export interface CallerMark {
  /** What reads for the caller, a view engine: another one is another caller. */
  readonly source: object;
  /** How often `source` has changed callers (`ViewEngine.callerEpoch`). */
  readonly epoch: number;
  /**
   * The host's own engine, read beside `source`: a host may take another one
   * for the next user while a view of the former is still open. `null`, or
   * left out: the host gave none.
   */
  readonly host?: { readonly source: object; readonly epoch: number } | null;
}

/**
 * Whether the caller read as `after` is still the one read as `before`.
 * `null`, a host that keeps nothing to tell callers by, equals itself;
 * `undefined`, a caller that could not be read, equals nothing. The host's
 * engine must be the same where `before` has one; where it has none there is
 * nothing to compare, and `source` alone decides.
 */
export function sameCaller(
  before: CallerMark | null | undefined,
  after: CallerMark | null | undefined,
): boolean {
  if (before === undefined || after === undefined) return false;
  if (before === null || after === null) return before === after;
  if (before.source !== after.source || before.epoch !== after.epoch)
    return false;
  const host = before.host ?? null;
  return (
    host === null ||
    (host.source === after.host?.source && host.epoch === after.host.epoch)
  );
}

const CALLER_CHANGED_REASON =
  'Who is signed in changed while this was being prepared, or could not be read: nothing was kept to approve. Ask for it again.';

interface StoredConfirmation<Frozen> {
  readonly frozen: Frozen;
  readonly shownAt: number;
  readonly caller?: CallerMark | null;
}

interface ConfirmedToolBaseSpec<Args extends ToolJsonObject, Plan, Frozen> {
  readonly name: string;
  readonly title: string;
  readonly description: string;
  readonly domain: WowTool<Args>['domain'];
  readonly risk: 'confirm' | 'destructive';
  readonly parameters: ToolSchemaObject;
  readonly now?: () => number;
  readonly ttlMs?: number;
  readonly requireConfirmedAt?: boolean;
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

  /** Captures the anti-TOCTOU snapshot stored when the confirmation prompt is shown. */
  readonly freeze: (plan: Plan) => Frozen;

  /**
   * Whose data the call works on now. Read before and after the plan is made
   * for a prompt, and right before `execute`; where two readings differ,
   * nothing runs. `null`: the host keeps no engine to tell callers by.
   * `undefined`: it cannot be read, so the call is refused. A tool that sets
   * no hook is not held to a caller.
   */
  readonly callerOf?: (args: Args) => CallerMark | null | undefined;

  /** Builds the user-facing confirmation prompt for a valid plan. */
  readonly prompt: (plan: Plan, args: Args) => ToolConfirmationPrompt;

  /** Builds the refusal/unavailable prompt when planning fails during `confirmation()`. */
  readonly unavailablePrompt: (
    reason: string,
    args: Args,
    details?: Readonly<Record<string, unknown>>,
  ) => ToolConfirmationPrompt;

  /**
   * Executes the confirmed side effect. `confirmedBy` is what `callerOf` read
   * as the prompt was shown, for a tool that asks again while it runs.
   */
  readonly execute: (
    args: Args,
    ctx: ToolCallContext,
    plan: Plan,
    frozen: Frozen,
    confirmedBy: CallerMark | null | undefined,
  ) => ToolJsonObject | Promise<ToolJsonObject>;
}

/**
 * Declarative specification for a fail-closed, anti-TOCTOU confirmed write tool.
 *
 * Tools that re-plan on execute (`replanOnExecute !== false`) must supply
 * `matches` to verify the frozen confirmation snapshot against the live plan.
 */
export type ConfirmedToolSpec<
  Args extends ToolJsonObject,
  Plan,
  Frozen = Plan,
> = ConfirmedToolBaseSpec<Args, Plan, Frozen> &
  (
    | {
        readonly replanOnExecute: false;
        readonly matches?: never;
      }
    | {
        readonly replanOnExecute?: true;
        /** Verifies that the snapshot frozen at confirmation time still matches the live plan. */
        readonly matches: (frozen: Frozen, plan: Plan) => boolean;
      }
  );

/** Builds a structured tool error record, promoting a non-blank `hint` to `hints` when absent. */
export function buildToolError(
  code: string,
  message: string,
  extra?: Readonly<Record<string, unknown>>,
): Record<string, unknown> {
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
  if (hint !== undefined && merged.hints === undefined) merged.hints = [hint];
  return merged;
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
  return buildToolError(outcome.code, outcome.message, {
    ...(outcome.hint !== undefined ? { hint: outcome.hint } : {}),
    ...(outcome.details ?? {}),
  }) as ToolJsonObject;
}

/**
 * Builds a fail-closed confirmed write {@link WowTool} backed by a single
 * bounded anti-TOCTOU {@link ConfirmationSnapshotStore}, uniform `AbortSignal`
 * cleanup, `confirmedAt < shownAt` checks, uniform turn/tool/args keying when
 * `ctx.callId` is omitted, and optional invalidation when the caller changes.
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

  const snapshotKey = (args: Args, ctx: ToolCallContext): string =>
    snapshotKeyOf(ctx, `${spec.name}#${stableFingerprint(args)}`);

  const callerChanged = (
    then: CallerMark | null | undefined,
    args: Args,
  ): boolean =>
    spec.callerOf !== undefined && !sameCaller(then, spec.callerOf(args));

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
      const key = snapshotKey(args, ctx);
      // Before anything that may throw: asked for again, what was shown for
      // the same call before is not to approve, whatever comes of this one.
      snapshots.delete(key);
      const caller = spec.callerOf?.(args);
      const finish = (
        outcome: ConfirmedPlanOutcome<Plan>,
      ): ToolConfirmationPrompt => {
        if (!outcome.ok) {
          // Nor what another request for the same call has shown meanwhile.
          snapshots.delete(key);
          return spec.unavailablePrompt(
            outcome.unavailableReason ?? outcome.message,
            args,
            outcome.details,
          );
        }
        if (callerChanged(caller, args)) {
          // The plan may hold the former caller's data: neither shown nor kept.
          snapshots.delete(key);
          return spec.unavailablePrompt(CALLER_CHANGED_REASON, args);
        }
        // Before it is kept: a prompt that throws has shown nothing to approve.
        const prompt = spec.prompt(outcome.plan, args);
        snapshots.put(
          key,
          {
            frozen: spec.freeze(outcome.plan),
            shownAt: now(),
            ...(caller !== undefined ? { caller } : {}),
          },
          ctx.signal,
        );
        return prompt;
      };
      const planned = spec.plan(args, ctx, 'confirmation');
      return isPromiseLike(planned) ? planned.then(finish) : finish(planned);
    },
    discardConfirmation: (args, ctx) => {
      snapshots.delete(snapshotKey(args, ctx));
    },
    execute: async (args, ctx): Promise<ToolJsonObject> => {
      if (ctx.signal.aborted) {
        return buildToolError('aborted', spec.abortedMessage, {
          ...(spec.abortedHint !== undefined ? { hint: spec.abortedHint } : {}),
        }) as ToolJsonObject;
      }
      const beforeError = spec.beforeExecute?.(args, ctx);
      if (beforeError) return beforeError;

      if (spec.requireConfirmedAt !== false && ctx.confirmedAt === undefined) {
        return buildToolError(
          'confirmation_required',
          spec.confirmationRequiredMessage ??
            `${spec.name} requires explicit user confirmation before executing.`,
          {
            hint:
              spec.confirmationRequiredHint ??
              'Present the confirmation prompt to the user first and execute only after confirmation.',
          },
        ) as ToolJsonObject;
      }
      const afterError = spec.afterConfirmedAt?.(args, ctx);
      if (afterError) return afterError;

      const staleError = (stored: unknown): ToolJsonObject =>
        buildToolError(
          'stale_confirmation',
          !stored ? spec.staleMissingMessage : spec.staleChangedMessage,
          {
            hint: !stored
              ? (spec.staleMissingHint ?? spec.staleHint)
              : spec.staleHint,
          },
        ) as ToolJsonObject;

      const key = snapshotKey(args, ctx);
      if (spec.replanOnExecute === false) {
        const stored = snapshots.take(key);
        const stale =
          !stored ||
          (ctx.confirmedAt !== undefined && ctx.confirmedAt < stored.shownAt) ||
          callerChanged(stored.caller, args);
        if (stale) return staleError(stored);
        return spec.execute(
          args,
          ctx,
          undefined as unknown as Plan,
          stored.frozen,
          stored.caller,
        );
      }

      const hasCallId = ctx.callId !== undefined && ctx.callId !== '';
      const byCall =
        spec.takeByCallBeforePlan && hasCallId
          ? snapshots.take(key)
          : undefined;
      const outcome = await spec.plan(args, ctx, 'execute', byCall?.frozen);
      if (!outcome.ok) return formatPlanFailure(outcome);

      const stored =
        spec.takeByCallBeforePlan && hasCallId ? byCall : snapshots.take(key);
      const afterTakeError = await spec.afterTake?.(outcome.plan, ctx);
      if (afterTakeError) return afterTakeError;

      // Read after the last await, so nothing changes between here and the run.
      const stale =
        !stored ||
        (ctx.confirmedAt !== undefined && ctx.confirmedAt < stored.shownAt) ||
        callerChanged(stored.caller, args) ||
        !spec.matches(stored.frozen, outcome.plan);
      if (stale) return staleError(stored);
      return spec.execute(
        args,
        ctx,
        outcome.plan,
        stored.frozen,
        stored.caller,
      );
    },
  };
}
