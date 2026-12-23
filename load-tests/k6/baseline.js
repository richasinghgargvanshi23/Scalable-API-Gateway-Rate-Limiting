// Baseline: a low, constant request rate, to measure latency without queueing.
//   RATE (requests/s, default 50), DURATION (default 2m), MAX_VUS (default 50)
import { setupTestData, teardownTestData, request, summary, TREND_STATS } from './lib/harness.js';
import { parseDuration } from './lib/durations.js';

const RATE = parseInt(__ENV.RATE || '50', 10);
const DURATION = __ENV.DURATION || '2m';
const MAX_VUS = parseInt(__ENV.MAX_VUS || '50', 10);

export const options = {
    summaryTrendStats: TREND_STATS,
    setupTimeout: '120s',
    teardownTimeout: '60s',
    scenarios: {
        load: {
            executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
            preAllocatedVUs: Math.min(MAX_VUS, Math.max(5, RATE)), maxVUs: MAX_VUS,
        },
    },
};

export function setup() { return setupTestData('baseline'); }
export default function (data) { request(data); }
export function teardown(data) { teardownTestData(data); }
export function handleSummary(data) {
    return summary(data, 'baseline', parseDuration(DURATION), { RATE, DURATION, MAX_VUS, TARGET_PATH: __ENV.TARGET_PATH || '/echo/load', METHOD: __ENV.METHOD || 'GET' });
}
