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

const DEFAULT_MAX_ERROR_CHARS = 1800;
const MIN_SECTION_BODY_CHARS = 8;

/**
 * Options controlling bounded formatting in {@link formatWowToolError}.
 */
export interface FormatWowToolErrorOptions {
  /** Maximum character length of the formatted summary; defaults to `1800`. */
  readonly maxChars?: number;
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
  return maxChars <= 1
    ? text.slice(0, maxChars)
    : `${text.slice(0, maxChars - 1)}…`;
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

function collectRejected(record: Record<string, unknown>): readonly string[] {
  if (!Array.isArray(record.rejected)) return [];
  const items: string[] = [];
  for (const entry of record.rejected) {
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

function isInspectToolName(toolName: string): boolean {
  return (
    toolName === 'view_inspect' ||
    toolName === 'form_inspect' ||
    toolName.endsWith('_inspect')
  );
}

function extractFailureCode(record: Record<string, unknown>): string {
  const explicit = readNonEmptyString(record.code);
  if (explicit !== undefined) return explicit;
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

function extractFailureMessage(record: Record<string, unknown>): string {
  const direct =
    readNonEmptyString(record.message) ?? readNonEmptyString(record.reason);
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
    return 'Query execution ended with status "error".';
  }
  if (Array.isArray(record.rejected) && record.rejected.length > 0) {
    if (Array.isArray(record.warnings)) {
      for (const warning of record.warnings) {
        const text = readNonEmptyString(warning);
        if (text !== undefined) return text;
      }
    }
    return `Rejected ${record.rejected.length} field(s).`;
  }
  return 'Tool execution failed.';
}

interface FormattedPart {
  readonly prefix: string;
  readonly body: string;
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
    const share = Math.floor(remaining / pending.length);
    const fitting = pending.filter(index => active[index].body.length <= share);
    if (fitting.length === 0) {
      const extra = remaining - share * pending.length;
      pending.forEach((index, pos) => {
        allocations[index] = share + (pos < extra ? 1 : 0);
      });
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
 * summary (`[code] summary | rejected: ... | issues: ... | hints: ...`) using
 * water-filling truncation so short diagnostic sections are preserved alongside
 * verbose ones.
 */
export function formatWowToolError(
  output: unknown,
  options?: FormatWowToolErrorOptions,
): string {
  const rawMax = options?.maxChars ?? DEFAULT_MAX_ERROR_CHARS;
  if (!Number.isFinite(rawMax) || rawMax <= 0) return '';
  const maxChars = Math.floor(rawMax);

  if (typeof output === 'string') {
    return truncateChars(output.trim() || 'Tool execution failed.', maxChars);
  }
  if (output instanceof Error) {
    return truncateChars(
      output.message.trim() || output.name || 'Tool execution failed.',
      maxChars,
    );
  }
  if (!isRecord(output)) {
    return truncateChars(
      output === null || output === undefined
        ? 'Tool execution failed.'
        : stringifyCompact(output),
      maxChars,
    );
  }

  const code = extractFailureCode(output);
  const summary = extractFailureMessage(output);
  const parts: FormattedPart[] = [{ prefix: '', body: `[${code}] ${summary}` }];

  const rejected = collectRejected(output);
  if (rejected.length > 0) {
    parts.push({ prefix: ' | rejected: ', body: rejected.join('; ') });
  }
  const issues = collectIssues(output);
  if (issues.length > 0) {
    parts.push({ prefix: ' | issues: ', body: issues.join('; ') });
  }
  const hints = collectHints(output);
  if (hints.length > 0) {
    parts.push({ prefix: ' | hints: ', body: hints.join('; ') });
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
