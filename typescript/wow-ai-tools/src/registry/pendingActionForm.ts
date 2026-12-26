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

import type { ActionFormField, FieldOption } from '@ahoo-wang/wow-view-engine';
import type {
  PendingAction,
  RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import type { ToolJsonValue } from '../core/contract.js';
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
} from '../view/types.js';

export interface PendingSubmitWaiter {
  readonly prevOutcome: RecordActionsController['outcome'];
  readonly prevReturned: PendingAction['returned'];
  sawRunning: boolean;
  readonly resolve: (result: FormSubmitResult) => void;
  readonly cleanupAbort: () => void;
}

/**
 * What a submission nobody waits for any more answers. A waiter is there from
 * the moment the run starts, so what it sent is under way.
 */
function unanswered(why: string): FormSubmitResult {
  return {
    ok: false,
    code: 'outcome_unknown',
    message: `${why} after the submission was sent: whether it took is unknown.`,
  };
}

/** Settles the waiter, if there is one, of a submission nobody waits for any more. */
export function abandonSubmitWaiter(
  waiterRef: { current: PendingSubmitWaiter | null },
  why: string,
): void {
  const waiter = waiterRef.current;
  if (!waiter) return;
  waiterRef.current = null;
  waiter.cleanupAbort();
  waiter.resolve(unanswered(why));
}

export interface PendingActionHandleRefs {
  readonly controllerRef: { readonly current: RecordActionsController | null };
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
      const hasDynamicLookup =
        field.optionsFor !== undefined && dynamicState?.status !== 'fallback';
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
        ...(hasDynamicLookup || (rawOptions && rawOptions.length > 0)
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

/** The fields the reader edited in the dialog; a tool's fill is not one. */
function editedOf(pending: PendingAction | null | undefined): string[] {
  return [...(pending?.edited ?? [])];
}

function isBlankActionValue(value: unknown): boolean {
  return (
    value === undefined ||
    value === null ||
    (typeof value === 'string' && value.trim() === '') ||
    (typeof value === 'number' && !Number.isFinite(value)) ||
    (Array.isArray(value) && value.length === 0)
  );
}

function prefillPendingAction(
  current: RecordActionsController | null,
  patch: FormPrefillPatch,
): FormPrefillResult {
  const activePending = current?.pending;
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
      dirtyFields: editedOf(activePending),
      fieldErrors: {},
      formErrors: ['Action form is closed.'],
    };
  }

  const applied: { path: string; value: ToolJsonValue }[] = [];
  const skipped: { path: string; reason: 'user_dirty' | 'unchanged' }[] = [];
  const rejected: FormPrefillResult['rejected'][number][] = [];
  const edited = editedOf(activePending);
  const nextInput: Record<string, unknown> = { ...activePending.input };
  const appliedPaths = new Set<string>();

  for (const [path, value] of Object.entries(patch.values)) {
    if (!ownField(activePending.action.form, path)) {
      rejected.push({
        path,
        reason: 'unknown_path',
        message: `Unknown action form field "${path}".`,
      });
      continue;
    }
    // Never a field the reader edited, whatever the caller asks.
    if (edited.includes(path)) {
      skipped.push({ path, reason: 'user_dirty' });
      continue;
    }
    if (Object.is(activePending.input[path], value)) {
      skipped.push({ path, reason: 'unchanged' });
      continue;
    }
    // A fill never lands on a field the reader edits before it applies.
    (current.fillInput ?? current.setInput)(path, value);
    applied.push({ path, value });
    nextInput[path] = value;
    appliedPaths.add(path);
  }

  const fieldErrors: Record<string, string> = {};
  for (const [name, field] of Object.entries(activePending.action.form)) {
    if (!appliedPaths.has(name) && name in activePending.invalid) {
      fieldErrors[name] = activePending.invalid[name];
    }
    const value = nextInput[name];
    if (field.check && !isBlankActionValue(value)) {
      try {
        const checked = field.check(value);
        if (checked !== true) fieldErrors[name] = checked;
      } catch {
        // The host's check threw; keep prior state and let submission decide.
      }
    }
    if (
      field.required !== false &&
      isBlankActionValue(value) &&
      !(name in fieldErrors)
    ) {
      fieldErrors[name] = 'Required';
    }
    const dynamicState = activePending.fieldOptions?.[name];
    if (dynamicState?.status === 'error' && !(name in fieldErrors)) {
      fieldErrors[name] = dynamicState.reason ?? 'Failed to load options.';
    }
  }
  const loadingOptions = Object.values(activePending.fieldOptions ?? {}).some(
    entry => entry.status === 'loading',
  );

  return {
    applied,
    skipped,
    rejected,
    valid:
      Object.keys(fieldErrors).length === 0 &&
      !loadingOptions &&
      activePending.able.length > 0,
    dirtyFields: edited,
    fieldErrors,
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
  const dynamic = activePending.fieldOptions?.[path];
  if (dynamic?.status === 'loading') {
    throw new Error(`Options for "${path}" are still loading.`);
  }
  if (dynamic?.status === 'error') {
    throw new Error(dynamic.reason ?? `Failed to load options for "${path}".`);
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
      return buildPendingFormSnapshot(
        formId,
        refs.sessionIdRef.current,
        current,
        activePending,
        editedOf(activePending),
      );
    },
    validate: () =>
      Promise.resolve(validatePendingAction(refs.controllerRef.current)),
    prefill: patch => prefillPendingAction(refs.controllerRef.current, patch),
    searchOptions: async (path, query, searchOpts) =>
      searchPendingOptions(refs.controllerRef.current, path, query, searchOpts),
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
          resolve(unanswered('The call was stopped'));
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

/** What a run came to, told whole: no record is left out of what it lists. */
function resultOf(
  outcome: NonNullable<RecordActionsController['outcome']>,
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
  const outcome = controller?.outcome ?? null;
  const returned = pending?.returned;

  const returnedChanged =
    returned !== undefined && returned !== waiter.prevReturned;
  const outcomeChanged = outcome !== null && outcome !== waiter.prevOutcome;

  if (returnedChanged && pending) {
    waiterRef.current = null;
    waiter.cleanupAbort();
    waiter.resolve({
      ok: false,
      code: 'validation_failed',
      message:
        returned.reason ??
        Object.values(pending.invalid)[0] ??
        'Action input was refused.',
      fieldErrors: pending.invalid,
      ...(returned.reason ? { formErrors: [returned.reason] } : {}),
    });
    return;
  }

  if (outcomeChanged) {
    waiterRef.current = null;
    waiter.cleanupAbort();
    waiter.resolve(resultOf(outcome));
    return;
  }

  if (waiter.sawRunning) {
    abandonSubmitWaiter(waiterRef, 'The run ended without an outcome');
    return;
  }
  if (!hasOpenForm) {
    waiterRef.current = null;
    waiter.cleanupAbort();
    waiter.resolve({
      ok: false,
      code: 'rejected',
      message: 'Action dialog closed before completing.',
    });
  }
}
