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
  ToolConfirmationLine,
  ToolConfirmationPrompt,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
  WowToolErrorCode,
} from '@ahoo-wang/wow-client/dsl';
import type {
  FormSnapshot,
  FormSubmitPolicy,
  FormToolHandle,
  ViewToolRegistry,
} from './types.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from './budget.js';
import {
  isSensitiveFormField,
  isSensitiveKeyName,
  REDACTED_VALUE,
} from './redact.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from './snapshots.js';
import {
  toolError,
  toToolJson,
  toToolJsonObject,
  truncateText,
} from './text.js';
import {
  buildFormSubmitConfirmationPrompt,
  buildFormUnavailableConfirmationPrompt,
  formConfirmationLabels,
  type ToolLocale,
} from './titles.js';

const MAX_CONFIRM_LINES = 30;
const MAX_CONFIRM_VALUE_CHARS = 200;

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
        'Optional operator-facing summary note shown in the confirmation prompt.',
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

interface PendingSubmitSnapshot {
  readonly formId: string;
  readonly sessionId: string;
  readonly fingerprint: string;
  readonly shownAt: number;
}

type GateResult =
  | { readonly ok: true; readonly snapshot: FormSnapshot }
  | {
      readonly ok: false;
      readonly code: WowToolErrorCode;
      readonly reason: string;
    };

function computeFormFingerprint(snap: FormSnapshot): string {
  if (snap.fingerprint) return snap.fingerprint;
  return stableFingerprint({
    formId: snap.formId,
    commandName: snap.commandName ?? null,
    aggregateId: snap.aggregateId ?? null,
    values: snap.values,
    dirtyFields: snap.dirtyFields,
  });
}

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
    };
  }
  if (!handle.submit) {
    return {
      ok: false,
      code: 'unsupported',
      reason: `Form "${handle.formId}" does not support programmatic submission.`,
    };
  }
  const snap = handle.snapshot();
  if (!isFormWhitelisted(snap, policy)) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" is not whitelisted by submitPolicy.`,
    };
  }
  if (snap.risk === 'destructive' && policy.allowDestructive !== true) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Destructive form "${snap.formId}" is blocked by submitPolicy.`,
    };
  }
  if (snap.fields.some(isSensitiveFormField)) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" contains sensitive or secret fields and cannot be submitted by tools.`,
    };
  }
  if (snap.readOnly) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" is read-only.`,
    };
  }
  if (snap.submitting) {
    return {
      ok: false,
      code: 'conflict',
      reason: `Form "${snap.formId}" is already submitting.`,
    };
  }
  if (snap.requiresManualHandling) {
    return {
      ok: false,
      code: 'forbidden',
      reason: `Form "${snap.formId}" requires manual operator handling.`,
    };
  }
  if (snap.submitBlockedReason) {
    return {
      ok: false,
      code: 'forbidden',
      reason: snap.submitBlockedReason,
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
    };
  }

  if (policy.canSubmit) {
    const decision = await policy.canSubmit(afterValidate);
    if (decision === false) {
      return {
        ok: false,
        code: 'forbidden',
        reason: `Form "${snap.formId}" submission was denied by policy.`,
      };
    }
    if (typeof decision === 'object' && !decision.allowed) {
      return {
        ok: false,
        code: 'forbidden',
        reason:
          decision.reason ??
          `Form "${snap.formId}" submission was denied by policy.`,
      };
    }
  }

  return { ok: true, snapshot: afterValidate };
}

function formatFieldLineValue(value: unknown, displayValue?: string): string {
  if (displayValue !== undefined && displayValue !== '') {
    return truncateText(displayValue, MAX_CONFIRM_VALUE_CHARS);
  }
  if (value === null || value === undefined) return '—';
  if (typeof value === 'string') {
    return truncateText(value, MAX_CONFIRM_VALUE_CHARS);
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  try {
    return truncateText(JSON.stringify(value), MAX_CONFIRM_VALUE_CHARS);
  } catch {
    return '[unserializable]';
  }
}

function buildConfirmationLines(
  snap: FormSnapshot,
  locale: ToolLocale,
): ToolConfirmationLine[] {
  const labels = formConfirmationLabels(locale);
  const lines: ToolConfirmationLine[] = [
    { label: labels.form, value: snap.title },
  ];
  if (snap.commandName) {
    lines.push({ label: labels.command, value: snap.commandName });
  }
  if (snap.aggregateId) {
    lines.push({ label: labels.targetId, value: snap.aggregateId });
  }
  const dirtySet = new Set(snap.dirtyFields);
  for (const field of snap.fields) {
    if (lines.length >= MAX_CONFIRM_LINES) break;
    if (!field.visible || isSensitiveFormField(field)) continue;
    const raw = snap.values[field.path];
    if (raw === undefined && !dirtySet.has(field.path)) continue;
    lines.push({
      label: field.label,
      value: formatFieldLineValue(raw, snap.displayValues?.[field.path]),
    });
  }
  return lines;
}

function redactSensitiveJson(value: ToolJsonValue): ToolJsonValue {
  if (Array.isArray(value)) {
    const items = value as readonly ToolJsonValue[];
    return items.map(item => redactSensitiveJson(item));
  }
  if (value !== null && typeof value === 'object') {
    const out: Record<string, ToolJsonValue> = {};
    for (const [key, entry] of Object.entries(value)) {
      if (isSensitiveKeyName(key)) {
        out[key] = entry === null || entry === '' ? null : REDACTED_VALUE;
      } else {
        out[key] = redactSensitiveJson(entry);
      }
    }
    return out;
  }
  return value;
}

/** Creates the fail-closed `form_submit` write tool with static confirmation and anti-TOCTOU snapshot validation. */
export function createFormSubmitTool(deps: SubmitFormDeps): WowTool {
  const now = deps.now ?? Date.now;
  const locale: ToolLocale = deps.locale ?? 'en';
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;
  const snapshots = new ConfirmationSnapshotStore<PendingSubmitSnapshot>({
    now,
  });

  return {
    name: 'form_submit',
    title: 'Submit Active Form',
    description:
      'Submit the topmost open whitelisted form after explicit user confirmation. Enforces policy whitelists, blocks destructive and secret-bearing forms by default, validates before confirming, and rejects stale confirmation payloads.',
    domain: 'form',
    safety: 'write',
    confirm: 'user',
    parameters: FORM_SUBMIT_SCHEMA,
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
      return { allowed: true };
    },
    confirmation: (args, ctx): ToolConfirmationPrompt => {
      const formId = typeof args.formId === 'string' ? args.formId : undefined;
      const resolved = deps.registry.resolveForm(formId);
      if (resolved.status !== 'ok') {
        return buildFormUnavailableConfirmationPrompt(locale, formId);
      }
      const snap = resolved.entry.handle.snapshot();
      const fingerprint = computeFormFingerprint(snap);
      const snapshotKey =
        snapshotKeyOf(ctx) ?? stableFingerprint({ formId: snap.formId });
      snapshots.set(
        snapshotKey,
        {
          formId: snap.formId,
          sessionId: snap.sessionId,
          fingerprint,
          shownAt: now(),
        },
        ctx.signal,
      );
      const customNote =
        typeof args.summary === 'string' && args.summary.trim() !== ''
          ? truncateText(args.summary.trim(), MAX_CONFIRM_VALUE_CHARS)
          : undefined;
      return buildFormSubmitConfirmationPrompt(locale, {
        title: snap.title,
        mode: snap.mode,
        lines: buildConfirmationLines(snap, locale),
        customNote,
        destructive: snap.risk === 'destructive',
      });
    },
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Form submission was aborted.');
      }
      if (!deps.policy.enabled) {
        return toolError(
          'forbidden',
          'Form submission is disabled by submitPolicy.',
        );
      }
      if (ctx.confirmedAt === undefined) {
        return toolError(
          'confirmation_required',
          'form_submit requires explicit user confirmation before executing.',
        );
      }

      const explicitFormId =
        typeof args.formId === 'string' ? args.formId : undefined;
      const callKey = snapshotKeyOf(ctx);
      let frozen = callKey ? snapshots.take(callKey) : undefined;
      if (!frozen && explicitFormId) {
        frozen = snapshots.take(stableFingerprint({ formId: explicitFormId }));
      }

      const formId = explicitFormId ?? frozen?.formId;
      const resolved = deps.registry.resolveForm(formId);
      if (resolved.status !== 'ok') {
        return toolError(
          'not_found',
          formId
            ? `Open form "${formId}" was not found.`
            : 'No open form is currently registered.',
        );
      }

      const handle = resolved.entry.handle;
      const gate = await evaluateSubmitGates(handle, deps.policy);
      if (!gate.ok) {
        return toolError(gate.code, gate.reason);
      }

      const currentSnap = gate.snapshot;
      if (!frozen && !explicitFormId) {
        frozen = snapshots.take(
          stableFingerprint({ formId: currentSnap.formId }),
        );
      }
      const currentFingerprint = computeFormFingerprint(currentSnap);
      if (
        !frozen ||
        ctx.confirmedAt < frozen.shownAt ||
        frozen.formId !== currentSnap.formId ||
        frozen.sessionId !== currentSnap.sessionId ||
        frozen.fingerprint !== currentFingerprint
      ) {
        return toolError(
          'stale_confirmation',
          !frozen
            ? 'Confirmation snapshot is missing or expired. Please confirm again before submitting.'
            : 'Form session or draft values changed after confirmation was displayed. Please re-inspect and confirm again.',
        );
      }

      const result = await handle.submit!({ signal: ctx.signal });
      if (!result.ok) {
        const codeMap: Record<typeof result.code, WowToolErrorCode> = {
          validation_failed: 'validation_failed',
          conflict: 'conflict',
          forbidden: 'forbidden',
          not_found: 'not_found',
          rejected: 'rejected',
          aborted: 'aborted',
          failed: 'failed',
        };
        return toolError(codeMap[result.code], result.message, {
          ...(result.fieldErrors ? { fieldErrors: result.fieldErrors } : {}),
          ...(result.formErrors ? { formErrors: result.formErrors } : {}),
        });
      }

      const payload = toToolJsonObject({
        ok: true,
        formId: currentSnap.formId,
        ...(result.commandId !== undefined
          ? { commandId: result.commandId }
          : {}),
        ...(result.aggregateId !== undefined
          ? { aggregateId: result.aggregateId }
          : {}),
        ...(result.message !== undefined ? { message: result.message } : {}),
        ...(result.data !== undefined
          ? { data: redactSensitiveJson(toToolJson(result.data)) }
          : {}),
      });
      return applyOutputBudget(payload, maxBytes, [
        current =>
          current.data === undefined
            ? null
            : { ...current, data: '[truncated]' },
      ]);
    },
  };
}
