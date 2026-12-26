import { fileURLToPath } from 'node:url';
import { syncSamples } from '../../../.github/scripts/docs-samples.mjs';

const REPO_ROOT = fileURLToPath(new URL('../../..', import.meta.url));

/**
 * Resolves `<!-- sample: <path>[#<selector>] -->` blocks from their repository
 * source files during the VitePress build, so a change to a frozen sample
 * immediately updates the built page without maintaining a second copy.
 */
export function liveSamples(md, root = REPO_ROOT) {
    md.core.ruler.before('block', 'wow-live-samples', state => {
        if (state.src.includes('<!-- sample:')) {
            state.src = syncSamples(state.src, root);
        }
    });
}
