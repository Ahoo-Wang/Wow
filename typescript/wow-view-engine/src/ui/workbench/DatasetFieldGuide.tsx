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

import { ArrowRightIcon } from 'lucide-react';
import type { DataViewDefinition } from '../../model/index.js';
import type { DatasetResource } from '../../runtime/datasetResources.js';
import { Badge } from '../components/badge.js';
import { Button } from '../components/button.js';
import {
  Dialog,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '../components/dialog.js';
import { Separator } from '../components/separator.js';
import { DatasetAccessStrip } from '../kit/DatasetAccessStrip.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { DialogContent } from '../kit/popups.js';
import { datasetDisplayTitle } from './DatasetSwitcher.js';

export interface DatasetFieldGuideProps {
  dataset: DatasetResource | null;
  definition?: DataViewDefinition;
  onOpenChange(open: boolean): void;
  onExplore?(datasetId: string): void;
}

/**
 * Plain-language field and metric glossary dialog for a dataset, aligned with
 * the Data Plaza field guide drawer.
 */
export function DatasetFieldGuide({
  dataset,
  definition,
  onOpenChange,
  onExplore,
}: DatasetFieldGuideProps) {
  const messages = useViewMessages();
  if (!dataset) return null;

  const title = datasetDisplayTitle(dataset, messages.say, definition);
  const description = dataset.entry.description?.trim();
  const metrics = definition?.metrics ?? [];
  const fields = definition?.fields ?? [];
  const fieldGroupByName = new Map<string, string>();
  for (const group of definition?.fieldGroups ?? []) {
    const label = messages.say(group.label);
    for (const fieldName of group.fields) {
      fieldGroupByName.set(fieldName, label);
    }
  }
  const maskedFields = new Set<string>([
    ...(definition?.access?.maskedColumns ?? []),
    ...(definition?.access?.joinMasks?.flatMap(entry => entry.columns) ?? []),
  ]);

  return (
    <Dialog open onOpenChange={onOpenChange}>
      <DialogContent
        data-slot="dataset-field-guide"
        className="fve:flex fve:max-h-[85vh] fve:flex-col fve:sm:max-w-lg"
      >
        <DialogHeader>
          <DialogTitle>
            {messages.label('label.dataset.plaza.guide-title', { title })}
          </DialogTitle>
          {description && <DialogDescription>{description}</DialogDescription>}
        </DialogHeader>

        <div className="fve:relative fve:flex fve:min-h-0 fve:flex-1 fve:flex-col fve:gap-4 fve:overflow-y-auto fve:pr-1">
          {definition?.access && (
            <DatasetAccessStrip
              access={definition.access}
              fields={definition.fields}
            />
          )}

          {metrics.length > 0 && (
            <div className="fve:flex fve:flex-col fve:gap-2">
              <span className="fve:text-xs fve:font-medium fve:text-muted-foreground">
                {messages.label('label.dataset.plaza.metrics')}
              </span>
              <div className="fve:flex fve:flex-wrap fve:gap-1.5">
                {metrics.map(metric => (
                  <Badge
                    key={metric.name}
                    variant="secondary"
                    title={metric.description}
                  >
                    {messages.say(metric.title ?? metric.name)}
                  </Badge>
                ))}
              </div>
            </div>
          )}

          {fields.length > 0 && (
            <>
              <Separator />
              <div className="fve:flex fve:flex-col fve:gap-2">
                <span className="fve:text-xs fve:font-medium fve:text-muted-foreground">
                  {messages.label('label.dataset.plaza.guide-fields')}
                </span>
                <div className="fve:flex fve:flex-col fve:divide-y fve:rounded-lg fve:border">
                  {fields.map(field => {
                    const groupName = fieldGroupByName.get(field.name);
                    const isMasked = maskedFields.has(field.name);
                    return (
                      <div
                        key={field.name}
                        className="fve:flex fve:items-start fve:justify-between fve:gap-3 fve:px-3 fve:py-2"
                      >
                        <div className="fve:flex fve:min-w-0 fve:flex-1 fve:flex-col fve:gap-0.5">
                          <span className="fve:truncate fve:text-sm fve:font-medium">
                            {messages.say(field.label)}
                          </span>
                          {field.description && (
                            <span className="fve:text-xs fve:text-muted-foreground">
                              {messages.say(field.description)}
                            </span>
                          )}
                        </div>
                        {(isMasked || groupName) && (
                          <div className="fve:flex fve:shrink-0 fve:items-center fve:gap-1.5">
                            {isMasked && (
                              <Badge variant="secondary">
                                {messages.label('label.dataset.plaza.masked')}
                              </Badge>
                            )}
                            {groupName && (
                              <Badge variant="outline">{groupName}</Badge>
                            )}
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              </div>
            </>
          )}
        </div>

        {onExplore && (
          <DialogFooter>
            <Button
              type="button"
              onClick={() => {
                onOpenChange(false);
                onExplore(dataset.id);
              }}
            >
              {messages.label('label.dataset.plaza.guide-open')}
              <ArrowRightIcon data-icon="inline-end" aria-hidden="true" />
            </Button>
          </DialogFooter>
        )}
      </DialogContent>
    </Dialog>
  );
}
