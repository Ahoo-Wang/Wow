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
  'label.dataset.switcher': 'Switch dataset',
  'label.dataset.search': 'Search datasets, descriptions, or metrics…',
  'label.dataset.no-match': 'No matching datasets',
  'label.dataset.no-match-hint':
    'Try adjusting the topic filter or search keyword.',
  'label.dataset.reset-filters': 'Reset filters',
  'label.dataset.plaza.title': 'Data Plaza',
  'label.dataset.plaza.subtitle':
    'Pick a curated dataset and start exploring right away.',
  'label.dataset.plaza.all-topics': 'All topics',
  'label.dataset.plaza.favorites': 'Favorites',
  'label.dataset.plaza.favorite-add': 'Star {title}',
  'label.dataset.plaza.favorite-remove': 'Unstar {title}',
  'label.dataset.plaza.metrics': 'Key metrics',
  'label.dataset.plaza.metric-count': '{count} metrics',
  'label.dataset.plaza.metric-count-one': '1 metric',
  'label.dataset.plaza.scoped': 'Within your access scope',
  'label.dataset.plaza.masked': 'Some fields masked',
  'label.dataset.plaza.explore': 'Explore',
  'label.dataset.plaza.guide': 'Field guide',
  'label.dataset.plaza.guide-title': 'Field guide · {title}',
  'label.dataset.plaza.guide-fields': 'Fields & definitions',
  'label.dataset.plaza.guide-system-show': 'Show system fields ({count})',
  'label.dataset.plaza.guide-system-hide': 'Hide system fields',
  'label.dataset.plaza.guide-open': 'Start analyzing',
  'label.dataset.plaza.back': 'Data Plaza',
  'label.dataset.plaza.count': 'Showing {shown} of {total} datasets',
  'label.dataset.plaza.total': '{count} datasets',
  'label.dataset.plaza.total-one': '1 dataset',
  'label.dataset.none': 'No dataset yet',
  'label.dataset.none-hint': 'A dataset appears here once a catalog serves it.',
  // A listing that misses services, whose datasets may exist: said above the
  // datasets listed, and beside 'No dataset yet'.
  'label.dataset.missing':
    'Datasets may be missing here: {services} gave no listing.',
  // An embedded dataset resolved by name while upstreams gave no listing:
  // another service's dataset of the same name may have been opened (#10822).
  'label.dataset.resolved-with-missing':
    '{services} gave no listing when this dataset was opened; another service’s dataset of the same name may be shown.',
  'label.dataset.missing-datasets':
    'Some datasets could not be read: {datasets}.',
  'label.dataset.missing-catalogs':
    '{count} dataset catalogs could not be listed; some datasets may be missing.',
  'label.dataset.missing-catalogs-one':
    '1 dataset catalog could not be listed; some datasets may be missing.',
  'label.dataset.missing-wordings':
    'Custom dataset wordings could not be read; showing default or earlier names.',
  'label.dataset.loading': 'Reading the datasets…',
  'label.dataset.refresh': 'Read the datasets again',
  'label.dataset.view.overview': 'Overview',
  'label.dataset.view.detail': 'Details',
  'label.dataset.access.scoped': 'Showing data within your access scope.',
  'label.dataset.access.masked':
    'Some sensitive fields are masked for your account ({count}).',
  'label.dataset.access.masked-one':
    '1 sensitive field is masked for your account.',
  'label.dataset.access.scoped-and-masked':
    'Showing data within your access scope; {count} sensitive fields are masked.',
  'label.dataset.access.scoped-and-masked-one':
    'Showing data within your access scope; 1 sensitive field is masked.',
  'label.dataset.access.masked-column': 'Masked column: {column}',
  'label.dataset.access.join-mask':
    'Related {source} columns masked when outside your scope: {columns}',
  'dataset.read.failed': 'The datasets served could not be read: {reason}',
} satisfies Record<string, string>;
