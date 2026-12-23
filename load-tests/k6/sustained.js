// Sustained: a constant request rate held for a long time (default 10 minutes), to show stability over time.
//   RATE (requests/s, default 200), DURATION (default 10m), MAX_VUS (default 190, below Nginx's 200 connections per address)
import { setupTestData, teardownTestData, request, summary, TREND_STATS } from './lib/harness.js';
import { parseDuration } from './lib/durations.js';

const RATE = parseInt(__ENV.RATE || '200', 10);
const DURATION = __ENV.DURATION || '10m';
const MAX_VUS = parseInt(__ENV.MAX_VUS || '190', 10);

export const options = {
    summaryTrendStats: TREND_STATS,
    setupTimeout: '120s',
    teardownTimeout: '60s',
    scenarios: {
        load: {
            executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
            preAllocatedVUs: Math.min(MAX_VUS, Math.max(10, Math.ceil(RATE / 10))), maxVUs: MAX_VUS,
        },
    },
};

export function setup() { return setupTestData('sustained'); }
export default function (data) { request(data); }
export function teardown(data) { teardownTestData(data); }
export function handleSummary(data) {
    return summary(data, 'sustained', parseDuration(DURATION), { RATE, DURATION, MAX_VUS, TARGET_PATH: __ENV.TARGET_PATH || '/echo/load', METHOD: __ENV.METHOD || 'GET' });
}
