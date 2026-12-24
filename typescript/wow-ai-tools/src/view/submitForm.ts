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
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
  WowToolErrorCode,
} from '../core/contract.js';
import {
  defineConfirmedTool,
  type ConfirmedPlanOutcome,
} from '../core/confirmedTool.js';
import type {
  FormSnapshot,
  FormSubmitPolicy,
  FormToolHandle,
  ViewToolRegistry,
} from './types.js';
import {
  applyOutputBudget,
  type BudgetShrinkStep,
  DEFAULT_MAX_OUTPUT_BYTES,
} from '../core/budget.js';
import { isSensitiveFieldOnForm, redactSensitiveValues } from './redact.js';
import { sentOf, shownSubmit } from './submitFormShown.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  CHECK_UNKNOWN_HINT,
  formatBoundedList,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJson,
  toToolJsonObject,
} from './text.js';
import {
  buildFormSubmitConfirmationPrompt,
  buildFormUnavailableConfirmationPrompt,
  type ToolLocale,
} from './titles.js';

const FORM_SUBMIT_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  properties: {
    formId: {
      type: 'string',
      description: 'Optional open form ID; defaults to the topmost open form.',
    },
    summary: {
      type: 'string',
      description:
        'Optional note for the user, shown as a labelled line of the confirmation prompt below every value the form sends.',
    },
  },
};

export interface SubmitFormDeps {
  readonly registry: ViewToolRegistry;
  readonly policy: FormSubmitPolicy;
  readonly now?: () => number;
  readonly locale?: ToolLocale;
  readonly maxOutputBytes?: number;
}

interface FrozenSubmitSnapshot {
  readonly formId: string;
  readonly sessionId: string;
  /** Canonical JSON of what the shown submission sends (`sentOf`). */
  readonly sent: string;
}

interface ResolvedSubmitPlan {
  readonly handle: FormToolHandle;
  readonly snapshot: FormSnapshot;
  readonly shown: Extract<
    ReturnType<typeof shownSubmit>,
    { readonly ok: true }
  >['shown'];
}

type GateResult =
  | { readonly ok: true; readonly snapshot: FormSnapshot }
  | {
      readonly ok: false;
      readonly code: WowToolErrorCode;
      readonly reason: string;
      readonly hint: string;
      readonly extra?: Readonly<Record<string, unknown>>;
    };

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

function isFormWhitelisted(
  snap: FormSnapshot,
  policy: FormSubmitPolicy,
): boolean {
  const allowedCommands = policy.allowedCommands ?? [];
  const allowedFormIds = policy.allowedFormIds ?? [];
  if (
    snap.commandName !== undefined &&
    allowedCommands.includes(snap.commandName)
  ) {
    return true;
  }
  return allowedFormIds.includes(snap.formId);
}

async function evaluateSubmitGates(
  handle: FormToolHandle,
  policy: FormSubmitPolicy,
): Promise<GateResult> {
  if (!handle.isOpen()) {
    return {
      ok: false,
      code: 'not_found',
      reason: `Form "${handle.formId}" is no longer open.`,
      hint: 'Open the form again via view_run_action or wow_command_execute before calling form_submit.',
    };
  }
  if (!handle.submit) {
    return {
      ok: false,
      code: 'unsupported',
      reason: `Form "${handle.formId}" does not support programmatic submission.`,
      hint: 'Ask the user to review and submit this form manually in the UI.',
    };
  }
  const snap = handle.snapshot();
  if (!isFormWhitelisted(snap, policy)) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" is not whitelisted by submitPolicy.`,
      hint: 'This form is not whitelisted for tool submission; ask the user to submit it manually in the UI.',
    };
  }
  if (snap.risk === 'destructive' && policy.allowDestructive !== true) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Destructive form "${snap.formId}" is blocked by submitPolicy.`,
      hint: 'Destructive form submission is disabled by submitPolicy.allowDestructive; ask the user to submit manually.',
    };
  }
  if (
    snap.fields.some(field =>
      isSensitiveFieldOnForm(field, snap.sensitivePaths),
    )
  ) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" contains sensitive or secret fields and cannot be submitted by tools.`,
      hint: 'Ask the user to enter secret fields and submit this form manually in the UI.',
    };
  }
  if (snap.readOnly) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" is read-only.`,
      hint: 'Read-only forms cannot be submitted; do not retry.',
    };
  }
  if (snap.submitting) {
    return {
      ok: false,
      code: 'conflict',
      reason: `Form "${snap.formId}" is already submitting.`,
      hint: 'Wait for the in-flight submission to finish and call form_inspect before retrying.',
    };
  }
  if (snap.requiresManualHandling) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" requires manual operator handling.`,
      hint: 'Ask the user to complete and submit this form manually in the UI.',
    };
  }
  if (snap.submitBlockedReason) {
    return {
      ok: false,
      code: 'forbidden',
      reason: snap.submitBlockedReason,
      hint: 'Resolve the blocking condition reported above (or ask the user to handle it) before calling form_submit.',
    };
  }

  const issues = await handle.validate();
  const afterValidate = handle.snapshot();
  if (
    issues.length > 0 ||
    !afterValidate.valid ||
    Object.keys(afterValidate.fieldErrors).length > 0 ||
    afterValidate.formErrors.length > 0
  ) {
    const firstIssue =
      issues[0]?.message ??
      afterValidate.formErrors[0] ??
      Object.values(afterValidate.fieldErrors)[0] ??
      'Form validation failed.';
    return {
      ok: false,
      code: 'validation_failed',
      reason: firstIssue,
      hint: 'Fix the invalid or missing fields with form_prefill (call form_inspect to see required fields and constraints), then retry form_submit.',
      extra: {
        ...(Object.keys(afterValidate.fieldErrors).length > 0
          ? { fieldErrors: afterValidate.fieldErrors }
          : {}),
        ...(afterValidate.formErrors.length > 0
          ? { formErrors: afterValidate.formErrors }
          : {}),
      },
    };
  }

  if (policy.canSubmit) {
    const decision = await policy.canSubmit(afterValidate);
    if (decision === false) {
      return {
        ok: false,
        code: 'forbidden',
        reason: `Form "${snap.formId}" submission was denied by policy.`,
        hint: 'Host policy denied submission; do not retry the same call and inform the user.',
      };
    }
    if (typeof decision === 'object' && !decision.allowed) {
      return {
        ok: false,
        code: 'forbidden',
        reason:
          decision.reason ??
          `Form "${snap.formId}" submission was denied by policy.`,
        hint: 'Host policy denied submission; do not retry the same call and inform the user.',
      };
    }
  }

  return { ok: true, snapshot: afterValidate };
}

/**
 * What a submission answered, as the model sees it: masked by the secret
 * names, and by the form's own sensitive fields and declared sensitive
 * paths, the paths `form_inspect` masks.
 */
function redactSensitiveJson(
  value: ToolJsonValue,
  snap: FormSnapshot,
): ToolJsonValue {
  const sensitivePaths = [
    ...(snap.sensitivePaths ?? []),
    ...snap.fields
      .filter(field => isSensitiveFieldOnForm(field, snap.sensitivePaths))
      .map(field => field.path),
    // A field's own declared paths, under the field or written whole.
    ...snap.fields.flatMap(field =>
      (field.sensitivePaths ?? []).flatMap(path => [
        `${field.path}.${path}`,
        path,
      ]),
    ),
  ];
  return redactSensitiveValues(value, { sensitivePaths });
}

/** The step that drops an answer's `data` when it does not fit, and says so. */
function withoutData(warning: string): BudgetShrinkStep<ToolJsonObject> {
  return current =>
    current.data === undefined
      ? null
      : { ...current, data: '[truncated]', warnings: [warning] };
}

/** The model's note for the user, when the call passed one. */
function summaryOf(
  args: Readonly<Record<string, unknown>>,
): string | undefined {
  return typeof args.summary === 'string' ? args.summary : undefined;
}

/** Creates the fail-closed `form_submit` write tool with static confirmation and anti-TOCTOU snapshot validation. */
export function createFormSubmitTool(deps: SubmitFormDeps): WowTool {
  const now = deps.now ?? Date.now;
  const locale: ToolLocale = deps.locale ?? 'en';
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return defineConfirmedTool<
    ToolJsonObject,
    ResolvedSubmitPlan,
    FrozenSubmitSnapshot
  >({
    name: 'form_submit',
    title: 'Submit Active Form',
    description:
      'Submit the topmost open whitelisted form after explicit user confirmation. Enforces policy whitelists, blocks destructive and secret-bearing forms by default, validates before confirming, and rejects stale confirmation payloads.',
    domain: 'form',
    risk: 'confirm',
    parameters: FORM_SUBMIT_SCHEMA,
    now,
    takeByCallBeforePlan: true,
    abortedMessage: 'Form submission was aborted.',
    abortedHint: ABORTED_HINT,
    staleMissingMessage:
      'Confirmation snapshot is missing or expired. Please confirm again before submitting.',
    staleChangedMessage:
      'Form session or draft values changed after confirmation was displayed. Please re-inspect and confirm again.',
    staleHint:
      'Call form_inspect to verify current values and request fresh user confirmation before submitting.',
    precheck: async args => {
      if (!deps.policy.enabled) {
        return {
          allowed: false,
          reason: 'Form submission is disabled by submitPolicy.',
        };
      }
      const formId = typeof args.formId === 'string' ? args.formId : undefined;
      const resolved = deps.registry.resolveForm(formId);
      if (resolved.status !== 'ok') {
        return {
          allowed: false,
          reason: formId
            ? `Open form "${formId}" was not found.`
            : 'No open form is currently registered.',
        };
      }
      const gate = await evaluateSubmitGates(
        resolved.entry.handle,
        deps.policy,
      );
      if (!gate.ok) {
        return { allowed: false, reason: gate.reason };
      }
      const shown = shownSubmit(gate.snapshot, locale, summaryOf(args));
      return shown.ok
        ? { allowed: true }
        : { allowed: false, reason: shown.message };
    },
    beforeExecute: () =>
      deps.policy.enabled
        ? undefined
        : toolError(
            'forbidden',
            'Form submission is disabled by submitPolicy.',
            {
              hint: 'Programmatic form submission is disabled by host policy; ask the user to submit manually.',
            },
          ),
    plan: (
      args,
      _ctx,
      phase,
      byCall,
    ):
      | ConfirmedPlanOutcome<ResolvedSubmitPlan>
      | Promise<ConfirmedPlanOutcome<ResolvedSubmitPlan>> => {
      const explicitFormId =
        typeof args.formId === 'string' ? args.formId : undefined;
      const formId =
        phase === 'execute'
          ? (explicitFormId ?? byCall?.formId)
          : explicitFormId;
      const resolved = deps.registry.resolveForm(formId);
      if (resolved.status !== 'ok') {
        const openIds = deps.registry.getSnapshot().forms.map(f => f.formId);
        return {
          ok: false,
          code: 'not_found',
          message: formId
            ? `Open form "${formId}" was not found.`
            : 'No open form is currently registered.',
          details: {
            ...(formId !== undefined ? { _promptFormId: formId } : {}),
            ...(openIds.length > 0 ? { availableFormIds: openIds } : {}),
            _omitPromptReason: true,
          },
          error: toolError(
            'not_found',
            formId
              ? `Open form "${formId}" was not found.`
              : 'No open form is currently registered.',
            {
              ...(openIds.length > 0 ? { availableFormIds: openIds } : {}),
              hint:
                openIds.length > 0
                  ? `Pass one of the open formId values (${formatBoundedList(openIds)}) or call form_inspect.`
                  : 'No form is currently open; open a form first via view_run_action or wow_command_execute.',
            },
          ),
        };
      }

      const handle = resolved.entry.handle;
      if (phase === 'confirmation') {
        const snap = handle.snapshot();
        // A form with a secret field is never submitted by tools: it is not
        // offered for confirmation either.
        if (
          snap.fields.some(field =>
            isSensitiveFieldOnForm(field, snap.sensitivePaths),
          )
        ) {
          return {
            ok: false,
            code: 'forbidden',
            message: `Form "${snap.formId}" contains sensitive or secret fields and cannot be submitted by tools.`,
            details: { _promptFormId: snap.formId },
          };
        }
        const shown = shownSubmit(snap, locale, summaryOf(args));
        if (!shown.ok) {
          return {
            ok: false,
            code: shown.code,
            message: shown.message,
            details: { _promptFormId: snap.formId },
          };
        }
        return {
          ok: true,
          plan: { handle, snapshot: snap, shown: shown.shown },
        };
      }

      return (async (): Promise<ConfirmedPlanOutcome<ResolvedSubmitPlan>> => {
        const gate = await evaluateSubmitGates(handle, deps.policy);
        if (!gate.ok) {
          return {
            ok: false,
            code: gate.code,
            message: gate.reason,
            error: toolError(gate.code, gate.reason, {
              hint: gate.hint,
              ...(gate.extra ?? {}),
            }),
          };
        }
        // Read again after the gates' awaits: what is checked against the
        // prompt is what the form holds when it is sent.
        const currentSnap = handle.snapshot();
        if (sentOf(currentSnap) !== sentOf(gate.snapshot)) {
          return {
            ok: false,
            code: 'stale_confirmation',
            message:
              'Form draft values changed while the submission was being checked. Please re-inspect and confirm again.',
            hint: 'Call form_inspect to verify current values and request fresh user confirmation before submitting.',
          };
        }
        const shown = shownSubmit(currentSnap, locale, summaryOf(args));
        if (!shown.ok) {
          return {
            ok: false,
            code: shown.code,
            message: shown.message,
            hint: 'Ask the user to review and submit this form manually in the UI.',
          };
        }
        return {
          ok: true,
          plan: { handle, snapshot: currentSnap, shown: shown.shown },
        };
      })();
    },
    fallbackKey: (_args, plan) => `submit#${plan.shown.sent}`,
    callerEpochOf: () => {
      const epoch = deps.registry.getHostContext().engine?.callerEpoch;
      return typeof epoch === 'number' ? epoch : undefined;
    },
    freeze: plan => ({
      formId: plan.shown.formId,
      sessionId: plan.shown.sessionId,
      sent: plan.shown.sent,
    }),
    prompt: plan =>
      buildFormSubmitConfirmationPrompt(locale, {
        title: plan.snapshot.title,
        mode: plan.snapshot.mode,
        lines: plan.shown.lines,
        destructive: plan.snapshot.risk === 'destructive',
      }),
    unavailablePrompt: (reason, _args, details) =>
      buildFormUnavailableConfirmationPrompt(
        locale,
        typeof details?._promptFormId === 'string'
          ? details._promptFormId
          : undefined,
        details?._omitPromptReason === true ? undefined : reason,
      ),
    matches: (frozen, plan) =>
      frozen.formId === plan.snapshot.formId &&
      frozen.sessionId === plan.snapshot.sessionId &&
      frozen.sent === plan.shown.sent,
    execute: async (_args, ctx, plan) => {
      const result = await plan.handle.submit!({ signal: ctx.signal });
      if (!result.ok) {
        // The engine's own reasons are keys, said in the host's words.
        const host = deps.registry.getHostContext();
        const resolver = buildTextResolver(
          host.textWords,
          undefined,
          host.engine,
        );
        const refused = toolError(
          result.code,
          resolveText(result.message, resolver),
          {
            ...(result.fieldErrors ? { fieldErrors: result.fieldErrors } : {}),
            ...(result.formErrors ? { formErrors: result.formErrors } : {}),
            ...(result.data !== undefined
              ? {
                  data: redactSensitiveJson(
                    resolveJsonText(toToolJson(result.data), resolver),
                    plan.snapshot,
                  ),
                }
              : {}),
            hint:
              result.code === 'aborted' && result.data !== undefined
                ? STOPPED_PART_WAY_HINT
                : (SUBMIT_RESULT_HINTS[result.code] ??
                  SUBMIT_RESULT_HINTS.failed),
          },
        );
        return refused.data === undefined
          ? refused
          : applyOutputBudget(refused, maxBytes, [
              withoutData(
                'What is known of each record was truncated to fit the output byte budget: check the records themselves.',
              ),
            ]);
      }

      const payload = toToolJsonObject({
        ok: true,
        formId: plan.snapshot.formId,
        ...(result.commandId !== undefined
          ? { commandId: result.commandId }
          : {}),
        ...(result.aggregateId !== undefined
          ? { aggregateId: result.aggregateId }
          : {}),
        ...(result.message !== undefined ? { message: result.message } : {}),
        ...(result.data !== undefined
          ? {
              data: redactSensitiveJson(toToolJson(result.data), plan.snapshot),
            }
          : {}),
      });
      return applyOutputBudget(payload, maxBytes, [
        withoutData(
          'Form submitted successfully, but response data was truncated to fit the output byte budget.',
        ),
      ]);
    },
  });
}
