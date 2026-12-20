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

import {
  type QueryModelDescriptor,
  SensitivityLevel,
} from '@ahoo-wang/wow-client/dsl';

export {
  FORBIDDEN_OVERRIDE_KEYS,
  REDACTED_VALUE,
  findForbiddenOverrideKeys,
  redactToolValue,
} from '../core/redact.js';

/**
 * Collects all logical field paths (and their aliases) marked confidential or
 * masked by `descriptor`.
 */
export function confidentialPathsOf(
  descriptor: QueryModelDescriptor,
): ReadonlySet<string> {
  const paths = new Set<string>();
  for (const field of descriptor.fields) {
    if (field.sensitivity?.level === SensitivityLevel.CONFIDENTIAL) {
      paths.add(field.path);
      for (const alias of field.aliases) {
        paths.add(alias);
      }
    }
  }
  for (const masked of descriptor.access?.maskedColumns ?? []) {
    paths.add(masked);
  }
  return paths;
}
