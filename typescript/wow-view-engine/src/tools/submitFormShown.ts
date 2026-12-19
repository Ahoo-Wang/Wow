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

import {
  visibleText,
  type ToolConfirmationLine,
} from '@ahoo-wang/wow-client/dsl';
import type { FormSnapshot } from './types.js';
import { utf8ByteLength } from './budget.js';
import { MAX_REDACT_DEPTH } from '../tool-registry/security.js';
import {
  isFormPathDeclaredSensitive,
  isSensitiveFormField,
  isSensitiveKeyName,
  redactFormValue,
} from './redact.js';
import { stableFingerprint } from './snapshots.js';
import { formConfirmationLabels, type ToolLocale } from './titles.js';

/**
 * The bound, in UTF-8 bytes, of what a `form_submit` confirmation shows
 * (16 KiB, as a client write tool's body): a submission is shown whole or
 * not sent.
 */
export const MAX_SUBMIT_CONFIRMATION_BYTES = 16_384;

/** What a `form_submit` confirmation shows of a form, and what it binds. */
export interface ShownSubmit {
  readonly formId: string;
  readonly sessionId: string;
  /**
   * Canonical JSON of what the submission sends — the form, its session,
   * command, targets and every value, secrets included — with the host's own fingerprint: an
   * execute runs only when it is still equal.
   */
  readonly sent: string;
  readonly lines: readonly ToolConfirmationLine[];
}

/** Canonical JSON of what submitting `snap` sends. */
export function sentOf(snap: FormSnapshot): string {
  return stableFingerprint({
    formId: snap.formId,
    sessionId: snap.sessionId,
    commandName: snap.commandName ?? null,
    aggregateId: snap.aggregateId ?? null,
    targetIds: snap.targetIds ?? null,
    values: snap.values,
    hostFingerprint: snap.fingerprint ?? null,
  });
}

/** The paths of `values` in the form's field order, then those no field declares. */
function sentPaths(snap: FormSnapshot): readonly string[] {
  const declared = snap.fields
    .map(field => field.path)
    .filter(path => Object.prototype.hasOwnProperty.call(snap.values, path));
  const declaredSet = new Set(declared);
  const others = Object.keys(snap.values)
    .filter(path => !declaredSet.has(path))
    .sort();
  return [...declared, ...others];
}

/**
 * `value` as a line shows it: the value sent, as canonical JSON, after the
 * host's display text when it has one that says something else.
 */
function shownValue(value: unknown, display: string | undefined): string {
  const json = stableFingerprint(value) ?? 'null';
  const plain = typeof value === 'string' ? value : json;
  const sent = visibleText(json);
  return display !== undefined && display !== '' && display !== plain
    ? `${visibleText(display)} = ${sent}`
    : sent;
}

/** Whether `value` nests deeper than the redaction reads: what is past it is not known to hold no secret. */
function deeperThanRedaction(value: unknown, depth = 0): boolean {
  if (value === null || typeof value !== 'object') return false;
  if (depth >= MAX_REDACT_DEPTH) return true;
  return Object.values(value as Record<string, unknown>).some(item =>
    deeperThanRedaction(item, depth + 1),
  );
}

/**
 * The value at `path` as the prompt shows it: a secret — of a secret field,
 * at a declared sensitive path or under a secret key name — is never shown
 * (it is still sent and bound); a value holding secrets shows the rest.
 */
function shownSentValue(
  snap: FormSnapshot,
  path: string,
  field: FormSnapshot['fields'][number] | undefined,
  labels: ReturnType<typeof formConfirmationLabels>,
): string {
  const value = snap.values[path];
  const secret =
    (field !== undefined
      ? isSensitiveFormField(field)
      : isSensitiveKeyName(path)) ||
    isFormPathDeclaredSensitive(path, snap.sensitivePaths);
  if (secret || deeperThanRedaction(value)) return labels.secret;
  const nested = redactFormValue(field ?? { path }, value, snap.sensitivePaths);
  return nested.redacted
    ? `${shownValue(nested.value, undefined)}${labels.secretParts(
        nested.redactedPaths.map(visibleText).join(', '),
      )}`
    : shownValue(value, snap.displayValues?.[path]);
}

/**
 * What a `form_submit` confirmation of `snap` shows: the form, its command
 * and the records it is sent to, every value the submission sends — of a
 * hidden field and of no field too — whole but for secrets, which are sent
 * and bound but never shown, and the model's note as a labelled line; every
 * text a record, a host or the model wrote with its hidden characters
 * spelled out. Refused when it is more than a prompt shows whole.
 */
export function shownSubmit(
  snap: FormSnapshot,
  locale: ToolLocale,
  summary: string | undefined,
):
  | { readonly ok: true; readonly shown: ShownSubmit }
  | {
      readonly ok: false;
      readonly code: 'body_too_large';
      readonly message: string;
    } {
  const labels = formConfirmationLabels(locale);
  const lines: ToolConfirmationLine[] = [
    { label: labels.form, value: visibleText(snap.title) },
  ];
  if (snap.commandName !== undefined) {
    lines.push({ label: labels.command, value: visibleText(snap.commandName) });
  }
  if (snap.aggregateId !== undefined) {
    lines.push({
      label: labels.targetId,
      value: visibleText(snap.aggregateId),
    });
  }
  const targets = snap.targetIds ?? [];
  if (
    targets.length > 1 ||
    (targets.length === 1 && targets[0] !== snap.aggregateId)
  ) {
    lines.push({
      label: labels.targets,
      value: targets.map(id => visibleText(id)).join(', '),
    });
  }
  const fields = new Map(snap.fields.map(field => [field.path, field]));
  for (const path of sentPaths(snap)) {
    const value = snap.values[path];
    if (value === undefined) continue;
    const field = fields.get(path);
    const label =
      field === undefined
        ? `${visibleText(path)}${labels.notAField}`
        : `${visibleText(field.label)}${field.visible ? '' : labels.hidden}`;
    lines.push({ label, value: shownSentValue(snap, path, field, labels) });
  }
  if (summary !== undefined && summary.trim() !== '') {
    lines.push({ label: labels.summary, value: visibleText(summary.trim()) });
  }
  const bytes = lines.reduce(
    (total, line) =>
      total + utf8ByteLength(line.label ?? '') + utf8ByteLength(line.value),
    0,
  );
  if (bytes > MAX_SUBMIT_CONFIRMATION_BYTES) {
    return {
      ok: false,
      code: 'body_too_large',
      message: `Form "${snap.formId}" sends ${bytes} bytes; a confirmation shows at most ${MAX_SUBMIT_CONFIRMATION_BYTES} bytes whole, so it is not submitted by tools.`,
    };
  }
  return {
    ok: true,
    shown: {
      formId: snap.formId,
      sessionId: snap.sessionId,
      sent: sentOf(snap),
      lines,
    },
  };
}
