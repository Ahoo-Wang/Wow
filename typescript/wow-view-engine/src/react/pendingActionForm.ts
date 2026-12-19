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

import type { ToolJsonValue } from '@ahoo-wang/wow-client/dsl';
import type { FieldOption } from '../model/index.js';
import type { ActionFormField } from '../runtime/actions.js';
import type {
  FormFieldDescriptor,
  FormFieldOption,
  FormFieldType,
  FormOptionCandidate,
  FormPrefillPatch,
  FormPrefillResult,
  FormSnapshot,
  FormSubmitResult,
  FormToolHandle,
} from '../tools/types.js';
import { stableFingerprint } from '../tools/snapshots.js';
import type {
  PendingAction,
  RecordActionsController,
} from './useRecordActions.js';

export interface PendingSubmitWaiter {
  readonly prevOutcome: RecordActionsController['outcome'];
  readonly prevReturned: PendingAction['returned'];
  sawRunning: boolean;
  readonly resolve: (result: FormSubmitResult) => void;
  readonly cleanupAbort: () => void;
}

export interface PendingActionHandleRefs {
  readonly controllerRef: { readonly current: RecordActionsController | null };
  /** The fields the reader edited in the dialog: never the tool's own writes. */
  readonly dirtyRef: { readonly current: Set<string> };
  /**
   * The value each field held when this session last saw it: at the dialog's
   * opening, at each look, and as the tool's own prefill wrote it. A field
   * whose value moves away from it without the tool writing it is the
   * reader's edit.
   */
  readonly seenRef: { readonly current: Map<string, unknown> };
  readonly waiterRef: { current: PendingSubmitWaiter | null };
  readonly sessionIdRef: { readonly current: string };
}

function resolveFieldOptions(
  name: string,
  field: ActionFormField,
  pending: PendingAction,
): readonly FieldOption[] | undefined {
  const dynamic = pending.fieldOptions?.[name];
  if (dynamic) {
    if (dynamic.status === 'ready') return dynamic.options;
    return field.options;
  }
  return field.options;
}

function toFormFieldOptions(
  options: readonly FieldOption[] | undefined,
): readonly FormFieldOption[] | undefined {
  if (!options) return undefined;
  return options.map(opt => ({
    value: opt.value,
    label: opt.label,
  }));
}

function inferFieldType(
  field: ActionFormField,
  options: readonly FieldOption[] | undefined,
): FormFieldType {
  if (options !== undefined || field.optionsFor !== undefined) return 'enum';
  if (field.input === 'number') return 'number';
  if (field.input === 'boolean') return 'boolean';
  return 'string';
}

export function buildPendingFormSnapshot(
  formId: string,
  sessionId: string,
  controller: RecordActionsController,
  pending: PendingAction,
  dirtyFields: readonly string[],
): FormSnapshot {
  const formDef = pending.action.form ?? {};
  const fieldErrors: Record<string, string> = { ...pending.invalid };
  for (const missingName of pending.missing) {
    if (!(missingName in fieldErrors)) {
      fieldErrors[missingName] = 'Required';
    }
  }
  const fields: FormFieldDescriptor[] = Object.entries(formDef).map(
    ([name, field]) => {
      const dynamicState = pending.fieldOptions?.[name];
      const rawOptions = resolveFieldOptions(name, field, pending);
      if (dynamicState?.status === 'error' && !(name in fieldErrors)) {
        fieldErrors[name] = dynamicState.reason ?? 'Failed to load options.';
      }
      return {
        path: name,
        label: field.label,
        type: inferFieldType(field, rawOptions),
        required: field.required !== false,
        visible: true,
        readOnly: false,
        disabled: dynamicState?.status === 'loading',
        ...(rawOptions ? { options: toFormFieldOptions(rawOptions) } : {}),
        ...(field.optionsFor !== undefined ||
        (rawOptions && rawOptions.length > 0)
          ? { searchable: true }
          : {}),
      };
    },
  );

  const formErrors: string[] = [];
  if (pending.returned?.reason) {
    formErrors.push(pending.returned.reason);
  }
  const loadingOptions = Object.values(pending.fieldOptions ?? {}).some(
    entry => entry.status === 'loading',
  );
  const submitBlockedReason =
    pending.able.length === 0
      ? 'No target records are eligible for this action.'
      : loadingOptions
        ? 'Action form options are still loading.'
        : null;

  return {
    formId,
    sessionId,
    title: pending.action.label,
    commandName: pending.action.id,
    mode: 'action',
    ...(pending.keys.length === 1
      ? { aggregateId: String(pending.keys[0]) }
      : {}),
    targetIds: pending.able.map(String),
    risk: pending.action.tone === 'danger' ? 'destructive' : 'confirm',
    readOnly: false,
    submitting: controller.running !== null,
    dirty: dirtyFields.length > 0,
    dirtyFields,
    valid:
      pending.missing.length === 0 &&
      Object.keys(pending.invalid).length === 0 &&
      !loadingOptions &&
      pending.able.length > 0,
    submitBlockedReason,
    fields,
    values: pending.input,
    fieldErrors,
    formErrors,
  };
}

function ownField(form: object, path: string): boolean {
  return Object.prototype.hasOwnProperty.call(form, path);
}

function sameInput(left: unknown, right: unknown): boolean {
  if (Object.is(left, right)) return true;
  if (
    left === null ||
    right === null ||
    typeof left !== 'object' ||
    typeof right !== 'object'
  ) {
    return false;
  }
  try {
    return stableFingerprint(left) === stableFingerprint(right);
  } catch {
    return false;
  }
}

/**
 * Records as the reader's edit every field of the open dialog whose value
 * moved since this session last saw it. The first look at a field only
 * records its value. A field once edited stays edited for the session.
 */
export function noteReaderEdits(
  pending: PendingAction | null | undefined,
  dirtySet: Set<string>,
  seen: Map<string, unknown>,
): void {
  const form = pending?.action.form;
  if (!pending || !form) return;
  for (const path of Object.keys(form)) {
    const value = pending.input[path];
    if (!seen.has(path)) {
      seen.set(path, value);
      continue;
    }
    if (!sameInput(seen.get(path), value)) {
      dirtySet.add(path);
      seen.set(path, value);
    }
  }
}

function validatePendingAction(
  current: RecordActionsController | null,
): readonly { readonly path: string | null; readonly message: string }[] {
  const activePending = current?.pending;
  if (!current || !activePending) {
    return [{ path: null, message: 'Action form is closed.' }];
  }
  const issues: { path: string | null; message: string }[] = [];
  for (const name of activePending.missing) {
    issues.push({ path: name, message: `Field "${name}" is required.` });
  }
  for (const [name, reason] of Object.entries(activePending.invalid)) {
    issues.push({ path: name, message: reason });
  }
  for (const [name, optState] of Object.entries(
    activePending.fieldOptions ?? {},
  )) {
    if (optState.status === 'loading') {
      issues.push({
        path: name,
        message: `Options for "${name}" are still loading.`,
      });
    } else if (optState.status === 'error') {
      issues.push({
        path: name,
        message: optState.reason ?? `Failed to load options for "${name}".`,
      });
    }
  }
  if (activePending.returned?.reason) {
    issues.push({ path: null, message: activePending.returned.reason });
  }
  return issues;
}

function prefillPendingAction(
  current: RecordActionsController | null,
  dirtySet: Set<string>,
  seen: Map<string, unknown>,
  patch: FormPrefillPatch,
): FormPrefillResult {
  const activePending = current?.pending;
  noteReaderEdits(activePending, dirtySet, seen);
  if (!current || !activePending || !activePending.action.form) {
    return {
      applied: [],
      skipped: [],
      rejected: Object.keys(patch.values).map(path => ({
        path,
        reason: 'unknown_path',
        message: 'Action form is closed.',
      })),
      valid: false,
      dirtyFields: [...dirtySet],
      fieldErrors: {},
      formErrors: ['Action form is closed.'],
    };
  }

  const applied: { path: string; value: ToolJsonValue }[] = [];
  const skipped: { path: string; reason: 'user_dirty' | 'unchanged' }[] = [];
  const rejected: FormPrefillResult['rejected'][number][] = [];

  for (const [path, value] of Object.entries(patch.values)) {
    if (!ownField(activePending.action.form, path)) {
      rejected.push({
        path,
        reason: 'unknown_path',
        message: `Unknown action form field "${path}".`,
      });
      continue;
    }
    if (Object.is(activePending.input[path], value)) {
      skipped.push({ path, reason: 'unchanged' });
      continue;
    }
    current.setInput(path, value);
    seen.set(path, value);
    applied.push({ path, value });
  }

  return {
    applied,
    skipped,
    rejected,
    valid:
      activePending.missing.length === 0 &&
      Object.keys(activePending.invalid).length === 0,
    dirtyFields: [...dirtySet],
    fieldErrors: activePending.invalid,
    formErrors: activePending.returned?.reason
      ? [activePending.returned.reason]
      : [],
  };
}

function searchPendingOptions(
  current: RecordActionsController | null,
  path: string,
  query: string,
  searchOpts?: { readonly cursor?: string; readonly limit?: number },
): {
  readonly items: readonly FormOptionCandidate[];
  readonly nextCursor: string | null;
} {
  const activePending = current?.pending;
  const form = activePending?.action.form;
  const field =
    form !== undefined && ownField(form, path) ? form[path] : undefined;
  if (!activePending || !field) {
    return { items: [], nextCursor: null };
  }
  const rawOptions = resolveFieldOptions(path, field, activePending) ?? [];
  const needle = query.trim().toLowerCase();
  const filtered: FormOptionCandidate[] = rawOptions
    .filter(
      opt =>
        needle === '' ||
        opt.label.toLowerCase().includes(needle) ||
        String(opt.value).toLowerCase().includes(needle),
    )
    .map(opt => ({
      value: typeof opt.value === 'boolean' ? String(opt.value) : opt.value,
      label: opt.label,
    }));
  const offset = searchOpts?.cursor ? Number(searchOpts.cursor) || 0 : 0;
  const limit = Math.max(1, Math.min(50, searchOpts?.limit ?? 20));
  const page = filtered.slice(offset, offset + limit);
  const nextCursor =
    offset + limit < filtered.length ? String(offset + limit) : null;
  return { items: page, nextCursor };
}

export function createPendingActionHandle(
  formId: string,
  refs: PendingActionHandleRefs,
): FormToolHandle {
  return {
    formId,
    isOpen: () => {
      const current = refs.controllerRef.current;
      return current?.pending !== null && current?.pending?.form === true;
    },
    snapshot: () => {
      const current = refs.controllerRef.current;
      const activePending = current?.pending;
      if (!current || !activePending) {
        return {
          formId,
          sessionId: refs.sessionIdRef.current,
          title: formId,
          mode: 'action',
          risk: 'confirm',
          readOnly: true,
          submitting: false,
          dirty: false,
          dirtyFields: [],
          valid: false,
          submitBlockedReason: 'Action form is closed.',
          fields: [],
          values: {},
          fieldErrors: {},
          formErrors: [],
        };
      }
      noteReaderEdits(
        activePending,
        refs.dirtyRef.current,
        refs.seenRef.current,
      );
      return buildPendingFormSnapshot(
        formId,
        refs.sessionIdRef.current,
        current,
        activePending,
        [...refs.dirtyRef.current],
      );
    },
    validate: () =>
      Promise.resolve(validatePendingAction(refs.controllerRef.current)),
    prefill: patch =>
      prefillPendingAction(
        refs.controllerRef.current,
        refs.dirtyRef.current,
        refs.seenRef.current,
        patch,
      ),
    searchOptions: (path, query, searchOpts) =>
      Promise.resolve(
        searchPendingOptions(
          refs.controllerRef.current,
          path,
          query,
          searchOpts,
        ),
      ),
    submit: ({ signal }) => {
      const current = refs.controllerRef.current;
      const activePending = current?.pending;
      if (!current || !activePending) {
        return Promise.resolve({
          ok: false,
          code: 'not_found',
          message: 'Action form is no longer open.',
        });
      }
      if (signal.aborted) {
        return Promise.resolve({
          ok: false,
          code: 'aborted',
          message: 'Action submission was aborted.',
        });
      }
      if (refs.waiterRef.current) {
        return Promise.resolve({
          ok: false,
          code: 'conflict',
          message: 'Action form is already submitting.',
        });
      }

      return new Promise<FormSubmitResult>(resolve => {
        const onAbort = () => {
          if (refs.waiterRef.current?.resolve === resolve) {
            refs.waiterRef.current = null;
          }
          refs.controllerRef.current?.stop();
          resolve({
            ok: false,
            code: 'aborted',
            message: 'Action submission was aborted.',
          });
        };
        signal.addEventListener('abort', onAbort, { once: true });
        refs.waiterRef.current = {
          prevOutcome: current.outcome,
          prevReturned: activePending.returned,
          sawRunning: false,
          resolve,
          cleanupAbort: () => signal.removeEventListener('abort', onAbort),
        };
        current.confirm();
      });
    },
  };
}
