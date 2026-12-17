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
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import type {
  FormFieldDescriptor,
  FormPrefillResult,
  FormSnapshot,
  ViewToolRegistry,
} from './types.js';
import {
  findSensitiveNestedPaths,
  isFormPathDeclaredSensitive,
  isSensitiveFormField,
  isSensitivePrefillPathTarget,
} from './redact.js';
import {
  ABORTED_HINT,
  formatBoundedList,
  isRecordObject,
  rankClosestNames,
  toolError,
  toToolJsonObject,
} from './text.js';

const FORM_PREFILL_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['values'],
  properties: {
    formId: {
      type: 'string',
      description: 'Optional open form ID; defaults to the topmost open form.',
    },
    values: {
      type: 'object',
      minProperties: 1,
      description: 'Map of field path to target draft value.',
    },
    labels: {
      type: 'object',
      additionalProperties: {
        oneOf: [
          { type: 'string' },
          { type: 'array', items: { type: 'string' } },
        ],
      },
      description:
        'Optional display labels for reference/multi_reference fields.',
    },
    overwriteDirty: {
      type: 'boolean',
      description: 'Default false: skips fields already edited by the user.',
    },
    validate: {
      type: 'boolean',
      description: 'Run validation after prefill; defaults to true.',
    },
  },
};

export interface PrefillFormDeps {
  readonly registry: ViewToolRegistry;
}

function validateOptionValue(
  field: FormFieldDescriptor,
  value: ToolJsonValue,
): boolean {
  if (value === null) return !field.required;
  if (!field.options || field.options.length === 0) return true;
  if (field.type === 'multi_enum') {
    if (!Array.isArray(value)) return false;
    return value.every(entry =>
      field.options!.some(
        option => !option.disabled && Object.is(option.value, entry),
      ),
    );
  }
  return field.options.some(
    option => !option.disabled && Object.is(option.value, value),
  );
}

function formatInvalidOptionMessage(
  path: string,
  field: FormFieldDescriptor,
  value: ToolJsonValue,
): string {
  const selectable = (field.options ?? [])
    .filter(option => !option.disabled)
    .map(option => JSON.stringify(option.value));
  const allowedSuffix =
    selectable.length > 0
      ? ` Allowed values: ${selectable.slice(0, 15).join(', ')}${selectable.length > 15 ? ', ...' : ''}${!field.required ? ' (or null to clear)' : ''}.`
      : '';
  if (value === null && field.required) {
    return `Required field "${path}" cannot be cleared with null.${allowedSuffix}`;
  }
  return `Value for "${path}" is not among the field's selectable options.${allowedSuffix}`;
}

function filterAcceptedLabels(
  rawLabels: unknown,
  acceptedValues: Readonly<Record<string, ToolJsonValue>>,
): Record<string, string | readonly string[]> | undefined {
  if (!isRecordObject(rawLabels)) return undefined;
  const acceptedLabels: Record<string, string | readonly string[]> = {};
  for (const [path, label] of Object.entries(rawLabels)) {
    if (!Object.prototype.hasOwnProperty.call(acceptedValues, path)) continue;
    if (
      typeof label === 'string' ||
      (Array.isArray(label) && label.every(entry => typeof entry === 'string'))
    ) {
      acceptedLabels[path] = label;
    }
  }
  return Object.keys(acceptedLabels).length > 0 ? acceptedLabels : undefined;
}

function buildPrefillFeedback(
  allSkipped: FormPrefillResult['skipped'],
  allRejected: FormPrefillResult['rejected'],
  editablePaths: readonly string[],
): { readonly warnings?: readonly string[]; readonly hint?: string } {
  const warnings: string[] = [];
  if (allRejected.length > 0) {
    warnings.push(
      `Rejected ${allRejected.length} field(s): ${allRejected.map(entry => `${entry.path} (${entry.reason})`).join(', ')}.`,
    );
  }
  if (allSkipped.length > 0) {
    warnings.push(
      `Skipped ${allSkipped.length} field(s): ${allSkipped.map(entry => `${entry.path} (${entry.reason})`).join(', ')}.`,
    );
  }
  const hintParts: string[] = [];
  if (allRejected.length > 0) {
    const unknownRejected = allRejected.filter(
      entry => entry.reason === 'unknown_path',
    );
    if (unknownRejected.length > 0 && editablePaths.length > 0) {
      const closest = rankClosestNames(
        unknownRejected[0].path,
        editablePaths,
        5,
      );
      hintParts.push(
        `Use valid editable field paths (closest: ${formatBoundedList(closest)}); call form_inspect for full field metadata.`,
      );
    } else {
      hintParts.push(
        'Call form_inspect to verify editable fields, options, and non-sensitive paths before retrying rejected fields.',
      );
    }
  }
  if (allSkipped.some(entry => entry.reason === 'user_dirty')) {
    hintParts.push(
      'Pass overwriteDirty: true to overwrite user-edited dirty fields if intended.',
    );
  }
  return {
    ...(warnings.length > 0 ? { warnings } : {}),
    ...(hintParts.length > 0 ? { hint: hintParts.join(' ') } : {}),
  };
}

function partitionPrefillValues(
  snap: FormSnapshot,
  rawValues: Readonly<Record<string, unknown>>,
  overwriteDirty: boolean,
): {
  readonly acceptedValues: Record<string, ToolJsonValue>;
  readonly preSkipped: FormPrefillResult['skipped'][number][];
  readonly preRejected: FormPrefillResult['rejected'][number][];
  readonly editablePaths: readonly string[];
} {
  const fieldsByPath = new Map(snap.fields.map(field => [field.path, field]));
  const editablePaths = snap.fields
    .filter(
      field =>
        field.visible &&
        !field.readOnly &&
        !field.disabled &&
        !isSensitiveFormField(field) &&
        !isFormPathDeclaredSensitive(field.path, snap.sensitivePaths),
    )
    .map(field => field.path);
  const dirtySet = new Set(snap.dirtyFields);
  const acceptedValues: Record<string, ToolJsonValue> = {};
  const preSkipped: FormPrefillResult['skipped'][number][] = [];
  const preRejected: FormPrefillResult['rejected'][number][] = [];

  for (const [path, val] of Object.entries(rawValues)) {
    const field = fieldsByPath.get(path);
    if (!field) {
      if (
        isSensitivePrefillPathTarget(
          path,
          snap.fields,
          val,
          snap.sensitivePaths,
        )
      ) {
        preRejected.push({
          path,
          reason: 'sensitive',
          message: `Sensitive or secret path "${path}" cannot be prefilled by tools.`,
        });
      } else {
        const closest =
          editablePaths.length > 0
            ? rankClosestNames(path, editablePaths, 5)
            : [];
        preRejected.push({
          path,
          reason: 'unknown_path',
          message:
            closest.length > 0
              ? `Unknown form field "${path}". Closest valid editable fields: ${formatBoundedList(closest, 5)}.`
              : `Unknown form field "${path}".`,
        });
      }
      continue;
    }
    if (
      isSensitiveFormField(field) ||
      isFormPathDeclaredSensitive(field.path, snap.sensitivePaths)
    ) {
      preRejected.push({
        path,
        reason: 'sensitive',
        message: `Sensitive or secret field "${path}" cannot be prefilled by tools.`,
      });
      continue;
    }
    const nestedSensitivePaths = findSensitiveNestedPaths(
      field,
      val,
      snap.sensitivePaths,
    );
    if (nestedSensitivePaths.length > 0) {
      preRejected.push({
        path,
        reason: 'sensitive',
        message: `Field "${path}" contains sensitive nested path(s) (${nestedSensitivePaths.join(', ')}) and cannot be prefilled by tools.`,
      });
      continue;
    }
    if (!field.visible) {
      const reason: FormPrefillResult['rejected'][number]['reason'] = 'hidden';
      preRejected.push({
        path,
        reason,
        message: `Hidden field "${path}" cannot be prefilled.`,
      });
      continue;
    }
    if (field.readOnly) {
      preRejected.push({
        path,
        reason: 'read_only',
        message: `Read-only field "${path}" cannot be prefilled.`,
      });
      continue;
    }
    if (field.disabled) {
      preRejected.push({
        path,
        reason: 'disabled',
        message: `Disabled field "${path}" cannot be prefilled.`,
      });
      continue;
    }
    if (!overwriteDirty && dirtySet.has(path)) {
      preSkipped.push({ path, reason: 'user_dirty' });
      continue;
    }
    if (
      (field.type === 'enum' || field.type === 'multi_enum') &&
      !validateOptionValue(field, val as ToolJsonValue)
    ) {
      preRejected.push({
        path,
        reason: 'invalid_option',
        message: formatInvalidOptionMessage(path, field, val as ToolJsonValue),
      });
      continue;
    }
    acceptedValues[path] = val as ToolJsonValue;
  }

  return { acceptedValues, preSkipped, preRejected, editablePaths };
}

/** Creates the `form_prefill` draft tool that fills form fields safely without ever submitting. */
export function createFormPrefillTool(deps: PrefillFormDeps): WowTool {
  return {
    name: 'form_prefill',
    title: 'Prefill Active Form Draft',
    description:
      'Fill draft values into the topmost open form without submitting. Respects user dirtyFields by default and rejects readOnly, disabled, hidden, secret/sensitive, unknown, or invalid-option fields.',
    domain: 'form',
    safety: 'draft',
    risk: 'safe',
    parameters: FORM_PREFILL_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Form prefill was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const formId = typeof args.formId === 'string' ? args.formId : undefined;
      const rawValues = isRecordObject(args.values) ? args.values : null;
      if (!rawValues || Object.keys(rawValues).length === 0) {
        return toolError(
          'invalid_arguments',
          'form_prefill requires a non-empty values object.',
          {
            hint: 'Call form_inspect to see editable field paths, then pass values: { "<fieldPath>": <value> }.',
          },
        );
      }

      const resolved = deps.registry.resolveForm(formId);
      if (resolved.status !== 'ok') {
        const openIds =
          resolved.status === 'not_found'
            ? resolved.available.map(item => item.formId)
            : [];
        return toolError(
          'not_found',
          formId
            ? `Open form "${formId}" was not found.`
            : 'No open form is currently registered.',
          {
            ...(openIds.length > 0 ? { availableFormIds: openIds } : {}),
            hint:
              openIds.length > 0
                ? `Omit formId to target the topmost open form, or pass one of availableFormIds: ${formatBoundedList(openIds)}.`
                : 'No form is currently open. Open a command/action form first via view_run_action (for a form-backed action), wow_command_execute, or ask the user to open it in the UI.',
          },
        );
      }
      const handle = resolved.entry.handle;
      const snap = handle.snapshot();
      if (snap.readOnly) {
        return toolError('forbidden', `Form "${snap.formId}" is read-only.`, {
          hint: 'Read-only forms cannot be prefilled; inform the user and do not retry form_prefill.',
        });
      }
      if (snap.submitting) {
        return toolError(
          'conflict',
          `Form "${snap.formId}" is currently submitting.`,
          {
            hint: 'Wait for the in-flight submission to finish and call form_inspect before retrying.',
          },
        );
      }

      const overwriteDirty = args.overwriteDirty === true;
      const shouldValidate = args.validate !== false;
      const { acceptedValues, preSkipped, preRejected, editablePaths } =
        partitionPrefillValues(snap, rawValues, overwriteDirty);
      const filteredLabels = filterAcceptedLabels(args.labels, acceptedValues);

      let result: FormPrefillResult;
      if (Object.keys(acceptedValues).length > 0) {
        result = await handle.prefill(
          {
            values: acceptedValues,
            ...(filteredLabels ? { labels: filteredLabels } : {}),
          },
          {
            overwriteDirty,
            validate: shouldValidate,
            signal: ctx.signal,
          },
        );
      } else {
        result = {
          applied: [],
          skipped: [],
          rejected: [],
          valid: snap.valid,
          dirtyFields: snap.dirtyFields,
          fieldErrors: snap.fieldErrors,
          formErrors: snap.formErrors,
        };
      }

      const allSkipped = [...preSkipped, ...result.skipped];
      const allRejected = [...preRejected, ...result.rejected];
      const feedback = buildPrefillFeedback(
        allSkipped,
        allRejected,
        editablePaths,
      );

      return toToolJsonObject({
        ok: true,
        formId: snap.formId,
        submitted: false,
        applied: result.applied,
        skipped: allSkipped,
        rejected: allRejected,
        valid: result.valid,
        dirtyFields: result.dirtyFields,
        fieldErrors: result.fieldErrors,
        formErrors: result.formErrors,
        ...feedback,
      });
    },
  };
}
