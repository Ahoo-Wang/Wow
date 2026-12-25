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

import { describe, expect, it } from 'vitest';
import { SensitivityLevel, sensitivityLevelOf } from '../../src/dsl.js';

describe('sensitivityLevelOf', () => {
  it('reads display case-insensitively and trimmed', () => {
    expect(sensitivityLevelOf('display')).toBe(SensitivityLevel.DISPLAY);
    expect(sensitivityLevelOf('DISPLAY')).toBe(SensitivityLevel.DISPLAY);
    expect(sensitivityLevelOf('  Display  ')).toBe(SensitivityLevel.DISPLAY);
  });

  it('reads confidential and any unknown sensitivity level as confidential', () => {
    expect(sensitivityLevelOf('confidential')).toBe(
      SensitivityLevel.CONFIDENTIAL,
    );
    expect(sensitivityLevelOf('CONFIDENTIAL')).toBe(
      SensitivityLevel.CONFIDENTIAL,
    );
    expect(sensitivityLevelOf('sealed')).toBe(SensitivityLevel.CONFIDENTIAL);
    expect(sensitivityLevelOf('regulated')).toBe(SensitivityLevel.CONFIDENTIAL);
    expect(sensitivityLevelOf('pii')).toBe(SensitivityLevel.CONFIDENTIAL);
    expect(sensitivityLevelOf('')).toBe(SensitivityLevel.CONFIDENTIAL);
    expect(sensitivityLevelOf('   ')).toBe(SensitivityLevel.CONFIDENTIAL);
    expect(sensitivityLevelOf(123 as unknown as string)).toBe(
      SensitivityLevel.CONFIDENTIAL,
    );
  });

  it('returns undefined for undefined or null', () => {
    expect(sensitivityLevelOf(undefined)).toBeUndefined();
    expect(sensitivityLevelOf(null)).toBeUndefined();
  });
});
