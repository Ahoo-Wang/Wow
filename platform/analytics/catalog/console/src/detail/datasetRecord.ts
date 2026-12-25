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

import type { DatasetDefinition, DatasetState } from "@/generated/index.ts";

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

/**
 * The versions, current or pinned, that do not say which types their source
 * columns had. No query reads such a version, whoever is given it
 * (`DatasetState.serves`), and publishing the dataset again mends each: it
 * gives a new current version, and moves the pins to it. Which of them
 * `stable` gives is the catalog's to say, not asked here. Named only where the
 * page says nothing else against them: a retired dataset, or one that serves
 * no more while it needs revision, says so itself. A list's row holds no
 * versions, so it names none.
 */
export function unrecordedVersions(state: DatasetState): number[] {
  const mayServe =
    state.status === "PUBLISHED" ||
    (state.status === "NEEDS_REVISION" && state.stillServing);
  if (!mayServe) return [];
  const named = new Set([
    state.current,
    ...pinsOf(state).map(({ version }) => version),
  ]);
  return versionsInOrder(state)
    .filter(({ artifact }) => artifact.sourceColumns == null)
    .map(({ artifact }) => artifact.version)
    .filter((version) => named.has(version));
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
