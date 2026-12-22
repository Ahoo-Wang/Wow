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

/**
 * Developer terms that must NEVER leak into user-facing retail insight screens.
 * Checked by both unit tests and Chromium Storybook interactions.
 */
export const FORBIDDEN_JARGON: readonly string[] = [
  'Manifest',
  'AST',
  'ClickHouse',
  'ETag',
  'AggregateRef',
  'ViewStore',
  'QueryModelDescriptor',
  'SQL',
  'RPC',
  'JSON',
  'tenantField',
];

const JARGON_PATTERNS: readonly { term: string; pattern: RegExp }[] = [
  ...FORBIDDEN_JARGON.map(term => ({
    term,
    pattern: new RegExp(`\\b${term}\\b`, 'i'),
  })),
  { term: 'L0/L1/L2', pattern: /\bL[0-3]\b/ },
];

/** Returns any forbidden developer terms found in visible UI text. */
export function findDeveloperJargon(text: string): string[] {
  const hits: string[] = [];
  for (const { term, pattern } of JARGON_PATTERNS) {
    if (pattern.test(text)) hits.push(term);
  }
  return hits;
}
