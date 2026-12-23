// Spike: a base rate, a sudden jump to a much higher rate, and back, to show behaviour during and after the spike.
//   BASE_RATE (default 50), SPIKE_RATE (default 500), BASE_DURATION (default 1m, before and after),
//   SPIKE_DURATION (default 30s), RAMP (default 5s, the time to jump up or down), MAX_VUS (default 190)
import { setupTestData, teardownTestData, request, summary, stageThresholds, TREND_STATS } from './lib/harness.js';
import { parseDuration } from './lib/durations.js';

const BASE_RATE = parseInt(__ENV.BASE_RATE || '50', 10);
const SPIKE_RATE = parseInt(__ENV.SPIKE_RATE || '500', 10);
const BASE_DURATION = __ENV.BASE_DURATION || '1m';
const SPIKE_DURATION = __ENV.SPIKE_DURATION || '30s';
const RAMP = __ENV.RAMP || '5s';
const MAX_VUS = parseInt(__ENV.MAX_VUS || '190', 10);

const stages = [
    { target: BASE_RATE, duration: BASE_DURATION },
    { target: SPIKE_RATE, duration: RAMP },
    { target: SPIKE_RATE, duration: SPIKE_DURATION },
    { target: BASE_RATE, duration: RAMP },
    { target: BASE_RATE, duration: BASE_DURATION },
];
// Reporting stages, in the same order as the executor stages.
const phases = ['before', 'ramp-up', 'spike', 'ramp-down', 'after'].map((name, i) => ({
    name, seconds: parseDuration(stages[i].duration), targetRate: stages[i].target,
}));

export const options = {
    summaryTrendStats: TREND_STATS,
    setupTimeout: '120s',
    teardownTimeout: '60s',
    thresholds: stageThresholds(phases),
    scenarios: {
        load: {
            executor: 'ramping-arrival-rate', startRate: BASE_RATE, timeUnit: '1s', stages,
            // Pre-allocated so k6 does not create VUs during the jump (creating them late drops iterations).
            preAllocatedVUs: Math.min(MAX_VUS, 100), maxVUs: MAX_VUS,
        },
    },
};

export function setup() { return setupTestData('spike'); }
export default function (data) { request(data, phases); }
export function teardown(data) { teardownTestData(data); }
export function handleSummary(data) {
    const seconds = stages.reduce((sum, s) => sum + parseDuration(s.duration), 0);
    return summary(data, 'spike', seconds, { BASE_RATE, SPIKE_RATE, BASE_DURATION, SPIKE_DURATION, RAMP, MAX_VUS, TARGET_PATH: __ENV.TARGET_PATH || '/echo/load', METHOD: __ENV.METHOD || 'GET' }, phases);
}
