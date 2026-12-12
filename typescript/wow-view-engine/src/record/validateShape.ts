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

import type { Issue, IssuePath, RecordViewConfig } from '../model/index.js';
import { isPlainObject, issue } from '../filter/index.js';
import { kanbanShapeIssues } from './kanban.js';

/**
 * Whether the config has the skeleton the rules read through. Each part is
 * reported at its own path; the entries are asked only for a `field`, since
 * what a field must be is the rules' question, not this one's.
 */
export function validateShape(config: RecordViewConfig): Issue[] {
  const issues: Issue[] = [];
  const namesField = (entry: unknown): entry is Record<string, unknown> =>
    isPlainObject(entry) && typeof entry.field === 'string';
  const listOf = (
    list: unknown,
    path: IssuePath,
    code: string,
    entryIs: (entry: unknown) => boolean,
  ) => {
    if (!Array.isArray(list)) {
      issues.push(issue(code, path));
      return;
    }
    list.forEach((entry, index) => {
      if (!entryIs(entry)) issues.push(issue(code, [...path, index]));
    });
  };

  listOf(config.sort, ['sort'], 'record.sort.invalid', namesField);
  if (!isPlainObject(config.table))
    issues.push(issue('record.table.invalid', ['table']));
  else
    listOf(
      config.table.columns,
      ['table', 'columns'],
      'record.table.invalid',
      namesField,
    );
  if (!isPlainObject(config.card)) {
    issues.push(issue('record.card.invalid', ['card']));
  } else {
    if (typeof config.card.title !== 'string')
      issues.push(issue('record.card.invalid', ['card', 'title']));
    listOf(
      config.card.fields,
      ['card', 'fields'],
      'record.card.invalid',
      entry => typeof entry === 'string',
    );
  }
  if (config.summaries !== undefined)
    listOf(
      config.summaries,
      ['summaries'],
      'record.summaries.invalid',
      entry => namesField(entry) && typeof entry.function === 'string',
    );
  issues.push(...kanbanShapeIssues(config));
  return issues;
}
