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
  ViewToolRegistry,
} from './types.js';
import {
  findSensitiveNestedPaths,
  isFormPathDeclaredSensitive,
  isSensitiveFormField,
  isSensitivePrefillPathTarget,
} from './redact.js';
import { isRecordObject, toolError, toToolJsonObject } from './text.js';

const FORM_PREFILL_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['values'],
  properties: {
    formId: { type: 'string' },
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

/** Creates the `form_prefill` draft tool that fills form fields safely without ever submitting. */
export function createFormPrefillTool(deps: PrefillFormDeps): WowTool {
  return {
    name: 'form_prefill',
    title: 'Prefill Active Form Draft',
    description:
      'Fill draft values into the topmost open form without submitting. Respects user dirtyFields by default and rejects readOnly, disabled, hidden, secret/sensitive, unknown, or invalid-option fields.',
    domain: 'form',
    safety: 'draft',
    parameters: FORM_PREFILL_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Form prefill was aborted.');
      }
      const formId = typeof args.formId === 'string' ? args.formId : undefined;
      const rawValues = isRecordObject(args.values) ? args.values : null;
      if (!rawValues || Object.keys(rawValues).length === 0) {
        return toolError(
          'invalid_arguments',
          'form_prefill requires a non-empty values object.',
        );
      }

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
      const snap = handle.snapshot();
      if (snap.readOnly) {
        return toolError('forbidden', `Form "${snap.formId}" is read-only.`);
      }
      if (snap.submitting) {
        return toolError(
          'conflict',
          `Form "${snap.formId}" is currently submitting.`,
        );
      }

      const overwriteDirty = args.overwriteDirty === true;
      const shouldValidate = args.validate !== false;
      const fieldsByPath = new Map(
        snap.fields.map(field => [field.path, field]),
      );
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
            continue;
          }
          preRejected.push({
            path,
            reason: 'unknown_path',
            message: `Unknown form field "${path}".`,
          });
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
          const reason: FormPrefillResult['rejected'][number]['reason'] =
            'hidden';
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
          !validateOptionValue(field, val)
        ) {
          preRejected.push({
            path,
            reason: 'invalid_option',
            message: `Value for "${path}" is not among the field's selectable options.`,
          });
          continue;
        }
        acceptedValues[path] = val;
      }

      const labelsArg = isRecordObject(args.labels)
        ? (args.labels as Readonly<Record<string, string | readonly string[]>>)
        : undefined;

      let result: FormPrefillResult;
      if (Object.keys(acceptedValues).length > 0) {
        result = await handle.prefill(
          {
            values: acceptedValues,
            ...(labelsArg ? { labels: labelsArg } : {}),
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

      return toToolJsonObject({
        ok: true,
        formId: snap.formId,
        submitted: false,
        applied: result.applied,
        skipped: [...preSkipped, ...result.skipped],
        rejected: [...preRejected, ...result.rejected],
        valid: result.valid,
        dirtyFields: result.dirtyFields,
        fieldErrors: result.fieldErrors,
        formErrors: result.formErrors,
      });
    },
  };
}
