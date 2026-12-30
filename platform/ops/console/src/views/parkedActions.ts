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

import type { Violation } from "@ahoo-wang/wow-client";
import {
  ActionInputError,
  actions,
  type ActionConfirm,
  type ActionInput,
  type RecordActions,
  type RecordRow,
} from "@ahoo-wang/wow-view-engine";
import type { ApplyRetrySpec } from "@/generated/index.ts";
import { PARKED_WORDS } from "./parked.ts";
import type { ParkedCommands } from "./parkedCommands.ts";
import { EarlierPressTakenError, refusedInput } from "./parkedCommands.ts";
import {
  isUnknownOutcome,
  problemText,
  textKeys,
  type Words,
} from "@ahoo-wang/wow-console-kit";

/** The words of the actions, per language; a `-one` form where English counts one apart. */
export const PARKED_ACTION_WORDS = {
  en: {
    retry: "Retry",
    retryConfirm: "Retry {count} entries?",
    "retryConfirm-one": "Retry {count} entry?",
    retryBody:
      "Parked in {where}. The owning service handles each parked aggregate again from where it is parked.",
    skip: "Skip",
    skipConfirm: "Skip {count} entries?",
    "skipConfirm-one": "Skip {count} entry?",
    skipBody:
      "Parked in {where}. The owning service resolves each entry without handling what was parked. This cannot be undone.",
    reason: "Reason",
    markRecoverable: "Mark recoverability",
    markAs: "Mark as",
    markAsValue: "Mark as {value}",
    markConfirm: "Mark {count} entries as {value}?",
    "markConfirm-one": "Mark {count} entry as {value}?",
    markUnrecoverableBody:
      "Parked in {where}. The owning service stops retrying an unrecoverable entry automatically.",
    markBody:
      "Parked in {where}. This changes whether the owning service retries it.",
    applyRetrySpec: "Apply retry spec",
    applyConfirm: "Apply the retry spec to {count} entries?",
    "applyConfirm-one": "Apply the retry spec to {count} entry?",
    applyBody:
      "Parked in {where}. A value left blank keeps the one the entry is retried by now. Durations read PT3M or 3m.",
    maxRetries: "Max retries",
    initialBackoff: "Initial backoff",
    claimTtl: "Claim TTL",
    resolved: "This entry is resolved: nothing is parked to act on.",
    skipOnly:
      "This entry can only be skipped: what was parked cannot be handled again.",
    noParking: "This entry shows no parking to skip: read it again.",
    alreadyMarked: "Already marked so.",
    sent: "{count} sent to the owning service",
    "sent-one": "{record} sent to the owning service",
    alreadySent:
      "The earlier request had already been taken, so this one added nothing. Press again to ask anew.",
    wholeNumber: "A whole number from 0 to 2147483647.",
    duration: "A duration such as PT3M, 3m or 1h 30m, not negative.",
  },
  "zh-CN": {
    retry: "重试",
    retryConfirm: "重试 {count} 个条目？",
    "retryConfirm-one": "重试 {count} 个条目？",
    retryBody: "停放于 {where}。所属服务从停放处重新处理每个聚合。",
    skip: "跳过",
    skipConfirm: "跳过 {count} 个条目？",
    "skipConfirm-one": "跳过 {count} 个条目？",
    skipBody:
      "停放于 {where}。所属服务不处理停放的内容，直接解决每个条目。此操作无法撤销。",
    reason: "原因",
    markRecoverable: "标记可恢复性",
    markAs: "标记为",
    markAsValue: "标记为{value}",
    markConfirm: "将 {count} 个条目标记为{value}？",
    "markConfirm-one": "将 {count} 个条目标记为{value}？",
    markUnrecoverableBody:
      "停放于 {where}。所属服务不再自动重试不可恢复的条目。",
    markBody: "停放于 {where}。这会改变所属服务是否重试它。",
    applyRetrySpec: "应用重试规格",
    applyConfirm: "对 {count} 个条目应用重试规格？",
    "applyConfirm-one": "对 {count} 个条目应用重试规格？",
    applyBody:
      "停放于 {where}。留空的值保持条目当前的重试规格。时长写作 PT3M 或 3m。",
    maxRetries: "最大重试次数",
    initialBackoff: "初始退避",
    claimTtl: "认领租期",
    resolved: "此条目已解决，没有可操作的停放内容。",
    skipOnly: "此条目仅可跳过，停放的内容无法重新处理。",
    noParking: "此条目没有显示可跳过的停放，请重新读取。",
    alreadyMarked: "已经是这个标记。",
    sent: "{count} 项已发送给所属服务",
    "sent-one": "{record} 已发送给所属服务",
    alreadySent: "之前的请求已被接受，这次没有新增请求。再按一次即可重新提交。",
    wholeNumber: "填 0 到 2147483647 之间的整数。",
    duration: "填一个不为负的时长，例如 PT3M、3m 或 1h 30m。",
  },
} satisfies Words;

const t = textKeys("parkedActions", PARKED_ACTION_WORDS.en);
const field = textKeys("parked", PARKED_WORDS.en);

/** The recoverabilities an operator marks, in the order a menu lists them. */
const RECOVERABILITY = [
  { value: "recoverable", label: field.recoverableYes },
  { value: "unrecoverable", label: field.recoverableNo },
  { value: "unknown", label: field.recoverableUnknown },
];

/** What a row holds of an entry's state for the actions (`record.rowFields`). */
function stateOf(row: RecordRow): {
  status?: string;
  recoverable?: string;
  skipOnly: boolean;
} {
  const state = (row.data.state ?? {}) as Record<string, unknown>;
  return {
    status: typeof state.status === "string" ? state.status : undefined,
    recoverable:
      typeof state.recoverable === "string" ? state.recoverable : undefined,
    skipOnly: state.skipOnly === true,
  };
}

/** A resolved entry takes no action (`ops.parked.resolved`). */
function parked(row: RecordRow): true | string {
  return stateOf(row).status === "resolved" ? t.resolved : true;
}

/** A retry of an entry that can only be skipped is refused (`ops.parked.skip-only`). */
function retryable(row: RecordRow): true | string {
  const open = parked(row);
  if (open !== true) return open;
  return stateOf(row).skipOnly ? t.skipOnly : true;
}

/**
 * Where the entries a question is asked over are parked: service, context
 * and subscription, which an aggregate's id alone does not tell. One entry's
 * place, or each place of a selection with how many of it are parked there,
 * the most first — all of them, since a skip cannot be undone. What the rows
 * in hand do not tell is a `?`.
 */
function parkedIn(rows: readonly RecordRow[] = []): string {
  if (rows.length === 0) return "?";
  const places = new Map<string, number>();
  for (const row of rows) {
    const state = (row.data.state ?? {}) as Record<string, unknown>;
    const place = [state.service, state.context, state.subscription]
      .map((part) => (typeof part === "string" && part !== "" ? part : "?"))
      .join(" · ");
    places.set(place, (places.get(place) ?? 0) + 1);
  }
  return [...places]
    .sort(([, left], [, right]) => right - left)
    .map(([place, count]) => (rows.length > 1 ? `${place} ×${count}` : place))
    .join("; ");
}

/** A question whose words say where the entries it is asked over are parked. */
function asking(question: ActionConfirm) {
  return (
    _input: ActionInput,
    rows?: readonly RecordRow[],
  ): ActionConfirm => ({ ...question, values: { where: parkedIn(rows) } });
}

function idOf(row: RecordRow): string {
  return String(row.key);
}

/**
 * When the parking the row shows was parked (epoch milliseconds, as Wow's
 * JSON writes a long: a string), which every action names.
 */
function failedAtOf(row: RecordRow): string | undefined {
  const failedAt = ((row.data.state ?? {}) as Record<string, unknown>).failedAt;
  if (typeof failedAt === "number") return String(failedAt);
  return typeof failedAt === "string" && failedAt !== "" ? failedAt : undefined;
}

/** A typed text, or nothing when it was left blank. */
function textOf(input: ActionInput, name: string): string | undefined {
  const value = input[name];
  if (typeof value !== "string") return undefined;
  const trimmed = value.trim();
  return trimmed === "" ? undefined : trimmed;
}

/**
 * A skip discards what was parked, so it names the parking the row shows
 * (`Skip.failedAt` is required): a row that shows none offers no skip.
 */
function skippable(row: RecordRow): true | string {
  const open = parked(row);
  if (open !== true) return open;
  return failedAtOf(row) === undefined ? t.noParking : true;
}

/** The parking a skip names: the row's, which [skippable] made sure of. */
function parkingOf(row: RecordRow): string {
  const failedAt = failedAtOf(row);
  if (failedAt === undefined) throw new Error(t.noParking);
  return failedAt;
}

/** The retry spec the form asks for: what was left blank is left out. */
export function retrySpecOf(input: ActionInput): ApplyRetrySpec {
  const spec: ApplyRetrySpec = {};
  const maxRetries = input.maxRetries;
  if (typeof maxRetries === "number" && Number.isFinite(maxRetries))
    spec.maxRetries = maxRetries;
  else if (typeof maxRetries === "string" && maxRetries.trim() !== "")
    spec.maxRetries = Number(maxRetries);
  const initialBackoff = textOf(input, "initialBackoff");
  if (initialBackoff) spec.initialBackoff = initialBackoff;
  const claimTtl = textOf(input, "claimTtl");
  if (claimTtl) spec.claimTtl = claimTtl;
  return spec;
}

/** The most retries the service reads: `ApplyRetrySpec.maxRetries` is an `Int`. */
const MAX_RETRIES = 2_147_483_647;

/** A retry count's check: a whole number from 0 to the service's `Int`. */
function wholeNumberCheck(value: unknown): true | string {
  const number = typeof value === "string" ? Number(value.trim()) : value;
  return typeof number === "number" &&
    Number.isInteger(number) &&
    number >= 0 &&
    number <= MAX_RETRIES
    ? true
    : t.wholeNumber;
}

/**
 * The code of the service's `RetryDuration` constraint: a violation carries
 * its constraint's name, which the host writes in lower-kebab on the wire.
 */
const DURATION_CODES: ReadonlySet<string> = new Set([
  "RetryDuration",
  "retry-duration",
]);

/**
 * Why a field was refused, under it: a duration in the console's own words —
 * a key, which the form says in the reader's language as it says a check's —
 * and anything else in the service's.
 */
function whyRefused({ code, message }: Violation): string {
  return DURATION_CODES.has(code) ? t.duration : message;
}

/**
 * The service's refusal as the engine reports it: its problem's words and
 * code rather than the client's wording of the request. A refusal of what
 * the form sent hands the form back with it, each field the service named
 * marked (`ActionInputError`). An outcome left unknown is thrown as it came,
 * so the engine says it as unknown, not as failed.
 */
async function said<T>(command: Promise<T>): Promise<T> {
  try {
    return await command;
  } catch (error) {
    if (error instanceof EarlierPressTakenError)
      throw new Error(t.alreadySent, { cause: error });
    if (isUnknownOutcome(error)) throw error;
    const fields = refusedInput(error, whyRefused);
    if (fields) throw new ActionInputError(problemText(error), fields);
    throw new Error(problemText(error), { cause: error });
  }
}

/**
 * An operator's actions on a parked entry (D141), as the 9.x dashboard
 * offers them on a failed execution: retry in the row, the rest behind its
 * menu, all four over a selection and in the detail. Each asks first and
 * reports its outcome; the service keeps the last word (an entry resolved
 * meanwhile is refused with `ops.parked.resolved`, a caller without
 * `ops.operator` with `wow.auth.forbidden`).
 *
 * `mayAct` is whether the caller may act on the entries at all, asked as the
 * topology page asks it for removal ({@link isOperator}): when not, or not
 * known, no action is offered.
 */
export function parkedActions(
  commands: ParkedCommands,
  mayAct: () => boolean,
): RecordActions {
  const hidden = () => !mayAct();
  return actions([
    {
      id: "retry",
      hidden,
      label: t.retry,
      primary: true,
      available: retryable,
      form: { reason: { label: t.reason, required: false } },
      confirm: asking({ title: t.retryConfirm, body: t.retryBody }),
      done: t.sent,
      run: (row, input) =>
        said(
          commands.retry(idOf(row), textOf(input, "reason"), failedAtOf(row)),
        ),
    },
    {
      id: "skip",
      hidden,
      label: t.skip,
      tone: "danger",
      available: skippable,
      form: { reason: { label: t.reason, required: false } },
      confirm: asking({ title: t.skipConfirm, body: t.skipBody }),
      done: t.sent,
      run: (row, input) =>
        said(
          commands.skip(idOf(row), textOf(input, "reason"), parkingOf(row)),
        ),
    },
    {
      id: "markRecoverable",
      hidden,
      label: t.markRecoverable,
      form: { recoverable: { label: t.markAs, options: RECOVERABILITY } },
      available: (row, { input }) => {
        const open = parked(row);
        if (open !== true) return open;
        return input?.recoverable !== undefined &&
          input.recoverable === stateOf(row).recoverable
          ? t.alreadyMarked
          : true;
      },
      confirm: ({ recoverable }, rows) => ({
        title: t.markConfirm,
        action: t.markAsValue,
        values: { where: parkedIn(rows) },
        ...(recoverable === "unrecoverable"
          ? { body: t.markUnrecoverableBody, tone: "danger" as const }
          : { body: t.markBody }),
      }),
      done: t.sent,
      run: (row, { recoverable }) =>
        said(
          commands.markRecoverable(
            idOf(row),
            String(recoverable),
            failedAtOf(row),
          ),
        ),
    },
    {
      id: "applyRetrySpec",
      hidden,
      label: t.applyRetrySpec,
      available: parked,
      form: {
        maxRetries: {
          label: t.maxRetries,
          input: "number",
          required: false,
          check: wholeNumberCheck,
        },
        // The service judges a duration (`RetryDuration`); see `whyRefused`.
        initialBackoff: { label: t.initialBackoff, required: false },
        claimTtl: { label: t.claimTtl, required: false },
      },
      confirm: asking({ title: t.applyConfirm, body: t.applyBody }),
      done: t.sent,
      run: (row, input) =>
        said(
          commands.applyRetrySpec(
            idOf(row),
            retrySpecOf(input),
            failedAtOf(row),
          ),
        ),
    },
  ]);
}
