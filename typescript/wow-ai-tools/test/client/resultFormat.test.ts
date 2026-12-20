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

import { describe, expect, it } from 'vitest';
import {
  formatWowToolError,
  inspectWowToolResult,
  toToolJsonValue,
} from '../../src/client.js';

describe('toToolJsonValue (public /tools export)', () => {
  it('strips undefined, function, and symbol object properties while normalizing non-JSON primitives', () => {
    const fn = () => 'ignored';
    const sym = Symbol('tag');
    const normalized = toToolJsonValue({
      text: 'ok',
      flag: true,
      num: 42,
      nan: Number.NaN,
      posInf: Number.POSITIVE_INFINITY,
      negInf: Number.NEGATIVE_INFINITY,
      big: BigInt('12345678901234567890'),
      validDate: new Date('2026-06-01T12:00:00.000Z'),
      invalidDate: new Date('not-a-date'),
      absent: undefined,
      callback: fn,
      marker: sym,
      nested: [undefined, Number.NaN, BigInt(7), new Date('invalid')],
    });

    expect(normalized).toEqual({
      text: 'ok',
      flag: true,
      num: 42,
      nan: null,
      posInf: null,
      negInf: null,
      big: '12345678901234567890',
      validDate: '2026-06-01T12:00:00.000Z',
      invalidDate: null,
      nested: [null, null, '7', null],
    });
    expect(JSON.parse(JSON.stringify(normalized))).toEqual(normalized);
  });

  it('guards circular objects and arrays without breaking shared DAG references', () => {
    const shared = { id: 'node-1' };
    const cyclicObj: Record<string, unknown> = {
      name: 'root',
      left: shared,
      right: shared,
    };
    cyclicObj.self = cyclicObj;

    const cyclicArr: unknown[] = ['head'];
    cyclicArr.push(cyclicArr);

    expect(toToolJsonValue(cyclicObj)).toEqual({
      name: 'root',
      left: { id: 'node-1' },
      right: { id: 'node-1' },
      self: '[Circular]',
    });
    expect(toToolJsonValue(cyclicArr)).toEqual(['head', '[Circular]']);
  });
});

describe('inspectWowToolResult', () => {
  it('detects explicit { ok: false } tool error envelopes', () => {
    const result = inspectWowToolResult('wow_query', {
      ok: false,
      code: 'validation_failed',
      message: 'Unknown field "state.unknown".',
      hints: ['Use "state.status" instead.'],
      details: {
        issues: [{ path: 'filter.field', message: 'Field does not exist' }],
      },
    });

    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.code).toBe('validation_failed');
      expect(result.summary).toBe(
        '[validation_failed] Unknown field "state.unknown". | issues: filter.field: Field does not exist | hints: Use "state.status" instead.',
      );
    }
  });

  it('detects queryStatus === "error" on non-inspect tools while allowing view_inspect passive error state', () => {
    const payload = {
      ok: true,
      queryStatus: 'error',
      queryError: 'wow.query.timeout',
      warnings: ['Query execution ended with status "error".'],
    };

    expect(inspectWowToolResult('view_inspect', payload)).toEqual({ ok: true });
    expect(inspectWowToolResult('form_inspect', payload)).toEqual({ ok: true });

    const queryResult = inspectWowToolResult('view_query', payload);
    expect(queryResult.ok).toBe(false);
    if (!queryResult.ok) {
      expect(queryResult.code).toBe('wow.query.timeout');
      expect(queryResult.summary).toContain('[wow.query.timeout]');
      expect(queryResult.summary).toContain(
        'Query execution ended with status "error".',
      );
    }

    const objectQueryError = inspectWowToolResult('view_query', {
      ok: true,
      queryStatus: 'error',
      queryError: { code: 'backend_down', message: 'Query backend offline' },
    });
    expect(objectQueryError.ok).toBe(false);
    if (!objectQueryError.ok) {
      expect(objectQueryError.code).toBe('backend_down');
      expect(objectQueryError.summary).toBe(
        '[backend_down] Query backend offline | hints: Check filter, sort, field names, or permissions; call view_inspect or catalog_discover to verify available fields before retrying.',
      );
    }
  });

  it('detects form_prefill all-rejected envelopes and treats partial prefill as ok', () => {
    const allRejected = inspectWowToolResult('form_prefill', {
      ok: true,
      formId: 'create-order',
      submitted: false,
      applied: [],
      skipped: [],
      rejected: [
        {
          path: 'secretToken',
          reason: 'sensitive',
          message: 'Sensitive fields cannot be prefilled.',
        },
        {
          path: 'badField',
          reason: 'unknown_path',
          message: 'Unknown field path.',
        },
      ],
      fieldErrors: { amount: 'Must be positive' },
      formErrors: ['Form is incomplete'],
      hint: 'Call form_inspect to read editable field paths.',
    });

    expect(allRejected.ok).toBe(false);
    if (!allRejected.ok) {
      expect(allRejected.code).toBe('prefill_rejected');
      expect(allRejected.summary).toContain('[prefill_rejected]');
      expect(allRejected.summary).toContain(
        'rejected: secretToken (sensitive): Sensitive fields cannot be prefilled.; badField (unknown_path): Unknown field path.',
      );
      expect(allRejected.summary).toContain(
        'issues: amount: Must be positive; Form is incomplete',
      );
      expect(allRejected.summary).toContain(
        'hints: Call form_inspect to read editable field paths.',
      );
    }

    const partialPrefill = inspectWowToolResult('form_prefill', {
      ok: true,
      applied: [{ path: 'name', value: 'Acme' }],
      rejected: [
        { path: 'id', reason: 'read_only', message: 'Read-only field' },
      ],
    });
    expect(partialPrefill).toEqual({ ok: true });
  });

  it('returns { ok: true } for non-object and healthy outputs', () => {
    expect(inspectWowToolResult('wow_query', null)).toEqual({ ok: true });
    expect(inspectWowToolResult('wow_query', 'ok')).toEqual({ ok: true });
    expect(inspectWowToolResult('wow_query', [1, 2])).toEqual({ ok: true });
    expect(
      inspectWowToolResult('wow_query', { ok: true, data: { items: [] } }),
    ).toEqual({ ok: true });
  });
});

describe('formatWowToolError', () => {
  it('formats structured object hints, violations, rejected entries, and deduplicates singular hint', () => {
    const formatted = formatWowToolError({
      ok: false,
      code: 'invalid_arguments',
      message: 'Filter arguments are invalid.',
      details: {
        violations: [
          { path: 'filter.op', code: 'InvalidOp', message: 'Unsupported op' },
        ],
      },
      hints: {
        guidance: 'Use eq or in for enum fields.',
        allowedOperators: ['eq', 'in'],
      },
      hint: 'Use eq or in for enum fields.',
    });

    expect(formatted).toBe(
      '[invalid_arguments] Filter arguments are invalid. | issues: filter.op (InvalidOp): Unsupported op | hints: Use eq or in for enum fields.; allowedOperators: eq, in',
    );
  });

  it('uses water-filling truncation to preserve short sections and never exceeds maxChars', () => {
    const longIssue = `field.path: ${'x'.repeat(2400)}`;
    const formatted = formatWowToolError(
      {
        ok: false,
        code: 'validation_failed',
        message: 'Validation failed on submit.',
        rejected: [
          { path: 'status', reason: 'invalid_option', message: 'Bad enum' },
        ],
        issues: [longIssue],
        hints: ['Call catalog_discover before retrying.'],
      },
      { maxChars: 300 },
    );

    expect(formatted.length).toBeLessThanOrEqual(300);
    expect(formatted).toContain(
      '[validation_failed] Validation failed on submit.',
    );
    expect(formatted).toContain('rejected: status (invalid_option): Bad enum');
    expect(formatted).toContain(
      'hints: Call catalog_discover before retrying.',
    );
    expect(formatted).toContain('issues: field.path:');
    expect(formatted).toContain('…');
  });

  it('handles default 1800-char bound, tiny maxChars, and non-object inputs safely', () => {
    const defaultBounded = formatWowToolError({
      ok: false,
      code: 'failed',
      message: 'A'.repeat(3000),
      hints: ['Retry with a narrower query.'],
    });
    expect(defaultBounded.length).toBeLessThanOrEqual(1800);
    expect(defaultBounded).toContain('hints: Retry with a narrower query.');

    expect(
      formatWowToolError({ ok: false, message: 'err' }, { maxChars: 0 }),
    ).toBe('');
    expect(
      formatWowToolError({ ok: false, message: 'err' }, { maxChars: -5 }),
    ).toBe('');
    expect(
      formatWowToolError(
        { ok: false, code: 'failed', message: 'boom' },
        { maxChars: 1 },
      ).length,
    ).toBe(1);
    expect(
      formatWowToolError(
        {
          ok: false,
          code: 'failed',
          message: 'Something failed',
          hints: ['A hint'],
        },
        { maxChars: 20 },
      ).length,
    ).toBeLessThanOrEqual(20);

    expect(formatWowToolError('plain error text')).toBe('plain error text');
    expect(formatWowToolError('   ')).toBe('Tool execution failed.');
    expect(formatWowToolError(new Error('network failure'))).toBe(
      'network failure',
    );
    expect(formatWowToolError(new Error(''))).toBe('Error');
    expect(formatWowToolError(Object.assign(new Error(''), { name: '' }))).toBe(
      'Tool execution failed.',
    );
    expect(formatWowToolError(null)).toBe('Tool execution failed.');
    expect(formatWowToolError(undefined)).toBe('Tool execution failed.');
    expect(formatWowToolError(503)).toBe('503');
    expect(formatWowToolError(true)).toBe('true');
    expect(formatWowToolError(BigInt(99))).toBe('99');
    expect(formatWowToolError([1, 2])).toBe('[1,2]');
    expect(formatWowToolError(() => 1)).toContain('1');
    const cyclicArr: unknown[] = [1];
    cyclicArr.push(cyclicArr);
    expect(formatWowToolError(cyclicArr)).toBe('1,');
    expect(
      formatWowToolError({ ok: false, blockedBy: 'dirty', reason: 'Unsaved' }),
    ).toBe('[dirty] Unsaved');
  });

  it('covers structured entry variants, query/prefill fallbacks, hint object edge cases, and multi-section truncation', () => {
    // Custom *_inspect tool treats passive queryStatus="error" as ok
    expect(
      inspectWowToolResult('dashboard_inspect', {
        ok: true,
        queryStatus: 'error',
      }),
    ).toEqual({ ok: true });

    // queryStatus="error" fallbacks without queryError or warnings
    const bareQueryErr = inspectWowToolResult('view_query', {
      ok: true,
      queryStatus: 'error',
      warnings: ['   '],
    });
    expect(bareQueryErr).toEqual({
      ok: false,
      code: 'query_error',
      summary:
        '[query_error] Query execution ended with status "error". | hints: Check filter, sort, field names, or permissions; call view_inspect or catalog_discover to verify available fields before retrying.',
    });

    // queryStatus="error" with object queryError lacking code and message
    const objNoCode = inspectWowToolResult('view_query', {
      ok: true,
      queryStatus: 'error',
      queryError: {},
      warnings: ['   ', 'Query fell back to warning message'],
    });
    expect(objNoCode).toEqual({
      ok: false,
      code: 'query_error',
      summary:
        '[query_error] Query fell back to warning message | hints: Check filter, sort, field names, or permissions; call view_inspect or catalog_discover to verify available fields before retrying.',
    });

    // form_prefill all-rejected with warnings taking precedence as summary
    const prefillWithWarning = inspectWowToolResult('form_prefill', {
      ok: true,
      applied: [],
      rejected: [{ path: 'status' }],
      warnings: ['   ', 'All prefill fields were rejected.'],
    });
    expect(prefillWithWarning).toEqual({
      ok: false,
      code: 'prefill_rejected',
      summary:
        '[prefill_rejected] All prefill fields were rejected. | rejected: status | hints: Call form_inspect to verify editable field paths, read-only/sensitive restrictions, and field constraints before retrying.',
    });

    // Bare { ok: false } without code or message
    expect(formatWowToolError({ ok: false })).toBe(
      '[failed] Tool execution failed.',
    );

    // Structured entry variants across rejected, issues, fieldErrors, and object hints
    const rich = formatWowToolError({
      ok: false,
      code: 'validation_failed',
      message: 'Multiple issues',
      rejected: ['   ', 'duplicate', 'duplicate', { path: 'onlyPath' }],
      issues: [
        null,
        undefined,
        42,
        { field: 'amount', code: 'Min', message: 'Too small' },
        { code: 'RuleX', message: 'Rule violated' },
        { message: 'Plain message only' },
        { reason: 'only_reason' },
        { custom: 1 },
      ],
      fieldErrors: {
        empty: '   ',
        ignored: 123,
        name: 'Required',
      },
      hints: {
        guidance: 'Check schema first.',
        nullIgnored: null,
        undefinedIgnored: undefined,
        nextAction: 'catalog_discover',
        blankString: '   ',
        emptyArray: [],
        blankArray: ['   '],
        numericIgnored: 7,
      },
    });
    expect(rich).toBe(
      '[validation_failed] Multiple issues | rejected: duplicate; onlyPath | issues: 42; amount (Min): Too small; [RuleX] Rule violated; Plain message only; only_reason; {"custom":1}; name: Required | hints: Check schema first.; nextAction: catalog_discover',
    );

    // Multi-section water-filling with odd remainder across two long sections and dropping trailing sections when tight
    const twoLong = formatWowToolError(
      {
        ok: false,
        code: 'err',
        message: 'M'.repeat(120),
        issues: ['I'.repeat(120)],
        hints: ['H'.repeat(120)],
      },
      { maxChars: 34 },
    );
    expect(twoLong.length).toBeLessThanOrEqual(34);
    expect(twoLong).toContain('[err]');
    expect(twoLong).toContain(' | issues: ');
    expect(twoLong).not.toContain(' | hints: ');
  });

  it('extracts scopeFilterIssues and low-weight structured details while skipping empty or duplicated details', () => {
    const formatted = formatWowToolError({
      ok: false,
      code: 'invalid_scope',
      message: 'Scope filter rejected.',
      issues: [{ path: 'filter.status', message: 'Invalid enum' }],
      scopeFilterIssues: [
        {
          path: 'scope.tenantId',
          code: 'forbidden_scope',
          message: 'Tenant override not allowed',
        },
        {
          path: 'scope.tenantId',
          code: 'forbidden_scope',
          message: 'Tenant override not allowed',
        },
        '   ',
      ],
      details: {
        issues: [{ path: 'filter.status', message: 'Invalid enum' }],
        violations: [{ path: 'filter.op', message: 'Unsupported op' }],
        status: 403,
        ignored: undefined,
      },
      hints: ['Remove tenantId from scope filter.'],
    });

    expect(formatted).toBe(
      '[invalid_scope] Scope filter rejected. | issues: filter.status: Invalid enum; filter.op: Unsupported op | scopeFilterIssues: scope.tenantId (forbidden_scope): Tenant override not allowed | hints: Remove tenantId from scope filter. | details: {"status":403}',
    );

    // Empty objects, arrays, whitespace strings, and undefined-only objects are skipped
    expect(
      formatWowToolError({ ok: false, code: 'err', message: 'm', details: {} }),
    ).toBe('[err] m');
    expect(
      formatWowToolError({ ok: false, code: 'err', message: 'm', details: [] }),
    ).toBe('[err] m');
    expect(
      formatWowToolError({
        ok: false,
        code: 'err',
        message: 'm',
        details: '   ',
      }),
    ).toBe('[err] m');
    expect(
      formatWowToolError({
        ok: false,
        code: 'err',
        message: 'm',
        details: { onlyUndef: undefined },
      }),
    ).toBe('[err] m');

    // Non-empty string, array, and primitive details are formatted compactly
    expect(
      formatWowToolError({
        ok: false,
        code: 'err',
        message: 'm',
        details: '  extra context  ',
      }),
    ).toBe('[err] m | details: extra context');
    expect(
      formatWowToolError({
        ok: false,
        code: 'err',
        message: 'm',
        details: ['a', 'b'],
      }),
    ).toBe('[err] m | details: ["a","b"]');
    expect(
      formatWowToolError({
        ok: false,
        code: 'err',
        message: 'm',
        details: 503,
      }),
    ).toBe('[err] m | details: 503');
  });

  it('localizes fallback summaries and default self-correcting hints for en and zh-CN', () => {
    // Generic / soft failure fallbacks
    expect(formatWowToolError({ ok: false }, { locale: 'zh-CN' })).toBe(
      '[failed] 工具执行失败。',
    );
    expect(formatWowToolError('   ', { locale: 'zh-CN' })).toBe(
      '工具执行失败。',
    );
    expect(formatWowToolError(null, { locale: 'zh-CN' })).toBe(
      '工具执行失败。',
    );
    expect(
      formatWowToolError(Object.assign(new Error(''), { name: '' }), {
        locale: 'zh-CN',
      }),
    ).toBe('工具执行失败。');

    // queryStatus="error" in zh-CN via inspectWowToolResult
    const zhQuery = inspectWowToolResult(
      'view_query',
      { ok: true, queryStatus: 'error' },
      { locale: 'zh-CN' },
    );
    expect(zhQuery).toEqual({
      ok: false,
      code: 'query_error',
      summary:
        '[query_error] 查询执行失败（queryStatus: error）。 | hints: 请检查筛选条件、排序、字段名或权限配置，可先调用 view_inspect 或 catalog_discover 核对可用字段后重试。',
    });

    // form_prefill all-rejected in zh-CN via inspectWowToolResult
    const zhPrefill = inspectWowToolResult(
      'form_prefill',
      {
        ok: true,
        applied: [],
        rejected: [{ path: 'email', reason: 'read_only', message: '只读字段' }],
      },
      { locale: 'zh-CN' },
    );
    expect(zhPrefill).toEqual({
      ok: false,
      code: 'prefill_rejected',
      summary:
        '[prefill_rejected] 表单预填被拒绝（共 1 个字段）。 | rejected: email (read_only): 只读字段 | hints: 请先调用 form_inspect 核对可编辑字段路径、只读/敏感限制及字段约束后重试。',
    });

    // Explicit hints suppress default self-correcting hints
    const explicitQuery = inspectWowToolResult(
      'view_query',
      {
        ok: true,
        queryStatus: 'error',
        hints: ['Use narrower time range.'],
      },
      { locale: 'zh-CN' },
    );
    expect(explicitQuery).toEqual({
      ok: false,
      code: 'query_error',
      summary:
        '[query_error] 查询执行失败（queryStatus: error）。 | hints: Use narrower time range.',
    });

    // Nested error object and string error extraction
    expect(
      formatWowToolError({
        ok: false,
        error: { code: 'nested_code', message: 'Nested error message' },
      }),
    ).toBe('[nested_code] Nested error message');
    expect(
      formatWowToolError({
        ok: false,
        error: 'Plain string nested error',
      }),
    ).toBe('[failed] Plain string nested error');
    expect(
      formatWowToolError({
        ok: false,
        error: {},
      }),
    ).toBe('[failed] Tool execution failed.');

    // Direct formatWowToolError call on record without ok: false or soft failure markers
    expect(formatWowToolError({ message: 'Direct error' })).toBe(
      '[failed] Direct error',
    );
  });

  it('allocates proportional weighted budgets across sections and preserves UTF-16 surrogate pairs on truncation', () => {
    const formatted = formatWowToolError(
      {
        ok: false,
        code: 'validation_failed',
        message: 'Summary text',
        issues: ['I'.repeat(500)],
        scopeFilterIssues: ['S'.repeat(500)],
        hints: ['H'.repeat(500)],
        details: { blob: 'D'.repeat(500) },
      },
      { maxChars: 240 },
    );
    expect(formatted.length).toBeLessThanOrEqual(240);
    const issuesPart = formatted.match(/\| issues: ([^|]+)/)?.[1]?.trim() ?? '';
    const detailsPart =
      formatted.match(/\| details: ([^|]+)/)?.[1]?.trim() ?? '';
    expect(issuesPart.length).toBeGreaterThan(detailsPart.length);

    // Surrogate pair boundary truncation never leaves a lone high surrogate
    const emojiText = 'A😀B😀C';
    const truncated = formatWowToolError(emojiText, { maxChars: 3 });
    expect(truncated).toBe('A…');
    expect(truncated.length).toBeLessThanOrEqual(3);
  });
});
