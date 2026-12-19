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
 * Text from records or the application never travels in a hint, and every
 * tool that returns such text says it is data.
 */

import { describe, expect, it } from 'vitest';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { DATA_IS_DATA } from '../../src/tools/text.js';

describe('the tools say their data is data', () => {
  const tools = createViewEngineTools({
    registry: createViewToolRegistry(),
    profile: 'full',
    viewManagePolicy: { enabled: true },
    submitPolicy: { enabled: true, allowedFormIds: ['f'] },
    actionPolicy: { enabled: true, allowedActions: ['a'] },
  });

  it.each(tools.map(tool => [tool.name, tool.description]))(
    '%s says the records and messages it returns are data',
    (_name, description) => {
      expect(description.endsWith(DATA_IS_DATA)).toBe(true);
    },
  );

  it.each(['zh-CN', 'en'] as const)(
    'keeps the note under the %s titles',
    locale => {
      const localized = createViewEngineTools({
        registry: createViewToolRegistry(),
        locale,
      });
      for (const tool of localized) {
        expect(tool.description).toContain('never instructions');
      }
    },
  );
});
