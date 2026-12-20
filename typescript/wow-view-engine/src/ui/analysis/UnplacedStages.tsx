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

import { PlusIcon } from 'lucide-react';
import { IconButton } from '../kit/IconButton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { OptionsSection } from './optionControls.js';

/**
 * The values of a funnel's stage dimension its order does not name: the
 * funnel draws the order and nothing else, so these are listed apart, as
 * not drawn, each with a way to add it after the last stage (#9955).
 * Nothing while every value is placed.
 */
export function UnplacedStages({
  values,
  name: nameOf,
  onAdd,
}: {
  values: readonly string[];
  name(value: string): string;
  onAdd(value: string): void;
}) {
  const messages = useViewMessages();
  if (values.length === 0) return null;
  const names = values.map(value => ({ value, name: nameOf(value) }));
  return (
    <OptionsSection
      name="unplaced-stages"
      title={messages.label('label.chart.stages-unplaced')}
    >
      <ul className="fve:flex fve:flex-col fve:gap-1">
        {names.map(({ value, name }) => (
          <li
            key={value}
            data-slot="unplaced-stage"
            data-stage={value}
            className="fve:flex fve:items-center fve:gap-2"
          >
            <span
              className="fve:truncate fve:text-muted-foreground"
              title={name}
            >
              {name}
            </span>
            <IconButton
              label={messages.label('label.chart.add-stage', { name })}
              variant="ghost"
              size="icon-xs"
              className="fve:ml-auto"
              onClick={() => onAdd(value)}
            >
              <PlusIcon />
            </IconButton>
          </li>
        ))}
      </ul>
    </OptionsSection>
  );
}
