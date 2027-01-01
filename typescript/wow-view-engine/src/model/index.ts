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
 * Types and constants only: the three facts of `docs/design/README.md` say
 * definitions are code, configs are data and runtime state is transient, so
 * this layer describes the first two and depends on nothing else.
 */
export * from './analysis.js';
// Internal: canonical field path resolution under aliases; no entry names it.
export * from './canonicalPath.js';
export * from './cartesian.js';
export * from './chart.js';
export * from './config.js';
// By name: the readings are the kernels' and the UI's, read from the file.
export type { CurrencyReading } from './currency.js';
export * from './dashboard.js';
export * from './definition.js';
// Internal: where Wow reads a deletion condition; no entry names it.
export * from './deletionScope.js';
export * from './field.js';
export * from './fieldNumeric.js';
export * from './fieldSensitivity.js';
export * from './fieldTemporal.js';
export * from './filter.js';
export * from './freshness.js';
export * from './instance.js';
export * from './issue.js';
export * from './json.js';
export * from './limits.js';
export * from './record.js';
export * from './storeError.js';
export * from './text.js';
export * from './values.js';
// Internal: the protocol's values; no entry names them.
export * from './wire.js';
