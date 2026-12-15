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
 * The standalone dataset view: the picker of the datasets served, what it
 * says while none is, and why they could not be read.
 */
export const datasetMessages = {
  'label.dataset.picker': 'Dataset',
  'label.dataset.none': 'No dataset yet',
  'label.dataset.none-hint': 'A dataset appears here once a catalog serves it.',
  'label.dataset.loading': 'Reading the datasets…',
  'label.dataset.refresh': 'Read the datasets again',
  'label.dataset.view.overview': 'Overview',
  'label.dataset.view.detail': 'Details',
  'label.dataset.access.scoped': 'Showing data within your access scope.',
  'label.dataset.access.masked':
    'Some sensitive fields are masked for your account ({count}).',
  'label.dataset.access.scoped-and-masked':
    'Showing data within your access scope; {count} sensitive field(s) are masked.',
  'label.dataset.access.masked-column': 'Masked column: {column}',
  'label.dataset.access.join-mask':
    'Related {source} columns masked when outside your scope: {columns}',
  'label.dataset.state-preview': 'Live record state',
  'label.dataset.state-loading': 'Loading live state…',
  'label.dataset.state-unavailable': 'Live state could not be loaded: {reason}',
  'dataset.read.failed': 'The datasets served could not be read: {reason}',
} satisfies Record<string, string>;
