// Failure drill load: a constant request rate through Nginx while load-tests/run-failure-drill.ps1 interrupts and
// restores services. The script itself injects nothing; it only produces steady traffic and records, per response,
// the drill_response sample (outcome class, Problem Details code, rate-limit headers present), which the runner
// writes to timeseries.csv.gz (-TimeSeries) for the per-second analysis.
//   RATE (requests/s, default 200), DURATION (default 6m), MAX_VUS (default 190, below Nginx's 200 connections per
//   address). FAIL_MODE (OPEN or CLOSED) and the other harness variables apply as usual.
import { setupTestData, teardownTestData, request, summary, TREND_STATS } from './lib/harness.js';
import { parseDuration } from './lib/durations.js';

const RATE = parseInt(__ENV.RATE || '200', 10);
const DURATION = __ENV.DURATION || '6m';
const MAX_VUS = parseInt(__ENV.MAX_VUS || '190', 10);

export const options = {
    summaryTrendStats: TREND_STATS,
    setupTimeout: '120s',
    teardownTimeout: '120s',
    scenarios: {
        load: {
            executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
            preAllocatedVUs: Math.min(MAX_VUS, 100), maxVUs: MAX_VUS,
        },
    },
};

export function setup() { return setupTestData('drill'); }
export default function (data) { request(data, null, { outcomes: true }); }
export function teardown(data) { teardownTestData(data); }
export function handleSummary(data) {
    return summary(data, 'drill', parseDuration(DURATION), { RATE, DURATION, MAX_VUS, TARGET_PATH: __ENV.TARGET_PATH || '/echo/load', METHOD: __ENV.METHOD || 'GET' });
}
