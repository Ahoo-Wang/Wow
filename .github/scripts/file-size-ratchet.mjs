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

export const RATCHET_FILE = '.github/file-size-ratchet.json';
export const DEFAULT_FILE_SIZE_LIMIT = 600;

const EXCLUDED_PREFIXES = [
  'examples/',
  'skills/',
  'test/',
  'query/query-tck/',
  'typescript/storybook/',
];

const EXCLUDED_SEGMENT =
  /(?:^|\/)(?:generated|test|tests|integrationTest|testFixtures|jvmDefault|theme-check)\//;

const EXCLUDED_SUFFIX = /\.(?:test|spec|stories)\.(?:ts|tsx)$/;

const comparePaths = (a, b) => (a < b ? -1 : a > b ? 1 : 0);

/**
 * Whether a tracked repository-relative path is a production Kotlin or
 * TypeScript source governed by the 600-line file-size ratchet.
 */
export function isRatchetedSource(file) {
  if (EXCLUDED_PREFIXES.some(prefix => file.startsWith(prefix))) return false;
  if (EXCLUDED_SEGMENT.test(file)) return false;
  if (EXCLUDED_SUFFIX.test(file)) return false;
  return (
    /(?:^|\/)src\/main\/kotlin\/.*\.kt$/.test(file) ||
    /(?:^|\/)src\/.*\.(?:ts|tsx)$/.test(file)
  );
}

/** Counts logical lines matching `wc -l` / editor line counts. */
export function lineCount(content) {
  if (content.length === 0) return 0;
  return content.replace(/\r?\n$/, '').split(/\r?\n/).length;
}

/**
 * Builds a fresh sorted ratchet object from current tracked files.
 */
export function buildFileSizeRatchet(
  files,
  read,
  limit = DEFAULT_FILE_SIZE_LIMIT,
) {
  const entries = [];
  for (const file of files) {
    if (!isRatchetedSource(file)) continue;
    const lines = lineCount(read(file));
    if (lines > limit) entries.push([file, lines]);
  }
  entries.sort(([a], [b]) => comparePaths(a, b));
  return {
    limit,
    baselines: Object.fromEntries(entries),
  };
}

/**
 * Validates tracked production sources against `.github/file-size-ratchet.json`.
 * Returns `{ file, entry, why }` problem records compatible with `repo-hygiene.mjs`.
 */
export function fileSizeRatchetProblems(files, read, ratchetText) {
  const problems = [];
  let ratchet;
  try {
    ratchet = JSON.parse(ratchetText);
  } catch (error) {
    return [
      {
        file: RATCHET_FILE,
        entry: 'json',
        why: `invalid JSON (${error instanceof Error ? error.message : String(error)})`,
      },
    ];
  }
  if (
    !ratchet ||
    typeof ratchet !== 'object' ||
    Array.isArray(ratchet) ||
    !Number.isInteger(ratchet.limit) ||
    ratchet.limit <= 0 ||
    !ratchet.baselines ||
    typeof ratchet.baselines !== 'object' ||
    Array.isArray(ratchet.baselines)
  ) {
    return [
      {
        file: RATCHET_FILE,
        entry: 'schema',
        why: 'must be an object with a positive integer "limit" and an object "baselines"',
      },
    ];
  }

  const { limit, baselines } = ratchet;
  const checkedFiles = files.filter(isRatchetedSource);
  const checkedSet = new Set(checkedFiles);
  const baselineKeys = Object.keys(baselines);

  for (let i = 1; i < baselineKeys.length; i++) {
    if (comparePaths(baselineKeys[i], baselineKeys[i - 1]) < 0) {
      problems.push({
        file: RATCHET_FILE,
        entry: baselineKeys[i],
        why: `baselines keys must be sorted lexicographically (run node .github/scripts/repo-hygiene.mjs --tighten-ratchet)`,
      });
    }
  }

  const validBaselines = new Set();
  for (const key of baselineKeys) {
    const maxLines = baselines[key];
    if (!Number.isInteger(maxLines) || maxLines <= limit) {
      problems.push({
        file: RATCHET_FILE,
        entry: key,
        why: `baseline ceiling must be an integer greater than ${limit}`,
      });
      continue;
    }
    if (!checkedSet.has(key)) {
      problems.push({
        file: RATCHET_FILE,
        entry: key,
        why: `names no checked production source file; delete it from ${RATCHET_FILE}`,
      });
      continue;
    }
    validBaselines.add(key);
  }

  for (const file of checkedFiles) {
    const lines = lineCount(read(file));
    if (Object.hasOwn(baselines, file)) {
      if (!validBaselines.has(file)) continue;
      const maxLines = baselines[file];
      if (lines > maxLines) {
        problems.push({
          file,
          entry: 'file-size-ratchet',
          why: `grew past its file-size ratchet ceiling (${lines} > ${maxLines}); extract the added responsibility instead of growing one file`,
        });
      } else if (lines <= limit) {
        problems.push({
          file: RATCHET_FILE,
          entry: file,
          why: `is now ${lines} lines (<= ${limit}); delete it from ${RATCHET_FILE} to lock in the improvement`,
        });
      }
    } else if (lines > limit) {
      problems.push({
        file,
        entry: 'file-size-ratchet',
        why: `exceeds the ${limit}-line limit (${lines} lines); split the responsibility instead of growing one file`,
      });
    }
  }

  return problems;
}
