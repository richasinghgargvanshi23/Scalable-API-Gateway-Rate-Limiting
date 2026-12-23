// Stress: the request rate rises step by step until the system (or the load generator) cannot keep up, to find the
// breaking point and which limit is reached first. The test stops early once more than ABORT_ERROR_RATE of the
// requests fail unexpectedly (no response, or any 5xx except 503 UPSTREAM_CONCURRENCY_LIMIT), measured after the first step.
//   START_RATE (default 100), STEP_RATE (default 100), STEPS (default 8), STEP_DURATION (default 1m),
//   MAX_VUS (default 190), ABORT_ERROR_RATE (default 0.10)
import { setupTestData, teardownTestData, request, summary, elapsedLoadSeconds, stageThresholds, TREND_STATS } from './lib/harness.js';
import { parseDuration } from './lib/durations.js';

const START_RATE = parseInt(__ENV.START_RATE || '100', 10);
const STEP_RATE = parseInt(__ENV.STEP_RATE || '100', 10);
const STEPS = parseInt(__ENV.STEPS || '8', 10);
const STEP_DURATION = __ENV.STEP_DURATION || '1m';
const MAX_VUS = parseInt(__ENV.MAX_VUS || '190', 10);
const ABORT_ERROR_RATE = parseFloat(__ENV.ABORT_ERROR_RATE || '0.10');

const stages = [];
const steps = []; // one reporting stage per step: its 5 s ramp plus its hold
for (let i = 0; i < STEPS; i++) {
    const target = START_RATE + i * STEP_RATE;
    stages.push({ target, duration: '5s' });
    stages.push({ target, duration: STEP_DURATION });
    steps.push({ name: `step${i + 1}-${target}rps`, targetRate: target, seconds: 5 + parseDuration(STEP_DURATION) });
}

export const options = {
    summaryTrendStats: TREND_STATS,
    setupTimeout: '120s',
    teardownTimeout: '60s',
    thresholds: Object.assign({
        load_unexpected_errors: [{ threshold: `rate<${ABORT_ERROR_RATE}`, abortOnFail: true, delayAbortEval: STEP_DURATION }],
    }, stageThresholds(steps)),
    scenarios: {
        load: {
            executor: 'ramping-arrival-rate', startRate: START_RATE, timeUnit: '1s', stages,
            // Pre-allocated so k6 does not create VUs while the rate rises (creating them late drops iterations).
            preAllocatedVUs: Math.min(MAX_VUS, 100), maxVUs: MAX_VUS,
        },
    },
};

export function setup() { return setupTestData('stress'); }
export default function (data) { request(data, steps); }
export function teardown(data) { teardownTestData(data); }
export function handleSummary(data) {
    const planned = stages.reduce((sum, s) => sum + parseDuration(s.duration), 0);
    // If the run was aborted, the load phase was shorter than planned.
    return summary(data, 'stress', elapsedLoadSeconds(data, planned), { START_RATE, STEP_RATE, STEPS, STEP_DURATION, MAX_VUS, ABORT_ERROR_RATE, TARGET_PATH: __ENV.TARGET_PATH || '/echo/load', METHOD: __ENV.METHOD || 'GET' }, steps);
}
