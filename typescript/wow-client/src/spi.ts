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
 * `@ahoo-wang/wow-client/spi`: helpers the companion packages
 * (`wow-generator`, `wow-view-engine`, `wow-ai-tools`) share — the walker of a
 * Manifest's JSON Schemas, and the lookup of a query model's fields with their
 * aliases, dynamic keys and sensitivity.
 *
 * Every export is `@experimental`: a minor release may change it. It loads no
 * HTTP code: no Fetcher, no decorators, no `reflect-metadata`.
 */
export {
  computedNames,
  isComputed,
  isNullAlternative,
  type ManifestSchemaDefs,
  type ManifestSchemaObject,
  requiredInputNames,
  schemaPartsOf,
} from './manifestSchema.js';
export {
  type FieldLookup,
  fieldLookupOf,
  type ModelField,
  resolveModelField,
} from './dsl/fieldLookup.js';
