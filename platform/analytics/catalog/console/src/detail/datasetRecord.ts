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

import type {
  DatasetApproval,
  DatasetDefinition,
  DatasetState,
  SensitivityLevel,
} from "@/generated/index.ts";
import { translate, type Locale } from "@/i18n.tsx";

/** A dataset's state as the detail reads it: the whole record's `state`. */
export function datasetOf(data: Record<string, unknown>): DatasetState {
  return (data.state ?? {}) as DatasetState;
}

/**
 * The versions published, the current one first, then the newest first:
 * the list a data owner rolls back from.
 */
export function versionsInOrder(state: DatasetState): DatasetState["versions"] {
  const newest = [...(state.versions ?? [])].reverse();
  return [
    ...newest.filter(({ artifact }) => artifact.version === state.current),
    ...newest.filter(({ artifact }) => artifact.version !== state.current),
  ];
}

/** A version a channel, or an application whatever its channel, is pinned to. */
export interface Pin {
  kind: "channel" | "app";
  name: string;
  version: number;
}

/**
 * The versions pinned (`state.distribution`): `stable` first, then the other
 * channels, then the applications, each by name. A list's row holds no
 * distribution, whatever the type says: it names none.
 */
export function pinsOf(state: DatasetState): Pin[] {
  const channels = state.distribution?.channels ?? {};
  const appOverrides = state.distribution?.appOverrides ?? {};
  const pins = (kind: Pin["kind"], versions: Record<string, number>): Pin[] =>
    Object.keys(versions)
      .sort()
      .map((name) => ({ kind, name, version: versions[name] }));
  const ofChannels = pins("channel", channels);
  return [
    ...ofChannels.filter(({ name }) => name === "stable"),
    ...ofChannels.filter(({ name }) => name !== "stable"),
    ...pins("app", appOverrides),
  ];
}

function levelRank(level: SensitivityLevel | null | undefined): number {
  if (level === "confidential") return 2;
  if (level === "display") return 1;
  return 0;
}

function levelWord(
  level: SensitivityLevel | null | undefined,
  locale: Locale,
): string {
  if (level === "confidential")
    return translate(locale, "protectionConfidential");
  if (level === "display") return translate(locale, "protectionDisplay");
  return translate(locale, "protectionNone");
}

/**
 * Renders a structured `DatasetApproval` into a sentence in `locale`.
 * Exhaustive on `approval.kind` and `SensitiveRead.use` so new catalog approval
 * kinds fail compilation until localized.
 */
export function approvalText(
  approval: DatasetApproval,
  locale: Locale = "en",
): string {
  switch (approval.kind) {
    case "sensitive-read": {
      const values = approval.values
        .map(({ ref, level }) => `${ref} (${levelWord(level, locale)})`)
        .join(", ");
      const params = {
        name: approval.name,
        rollup: approval.rollup ?? "",
        values,
      };
      switch (approval.use) {
        case "JOIN_KEY":
          return translate(locale, "approvalJoinKey", params);
        case "GROUP_KEY":
          return translate(
            locale,
            approval.rollup ? "approvalRollupGroupKey" : "approvalGroupKey",
            params,
          );
        case "COLUMN":
          return translate(locale, "approvalColumn", params);
        case "METRIC":
          return translate(
            locale,
            approval.rollup ? "approvalRollupMetric" : "approvalMetric",
            params,
          );
        case "FILTER":
          return translate(
            locale,
            approval.rollup ? "approvalRollupFilter" : "approvalFilter",
            params,
          );
        case "UNNEST":
          return translate(
            locale,
            approval.rollup ? "approvalRollupUnnest" : "approvalUnnest",
            params,
          );
        default: {
          const exhaustive: never = approval.use;
          return exhaustive;
        }
      }
    }
    case "protection-lowered":
      if (levelRank(approval.given.level) < levelRank(approval.lineage.level)) {
        return translate(locale, "approvalProtectionLevel", {
          column: approval.column,
          given: levelWord(approval.given.level, locale),
          lineage: levelWord(approval.lineage.level, locale),
        });
      }
      if (approval.lineage.redact && !approval.given.redact) {
        return translate(locale, "approvalProtectionRedacted", {
          column: approval.column,
        });
      }
      return translate(locale, "approvalProtectionMask", {
        column: approval.column,
        givenPrefix: approval.given.keepPrefix ?? 0,
        givenSuffix: approval.given.keepSuffix ?? 0,
        lineagePrefix: approval.lineage.keepPrefix ?? 0,
        lineageSuffix: approval.lineage.keepSuffix ?? 0,
      });
    case "policy-exempted":
      return translate(locale, "approvalPolicyExempted", {
        alias: approval.alias,
        aggregate: approval.aggregate,
      });
    case "rollup-keys-omitted":
      return translate(locale, "approvalRollupKeysOmitted", {
        alias: approval.alias,
        keys: approval.keys.join(", "),
      });
    case "every-publication":
      return translate(locale, "approvalEveryPublication");
    default: {
      const exhaustive: never = approval;
      return exhaustive;
    }
  }
}

const APPROVAL_KINDS: Record<DatasetApproval["kind"], true> = {
  "sensitive-read": true,
  "protection-lowered": true,
  "policy-exempted": true,
  "rollup-keys-omitted": true,
  "every-publication": true,
};

function isDatasetApproval(value: unknown): value is DatasetApproval {
  return (
    typeof value === "object" &&
    value !== null &&
    "kind" in value &&
    typeof value.kind === "string" &&
    Object.hasOwn(APPROVAL_KINDS, value.kind)
  );
}

function unknownApprovalKind(value: unknown): string | null {
  if (
    typeof value === "object" &&
    value !== null &&
    "kind" in value &&
    typeof value.kind === "string" &&
    value.kind.trim() !== ""
  ) {
    return value.kind;
  }
  return null;
}

/**
 * Formats a `state.requestReasons` value as one localized line of approval
 * sentences, or `""` when empty or absent.
 */
export function requestReasonsText(
  reasons: unknown,
  locale: Locale = "en",
): string {
  if (!Array.isArray(reasons) || reasons.length === 0) return "";
  const parts: string[] = [];
  for (const reason of reasons) {
    if (isDatasetApproval(reason)) {
      parts.push(approvalText(reason, locale));
    } else {
      const kind = unknownApprovalKind(reason);
      if (kind !== null) parts.push(kind);
    }
  }
  return parts.join(" ");
}

/** A definition as the editor writes it: indented JSON. */
export function definitionText(
  definition: DatasetDefinition | null | undefined,
): string {
  return definition ? JSON.stringify(definition, null, 2) : "";
}

/**
 * Why the editor's text is not a definition: not JSON, where it stops
 * being JSON (`line`, `column`, from 1), or JSON that is not an object.
 * Said in the console's words, not the browser parser's.
 */
export type DefinitionError =
  { kind: "json"; line?: number; column?: number } | { kind: "object" };

/** Where a JSON text stops being JSON: the index a reader of it fails at. */
class NotJson extends Error {
  constructor(readonly at: number) {
    super(`Not JSON at ${at}`);
  }
}

const JSON_HEX = /[0-9a-fA-F]/;
const JSON_ESCAPES = '"\\/bfnrt';

/**
 * The index `text` first goes wrong at, read as JSON from the start, or
 * `null` when it is JSON. The browser's own parser knows, but says it in
 * its own words, in its own language, and some (V8) no longer say where.
 */
export function notJsonAt(text: string): number | null {
  let at = 0;
  function fail(): never {
    throw new NotJson(at);
  }
  const space = () => {
    while (at < text.length && " \t\n\r".includes(text[at])) at++;
  };
  const expect = (char: string) => {
    space();
    if (text[at] !== char) fail();
    at++;
  };
  const word = (literal: string) => {
    if (!text.startsWith(literal, at)) fail();
    at += literal.length;
  };
  const string = () => {
    at++;
    while (at < text.length) {
      const char = text[at];
      if (char === '"') {
        at++;
        return;
      }
      if (char < " ") fail();
      if (char === "\\") {
        at++;
        const escaped = text[at];
        if (escaped === undefined) fail();
        if (escaped === "u") {
          at++;
          for (let i = 0; i < 4; i++) {
            if (at >= text.length || !JSON_HEX.test(text[at])) fail();
            at++;
          }
        } else if (JSON_ESCAPES.includes(escaped)) {
          at++;
        } else {
          fail();
        }
      } else {
        at++;
      }
    }
    fail();
  };
  const numberPattern = /-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/y;
  const number = () => {
    numberPattern.lastIndex = at;
    const found = numberPattern.exec(text);
    if (!found) fail();
    at += found[0].length;
  };
  const objectKey = () => {
    space();
    if (text[at] !== '"') fail();
    string();
    expect(":");
  };
  try {
    // Explicit stack of open containers so deeply nested input never overflows
    // the JS call stack.
    const containers: ("{" | "[")[] = [];
    for (;;) {
      space();
      const char = text[at];
      if (char === "{") {
        at++;
        space();
        if (text[at] === "}") {
          at++;
        } else {
          containers.push("{");
          objectKey();
          continue;
        }
      } else if (char === "[") {
        at++;
        space();
        if (text[at] === "]") {
          at++;
        } else {
          containers.push("[");
          continue;
        }
      } else if (char === '"') {
        string();
      } else if (char === "t") {
        word("true");
      } else if (char === "f") {
        word("false");
      } else if (char === "n") {
        word("null");
      } else if (char === "-" || (char >= "0" && char <= "9")) {
        number();
      } else {
        fail();
      }
      let nextValue = false;
      while (containers.length > 0) {
        space();
        const container = containers[containers.length - 1];
        const close = container === "{" ? "}" : "]";
        if (text[at] === close) {
          at++;
          containers.pop();
          continue;
        }
        expect(",");
        if (container === "{") objectKey();
        nextValue = true;
        break;
      }
      if (!nextValue) break;
    }
    space();
    if (at < text.length) fail();
    return null;
  } catch (error) {
    if (error instanceof NotJson) return error.at;
    throw error;
  }
}

/** The line and column of `index` in `text`, from 1. */
function lineAndColumn(
  text: string,
  index: number,
): { line: number; column: number } {
  const before = text.slice(0, index).split("\n");
  return { line: before.length, column: before[before.length - 1].length + 1 };
}

/**
 * The definition the editor's text holds, or why it is not one. Only that it
 * is a JSON object is checked here: whether it binds is the catalog's to say.
 */
export function parseDefinition(
  text: string,
): { definition: DatasetDefinition } | { error: DefinitionError } {
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    const at = notJsonAt(text);
    return {
      error: { kind: "json", ...(at === null ? {} : lineAndColumn(text, at)) },
    };
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed))
    return { error: { kind: "object" } };
  return { definition: parsed as DatasetDefinition };
}

/** A new dataset's definition to start from: one source, with empty unnest/rollup/join/filter slots ready to fill. */
export const DEFINITION_TEMPLATE: DatasetDefinition = {
  subject: "o",
  sources: [{ alias: "o", sourceId: "" }],
  unnests: [],
  rollups: [],
  joins: [],
  columns: [{ name: "id", from: "o.id" }],
  filters: [],
  identity: "id",
};
