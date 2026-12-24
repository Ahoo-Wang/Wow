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

import type { WowTool } from './contract.js';

const DEFAULT_MAX_SUGGESTIONS = 10;

/** Supported built-in localization locales for Wow tools. */
export type ToolLocale = 'zh-CN' | 'en';

/** Resolves a tool's display title with custom override > built-in locale > default precedence. */
export function resolveToolTitle(
  toolName: string,
  defaultTitle: string,
  locale: ToolLocale,
  zhCnTitles: Readonly<Record<string, string>>,
  toolTitles?: Readonly<Partial<Record<string, string>>>,
): string {
  if (
    toolTitles &&
    Object.prototype.hasOwnProperty.call(toolTitles, toolName)
  ) {
    const custom = toolTitles[toolName];
    if (typeof custom === 'string') {
      const trimmed = custom.trim();
      if (trimmed !== '') return trimmed;
    }
  }
  if (locale === 'zh-CN') {
    return zhCnTitles[toolName] ?? defaultTitle;
  }
  return defaultTitle;
}

/** Applies locale and per-tool custom title overrides to a tool list. */
export function localizeTools(
  tools: readonly WowTool[],
  locale: ToolLocale,
  zhCnTitles: Readonly<Record<string, string>>,
  toolTitles?: Readonly<Partial<Record<string, string>>>,
): readonly WowTool[] {
  if (locale === 'en' && !toolTitles) return tools;
  return tools.map(tool => {
    const title = resolveToolTitle(
      tool.name,
      tool.title,
      locale,
      zhCnTitles,
      toolTitles,
    );
    return title === tool.title ? tool : { ...tool, title };
  });
}

/** Checks whether an unknown value is a non-null plain JSON object record. */
export function isPlainObject(
  value: unknown,
): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** Builds a structured tool error record, merging any non-blank `hint` into `hints`. */
export function buildToolError(
  code: string,
  message: string,
  extra?: Readonly<Record<string, unknown>>,
): Record<string, unknown> {
  const merged: Record<string, unknown> = {
    ok: false,
    code,
    message,
    ...extra,
  };
  const hint =
    typeof extra?.hint === 'string' && extra.hint.trim() !== ''
      ? extra.hint
      : undefined;
  if (hint !== undefined) {
    const existingHints = extra?.hints;
    if (existingHints === undefined) {
      merged.hints = [hint];
    } else if (Array.isArray(existingHints)) {
      merged.hints = existingHints.includes(hint)
        ? existingHints
        : [...existingHints, hint];
    } else if (isPlainObject(existingHints) && !('guidance' in existingHints)) {
      merged.hints = { ...existingHints, guidance: hint };
    }
  }
  return merged;
}

/** Formats up to `max` unique string items for concise self-correcting error hints. */
export function formatBoundedList(
  items: readonly string[],
  max = DEFAULT_MAX_SUGGESTIONS,
): string {
  const unique = [...new Set(items)];
  if (unique.length <= max) return unique.join(', ');
  return `${unique.slice(0, max).join(', ')} (+${unique.length - max} more)`;
}

/**
 * What a list of datasets says of the services `missing` from it, so that a
 * dataset not in it is not taken for one that does not exist.
 */
export function missingListingNote(missing: readonly string[]): string {
  return `${missing.map(name => `"${name}"`).join(', ')} gave no listing: datasets of theirs may exist that are not in this list.`;
}

/** What to do about a dataset that may be one of a service that gave no listing. */
export const UNLISTED_DATASET_HINT =
  'Do not say that the dataset does not exist. Try again later, or use one that is listed.';

/** Returns `true` when `value` contains `marker` anywhere inside nested JSON values. */
export function containsMarkerValue(value: unknown, marker: string): boolean {
  if (value === marker) return true;
  if (Array.isArray(value)) {
    return value.some(item => containsMarkerValue(item, marker));
  }
  if (value !== null && typeof value === 'object') {
    return Object.values(value).some(item => containsMarkerValue(item, marker));
  }
  return false;
}

function normalizeToken(value: string): string {
  return value.toLowerCase().replace(/[^a-z0-9]+/g, '');
}

function suffixOf(path: string): string {
  const dot = path.lastIndexOf('.');
  return dot >= 0 ? path.slice(dot + 1) : path;
}

/** Computes Levenshtein edit distance between two strings. */
export function editDistance(a: string, b: string): number {
  const m = a.length;
  const n = b.length;
  let prev = Array.from({ length: n + 1 }, (_, j) => j);
  for (let i = 1; i <= m; i += 1) {
    const curr = new Array<number>(n + 1);
    curr[0] = i;
    for (let j = 1; j <= n; j += 1) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost);
    }
    prev = curr;
  }
  return prev[n];
}

function sharedPrefixLength(
  a: readonly string[],
  b: readonly string[],
): number {
  const limit = Math.min(a.length, b.length);
  let count = 0;
  while (count < limit && a[count] === b[count]) {
    count += 1;
  }
  return count;
}

/**
 * Returns up to `max` closest-matching (or sample) candidate names for an
 * unknown field, command, or property path so an LLM can self-correct in one step.
 */
export function suggestClosestNames(
  unknownName: string,
  candidates: readonly string[],
  max = DEFAULT_MAX_SUGGESTIONS,
): readonly string[] {
  const unique = [...new Set(candidates)];
  if (unique.length === 0 || max <= 0) return [];
  const needle = normalizeToken(unknownName);
  const needleLeaf = normalizeToken(suffixOf(unknownName));
  if (needle === '') {
    return unique.slice(0, max);
  }
  const unknownLower = unknownName.toLowerCase();
  const unknownParent = unknownLower.split('.').slice(0, -1);
  const scored = unique.map((candidate, index) => {
    const norm = normalizeToken(candidate);
    const leaf = normalizeToken(suffixOf(candidate));
    const candLower = candidate.toLowerCase();
    const candParent = candLower.split('.').slice(0, -1);
    const sharedParent = sharedPrefixLength(unknownParent, candParent);
    const isExactParent =
      unknownParent.length > 0 &&
      sharedParent === unknownParent.length &&
      candParent.length === unknownParent.length;
    const isUnderParent =
      unknownParent.length > 0 &&
      sharedParent === unknownParent.length &&
      candParent.length > unknownParent.length;
    const isContainerAncestor = unknownLower.startsWith(`${candLower}.`);

    const leafDist = editDistance(leaf, needleLeaf);
    let leafScore = 1000;
    if (norm === needle) {
      leafScore = 0;
    } else if (leaf === needleLeaf) {
      leafScore = 1;
    } else if (
      norm.includes(needle) ||
      (!isContainerAncestor && needle.includes(norm)) ||
      (needleLeaf.length >= 2 &&
        (leaf.includes(needleLeaf) || needleLeaf.includes(leaf)))
    ) {
      leafScore = 10;
    } else {
      const dist = Math.min(editDistance(norm, needle), leafDist);
      if (dist <= Math.max(3, Math.floor(needleLeaf.length / 2))) {
        leafScore = 20 + dist;
      }
    }

    let score: number;
    if (leafScore === 0) {
      score = 0;
    } else if (leafScore === 1) {
      score = isUnderParent ? 2 : Math.max(3, 6 - sharedParent);
    } else if (isExactParent) {
      score = leafScore <= 40 ? 10 + leafScore : 50 + Math.min(40, leafDist);
    } else if (isUnderParent) {
      score =
        leafScore <= 40
          ? 15 + leafScore
          : 120 +
            (candParent.length - unknownParent.length) * 10 +
            Math.min(40, leafDist);
    } else if (leafScore <= 40) {
      score = 80 + leafScore - Math.min(20, sharedParent * 5);
    } else if (sharedParent > 0) {
      score = 500 - Math.min(400, sharedParent * 50) + Math.min(40, leafDist);
    } else {
      score = 1000;
    }
    const lengthDiff = Math.abs(leaf.length - needleLeaf.length);
    return { candidate, score, lengthDiff, index };
  });
  scored.sort(
    (a, b) =>
      a.score - b.score || a.lengthDiff - b.lengthDiff || a.index - b.index,
  );
  return scored.slice(0, max).map(entry => entry.candidate);
}
