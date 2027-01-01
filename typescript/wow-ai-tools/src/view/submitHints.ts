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

import { classifyThrownSubmit } from './submitErrorClassifier.js';
import { CHECK_UNKNOWN_HINT, isRecordObject } from './text.js';
import type { FormSubmitResult } from './types.js';

/** What to do next, by the code a submission was refused with. */
const SUBMIT_RESULT_HINTS: Readonly<Record<string, string>> = {
  validation_failed:
    'Fix invalid/missing fields with form_prefill (inspect schema via form_inspect), then retry form_submit.',
  conflict:
    'A version or state conflict occurred; refresh the underlying record/form via form_inspect before retrying.',
  forbidden:
    'Submission was forbidden; do not retry the same call and inform the user.',
  not_found:
    'Target resource or form no longer exists; re-inspect active surfaces/forms first.',
  rejected:
    'Domain command was rejected; review the error message and adjust fields via form_prefill or inform the user.',
  aborted: 'Submission was cancelled; only retry if the user asks again.',
  outcome_unknown: CHECK_UNKNOWN_HINT,
  failed:
    'Submission failed; review the error message and form state via form_inspect before retrying.',
};

/** For a run that was stopped with some of its records done. */
const STOPPED_PART_WAY_HINT =
  'The run was stopped part way: "data" lists the records it was done for (doneKeys), the ones that failed, and the ones it was not started for (notStarted). Tell the user which; submit again only for the last, and only if the user asks.';

/** For a run whose form came back for only some of its records. */
const RETURNED_IN_PART_HINT =
  'The form came back for the records in data.returnedKeys alone, and is open again only for them: fix its fields with form_prefill before submitting it again. The records in data.doneKeys are done; never send them again. Tell the user what became of each record "data" lists.';

const NOT_STARTED_HINT =
  'The records in data.notStarted were not started, and the open form does not cover them: run the action again for them only if the user asks.';

const ABORT_SETTLE_GRACE_MS = 50;

/** What to do next after a submission that did not go through whole. */
export function submitHintOf(
  result: Extract<FormSubmitResult, { readonly ok: false }>,
): string {
  const data = isRecordObject(result.data) ? result.data : undefined;
  if (data?.returnedKeys !== undefined) {
    return [
      RETURNED_IN_PART_HINT,
      ...(data.unknown !== undefined
        ? [`First check the records in data.unknown. ${CHECK_UNKNOWN_HINT}`]
        : []),
      ...(data.notStarted !== undefined ? [NOT_STARTED_HINT] : []),
    ].join(' ');
  }
  if (result.code === 'aborted' && result.data !== undefined) {
    return STOPPED_PART_WAY_HINT;
  }
  return SUBMIT_RESULT_HINTS[result.code] ?? SUBMIT_RESULT_HINTS.failed;
}

/**
 * Invokes `FormToolHandle.submit` inside `form_submit`'s protected boundary:
 * refuses pre-dispatch aborts, bounds submission, synchronous throws, and
 * asynchronous rejection classification under the abort grace window, enforces
 * canonical Wow outcome checks across the cause chain before refusal shortcuts,
 * never discloses raw or nested sensitive values, and maps uncertain outcomes
 * to `outcome_unknown`.
 */
export async function runSubmitSafely(
  invoke: (options: { signal: AbortSignal }) => Promise<FormSubmitResult>,
  signal: AbortSignal,
): Promise<FormSubmitResult> {
  if (signal.aborted) {
    return {
      ok: false,
      code: 'aborted',
      message: 'Form submission was aborted.',
    };
  }
  let attempt: Promise<FormSubmitResult>;
  try {
    attempt = Promise.resolve(invoke({ signal }));
  } catch (syncError) {
    attempt = Promise.reject(syncError);
  }
  const settledAttempt = attempt.catch(error =>
    classifyThrownSubmit(error, signal),
  );
  let timer: ReturnType<typeof setTimeout> | null = null;
  let onAbort = () => {};
  const aborted = new Promise<FormSubmitResult>(resolve => {
    const startGrace = () => {
      if (timer !== null) return;
      timer = setTimeout(() => {
        resolve({
          ok: false,
          code: 'outcome_unknown',
          message:
            'The submission was stopped after it was sent: whether it took is unknown.',
        });
      }, ABORT_SETTLE_GRACE_MS);
      (timer as { unref?: () => void }).unref?.();
    };
    onAbort = startGrace;
    if (signal.aborted) startGrace();
    else signal.addEventListener('abort', onAbort, { once: true });
  });
  try {
    return await Promise.race([settledAttempt, aborted]);
  } finally {
    signal.removeEventListener('abort', onAbort);
    if (timer !== null) clearTimeout(timer);
    void settledAttempt.catch(() => {});
  }
}
