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

import type { RecordKey } from '@ahoo-wang/wow-view-engine';
import type {
  PendingAction,
  RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import type { FormSubmitResult } from '../view/types.js';

/** A submission under way, waiting for its run to come to something. */
export interface PendingSubmitWaiter {
  readonly prevOutcome: RecordActionsController['outcome'];
  readonly prevReturned: PendingAction['returned'];
  /** The records it was sent for: each is to be accounted for in the answer. */
  readonly sentKeys: readonly RecordKey[];
  sawRunning: boolean;
  readonly resolve: (result: FormSubmitResult) => void;
  readonly cleanupAbort: () => void;
}

type RunOutcome = Pick<
  NonNullable<RecordActionsController['outcome']>,
  'succeeded' | 'failed' | 'refused' | 'unknown' | 'skipped'
>;

const NO_OUTCOME: RunOutcome = {
  succeeded: [],
  failed: [],
  refused: [],
  unknown: [],
  skipped: [],
};

const UNREPORTED =
  'The run did not say what became of this record: whether it took is unknown.';

/**
 * What a submission nobody waits for any more answers. A waiter is there from
 * the moment the run starts, so what it sent is under way.
 */
export function unanswered(why: string): FormSubmitResult {
  return {
    ok: false,
    code: 'outcome_unknown',
    message: `${why} after the submission was sent: whether it took is unknown.`,
  };
}

function settle(
  waiterRef: { current: PendingSubmitWaiter | null },
  waiter: PendingSubmitWaiter,
  result: FormSubmitResult,
): void {
  waiterRef.current = null;
  waiter.cleanupAbort();
  waiter.resolve(result);
}

/** Settles the waiter, if there is one, of a submission nobody waits for any more. */
export function abandonSubmitWaiter(
  waiterRef: { current: PendingSubmitWaiter | null },
  why: string,
): void {
  const waiter = waiterRef.current;
  if (waiter) settle(waiterRef, waiter, unanswered(why));
}

/**
 * `outcome` with nothing sent left unsaid: a record the run did not report
 * came back with the form (`back`), or what became of it is not known.
 */
function wholeOutcome(
  sentKeys: readonly RecordKey[],
  outcome: RunOutcome,
  back: readonly { readonly key: RecordKey; readonly reason: string }[] = [],
): RunOutcome {
  const told = new Set<RecordKey>([
    ...outcome.succeeded,
    ...outcome.skipped,
    ...[...outcome.failed, ...outcome.refused, ...outcome.unknown].map(
      ({ key }) => key,
    ),
  ]);
  const returned = back.filter(({ key }) => !told.has(key));
  for (const { key } of returned) told.add(key);
  return {
    ...outcome,
    failed: [...outcome.failed, ...returned],
    unknown: [
      ...outcome.unknown,
      ...sentKeys
        .filter(key => !told.has(key))
        .map(key => ({ key, reason: UNREPORTED })),
    ],
  };
}

/**
 * What a run came to, told whole: no record is left out of what it lists.
 * `returnedKeys` are the records its form is open again for, if any.
 */
function resultOf(
  outcome: RunOutcome,
  returnedKeys: readonly RecordKey[] = [],
): FormSubmitResult {
  const { succeeded, failed, refused, unknown, skipped } = outcome;
  const reasonsOf = (records: typeof failed) =>
    records.map(({ key, reason }) => ({ key, reason }));
  const data = {
    doneCount: succeeded.length,
    doneKeys: [...succeeded],
    ...(failed.length > 0 ? { failed: reasonsOf(failed) } : {}),
    ...(refused.length > 0 ? { refused: reasonsOf(refused) } : {}),
    ...(unknown.length > 0 ? { unknown: reasonsOf(unknown) } : {}),
    ...(skipped.length > 0 ? { notStarted: [...skipped] } : {}),
    ...(returnedKeys.length > 0 ? { returnedKeys: [...returnedKeys] } : {}),
  };
  if (unknown.length > 0)
    return {
      ok: false,
      code: 'outcome_unknown',
      message: unknown[0].reason,
      data,
    };
  if (skipped.length > 0)
    return {
      ok: false,
      code: 'aborted',
      message: `Action run was stopped: done for ${succeeded.length} record(s), not started for ${skipped.length}.`,
      data,
    };
  const [first] = [...failed, ...refused];
  if (first !== undefined)
    return {
      ok: false,
      code: 'failed',
      message: first.reason || 'Action execution failed.',
      data,
    };
  return {
    ok: true,
    message: `Completed for ${succeeded.length} record(s).`,
    data,
  };
}

/**
 * What a run whose form came back answers. Where every record it was sent for
 * came back with the form, only the input was refused: `validation_failed`.
 * Otherwise some records are done, unknown or not started, and sending the
 * form again without knowing which would do them twice, so each is told as
 * after any run, with the ones the form is open again for.
 */
function returnedResult(
  sentKeys: readonly RecordKey[],
  pending: PendingAction,
  returned: NonNullable<PendingAction['returned']>,
  outcome: RunOutcome,
): FormSubmitResult {
  const back = new Set(pending.keys);
  const why =
    returned.reason ??
    Object.values(pending.invalid)[0] ??
    'Action input was refused.';
  const input = {
    fieldErrors: pending.invalid,
    ...(returned.reason ? { formErrors: [returned.reason] } : {}),
  };
  const onlyInputRefused =
    sentKeys.every(key => back.has(key)) &&
    outcome.succeeded.length === 0 &&
    outcome.unknown.length === 0 &&
    outcome.skipped.length === 0 &&
    outcome.refused.length === 0 &&
    outcome.failed.every(({ key }) => back.has(key));
  if (onlyInputRefused)
    return { ok: false, code: 'validation_failed', message: why, ...input };

  const whole = wholeOutcome(
    sentKeys,
    outcome,
    pending.keys.map(key => ({ key, reason: why })),
  );
  return { ...resultOf(whole, pending.keys), ...input };
}

/**
 * Settles an active {@link PendingSubmitWaiter} when a
 * {@link RecordActionsController}'s `running`, `outcome`, or `pending.returned`
 * state transitions. Used by `ViewToolRegistry.syncActionController`.
 */
export function settlePendingSubmitWaiter(
  waiterRef: { current: PendingSubmitWaiter | null },
  controller: RecordActionsController | null,
  hasOpenForm: boolean,
): void {
  const waiter = waiterRef.current;
  if (!waiter) return;
  const running = controller?.running ?? null;
  if (running !== null) {
    waiter.sawRunning = true;
    return;
  }
  const pending = controller?.pending ?? null;
  const returned = pending?.returned;
  const outcome =
    controller?.outcome && controller.outcome !== waiter.prevOutcome
      ? controller.outcome
      : null;

  // Both change in one update of the engine: the form that came back is not
  // all there is to tell.
  if (pending && returned !== undefined && returned !== waiter.prevReturned) {
    settle(
      waiterRef,
      waiter,
      returnedResult(waiter.sentKeys, pending, returned, outcome ?? NO_OUTCOME),
    );
    return;
  }

  if (outcome) {
    const whole = wholeOutcome(waiter.sentKeys, outcome);
    settle(waiterRef, waiter, resultOf(whole));
    return;
  }

  if (waiter.sawRunning) {
    abandonSubmitWaiter(waiterRef, 'The run ended without an outcome');
    return;
  }
  if (!hasOpenForm) {
    settle(waiterRef, waiter, {
      ok: false,
      code: 'rejected',
      message: 'Action dialog closed before completing.',
    });
  }
}
