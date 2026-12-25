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

import { mayHaveCommitted } from "@ahoo-wang/wow-client";
import {
  isUnknownOutcome,
  problemText,
  textKeys,
  unknownOutcome,
  type Words,
} from "@ahoo-wang/wow-console-kit";
import type {
  ActionInput,
  Availability,
  RecordRow,
} from "@ahoo-wang/wow-view-engine";
import { isVersionConflict } from "./catalogCommands.ts";

/** The words of a decision that was not carried out, per language. */
export const DECISION_WORDS = {
  en: {
    moved:
      "The record changed since it was read, so nothing was done. Look at it again and decide anew.",
    unread: "The row holds no version to decide over.",
    unanswered:
      "No answer came back that could be read, so the command may have been carried out.",
  },
  "zh-CN": {
    moved: "此记录读取后已被修改，未执行任何操作。请重新查看后再决定。",
    unread: "此行没有记录的版本，无法据以决定。",
    unanswered: "没有收到可读的答复，命令可能已经执行。",
  },
} satisfies Words;

const t = textKeys("decisions", DECISION_WORDS.en);

/**
 * The roles the caller in force holds, as its token says; none when it says
 * none. Whoever decides a command, the catalog's roles or CoSec's policies
 * (`CatalogSettings.rolesDecide`), the role documented for it is what the
 * console offers it by: a policy cannot be read ahead.
 */
export type CallerRoles = () => readonly string[];

/** A caller nothing is known of: it is offered no action a role is documented for. */
export const UNKNOWN_ROLES: CallerRoles = () => [];

/**
 * `true` where the caller holds one of `any`; else `reason`, so the action
 * is offered disabled with why rather than refused once confirmed
 * (`wow.auth.forbidden`).
 */
export function holds(
  roles: CallerRoles,
  any: readonly string[],
  reason: string,
): Availability {
  const held = roles();
  return any.some((role) => held.includes(role)) ? true : reason;
}

/** The first rule that refuses, else `true`. */
export function firstRefusal(
  ...rules: readonly (() => Availability)[]
): Availability {
  for (const rule of rules) {
    const able = rule();
    if (able !== true) return able;
  }
  return true;
}

/** The record's aggregate id: every view of the catalog keys its rows by it. */
export function idOf(row: RecordRow): string {
  return String(row.key);
}

/** The record's state, as its row fields read it. */
export function stateOf(row: RecordRow): Record<string, unknown> {
  return (row.data.state ?? {}) as Record<string, unknown>;
}

/**
 * What the engine receives when a command rejects: an unknown outcome stays
 * unknown (an answer the engine already knows as unknown is thrown as it came;
 * an unanswered or unreadable call becomes a `wow.command.unknown` problem so
 * the engine neither calls a cut 2xx a failure nor leaks the request URL), and
 * a known failure is put into the service's own words and code.
 */
function toldOf(error: unknown): unknown {
  if (!isUnknownOutcome(error))
    return new Error(problemText(error), { cause: error });
  return mayHaveCommitted(error) ? error : unknownOutcome(t.unanswered, error);
}

/**
 * Sends `command` for `row` with the version the row showed, which the
 * catalog refuses once the record moved on. A row that holds none is not
 * sent: without it the command would act on whatever the record holds when
 * it lands.
 */
export async function decided<T>(
  row: RecordRow,
  command: (id: string, seen: number) => Promise<T>,
): Promise<T> {
  const seen = row.data.version;
  if (typeof seen !== "number") throw new Error(t.unread);
  try {
    return await command(idOf(row), seen);
  } catch (error) {
    if (isUnknownOutcome(error)) throw toldOf(error);
    throw new Error(isVersionConflict(error) ? t.moved : problemText(error), {
      cause: error,
    });
  }
}

/**
 * What the rows a question is asked over say, for its words: one row's own
 * lines, or each row's under its id; `?` over no row in hand.
 */
export function saidBy(
  rows: readonly RecordRow[] = [],
  linesOf: (row: RecordRow) => readonly string[],
  separator: string,
): string {
  if (rows.length === 0) return "?";
  return rows
    .map((row) => {
      const lines = linesOf(row).join(separator);
      return rows.length > 1 ? `${idOf(row)}: ${lines}` : lines;
    })
    .join(rows.length > 1 ? "; " : "");
}

/** A typed text, or nothing when it was left blank. */
export function textOf(input: ActionInput, name: string): string | undefined {
  const value = input[name];
  if (typeof value !== "string") return undefined;
  const trimmed = value.trim();
  return trimmed === "" ? undefined : trimmed;
}

/**
 * The service's refusal as the engine reports it: its problem's words and
 * code rather than the client's wording of the request. An outcome left
 * unknown stays unknown so the engine does not report it as failed.
 */
export async function said<T>(command: Promise<T>): Promise<T> {
  try {
    return await command;
  } catch (error) {
    throw toldOf(error);
  }
}
