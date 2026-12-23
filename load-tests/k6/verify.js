// Post-recovery functional verification (failure drills, scenario 5). One VU, one iteration, through Nginx, with its
// own test data (created and deleted by the harness). Checks authentication, routing, distributed rate limiting, key
// revocation, request logging and analytics after the drills; writes verify.json and verify.md (and summary.*) to
// RESULTS_DIR. Run it with a small policy, for example RL_BURST=20, RL_TOKENS=1, RL_PERIOD=60 (the runner's -K6Env).
// Nothing secret is written: neither the API key nor the admin token appears in any output.
import http from 'k6/http';
import { check as k6check, sleep } from 'k6';
import { setupTestData, teardownTestData, login, adminCall, problemCode } from './lib/harness.js';

const NGINX_URL = __ENV.NGINX_URL;
const RESULTS_DIR = __ENV.RESULTS_DIR || '/results/manual';
const BURST = parseInt(__ENV.RL_BURST || '20', 10);
const EXTRA = 6; // requests sent beyond the burst, which must all be refused with 429

export const options = {
    setupTimeout: '120s',
    teardownTimeout: '60s',
    scenarios: { verify: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '3m' } },
};

// handleSummary runs in its own context, so results travel through k6 checks: one iteration, so each check name
// (with its measured detail after " | ") appears exactly once with one pass or one fail.
function check(name, ok, detail) {
    const label = `${name} | ${detail === undefined ? '' : String(detail).replace(/\|/g, '/')}`;
    k6check(null, { [label]: () => !!ok });
}

function get(url, key) {
    const headers = key ? { 'X-API-Key': key } : {};
    return http.get(url, { headers, tags: { phase: 'verify' }, timeout: '10s' });
}

export function setup() { return setupTestData('verify'); }

export default function (data) {
    const base = `${NGINX_URL}${data.prefix}`;
    let loadKeyRequests = 0;

    // Authentication.
    const ok = get(`${base}/echo/verify/a`, data.apiKey); loadKeyRequests++;
    check('valid API key is accepted (200)', ok.status === 200, `HTTP ${ok.status}`);
    const none = get(`${base}/echo/verify/b`, null);
    check('request without an API key is refused (401)', none.status === 401, `HTTP ${none.status} ${problemCode(none) || ''}`);
    const wrong = get(`${base}/echo/verify/c`, 'not-a-real-api-key');
    check('unknown API key is refused (401)', wrong.status === 401, `HTTP ${wrong.status} ${problemCode(wrong) || ''}`);

    // Routing.
    let echoed = null;
    try { echoed = ok.json(); } catch (e) { echoed = null; }
    check('route strips the service prefix (backend sees /echo/verify/a)', echoed && echoed.path === '/echo/verify/a',
        echoed ? `backend path ${echoed.path}` : 'no JSON body');
    const forwardedKey = echoed && echoed.headers && Object.keys(echoed.headers).some((h) => h.toLowerCase() === 'x-api-key');
    check('API key header is not forwarded to the backend', echoed && !forwardedKey, forwardedKey ? 'forwarded' : 'not forwarded');
    // Sent with the load key, so it is stored for the load client too (outcome ROUTE_NOT_FOUND, no route).
    const unknown = get(`${NGINX_URL}/api/no-such-route-${Date.now()}/x`, data.apiKey); loadKeyRequests++;
    check('unknown route gives 404 ROUTE_NOT_FOUND', unknown.status === 404 && problemCode(unknown) === 'ROUTE_NOT_FOUND',
        `HTTP ${unknown.status} ${problemCode(unknown) || ''}`);

    // Distributed rate limiting: Nginx alternates between the gateways; the bucket is shared in Redis.
    const remaining = [];
    let allowed = 0;
    let refused = 0;
    let retryAfter = true;
    for (let i = 0; i < BURST - 1 + EXTRA; i++) {
        const r = get(`${base}/echo/verify/rl`, data.apiKey); loadKeyRequests++;
        if (r.status === 200) {
            allowed++;
            remaining.push(parseInt(r.headers['X-Ratelimit-Remaining'], 10));
        } else if (r.status === 429) {
            refused++;
            if (!r.headers['Retry-After']) retryAfter = false;
        }
    }
    check(`burst of ${BURST}: ${BURST - 1} more requests allowed after the first`, allowed === BURST - 1, `${allowed} allowed`);
    check(`the ${EXTRA} requests beyond the burst get 429`, refused === EXTRA, `${refused} refused`);
    check('429 responses carry Retry-After', refused > 0 && retryAfter, retryAfter ? 'present' : 'missing');
    const decreasing = remaining.every((v, i) => i === 0 || v === remaining[i - 1] - 1);
    check('X-RateLimit-Remaining falls by exactly 1 per request across both gateways (one shared bucket)',
        remaining.length > 0 && decreasing && remaining[remaining.length - 1] === 0, remaining.join(','));

    // Revocation reaches both gateways (event through Redis).
    const token = login();
    const keys = adminCall('GET', `/api/v1/clients/${data.clientId}/api-keys`, token);
    let list = [];
    try { list = keys.json(); } catch (e) { list = []; }
    if (list && list.content) list = list.content;
    const keyId = list && list.length ? list[0].id : null;
    const revoke = keyId ? adminCall('POST', `/api/v1/clients/${data.clientId}/api-keys/${keyId}/revoke`, token) : { status: 0 };
    check('API key revoked through the admin API', revoke.status === 200, `HTTP ${revoke.status}`);
    const started = Date.now();
    let consecutive = 0;
    let probes = 0;
    while (consecutive < 4 && Date.now() - started < 15000) {
        const r = get(`${base}/echo/verify/revoked`, data.apiKey);
        probes++;
        consecutive = r.status === 401 ? consecutive + 1 : 0;
        if (consecutive < 4) sleep(0.1);
    }
    check('revoked key refused (401) on both gateways within 15 s', consecutive >= 4,
        `${Date.now() - started} ms, ${probes} probes`);

    // Request logging and analytics: every request made with the load key before revocation is stored once.
    sleep(4); // writer flush interval is 1 s
    const fromIso = new Date(data.loadStartMs - 60000).toISOString();
    const stored = adminCall('GET', `/api/v1/analytics/requests?clientId=${data.clientId}&from=${fromIso}&size=1`, token);
    const storedCount = stored.status === 200 ? stored.json('totalElements') : -1;
    check(`request logs stored for the load client (${loadKeyRequests} requests sent)`, storedCount === loadKeyRequests,
        `HTTP ${stored.status}, ${storedCount} stored`);
    const svc = adminCall('GET', `/api/v1/analytics/services/${data.serviceId}?from=${fromIso}`, token);
    let summary = null;
    try { summary = svc.json('summary'); } catch (e) { summary = null; }
    check('service analytics count the 429s as rate limited', summary && summary.rateLimitedRequests === refused,
        summary ? `rateLimitedRequests ${summary.rateLimitedRequests}, totalRequests ${summary.totalRequests}` : `HTTP ${svc.status}`);
    check('service analytics report no rate-limit degradation after recovery', summary && summary.rateLimitDegradedRequests === 0,
        summary ? `rateLimitDegradedRequests ${summary.rateLimitDegradedRequests}` : `HTTP ${svc.status}`);
}

export function teardown(data) { teardownTestData(data); }

export function handleSummary(data) {
    const results = (data.root_group.checks || []).map((c) => {
        const [name, detail] = c.name.split(' | ');
        return { name, ok: c.fails === 0 && c.passes > 0, detail: detail || '' };
    });
    const passed = results.filter((r) => r.ok).length;
    const md = ['# Post-recovery verification', '', `${passed} of ${results.length} checks passed.`, '',
        '| Check | Result | Detail |', '|---|---|---|'];
    for (const r of results) md.push(`| ${r.name} | ${r.ok ? 'PASS' : 'FAIL'} | ${r.detail} |`);
    const text = md.join('\n') + '\n';
    return {
        [`${RESULTS_DIR}/verify.json`]: JSON.stringify({ passed, total: results.length, checks: results }, null, 2),
        [`${RESULTS_DIR}/summary.md`]: text,
        stdout: text,
    };
}
