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
 * One dataset of `GET /wow/dataset`.
 *
 * `path` is the authoritative route to query it by, a federated BFF's
 * rewritten prefix included.
 */
export interface DatasetEntry {
  /** `{context}.{dataset}`. */
  readonly name: string;
  readonly context: string;
  readonly dataset: string;
  readonly title?: string | null;
  /** Human-readable description of the dataset, when declared. */
  readonly description?: string;
  /** The authoritative path of its query route. */
  readonly path: string;
  /** Current descriptor version (matching the descriptor ETag), when provided. */
  readonly version?: string;
  /** Discovery tags for grouping and filtering datasets. */
  readonly tags?: readonly string[];
}

/**
 * What `GET /wow/dataset` answers: the datasets the caller sees, and whose
 * are missing among them.
 */
export interface DatasetList {
  readonly datasets: readonly DatasetEntry[];
  /**
   * The upstreams of a federated dataset BFF that gave it no listing, by their
   * names there: their datasets may exist, and are not in `datasets`. Absent
   * when the listing is whole, as a service's own always is. An upstream that
   * refused the caller is not named.
   */
  readonly missing?: readonly string[];
}
