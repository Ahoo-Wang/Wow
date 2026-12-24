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
 * Dataset summary item optionally exposed by host context for catalog discovery.
 * @experimental
 */
export interface HostDatasetSummary {
  readonly id: string;
  readonly title: string;
  readonly tags?: readonly string[];
  readonly description?: string;
}

/**
 * The datasets a host serves, exposed by host context for catalog discovery.
 * @experimental
 */
export interface HostDatasetList {
  readonly datasets: readonly HostDatasetSummary[];
  /** The services that gave no listing: datasets of theirs may exist. Absent when the list is whole. */
  readonly missing?: readonly string[];
}

/**
 * The services `host`'s list of datasets misses, or `'unread'` where it cannot
 * be read: for an answer that does not rest on that list, which says so and
 * does not fail with it.
 */
export async function missingServices(host: {
  readonly listDatasets?: () => Promise<HostDatasetList>;
}): Promise<readonly string[] | 'unread'> {
  try {
    return (await host.listDatasets?.())?.missing ?? [];
  } catch {
    return 'unread';
  }
}
