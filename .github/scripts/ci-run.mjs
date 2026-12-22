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

/**
 * The name soak.yml, ga-e2e.yml and migration-rehearsal.yml give a dispatch
 * whose inputs are not their defaults, for the same reason: a shorter soak, or
 * one backend of two, leaves a case out.
 */
export const OWN_INPUTS_RUN = 'Run with inputs of its own';

/** Whether `run` tested all of what its workflow tests: only such a run counts for a release or as a nightly. */
export const testedInFull = run =>
  ![NEW_BASELINES_RUN, OWN_INPUTS_RUN].includes(run.display_title);
