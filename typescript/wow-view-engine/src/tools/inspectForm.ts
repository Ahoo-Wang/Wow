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
  ToolSchemaObject,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import type { ViewToolRegistry } from './types.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from './budget.js';
import {
  hasFormValue,
  isFormPathDeclaredSensitive,
  isSensitiveFormField,
  redactFormValue,
} from './redact.js';
import {
  ABORTED_HINT,
  formatBoundedList,
  toolError,
  toToolJsonObject,
} from './text.js';

const NO_OPEN_FORM_HINT =
  'No form is currently open on this page. Guide the user to open a form drawer or modal first (or trigger a form-backed action via view_run_action) before calling form_prefill or form_submit.';

const FORM_INSPECT_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  properties: {
    formId: {
      type: 'string',
      description:
        'Optional form ID; omitted targets the topmost open form or returns hasOpenForm: false when none is open.',
    },
    includeHidden: {
      type: 'boolean',
      description:
        'Include hidden form fields in the field list; defaults to false.',
    },
  },
};

export interface InspectFormDeps {
  readonly registry: ViewToolRegistry;
  readonly maxOutputBytes?: number;
}

/** Creates the `form_inspect` read-only tool with mandatory secret/sensitive field redaction. */
export function createFormInspectTool(deps: InspectFormDeps): WowTool {
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'form_inspect',
    title: 'Inspect Active Form',
    description:
      'Inspect the topmost open command form or action dialog: fields, constraints, options, current values, dirtyFields, and validation errors. Omitting formId safely probes current page state (returns ok: true with hasOpenForm: false when no form is open). Sensitive/secret fields are always redacted.',
    domain: 'form',
    safety: 'read',
    risk: 'safe',
    parameters: FORM_INSPECT_SCHEMA,
    execute: (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Form inspection was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const formId = typeof args.formId === 'string' ? args.formId : undefined;
      const includeHidden = args.includeHidden === true;
      const resolved = deps.registry.resolveForm(formId);
      if (resolved.status === 'empty' && args.formId === undefined) {
        return {
          ok: true,
          hasOpenForm: false,
          openForms: [],
          hint: NO_OPEN_FORM_HINT,
        };
      }
      if (resolved.status !== 'ok') {
        const available =
          resolved.status === 'not_found'
            ? resolved.available.map(item => ({
                formId: item.formId,
                title: item.handle.snapshot().title,
              }))
            : [];
        const openIds = available.map(item => item.formId);
        return toolError(
          'not_found',
          formId !== undefined
            ? `Open form "${formId}" was not found.`
            : 'No open form is currently registered.',
          {
            openForms: available,
            hint:
              openIds.length > 0
                ? `Omit formId to inspect the topmost open form, or pass one of openForms: ${formatBoundedList(openIds)}.`
                : 'No form is currently open. Open a command/action form first via view_run_action (for a form-backed action), wow_command_execute, or ask the user to open it in the UI.',
          },
        );
      }

      const openForms = deps.registry
        .getSnapshot()
        .forms.filter(item => item.handle.isOpen() !== false)
        .map(item => {
          const s = item.handle.snapshot();
          return {
            formId: item.formId,
            title: s.title,
            commandName: s.commandName ?? null,
            mode: s.mode,
            active: item.formId === resolved.entry.formId,
          };
        });

      const snap = resolved.entry.handle.snapshot();
      const dirtySet = new Set(snap.dirtyFields);
      const fields = snap.fields
        .filter(field => includeHidden || field.visible)
        .map(field => {
          const sensitive =
            isSensitiveFormField(field) ||
            isFormPathDeclaredSensitive(field.path, snap.sensitivePaths);
          const rawValue = snap.values[field.path];
          const hasValue = hasFormValue(rawValue);
          const nested = sensitive
            ? undefined
            : redactFormValue(field, rawValue, snap.sensitivePaths);
          const redacted = sensitive || nested!.redacted;
          return toToolJsonObject({
            path: field.path,
            label: field.label,
            type: field.type,
            widget: field.widget,
            required: field.required,
            visible: field.visible,
            readOnly: field.readOnly,
            disabled: field.disabled,
            sensitive,
            sensitivePaths:
              field.sensitivePaths && field.sensitivePaths.length > 0
                ? field.sensitivePaths
                : undefined,
            dirty: dirtySet.has(field.path),
            description: field.description,
            placeholder: field.placeholder,
            constraints: field.constraints,
            options: field.options,
            searchable: field.searchable === true,
            value: sensitive ? null : nested!.value,
            displayValue: redacted
              ? null
              : (snap.displayValues?.[field.path] ?? null),
            hasValue,
            redacted,
            redactedPaths:
              nested && nested.redactedPaths.length > 0
                ? nested.redactedPaths
                : undefined,
            error: snap.fieldErrors[field.path] ?? null,
          });
        });

      const sensitiveFieldPaths = snap.fields
        .filter(
          field =>
            isSensitiveFormField(field) ||
            isFormPathDeclaredSensitive(field.path, snap.sensitivePaths),
        )
        .map(field => field.path);
      const hasSensitiveFields = sensitiveFieldPaths.length > 0;
      const submitBlockReasons: string[] = [];
      if (hasSensitiveFields) submitBlockReasons.push('sensitive_fields');
      if (snap.readOnly) submitBlockReasons.push('read_only');
      if (snap.submitting) submitBlockReasons.push('submitting');
      if (snap.requiresManualHandling === true) {
        submitBlockReasons.push('requires_manual_handling');
      }
      if (snap.submitBlockedReason !== null) {
        submitBlockReasons.push('submit_blocked');
      }
      if (!snap.valid) submitBlockReasons.push('validation_errors');

      const canSubmit = submitBlockReasons.length === 0;
      const effectiveBlockedReason =
        snap.submitBlockedReason ??
        (hasSensitiveFields
          ? `Form "${snap.formId}" contains sensitive or secret field(s) (${sensitiveFieldPaths.join(', ')}) and cannot be submitted by tools.`
          : null);
      const submitHintParts: string[] = [];
      if (hasSensitiveFields) {
        submitHintParts.push(
          `form_submit is blocked because this form contains sensitive field(s) (${sensitiveFieldPaths.join(', ')}); ask the operator to review and submit it directly in the UI.`,
        );
      }
      if (snap.requiresManualHandling === true) {
        submitHintParts.push(
          'This form requires manual operator handling and cannot be submitted by tools.',
        );
      }
      if (snap.readOnly) {
        submitHintParts.push('This form is read-only and cannot be submitted.');
      }
      if (snap.submitting) {
        submitHintParts.push('Wait for the in-flight submission to finish.');
      }
      if (!snap.valid) {
        submitHintParts.push(
          'Fix the reported fieldErrors/formErrors via form_prefill before attempting submission.',
        );
      }

      const payload: ToolJsonObject = toToolJsonObject({
        ok: true,
        hasOpenForm: true,
        openForms,
        form: {
          formId: snap.formId,
          sessionId: snap.sessionId,
          title: snap.title,
          commandName: snap.commandName ?? null,
          mode: snap.mode,
          aggregateId: snap.aggregateId ?? null,
          risk: snap.risk,
          readOnly: snap.readOnly,
          submitting: snap.submitting,
          dirty: snap.dirty,
          dirtyFields: snap.dirtyFields,
          valid: snap.valid,
          canSubmit,
          submitBlockedReason: effectiveBlockedReason,
          ...(submitBlockReasons.length > 0 ? { submitBlockReasons } : {}),
          ...(submitHintParts.length > 0
            ? { hint: submitHintParts.join(' ') }
            : {}),
          sensitivePaths:
            snap.sensitivePaths && snap.sensitivePaths.length > 0
              ? snap.sensitivePaths
              : undefined,
          formErrors: snap.formErrors,
        },
        fields,
        outputTruncated: false,
      });

      return applyOutputBudget(payload, maxBytes);
    },
  };
}
