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

import { setOwnKey } from './ownKeys.js';

const DEFAULT_MAX_ERROR_CHARS = 1800;
const MIN_SECTION_BODY_CHARS = 8;

type WowToolErrorLocale = 'en' | 'zh-CN';
type WowToolFailureKind = 'ok_false' | 'query_error' | 'prefill_rejected';

const DEFAULT_QUERY_ERROR_HINT: Readonly<Record<WowToolErrorLocale, string>> = {
  en: 'Check filter, sort, field names, or permissions; call view_inspect or catalog_discover to verify available fields before retrying.',
  'zh-CN':
    '请检查筛选条件、排序、字段名或权限配置，可先调用 view_inspect 或 catalog_discover 核对可用字段后重试。',
};

const DEFAULT_PREFILL_REJECTED_HINT: Readonly<
  Record<WowToolErrorLocale, string>
> = {
  en: 'Call form_inspect to verify editable field paths, read-only/sensitive restrictions, and field constraints before retrying.',
  'zh-CN':
    '请先调用 form_inspect 核对可编辑字段路径、只读/敏感限制及字段约束后重试。',
};

/**
 * Options controlling bounded formatting in {@link formatWowToolError}.
 */
export interface FormatWowToolErrorOptions {
  /** Maximum character length of the formatted summary; defaults to `1800`. */
  readonly maxChars?: number;
  /** Locale for fallback messages and default self-correcting hints; defaults to `'en'`. */
  readonly locale?: 'en' | 'zh-CN';
}

/**
 * Structured inspection outcome returned by {@link inspectWowToolResult}.
 */
export type WowToolResultInspection =
  | {
      /** Indicates the tool output represents a logical success. */
      readonly ok: true;
    }
  | {
      /** Indicates the tool output represents a logical or soft failure. */
      readonly ok: false;
      /** Machine-readable failure code extracted or synthesized from the output. */
      readonly code: string;
      /** Bounded human-readable failure summary suitable for agent self-correction. */
      readonly summary: string;
    };

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function readNonEmptyString(value: unknown): string | undefined {
  if (typeof value !== 'string') return undefined;
  const trimmed = value.trim();
  return trimmed === '' ? undefined : trimmed;
}

function truncateChars(text: string, maxChars: number): string {
  if (text.length <= maxChars) return text;
  if (maxChars <= 1) return text.slice(0, maxChars);
  let cut = maxChars - 1;
  const lastCodeUnit = text.charCodeAt(cut - 1);
  if (cut > 1 && lastCodeUnit >= 0xd800 && lastCodeUnit <= 0xdbff) {
    cut -= 1;
  }
  return `${text.slice(0, cut)}…`;
}

function pushUnique(target: string[], candidate: string | undefined): void {
  if (candidate === undefined) return;
  const trimmed = candidate.trim();
  if (trimmed === '' || target.includes(trimmed)) return;
  target.push(trimmed);
}

function stringifyCompact(value: unknown): string {
  if (typeof value === 'string') return value.trim();
  if (
    typeof value === 'number' ||
    typeof value === 'boolean' ||
    typeof value === 'bigint'
  ) {
    return String(value);
  }
  try {
    return JSON.stringify(value) ?? String(value);
  } catch {
    return String(value);
  }
}

function formatStructuredEntry(entry: unknown): string | undefined {
  const plain = readNonEmptyString(entry);
  if (plain !== undefined) return plain;
  if (!isRecord(entry)) {
    return entry === null || entry === undefined
      ? undefined
      : stringifyCompact(entry);
  }
  const path =
    readNonEmptyString(entry.path) ?? readNonEmptyString(entry.field);
  const reason =
    readNonEmptyString(entry.reason) ?? readNonEmptyString(entry.code);
  const message = readNonEmptyString(entry.message);
  if (path !== undefined) {
    const label = reason !== undefined ? `${path} (${reason})` : path;
    return message !== undefined ? `${label}: ${message}` : label;
  }
  if (message !== undefined) {
    return reason !== undefined ? `[${reason}] ${message}` : message;
  }
  if (reason !== undefined) return reason;
  return stringifyCompact(entry);
}

function collectStructuredEntries(value: unknown): readonly string[] {
  if (!Array.isArray(value)) return [];
  const items: string[] = [];
  for (const entry of value) {
    pushUnique(items, formatStructuredEntry(entry));
  }
  return items;
}

function collectIssues(record: Record<string, unknown>): readonly string[] {
  const items: string[] = [];
  const details = isRecord(record.details) ? record.details : undefined;
  const sources = [
    record.issues,
    record.violations,
    details?.issues,
    details?.violations,
  ];
  for (const source of sources) {
    if (!Array.isArray(source)) continue;
    for (const entry of source) {
      pushUnique(items, formatStructuredEntry(entry));
    }
  }
  if (isRecord(record.fieldErrors)) {
    for (const [field, err] of Object.entries(record.fieldErrors)) {
      const text = readNonEmptyString(err);
      if (text !== undefined) {
        pushUnique(items, `${field}: ${text}`);
      }
    }
  }
  if (Array.isArray(record.formErrors)) {
    for (const err of record.formErrors) {
      pushUnique(items, readNonEmptyString(err));
    }
  }
  return items;
}

function formatDetails(value: unknown): string | undefined {
  if (value === undefined || value === null) return undefined;
  if (typeof value === 'string') return readNonEmptyString(value);
  if (Array.isArray(value)) {
    return value.length > 0 ? stringifyCompact(value) : undefined;
  }
  if (isRecord(value)) {
    const remaining: Record<string, unknown> = {};
    let count = 0;
    for (const [key, entry] of Object.entries(value)) {
      if ((key === 'issues' || key === 'violations') && Array.isArray(entry)) {
        continue;
      }
      if (entry === undefined) continue;
      setOwnKey(remaining, key, entry);
      count += 1;
    }
    return count > 0 ? stringifyCompact(remaining) : undefined;
  }
  return stringifyCompact(value);
}

function collectHints(record: Record<string, unknown>): readonly string[] {
  const items: string[] = [];
  const hints = record.hints;
  if (Array.isArray(hints)) {
    for (const entry of hints) {
      pushUnique(items, formatStructuredEntry(entry));
    }
  } else if (isRecord(hints)) {
    pushUnique(items, readNonEmptyString(hints.guidance));
    for (const [key, value] of Object.entries(hints)) {
      if (key === 'guidance' || value === undefined || value === null) continue;
      if (typeof value === 'string') {
        const text = readNonEmptyString(value);
        if (text !== undefined) pushUnique(items, `${key}: ${text}`);
      } else if (Array.isArray(value) && value.length > 0) {
        const joined = value
          .map(item => stringifyCompact(item))
          .filter(Boolean)
          .join(', ');
        if (joined !== '') pushUnique(items, `${key}: ${joined}`);
      }
    }
  }
  pushUnique(items, readNonEmptyString(record.hint));
  return items;
}

function isPrefillAllRejected(record: Record<string, unknown>): boolean {
  return (
    Array.isArray(record.applied) &&
    record.applied.length === 0 &&
    Array.isArray(record.rejected) &&
    record.rejected.length > 0
  );
}

function detectFailureKind(
  record: Record<string, unknown>,
): WowToolFailureKind {
  if (record.ok === false) return 'ok_false';
  if (record.queryStatus === 'error') return 'query_error';
  if (isPrefillAllRejected(record)) return 'prefill_rejected';
  return 'ok_false';
}

function isInspectToolName(toolName: string): boolean {
  return (
    toolName === 'view_inspect' ||
    toolName === 'form_inspect' ||
    toolName.endsWith('_inspect')
  );
}

function defaultFailureMessage(locale: WowToolErrorLocale): string {
  return locale === 'zh-CN' ? '工具执行失败。' : 'Tool execution failed.';
}

function extractNestedErrorMessage(error: unknown): string | undefined {
  const direct = readNonEmptyString(error);
  if (direct !== undefined) return direct;
  return isRecord(error) ? readNonEmptyString(error.message) : undefined;
}

function extractFailureCode(record: Record<string, unknown>): string {
  const explicit = readNonEmptyString(record.code);
  if (explicit !== undefined) return explicit;
  if (isRecord(record.error)) {
    const nestedCode = readNonEmptyString(record.error.code);
    if (nestedCode !== undefined) return nestedCode;
  }
  if (record.queryStatus === 'error') {
    const queryErrCode =
      readNonEmptyString(record.queryError) ??
      (isRecord(record.queryError)
        ? readNonEmptyString(record.queryError.code)
        : undefined);
    return queryErrCode ?? 'query_error';
  }
  if (isPrefillAllRejected(record)) {
    return 'prefill_rejected';
  }
  return readNonEmptyString(record.blockedBy) ?? 'failed';
}

function extractFailureMessage(
  record: Record<string, unknown>,
  locale: WowToolErrorLocale,
): string {
  const direct =
    readNonEmptyString(record.message) ??
    readNonEmptyString(record.reason) ??
    extractNestedErrorMessage(record.error);
  if (direct !== undefined) return direct;
  if (record.queryStatus === 'error') {
    if (isRecord(record.queryError)) {
      const errMsg = readNonEmptyString(record.queryError.message);
      if (errMsg !== undefined) return errMsg;
    }
    if (Array.isArray(record.warnings)) {
      for (const warning of record.warnings) {
        const text = readNonEmptyString(warning);
        if (text !== undefined) return text;
      }
    }
    return locale === 'zh-CN'
      ? '查询执行失败（queryStatus: error）。'
      : 'Query execution ended with status "error".';
  }
  if (Array.isArray(record.rejected) && record.rejected.length > 0) {
    if (Array.isArray(record.warnings)) {
      for (const warning of record.warnings) {
        const text = readNonEmptyString(warning);
        if (text !== undefined) return text;
      }
    }
    return locale === 'zh-CN'
      ? `表单预填被拒绝（共 ${record.rejected.length} 个字段）。`
      : `Rejected ${record.rejected.length} field(s).`;
  }
  return defaultFailureMessage(locale);
}

interface FormattedPart {
  readonly prefix: string;
  readonly body: string;
  readonly weight: number;
}

function waterFillParts(
  parts: readonly FormattedPart[],
  maxChars: number,
): string {
  const full = parts.map(part => `${part.prefix}${part.body}`).join('');
  if (full.length <= maxChars) return full;

  const active = [...parts];
  while (active.length > 1) {
    const fixedChars = active.reduce(
      (sum, part) => sum + part.prefix.length,
      0,
    );
    if (maxChars - fixedChars >= active.length * MIN_SECTION_BODY_CHARS) {
      break;
    }
    active.pop();
  }

  if (active.length === 1) {
    return truncateChars(`${active[0].prefix}${active[0].body}`, maxChars);
  }

  const fixedChars = active.reduce((sum, part) => sum + part.prefix.length, 0);
  let remaining = Math.max(0, maxChars - fixedChars);
  const allocations = new Array<number>(active.length).fill(0);
  let pending = active.map((_, index) => index);

  while (pending.length > 0) {
    const totalWeight = pending.reduce(
      (sum, index) => sum + active[index].weight,
      0,
    );
    const fitting = pending.filter(index => {
      const share = Math.floor(
        (remaining * active[index].weight) / totalWeight,
      );
      return active[index].body.length <= share;
    });
    if (fitting.length === 0) {
      let distributed = 0;
      for (const index of pending) {
        const share = Math.floor(
          (remaining * active[index].weight) / totalWeight,
        );
        allocations[index] = share;
        distributed += share;
      }
      let extra = remaining - distributed;
      for (const index of pending) {
        if (extra <= 0) break;
        allocations[index] += 1;
        extra -= 1;
      }
      break;
    }
    for (const index of fitting) {
      allocations[index] = active[index].body.length;
      remaining -= active[index].body.length;
    }
    const fittingSet = new Set(fitting);
    pending = pending.filter(index => !fittingSet.has(index));
  }

  return active
    .map(
      (part, index) =>
        `${part.prefix}${truncateChars(part.body, allocations[index])}`,
    )
    .join('');
}

/**
 * Formats a structured Wow tool failure payload into a bounded single-line
 * summary (`[code] summary | rejected: ... | issues: ... | scopeFilterIssues: ... | hints: ... | details: ...`)
 * using weighted water-filling truncation so short diagnostic sections are
 * preserved alongside verbose ones.
 */
export function formatWowToolError(
  output: unknown,
  options?: FormatWowToolErrorOptions,
): string {
  const rawMax = options?.maxChars ?? DEFAULT_MAX_ERROR_CHARS;
  if (!Number.isFinite(rawMax) || rawMax <= 0) return '';
  const maxChars = Math.floor(rawMax);
  const locale: WowToolErrorLocale = options?.locale ?? 'en';
  const fallback = defaultFailureMessage(locale);

  if (typeof output === 'string') {
    return truncateChars(output.trim() || fallback, maxChars);
  }
  if (output instanceof Error) {
    return truncateChars(
      output.message.trim() || output.name || fallback,
      maxChars,
    );
  }
  if (!isRecord(output)) {
    return truncateChars(
      output === null || output === undefined
        ? fallback
        : stringifyCompact(output),
      maxChars,
    );
  }

  const failureKind = detectFailureKind(output);
  const code = extractFailureCode(output);
  const summary = extractFailureMessage(output, locale);
  const parts: FormattedPart[] = [
    { prefix: '', body: `[${code}] ${summary}`, weight: 35 },
  ];

  const rejected = collectStructuredEntries(output.rejected);
  if (rejected.length > 0) {
    parts.push({
      prefix: ' | rejected: ',
      body: rejected.join('; '),
      weight: 40,
    });
  }
  const issues = collectIssues(output);
  if (issues.length > 0) {
    parts.push({
      prefix: ' | issues: ',
      body: issues.join('; '),
      weight: 35,
    });
  }
  const scopeFilterIssues = collectStructuredEntries(output.scopeFilterIssues);
  if (scopeFilterIssues.length > 0) {
    parts.push({
      prefix: ' | scopeFilterIssues: ',
      body: scopeFilterIssues.join('; '),
      weight: 20,
    });
  }
  const explicitHints = collectHints(output);
  const hints =
    explicitHints.length > 0
      ? explicitHints
      : failureKind === 'query_error'
        ? [DEFAULT_QUERY_ERROR_HINT[locale]]
        : failureKind === 'prefill_rejected'
          ? [DEFAULT_PREFILL_REJECTED_HINT[locale]]
          : [];
  if (hints.length > 0) {
    parts.push({
      prefix: ' | hints: ',
      body: hints.join('; '),
      weight: 30,
    });
  }
  const details = formatDetails(output.details);
  if (details !== undefined) {
    parts.push({
      prefix: ' | details: ',
      body: details,
      weight: 15,
    });
  }

  return waterFillParts(parts, maxChars);
}

/**
 * Inspects a Wow tool return payload to detect logical and soft failures
 * (`{ ok: false }`, non-inspect `{ queryStatus: 'error' }`, or `form_prefill`
 * rejecting every field with empty `applied`) and returns a bounded summary
 * when failed.
 */
export function inspectWowToolResult(
  toolName: string,
  output: unknown,
  options?: FormatWowToolErrorOptions,
): WowToolResultInspection {
  if (!isRecord(output)) {
    return { ok: true };
  }

  if (output.ok === false) {
    return {
      ok: false,
      code: extractFailureCode(output),
      summary: formatWowToolError(output, options),
    };
  }

  if (!isInspectToolName(toolName) && output.queryStatus === 'error') {
    return {
      ok: false,
      code: extractFailureCode(output),
      summary: formatWowToolError(output, options),
    };
  }

  if (isPrefillAllRejected(output)) {
    return {
      ok: false,
      code: extractFailureCode(output),
      summary: formatWowToolError(output, options),
    };
  }

  return { ok: true };
}
