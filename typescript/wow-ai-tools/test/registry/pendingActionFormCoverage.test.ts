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

import { describe, expect, it, vi } from 'vitest';
import {
  buildPendingFormSnapshot,
  createPendingActionHandle,
  type PendingActionHandleRefs,
} from '../../src/registry/pendingActionForm.js';
import type { PendingSubmitWaiter } from '../../src/registry/pendingSubmit.js';
import type {
  PendingAction,
  RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';

function makePending(overrides?: Partial<PendingAction>): PendingAction {
  return {
    action: {
      id: 'update',
      label: 'Update Order',
      form: {
        status: {
          label: 'Status',
          options: [
            { value: 'NEW', label: 'New' },
            { value: 'PAID', label: 'Paid' },
          ],
        },
        note: { label: 'Note', required: false },
      },
      run: () => Promise.resolve(),
    },
    place: 'row',
    keys: ['o1'],
    input: { status: 'NEW', note: '' },
    confirm: null,
    form: true,
    able: ['o1'],
    refused: [],
    missing: [],
    invalid: {},
    value: null,
    fieldOptions: {},
    ...overrides,
  };
}

function makeController(
  pending: PendingAction | null,
  overrides?: Partial<RecordActionsController>,
): RecordActionsController {
  return {
    row: () => [],
    bulk: [],
    pending,
    running: null,
    outcome: null,
    busy: () => false,
    start: vi.fn(),
    setInput: vi.fn((name: string, value: unknown) => {
      if (pending) {
        (pending.input as Record<string, unknown>)[name] = value;
      }
    }),
    confirm: vi.fn(),
    cancel: vi.fn(),
    stop: vi.fn(),
    clearOutcome: vi.fn(),
    retryOptions: vi.fn(),
    ...overrides,
  } as unknown as RecordActionsController;
}

function makeRefs(
  controller: RecordActionsController | null,
  sessionId = 'action-session-1',
): {
  refs: PendingActionHandleRefs;
  controllerBox: { current: RecordActionsController | null };
  waiterBox: { current: PendingSubmitWaiter | null };
} {
  const controllerBox = { current: controller };
  const waiterBox: { current: PendingSubmitWaiter | null } = { current: null };
  return {
    refs: {
      controllerRef: controllerBox,
      waiterRef: waiterBox,
      sessionIdRef: { current: sessionId },
    },
    controllerBox,
    waiterBox,
  };
}

describe('buildPendingFormSnapshot', () => {
  it('names every record the action is sent to, not the selection it was pressed on', () => {
    const pending = makePending({
      keys: ['o1', 'o2', 'o3'],
      able: ['o1', 3],
    });
    const snap = buildPendingFormSnapshot(
      'action:update:bulk',
      'sess-1',
      makeController(pending),
      pending,
      [],
    );
    expect(snap.targetIds).toEqual(['o1', '3']);
  });

  it('handles danger tone, multi-key bulk actions, missing/invalid precedence, dynamic option states, and form-level returned errors', () => {
    const pending = makePending({
      action: {
        id: 'cancelAll',
        label: 'Cancel Orders',
        tone: 'danger',
        form: {
          reason: {
            label: 'Reason',
            options: [
              { value: 'dup', label: 'Duplicate' },
              { value: 'fraud', label: 'Fraud' },
            ],
          },
          emptyOpts: {
            label: 'Empty Options',
            required: false,
            options: [],
          },
          loadingField: {
            label: 'Loading Field',
            required: false,
            optionsFor: () => Promise.resolve([]),
          },
          errorWithReason: {
            label: 'Error With Reason',
            required: false,
            optionsFor: () => Promise.resolve([]),
          },
          errorWithoutReason: {
            label: 'Error Without Reason',
            required: false,
            optionsFor: () => Promise.resolve([]),
          },
        },
        run: () => Promise.resolve(),
      },
      keys: ['o1', 'o2'],
      able: ['o1', 'o2'],
      missing: ['reason', 'errorWithReason'],
      invalid: { reason: 'Already invalid' },
      returned: { reason: 'Server rejected submission' },
      fieldOptions: {
        loadingField: { status: 'loading' },
        errorWithReason: { status: 'error', reason: 'Upstream timeout' },
        errorWithoutReason: { status: 'error', reason: null },
      },
    });
    const controller = makeController(pending, {
      running: {
        action: pending.action,
        total: 2,
        done: 0,
        succeeded: 0,
        failed: 0,
        refused: 0,
        unknown: 0,
      } as unknown as RecordActionsController['running'],
    });

    const snap = buildPendingFormSnapshot(
      'action:cancelAll:bulk',
      'sess-2',
      controller,
      pending,
      ['reason'],
    );

    expect(snap.risk).toBe('destructive');
    expect(snap.aggregateId).toBeUndefined();
    expect(snap.submitting).toBe(true);
    expect(snap.dirty).toBe(true);
    expect(snap.valid).toBe(false);
    expect(snap.submitBlockedReason).toBe(
      'Action form options are still loading.',
    );
    expect(snap.formErrors).toEqual(['Server rejected submission']);

    // Existing invalid error is preserved instead of overwritten by 'Required'
    expect(snap.fieldErrors.reason).toBe('Already invalid');
    // Missing field with dynamic error keeps 'Required' because missing ran before dynamic error check
    expect(snap.fieldErrors.errorWithReason).toBe('Required');
    // Optional field with dynamic error and no reason uses fallback message
    expect(snap.fieldErrors.errorWithoutReason).toBe('Failed to load options.');

    const reasonField = snap.fields.find(f => f.path === 'reason');
    expect(reasonField?.searchable).toBe(true);
    expect(reasonField?.options).toHaveLength(2);

    const emptyField = snap.fields.find(f => f.path === 'emptyOpts');
    expect(emptyField?.searchable).toBeUndefined();

    const loadingField = snap.fields.find(f => f.path === 'loadingField');
    expect(loadingField?.disabled).toBe(true);
    expect(loadingField?.searchable).toBe(true);
  });

  it('uses dynamic error reason when field has no prior error, handles missing form/fieldOptions, and blocks when no records are eligible', () => {
    const pendingWithDynamicReason = makePending({
      action: {
        id: 'assign',
        label: 'Assign',
        form: {
          owner: {
            label: 'Owner',
            required: false,
            optionsFor: () => Promise.resolve([]),
          },
        },
        run: () => Promise.resolve(),
      },
      able: [],
      fieldOptions: {
        owner: { status: 'error', reason: 'Directory offline' },
      },
    });
    const controller = makeController(pendingWithDynamicReason);
    const snap = buildPendingFormSnapshot(
      'action:assign:row',
      'sess-3',
      controller,
      pendingWithDynamicReason,
      [],
    );
    expect(snap.fieldErrors.owner).toBe('Directory offline');
    expect(snap.submitBlockedReason).toBe(
      'No target records are eligible for this action.',
    );
    expect(snap.valid).toBe(false);

    // Pending without action.form and without fieldOptions
    const pendingNoForm = makePending({
      action: {
        id: 'bare',
        label: 'Bare Action',
        run: () => Promise.resolve(),
      },
      fieldOptions: undefined,
    });
    const snapNoForm = buildPendingFormSnapshot(
      'action:bare:row',
      'sess-4',
      makeController(pendingNoForm),
      pendingNoForm,
      [],
    );
    expect(snapNoForm.fields).toEqual([]);
    expect(snapNoForm.submitBlockedReason).toBeNull();
    expect(snapNoForm.valid).toBe(true);
    expect(snapNoForm.aggregateId).toBe('o1');
  });
});

describe('createPendingActionHandle edge paths', () => {
  it('returns closed-form responses from isOpen, snapshot, validate, prefill, searchOptions, and submit when controller or pending is null', async () => {
    const { refs, controllerBox } = makeRefs(null, 'sess-closed');
    const handle = createPendingActionHandle('action:test:row', refs);

    expect(handle.isOpen()).toBe(false);

    const closedSnap = handle.snapshot();
    expect(closedSnap.readOnly).toBe(true);
    expect(closedSnap.valid).toBe(false);
    expect(closedSnap.submitBlockedReason).toBe('Action form is closed.');
    expect(closedSnap.fields).toEqual([]);
    expect(closedSnap.sessionId).toBe('sess-closed');

    expect(await handle.validate?.()).toEqual([
      { path: null, message: 'Action form is closed.' },
    ]);

    const closedPrefill = await handle.prefill({ values: { status: 'PAID' } });
    expect(closedPrefill.valid).toBe(false);
    expect(closedPrefill.formErrors).toEqual(['Action form is closed.']);
    expect(closedPrefill.rejected).toEqual([
      {
        path: 'status',
        reason: 'unknown_path',
        message: 'Action form is closed.',
      },
    ]);

    expect(await handle.searchOptions?.('status', 'new')).toEqual({
      items: [],
      nextCursor: null,
    });

    const closedSubmit = await handle.submit!({
      signal: new AbortController().signal,
    });
    expect(closedSubmit).toEqual({
      ok: false,
      code: 'not_found',
      message: 'Action form is no longer open.',
    });

    // Also when controller exists but pending has no form definition
    const pendingWithoutForm = makePending({
      action: { id: 'plain', label: 'Plain', run: () => Promise.resolve() },
      form: false,
    });
    controllerBox.current = makeController(pendingWithoutForm);
    expect(handle.isOpen()).toBe(false);
    const noFormPrefill = await handle.prefill({ values: { a: 1 } });
    expect(noFormPrefill.formErrors).toEqual(['Action form is closed.']);
    expect(noFormPrefill.rejected).toHaveLength(1);
  });

  it('validates loading options, error options with/without reason, ready options, missing fieldOptions, and returned form errors', async () => {
    const pending = makePending({
      action: {
        id: 'review',
        label: 'Review',
        form: {
          a: { label: 'A', optionsFor: () => Promise.resolve([]) },
          b: { label: 'B', optionsFor: () => Promise.resolve([]) },
          c: { label: 'C', optionsFor: () => Promise.resolve([]) },
          d: { label: 'D', optionsFor: () => Promise.resolve([]) },
        },
        run: () => Promise.resolve(),
      },
      missing: ['a'],
      invalid: { b: 'Bad value' },
      returned: { reason: 'Workflow rejected' },
      fieldOptions: {
        a: { status: 'loading' },
        b: { status: 'error', reason: 'API 503' },
        c: { status: 'error', reason: null },
        d: { status: 'ready', options: [{ value: 'ok', label: 'OK' }] },
      },
    });
    const controller = makeController(pending);
    const { refs, controllerBox } = makeRefs(controller);
    const handle = createPendingActionHandle('action:review:row', refs);

    const issues = await handle.validate?.();
    expect(issues).toEqual([
      { path: 'a', message: 'Field "a" is required.' },
      { path: 'b', message: 'Bad value' },
      { path: 'a', message: 'Options for "a" are still loading.' },
      { path: 'b', message: 'API 503' },
      { path: 'c', message: 'Failed to load options for "c".' },
      { path: null, message: 'Workflow rejected' },
    ]);

    // Also test validate when fieldOptions is undefined
    controllerBox.current = makeController(
      makePending({ fieldOptions: undefined, returned: undefined }),
    );
    expect(await handle.validate?.()).toEqual([]);
  });

  it('skips unchanged prefill values, propagates returned form errors, and keeps its own writes out of the dirty set', async () => {
    const pending = makePending({
      input: { status: 'NEW', note: 'keep' },
      returned: { reason: 'Retry after editing' },
    });
    const controller = makeController(pending);
    const { refs } = makeRefs(controller);
    const handle = createPendingActionHandle('action:update:row', refs);

    const res = await handle.prefill({
      values: {
        status: 'NEW',
        note: 'updated',
        bogus: 'ignored',
      },
    });

    expect(res.skipped).toEqual([{ path: 'status', reason: 'unchanged' }]);
    expect(res.applied).toEqual([{ path: 'note', value: 'updated' }]);
    expect(res.rejected).toEqual([
      {
        path: 'bogus',
        reason: 'unknown_path',
        message: 'Unknown action form field "bogus".',
      },
    ]);
    expect(res.dirtyFields).toEqual([]);
    expect(res.formErrors).toEqual(['Retry after editing']);
    expect(controller.setInput).toHaveBeenCalledTimes(1);
    expect(controller.setInput).toHaveBeenCalledWith('note', 'updated');
  });

  it.each(['constructor', 'toString', '__proto__', 'hasOwnProperty'])(
    'takes an inherited name %s for no field of the form',
    async name => {
      const controller = makeController(makePending());
      const { refs } = makeRefs(controller);
      const handle = createPendingActionHandle('action:update:row', refs);
      const values = JSON.parse(`{"${name}": "x"}`) as Record<string, string>;
      const res = await handle.prefill({ values });
      expect(res.applied).toEqual([]);
      expect(res.rejected).toEqual([
        {
          path: name,
          reason: 'unknown_path',
          message: `Unknown action form field "${name}".`,
        },
      ]);
      expect(controller.setInput).not.toHaveBeenCalled();
      expect(await handle.searchOptions?.(name, '')).toEqual({
        items: [],
        nextCursor: null,
      });
    },
  );

  it('searches boolean, value-matched, empty-option, and paginated option lists with valid and invalid cursors', async () => {
    const pending = makePending({
      action: {
        id: 'configure',
        label: 'Configure',
        form: {
          flag: {
            label: 'Flag',
            options: [
              { value: true as unknown as string, label: 'Enabled' },
              { value: false as unknown as string, label: 'Disabled' },
            ],
          },
          tags: {
            label: 'Tags',
            options: [
              { value: 't1', label: 'Alpha' },
              { value: 't2', label: 'Beta' },
              { value: 't3', label: 'Gamma' },
              { value: 't4', label: 'Delta' },
            ],
          },
          freeText: {
            label: 'Free Text',
          },
        },
        run: () => Promise.resolve(),
      },
    });
    const { refs } = makeRefs(makeController(pending));
    const handle = createPendingActionHandle('action:configure:row', refs);

    // Boolean option values convert to strings; empty query returns all
    const allFlags = await handle.searchOptions?.('flag', '');
    expect(allFlags).toEqual({
      items: [
        { value: 'true', label: 'Enabled' },
        { value: 'false', label: 'Disabled' },
      ],
      nextCursor: null,
    });

    // Match by option value string when label does not contain query
    const byValue = await handle.searchOptions?.('tags', 't3');
    expect(byValue).toEqual({
      items: [{ value: 't3', label: 'Gamma' }],
      nextCursor: null,
    });

    // Pagination with limit & nextCursor, then following cursor
    const page1 = await handle.searchOptions?.('tags', '', { limit: 2 });
    expect(page1).toEqual({
      items: [
        { value: 't1', label: 'Alpha' },
        { value: 't2', label: 'Beta' },
      ],
      nextCursor: '2',
    });

    const page2 = await handle.searchOptions?.('tags', '', {
      cursor: '2',
      limit: 2,
    });
    expect(page2).toEqual({
      items: [
        { value: 't3', label: 'Gamma' },
        { value: 't4', label: 'Delta' },
      ],
      nextCursor: null,
    });

    // Non-numeric cursor safely falls back to offset 0
    const badCursor = await handle.searchOptions?.('tags', '', {
      cursor: 'not-a-number',
      limit: 1,
    });
    expect(badCursor).toEqual({
      items: [{ value: 't1', label: 'Alpha' }],
      nextCursor: '1',
    });

    // Field with no options returns empty list
    const noOpts = await handle.searchOptions?.('freeText', '');
    expect(noOpts).toEqual({ items: [], nextCursor: null });
  });

  it('handles abort when waiterRef was already cleared before abort listener fires', async () => {
    const pending = makePending();
    const controller = makeController(pending);
    const { refs, waiterBox } = makeRefs(controller);
    const handle = createPendingActionHandle('action:update:row', refs);

    const ac = new AbortController();
    const submitPromise = handle.submit!({ signal: ac.signal });
    expect(waiterBox.current).not.toBeNull();

    // Simulate external replacement of waiterRef without running cleanupAbort
    waiterBox.current = null;
    ac.abort();

    const result = await submitPromise;
    expect(result).toEqual({
      ok: false,
      code: 'outcome_unknown',
      message:
        'The call was stopped after the submission was sent: whether it took is unknown.',
    });
    expect(controller.stop).toHaveBeenCalledTimes(1);
  });

  it('answers valid and fieldErrors from the values prefill just wrote (#9920)', async () => {
    const pending = makePending({
      action: {
        id: 'update',
        label: 'Update Order',
        form: {
          status: {
            label: 'Status',
            required: true,
            check: value => (value === 'BAD' ? 'Unsupported status' : true),
          },
          note: { label: 'Note', required: false },
        },
        run: () => Promise.resolve(),
      },
      input: { status: '', note: '' },
      missing: ['status'],
      invalid: {},
    });
    // Simulate React state update (controller.pending still holds pre-fill snapshot synchronously)
    const controller = makeController(pending, {
      fillInput: vi.fn(),
    });
    const { refs } = makeRefs(controller);
    const handle = createPendingActionHandle('action:update:row', refs);

    const filled = await handle.prefill({ values: { status: 'PAID' } });
    expect(filled.applied).toEqual([{ path: 'status', value: 'PAID' }]);
    expect(filled.valid).toBe(true);
    expect(filled.fieldErrors).toEqual({});

    const bad = await handle.prefill({ values: { status: 'BAD' } });
    expect(bad.valid).toBe(false);
    expect(bad.fieldErrors).toEqual({ status: 'Unsupported status' });

    const stillMissing = await handle.prefill({ values: { note: 'hello' } });
    expect(stillMissing.valid).toBe(false);
    expect(stillMissing.fieldErrors).toEqual({ status: 'Required' });
  });

  it('rejects searchOptions when dynamic options are loading or failed while keeping unknown fields and closed forms empty (#10460)', async () => {
    const pending = makePending({
      action: {
        id: 'assign',
        label: 'Assign',
        form: {
          loadingField: {
            label: 'Loading Field',
            optionsFor: () => Promise.resolve([]),
          },
          errorField: {
            label: 'Error Field',
            optionsFor: () => Promise.resolve([]),
          },
          errorNoReason: {
            label: 'Error Without Reason',
            optionsFor: () => Promise.resolve([]),
          },
          fallbackField: {
            label: 'Fallback Field',
            optionsFor: () => Promise.resolve([]),
          },
        },
        run: () => Promise.resolve(),
      },
      fieldOptions: {
        loadingField: { status: 'loading' },
        errorField: { status: 'error', reason: 'Directory offline' },
        errorNoReason: { status: 'error', reason: null },
        fallbackField: { status: 'fallback' },
      },
    });
    const controller = makeController(pending);
    const { refs, controllerBox } = makeRefs(controller);
    const handle = createPendingActionHandle('action:assign:row', refs);

    // Fallback optionsFor without static options is not marked searchable
    const snap = handle.snapshot();
    expect(
      snap.fields.find(f => f.path === 'fallbackField')?.searchable,
    ).toBeUndefined();
    expect(snap.fields.find(f => f.path === 'loadingField')?.searchable).toBe(
      true,
    );

    await expect(handle.searchOptions?.('loadingField', '')).rejects.toThrow(
      'Options for "loadingField" are still loading.',
    );
    await expect(handle.searchOptions?.('errorField', '')).rejects.toThrow(
      'Directory offline',
    );
    await expect(handle.searchOptions?.('errorNoReason', '')).rejects.toThrow(
      'Failed to load options for "errorNoReason".',
    );

    // Unknown field and closed form stay empty
    expect(await handle.searchOptions?.('unknownField', '')).toEqual({
      items: [],
      nextCursor: null,
    });
    controllerBox.current = null;
    expect(await handle.searchOptions?.('loadingField', '')).toEqual({
      items: [],
      nextCursor: null,
    });
  });
});
