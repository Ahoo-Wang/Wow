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

import type { Fetcher } from "@ahoo-wang/fetcher";
import { stringifyJson, type TextNumbers } from "@ahoo-wang/wow-client";
import {
  actions,
  text,
  type ActionForm,
  type ActionInput,
  type RecordActions,
  type RecordRow,
} from "@ahoo-wang/wow-view-engine";
import { AnalyticsCatalogRoutes } from "@/generated/index.ts";
import { said } from "./actionSupport.ts";
import type { Words } from "@ahoo-wang/wow-console-kit";

/** One input of a command a row offers: a property of its flat body. */
export interface CommandInput {
  name: string;
  type: "string" | "number" | "integer" | "boolean";
  required: boolean;
  nullable?: boolean;
  options?: string[] | null;
  description?: string | null;
  format?: string | null;
}

/** A command a row offers on the aggregate a reference field holds the id of. */
export interface ReferenceCommand {
  name: string;
  description?: string | null;
  inputs: CommandInput[];
}

/** A dataset's REFERENCE field, the aggregate it refers to, and the commands its rows offer on it. */
export interface ReferenceField {
  field: string;
  context: string;
  aggregate: string;
  commands: ReferenceCommand[];
}

/** What the catalog's `referenceActions` route answers. */
export interface ReferenceActions {
  dataset: string;
  fields: ReferenceField[];
}

/** Sends a row's command through the catalog's relay, answering its result. */
export type ReferenceSend = (
  dataset: string,
  field: string,
  id: string,
  command: string,
  body: Record<string, unknown>,
  textNumbers?: TextNumbers,
) => Promise<unknown>;

/** The words of the reference actions, per language. */
export const REFERENCE_WORDS = {
  en: {
    confirm: "{action} on {count} rows?",
    "confirm-one": "{action} on {count} row?",
    body: "The catalog sends it to {aggregate}, as you: that service decides whether you may.",
    noReference: "This row refers to no {aggregate}.",
    rounded:
      "This row's id of {aggregate} was read as a number past 2^53, which may be another aggregate's: it is not sent.",
    invalidNumber: "Enter a valid number.",
    invalidInteger: "Enter a whole number.",
    none: "None",
  },
  "zh-CN": {
    confirm: "对 {count} 行执行 {action}？",
    "confirm-one": "对 {count} 行执行 {action}？",
    body: "目录以你的身份将其发送给 {aggregate}：由该服务决定你是否可以执行。",
    noReference: "此行没有引用 {aggregate}。",
    rounded:
      "此行的 {aggregate} 标识被读成了超过 2^53 的数字，可能是另一个聚合的标识：不会发送。",
    invalidNumber: "请输入有效的数字。",
    invalidInteger: "请输入整数。",
    none: "无（空值）",
  },
} satisfies Words;

/** JSON Schema formats whose numbers JavaScript `Number` can round (`int64`, `bigint`, `decimal`). */
const EXACT_NUMBER_FORMATS = new Set(["int64", "bigint", "decimal"]);

/** JSON number grammar, matching `stringifyJson`. */
const JSON_NUMBER = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/;

/** JSON integer grammar (no fraction or exponent). */
const JSON_INTEGER = /^-?(?:0|[1-9]\d*)$/;

/** Whether `input` is a numeric field whose digits JS `Number` would lose past double precision. */
function isExactNumber(input: CommandInput): boolean {
  return (
    (input.type === "number" || input.type === "integer") &&
    input.format != null &&
    EXACT_NUMBER_FORMATS.has(input.format)
  );
}

/** Whether `input` requires an exact whole number (not a fraction or exponent). */
function isExactInteger(input: CommandInput): boolean {
  return (
    input.type === "integer" &&
    (input.format === "int64" || input.format === "bigint")
  );
}

/**
 * Exact-number marks for `inputs`, or `undefined` when no input needs exact
 * unquoted JSON number serialization (`int64`, `bigint`, `decimal`).
 */
export function textNumbersOf(
  inputs: readonly CommandInput[],
): TextNumbers | undefined {
  const marks: Record<string, true> = {};
  let any = false;
  for (const input of inputs) {
    if (isExactNumber(input)) {
      marks[input.name] = true;
      any = true;
    }
  }
  return any ? marks : undefined;
}

/**
 * The catalog's reference routes, through its generated client: the commands
 * each REFERENCE field of a served dataset offers on its rows, and the relay
 * that sends one as the caller in force. A refusal rejects with its
 * `WowProblemError`, the owning service's as it answered it.
 */
export function referenceRoutes(fetcher: Fetcher): {
  actions(dataset: string): Promise<ReferenceActions>;
  send: ReferenceSend;
} {
  const routes = new AnalyticsCatalogRoutes({ fetcher });
  return {
    actions: (dataset) =>
      routes.referenceActions(dataset) as Promise<ReferenceActions>,
    send: (dataset, field, id, command, body, textNumbers) =>
      textNumbers
        ? routes.routes.call("analytics-catalog", "sendReferenceAction", {
            path: { dataset, field, id, command },
            body: stringifyJson(body, textNumbers),
          })
        : routes.sendReferenceAction(dataset, field, id, command, body),
  };
}

/**
 * Whether `input` is sent as `null` when it is left blank: the service requires
 * the property and takes none for its value.
 */
function sentAsNull(input: CommandInput): boolean {
  return input.required && input.nullable === true;
}

/**
 * The form of `inputs`: a choice for an enumeration, a number, a yes/no or a
 * line of text. One that is sent as `null` when blank may be left blank, and an
 * enumeration says so with a choice of its own.
 */
export function formOf(
  inputs: readonly CommandInput[],
  t: (typeof REFERENCE_WORDS)["en"] = REFERENCE_WORDS.en,
): ActionForm {
  return Object.fromEntries(
    inputs.map((input) => [
      input.name,
      {
        label: input.description ?? input.name,
        required: input.required && !sentAsNull(input),
        ...(input.options?.length
          ? {
              options: [
                ...(sentAsNull(input) ? [{ value: "", label: t.none }] : []),
                ...input.options.map((value) => ({ value, label: value })),
              ],
            }
          : input.type === "boolean"
            ? { input: "boolean" as const }
            : input.type === "string"
              ? {}
              : isExactNumber(input)
                ? {
                    check: (value: unknown) => {
                      const text = String(value).trim();
                      return isExactInteger(input)
                        ? JSON_INTEGER.test(text) || t.invalidInteger
                        : JSON_NUMBER.test(text) || t.invalidNumber;
                    },
                  }
                : { input: "number" as const }),
      },
    ]),
  );
}

/**
 * Whether `value` is none: nothing, only spaces, or a number that is none, as
 * the view engine judges a field left blank. `Number("  ")` is `0`, so a blank
 * is told before a value is read as a number.
 */
function isBlank(value: unknown): boolean {
  return (
    value === undefined ||
    value === null ||
    (typeof value === "string" && value.trim() === "") ||
    (typeof value === "number" && !Number.isFinite(value))
  );
}

/**
 * The body a filled form gives: each value as its input's type takes it, one
 * left blank out (or `null`, where the input may be null and is required).
 * Exact-number fields (`int64`, `bigint`, `decimal`) stay exact decimal text so
 * `stringifyJson` writes their digits unquoted without passing through `Number`.
 */
export function bodyOf(
  inputs: readonly CommandInput[],
  input: ActionInput,
): Record<string, unknown> {
  const body: Record<string, unknown> = {};
  for (const field of inputs) {
    const value = valueOf(field, input[field.name]);
    if (value !== undefined) body[field.name] = value;
    else if (sentAsNull(field)) body[field.name] = null;
  }
  return body;
}

/** `value` as `field`'s type takes it; `undefined` when it is none of it. */
function valueOf(field: CommandInput, value: unknown): unknown {
  if (isBlank(value)) return undefined;
  if (field.type === "boolean") return value === true || value === "true";
  if (isExactNumber(field)) return String(value).trim();
  if (field.type === "string") return String(value);
  const number = Number(value);
  return Number.isFinite(number) ? number : undefined;
}

/** The id the row's `field` holds, or nothing. */
function idIn(row: RecordRow, field: string): string | null {
  const value = (row.data as Record<string, unknown>)[field];
  return value === undefined || value === null || value === ""
    ? null
    : String(value);
}

/**
 * Whether the row's `field` holds an integer past 2^53 as a `number`: read
 * through a double, it may be another aggregate's id, and no id is rebuilt
 * from it (#8975). The dataset's client reads an integer field as its
 * digits; a source that does not is refused here rather than trusted.
 */
function rounded(row: RecordRow, field: string): boolean {
  const value = (row.data as Record<string, unknown>)[field];
  return (
    typeof value === "number" &&
    Number.isInteger(value) &&
    !Number.isSafeInteger(value)
  );
}

/** Message key for a reference action's confirmation title (with its `-one` plural form). */
function confirmKey(dataset: string, field: string, command: string): string {
  return `referenceActions.${dataset}.${field}.${command}.confirm`;
}

/**
 * Confirmation title messages for served datasets' reference actions, in `t`'s
 * language, so the view engine resolves the `-one` form for a single row while
 * naming each service command.
 */
export function referenceActionMessages(
  references: Readonly<Record<string, ReferenceActions>>,
  t: (typeof REFERENCE_WORDS)["en"] = REFERENCE_WORDS.en,
): Record<string, string> {
  const messages: Record<string, string> = {};
  for (const served of Object.values(references)) {
    for (const field of served.fields) {
      for (const command of field.commands) {
        const action = `${command.name} · ${field.field}`;
        const key = confirmKey(served.dataset, field.field, command.name);
        messages[key] = t.confirm.replace("{action}", action);
        messages[`${key}-one`] = t["confirm-one"].replace("{action}", action);
      }
    }
  }
  return messages;
}

/**
 * A served dataset's row actions (D238 ⑤, D257): each command a REFERENCE
 * field offers, on the aggregate whose id the row holds there, sent through
 * the catalog's relay (`send`), which sends it to the owning service as the
 * caller. That service authorizes it, and its refusal is said in its words.
 * Its words are `t`, the console's language's: the commands are the
 * services', not the definition's, so their confirmation titles are keyed per
 * command in `referenceActionMessages` so plural forms apply.
 */
export function referenceActions(
  served: ReferenceActions,
  send: ReferenceSend,
  t: (typeof REFERENCE_WORDS)["en"] = REFERENCE_WORDS.en,
): RecordActions {
  return actions(
    served.fields.flatMap((field) =>
      field.commands.map((command) => {
        const aggregate = `${field.context}.${field.aggregate}`;
        const action = `${command.name} · ${field.field}`;
        const marks = textNumbersOf(command.inputs);
        return {
          id: `${field.field}.${command.name}`,
          label: action,
          available: (row: RecordRow) =>
            idIn(row, field.field) === null
              ? t.noReference.replace("{aggregate}", aggregate)
              : rounded(row, field.field)
                ? t.rounded.replace("{aggregate}", aggregate)
                : true,
          ...(command.inputs.length
            ? { form: formOf(command.inputs, t) }
            : {}),
          confirm: {
            title: text(confirmKey(served.dataset, field.field, command.name)),
            body: command.description
              ? `${command.description} ${t.body.replace("{aggregate}", aggregate)}`
              : t.body.replace("{aggregate}", aggregate),
          },
          run: (row: RecordRow, input: ActionInput) =>
            said(
              send(
                served.dataset,
                field.field,
                idIn(row, field.field)!,
                command.name,
                bodyOf(command.inputs, input),
                ...(marks ? [marks] : []),
              ),
            ),
        };
      }),
    ),
  );
}
