/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */

/**
 * The name ci.yml's `run-name` gives a dispatch with `update-screenshots`,
 * which GitHub's API answers as the run's `display_title`: it keeps no inputs.
 * Such a run takes new baselines where the others compare with them, so its
 * gate passes whatever the pictures show.
 */
export const NEW_BASELINES_RUN = 'CI with new screenshot baselines';

/** Whether `run` took new screenshot baselines, so that it tested less than a full run. */
export const tookNewBaselines = run => run.display_title === NEW_BASELINES_RUN;
