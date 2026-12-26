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
 * What is said of an answer in groups whose source leaves those of few records
 * out (`analysis.hidesGroups` of its descriptor), by every tool that gives
 * one (internal): unsaid, the assistant would tell of a month missing from the
 * rows as one without records.
 */
export const GROUPS_HIDDEN =
  'The source leaves out groups with too few records: a group missing from the answer may have records, and totals may count them. Say that such a group is not known; never report it as 0 or as having none.';
