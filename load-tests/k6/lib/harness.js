// Shared load-test harness (Phase 12). Imported by baseline.js, sustained.js, spike.js, stress.js and (failure
// drills) drill.js and verify.js.
//
// setup():    logs in to admin-service as the bootstrap administrator (credentials read from the Compose secret files
//             inside this container) and, in this order:
//             1. creates a uniquely named backend service; the load client with its API key and access grant; and a
//                separate probe client with its own key and grant;
//             2. waits until BOTH gateways route the service, probing with the probe client's key only;
//             3. only then creates the load client's rate-limit policy, followed by a sentinel policy for the probe
//                client, and waits until both gateways apply the sentinel (seen in X-RateLimit-Limit).
//             The load client's key is never used during setup, so its buckets are untouched when the load starts.
//             A policy's bucket is keyed by the policy's id, so the new policy starts with a full bucket. Gateways load
//             all policies as one snapshot and never replace a snapshot with an older one, so a gateway that applies
//             the sentinel (created after the load policy) has also applied the load policy.
// teardown(): deletes both clients (their keys, grants and policies are deleted with them) and the service.
// request():  one API request through Nginx, recorded in the load_* metrics below.
// summary():  writes summary.json and summary.md to RESULTS_DIR. It never writes setup data (API key, admin token).
//
// Configuration (environment variables, all optional):
//   TARGET_PATH   path behind the service prefix (default /echo/load); for example /delay/20 or /status/200
//   METHOD        GET (default) or POST (POST sends a 256-byte JSON body)
//   RL_BURST, RL_TOKENS, RL_PERIOD   the test client's policy (default 100000 / 100000 per 1 s, i.e. effectively
//                 unlimited for these tests; within RateLimitBounds). RL_POLICY=none creates no policy, so the
//                 gateway's default policy (100 per minute) applies.
//   FAIL_MODE     OPEN (default) or CLOSED, the service's rate-limit fail mode
//   RESPONSE_TIMEOUT_MS  the service's backend response timeout (default 5000)

import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const NGINX_URL = __ENV.NGINX_URL;
const ADMIN_URL = __ENV.ADMIN_URL;
const GATEWAY_URLS = (__ENV.GATEWAY_URLS || '').split(',').filter((u) => u);
const BACKEND_TARGET_URI = __ENV.BACKEND_TARGET_URI;
const RESULTS_DIR = __ENV.RESULTS_DIR || '/results/manual';
const TARGET_PATH = __ENV.TARGET_PATH || '/echo/load';
const METHOD = (__ENV.METHOD || 'GET').toUpperCase();

// Read in the init context from the mounted Compose secrets; never logged or returned.
const ADMIN_USERNAME = open('/run/secrets/BOOTSTRAP_ADMIN_USERNAME').trim();
const ADMIN_PASSWORD = open('/run/secrets/BOOTSTRAP_ADMIN_PASSWORD').trim();

// Load-phase metrics only (setup and teardown requests are not counted here).
const loadLatency = new Trend('load_latency', true);
const loadRequests = new Counter('load_requests');
const loadNon2xx = new Rate('load_non_2xx');
// Unexpected: no response at all, any 5xx except the gateway's intentional per-route concurrency limit
// (503 with Problem Details code UPSTREAM_CONCURRENCY_LIMIT). Every other 503 (UPSTREAM_UNAVAILABLE,
// RATE_LIMIT_UNAVAILABLE, AUTH_UNAVAILABLE, a backend's own 503, ...) counts as a genuine failure.
const loadUnexpected = new Rate('load_unexpected_errors');
const status2xx = new Counter('load_status_2xx');
const status429 = new Counter('load_status_429');
const status503Concurrency = new Counter('load_status_503_concurrency_limit');
const status503Other = new Counter('load_status_503_other');
const status5xxOther = new Counter('load_status_5xx_other');
const status4xxOther = new Counter('load_status_4xx_other');
const statusNone = new Counter('load_status_none');
// X-RateLimit-Remaining of load responses: its maximum is limit - 1 when the load started with a full bucket.
const rlRemaining = new Trend('load_ratelimit_remaining');
const rlLimit = new Trend('load_ratelimit_limit');
// Failure drills only (request(..., { outcomes: true })): one sample per response, tagged with its outcome class, the
// Problem Details code and whether rate-limit headers were present, so a time series (k6 --out csv) shows what
// clients saw second by second. Off by default: the other scenarios do not emit it.
const responseOutcome = new Trend('drill_response', true);

export const CONCURRENCY_LIMIT_CODE = 'UPSTREAM_CONCURRENCY_LIMIT';

export const TREND_STATS = ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'];

const BODY = JSON.stringify({ payload: 'x'.repeat(230) });

function requireEnv() {
    for (const [name, value] of Object.entries({ NGINX_URL, ADMIN_URL, BACKEND_TARGET_URI })) {
        if (!value) throw new Error(`${name} is not set (run through load-tests/run-load-test.ps1)`);
    }
    if (GATEWAY_URLS.length === 0) throw new Error('GATEWAY_URLS is not set');
}

export function adminCall(method, path, token, body) {
    const params = { headers: { 'Content-Type': 'application/json' }, tags: { phase: 'setup' }, timeout: '15s' };
    if (token) params.headers.Authorization = `Bearer ${token}`;
    return http.request(method, `${ADMIN_URL}${path}`, body === undefined ? null : JSON.stringify(body), params);
}

function expectStatus(response, allowed, what, showDetail = true) {
    if (!allowed.includes(response.status)) {
        // The Problem Details "detail" text explains a refusal. It is never shown for key creation, whose response
        // body contains the key.
        let detail = '';
        if (showDetail) {
            try { detail = `: ${response.json('detail') || ''}`; } catch (e) { detail = ''; }
        }
        throw new Error(`${what} failed with HTTP ${response.status}${detail}`);
    }
    return response;
}

export function login() {
    const response = expectStatus(adminCall('POST', '/api/v1/auth/login', null,
        { username: ADMIN_USERNAME, password: ADMIN_PASSWORD }), [200], 'admin login');
    return response.json('accessToken');
}

function randomSuffix() {
    const alphabet = 'abcdefghijklmnopqrstuvwxyz0123456789';
    let suffix = '';
    for (let i = 0; i < 8; i++) suffix += alphabet[Math.floor(Math.random() * alphabet.length)];
    return suffix;
}

export function setupTestData(label) {
    requireEnv();
    const token = login();
    const suffix = `${label}-${randomSuffix()}`;
    const routeId = `load-${suffix}`;
    const prefix = `/api/load-${suffix}`;
    const created = { serviceId: null, clientId: null, probeClientId: null };
    const counter = { requests: 0 };
    try {
        created.serviceId = expectStatus(adminCall('POST', '/api/v1/backend-services', token, {
            name: `load test ${suffix}`, routeId, pathPrefix: prefix, targetUri: BACKEND_TARGET_URI,
            stripPrefix: 2, connectTimeoutMs: 2000,
            responseTimeoutMs: parseInt(__ENV.RESPONSE_TIMEOUT_MS || '5000', 10),
            retryEnabled: false, rateLimitFailMode: __ENV.FAIL_MODE || 'OPEN', enabled: true,
        }), [201], 'create backend service').json('id');
        const load = createClient(token, `load test ${suffix}`, 'Phase 12 load-test client', created.serviceId,
            created, 'clientId');
        const probe = createClient(token, `load probe ${suffix}`, 'Phase 12 load-test setup probe', created.serviceId,
            created, 'probeClientId');

        // 2. Routing first, with the probe client only.
        const defaultLimit = awaitRouted(prefix, probe.apiKey, counter);

        // 3. Policies only after routing works.
        let policy = 'none (gateway default policy applies)';
        if ((__ENV.RL_POLICY || '').toLowerCase() !== 'none') {
            const limits = {
                burstCapacity: parseInt(__ENV.RL_BURST || '100000', 10),
                replenishTokens: parseInt(__ENV.RL_TOKENS || '100000', 10),
                replenishPeriodSeconds: parseInt(__ENV.RL_PERIOD || '1', 10),
            };
            expectStatus(adminCall('POST', '/api/v1/rate-limits', token,
                Object.assign({ clientId: created.clientId, serviceId: created.serviceId }, limits)),
                [201], 'create rate-limit policy');
            // Sentinel: a capacity that differs from the probe client's current limit, so applying it is visible.
            const sentinel = [997, 998, 999].find((v) => v !== defaultLimit && v !== limits.burstCapacity);
            expectStatus(adminCall('POST', '/api/v1/rate-limits', token, {
                clientId: created.probeClientId, serviceId: created.serviceId,
                burstCapacity: sentinel, replenishTokens: sentinel, replenishPeriodSeconds: 1,
            }), [201], 'create sentinel rate-limit policy');
            awaitPolicyApplied(prefix, probe.apiKey, sentinel, counter);
            policy = `${limits.burstCapacity} burst, ${limits.replenishTokens} per ${limits.replenishPeriodSeconds} s`;
        }
        console.log(`[setup] route ${routeId} ready on ${GATEWAY_URLS.length} gateways; policy: ${policy}; `
            + `${counter.requests} setup requests, all with the probe client`);
        return {
            prefix, apiKey: load.apiKey, routeId, serviceId: created.serviceId, clientId: created.clientId,
            probeClientId: created.probeClientId, policy, setupGatewayRequests: counter.requests, loadStartMs: Date.now(),
        };
    } catch (error) {
        deleteTestData(token, created);
        throw error;
    }
}

// A client with one API key and an access grant to the service. The key is never printed.
// The client's id is stored in created[field] as soon as the client exists, before the key and the grant are
// requested, so the caller's cleanup deletes the client (with whatever key or grant it got) if a later step fails.
function createClient(token, name, description, serviceId, created, field) {
    const clientId = expectStatus(adminCall('POST', '/api/v1/clients', token, { name, description }),
        [201], 'create client').json('id');
    created[field] = clientId;
    const apiKey = expectStatus(adminCall('POST', `/api/v1/clients/${clientId}/api-keys`, token,
        { name: 'load test key' }), [201], 'create API key', false).json('apiKey');
    expectStatus(adminCall('POST', `/api/v1/clients/${clientId}/access`, token, { serviceId }),
        [200, 201], 'grant access');
    return { clientId, apiKey };
}

function probeGet(gateway, prefix, apiKey, counter) {
    counter.requests++;
    return http.get(`${gateway}${prefix}/echo/ready`,
        { headers: { 'X-API-Key': apiKey }, tags: { phase: 'setup' }, timeout: '5s' });
}

// Waits until every gateway applies the sentinel policy: X-RateLimit-Limit equals its capacity.
function awaitPolicyApplied(prefix, apiKey, sentinel, counter) {
    const deadline = Date.now() + 90000;
    for (const gateway of GATEWAY_URLS) {
        for (;;) {
            const response = probeGet(gateway, prefix, apiKey, counter);
            if (response.status === 200 && response.headers['X-Ratelimit-Limit'] === String(sentinel)) break;
            if (Date.now() > deadline) {
                throw new Error(`rate-limit policies not applied on ${gateway} (last HTTP ${response.status})`);
            }
            sleep(0.2);
        }
    }
}

// Waits until every gateway (directly, bypassing Nginx) routes the new service: 3 consecutive 200s each.
// Returns the X-RateLimit-Limit the probe client saw (the default policy's capacity), or null without one.
function awaitRouted(prefix, apiKey, counter) {
    const deadline = Date.now() + 60000;
    let limit = null;
    for (const gateway of GATEWAY_URLS) {
        let ok = 0;
        while (ok < 3) {
            const response = probeGet(gateway, prefix, apiKey, counter);
            ok = response.status === 200 ? ok + 1 : 0;
            if (response.status === 200 && response.headers['X-Ratelimit-Limit']) {
                limit = parseInt(response.headers['X-Ratelimit-Limit'], 10);
            }
            if (ok < 3) {
                if (Date.now() > deadline) throw new Error(`route not ready on ${gateway} (last HTTP ${response.status})`);
                sleep(0.2);
            }
        }
    }
    return limit;
}

function deleteTestData(token, ids) {
    if (ids.clientId) adminCall('DELETE', `/api/v1/clients/${ids.clientId}`, token);
    if (ids.probeClientId) adminCall('DELETE', `/api/v1/clients/${ids.probeClientId}`, token);
    if (ids.serviceId) adminCall('DELETE', `/api/v1/backend-services/${ids.serviceId}`, token);
}

export function teardownTestData(data) {
    if (!data) return;
    const token = login();
    const client = data.clientId ? adminCall('DELETE', `/api/v1/clients/${data.clientId}`, token).status : 'n/a';
    const probe = data.probeClientId ? adminCall('DELETE', `/api/v1/clients/${data.probeClientId}`, token).status : 'n/a';
    const service = data.serviceId ? adminCall('DELETE', `/api/v1/backend-services/${data.serviceId}`, token).status : 'n/a';
    console.log(`[teardown] deleted test client (HTTP ${client}), probe client (HTTP ${probe}) and service (HTTP ${service})`);
}

// stages: optional list of { name, seconds } in load order. Each request is then tagged with the stage it falls in
// (by time since setup finished), and summary() reports every stage separately.
// options.outcomes: also record the drill_response sample described above.
export function request(data, stages, options) {
    const tags = stages ? { stage: stageAt(stages, Date.now() - data.loadStartMs) } : undefined;
    const params = { headers: { 'X-API-Key': data.apiKey }, tags: Object.assign({ phase: 'load' }, tags), timeout: '30s' };
    const url = `${NGINX_URL}${data.prefix}${TARGET_PATH}`;
    let response;
    if (METHOD === 'POST') {
        params.headers['Content-Type'] = 'application/json';
        response = http.post(url, BODY, params);
    } else {
        response = http.get(url, params);
    }
    const status = response.status;
    loadRequests.add(1, tags);
    if (status > 0) loadLatency.add(response.timings.duration, tags);
    loadNon2xx.add(status < 200 || status >= 300, tags);
    const concurrencyLimited = status === 503 && problemCode(response) === CONCURRENCY_LIMIT_CODE;
    loadUnexpected.add(status === 0 || (status >= 500 && !concurrencyLimited), tags);
    const remaining = response.headers['X-Ratelimit-Remaining'];
    if (remaining !== undefined) {
        rlRemaining.add(parseInt(remaining, 10));
        rlLimit.add(parseInt(response.headers['X-Ratelimit-Limit'], 10));
    }
    if (options && options.outcomes) {
        const code = status >= 400 ? (problemCode(response) || '-') : '-';
        responseOutcome.add(response.timings.duration, {
            outcome: outcomeClass(status, concurrencyLimited), code, rl: remaining === undefined ? 'n' : 'y',
        });
    }
    if (status >= 200 && status < 300) status2xx.add(1);
    else if (status === 429) status429.add(1);
    else if (concurrencyLimited) status503Concurrency.add(1);
    else if (status === 503) status503Other.add(1);
    else if (status >= 500) status5xxOther.add(1);
    else if (status >= 400) status4xxOther.add(1);
    else if (status === 0) statusNone.add(1);
}

function outcomeClass(status, concurrencyLimited) {
    if (status === 0) return 'none';
    if (status >= 200 && status < 300) return '2xx';
    if (status === 429) return '429';
    if (concurrencyLimited) return '503_concurrency_limit';
    if (status === 503) return '503_other';
    if (status >= 500) return '5xx_other';
    if (status >= 400) return '4xx_other';
    return 'other';
}

function stageAt(stages, elapsedMs) {
    let end = 0;
    for (const stage of stages) {
        end += stage.seconds * 1000;
        if (elapsedMs < end) return stage.name;
    }
    return stages[stages.length - 1].name;
}

// Thresholds that always pass; they only make k6 keep per-stage values (submetrics) for summary().
export function stageThresholds(stages) {
    const thresholds = {};
    for (const { name } of stages) {
        thresholds[`load_latency{stage:${name}}`] = ['max>=0'];
        thresholds[`load_requests{stage:${name}}`] = ['count>=0'];
        thresholds[`load_non_2xx{stage:${name}}`] = ['rate>=0'];
        thresholds[`load_unexpected_errors{stage:${name}}`] = ['rate>=0'];
    }
    return thresholds;
}

// The Problem Details "code" of a gateway error response, or null (no JSON body, for example a backend's own error).
export function problemCode(response) {
    const type = response.headers['Content-Type'] || '';
    if (!type.includes('json')) return null;
    try { return response.json('code') || null; } catch (e) { return null; }
}

function metric(data, name, field) {
    const m = data.metrics[name];
    return m && m.values && m.values[field] !== undefined ? m.values[field] : 0;
}

function ms(value) {
    return Math.round(value * 100) / 100;
}

// loadSeconds: the length of the load phase (the scenario's stages), used for the request rate.
// For a run stopped early, the time since setup finished (setup data holds only its timestamp here; the rest of the
// setup data, including the API key, is never written).
export function elapsedLoadSeconds(data, plannedSeconds) {
    const start = data.setup_data && data.setup_data.loadStartMs;
    return start ? Math.min(plannedSeconds, (Date.now() - start) / 1000) : plannedSeconds;
}

export function summary(data, scenarioName, loadSeconds, scenarioParameters, stages) {
    const parameters = Object.assign({}, scenarioParameters, {
        RL_POLICY: (__ENV.RL_POLICY || '').toLowerCase() === 'none' ? 'none' : 'per-client',
        RL_BURST: __ENV.RL_BURST || '100000', RL_TOKENS: __ENV.RL_TOKENS || '100000', RL_PERIOD: __ENV.RL_PERIOD || '1',
        FAIL_MODE: __ENV.FAIL_MODE || 'OPEN', RESPONSE_TIMEOUT_MS: __ENV.RESPONSE_TIMEOUT_MS || '5000',
    });
    const requests = metric(data, 'load_requests', 'count');
    const result = {
        scenario: scenarioName,
        k6Version: '2.4.0',
        finishedAt: new Date().toISOString(),
        parameters,
        loadPhaseSeconds: Math.round(loadSeconds * 10) / 10,
        requests,
        requestsPerSecond: loadSeconds > 0 ? Math.round((requests / loadSeconds) * 10) / 10 : 0,
        droppedIterations: metric(data, 'dropped_iterations', 'count'),
        maxVUs: metric(data, 'vus_max', 'max'),
        latencyMs: {
            avg: ms(metric(data, 'load_latency', 'avg')),
            min: ms(metric(data, 'load_latency', 'min')),
            p50: ms(metric(data, 'load_latency', 'med')),
            p90: ms(metric(data, 'load_latency', 'p(90)')),
            p95: ms(metric(data, 'load_latency', 'p(95)')),
            p99: ms(metric(data, 'load_latency', 'p(99)')),
            max: ms(metric(data, 'load_latency', 'max')),
        },
        nonSuccessRate: metric(data, 'load_non_2xx', 'rate'),
        unexpectedErrorRate: metric(data, 'load_unexpected_errors', 'rate'),
        setupGatewayRequests: (data.setup_data && data.setup_data.setupGatewayRequests) || 0,
        rateLimitHeaders: {
            limitMax: metric(data, 'load_ratelimit_limit', 'max'),
            remainingMax: metric(data, 'load_ratelimit_remaining', 'max'),
        },
        statusCounts: {
            '2xx': metric(data, 'load_status_2xx', 'count'),
            '429': metric(data, 'load_status_429', 'count'),
            '503_concurrency_limit': metric(data, 'load_status_503_concurrency_limit', 'count'),
            '503_other': metric(data, 'load_status_503_other', 'count'),
            '5xx_other': metric(data, 'load_status_5xx_other', 'count'),
            '4xx_other': metric(data, 'load_status_4xx_other', 'count'),
            no_response: metric(data, 'load_status_none', 'count'),
        },
        thresholdsFailed: Object.entries(data.metrics)
            .filter(([, m]) => m.thresholds && Object.values(m.thresholds).some((t) => !t.ok))
            .map(([name]) => name),
        stages: (stages || []).map((stage) => {
            const key = (name) => `${name}{stage:${stage.name}}`;
            const count = metric(data, key('load_requests'), 'count');
            return {
                name: stage.name, seconds: stage.seconds, targetRate: stage.targetRate, requests: count,
                requestsPerSecond: Math.round((count / stage.seconds) * 10) / 10,
                p50: ms(metric(data, key('load_latency'), 'med')), p95: ms(metric(data, key('load_latency'), 'p(95)')),
                p99: ms(metric(data, key('load_latency'), 'p(99)')), max: ms(metric(data, key('load_latency'), 'max')),
                nonSuccessRate: metric(data, key('load_non_2xx'), 'rate'),
                unexpectedErrorRate: metric(data, key('load_unexpected_errors'), 'rate'),
            };
        }).filter((stage) => stage.requests > 0),
    };
    const l = result.latencyMs;
    const s = result.statusCounts;
    const md = [
        `# Load test: ${scenarioName}`,
        '',
        `Finished ${result.finishedAt} (k6 2.4.0). Parameters: \`${JSON.stringify(parameters)}\``,
        '',
        '| Metric | Value |',
        '|---|---|',
        `| Requests (load phase) | ${requests} |`,
        `| Requests per second (over ${result.loadPhaseSeconds} s) | ${result.requestsPerSecond} |`,
        `| Dropped iterations (generator could not keep up) | ${result.droppedIterations} |`,
        `| Max VUs | ${result.maxVUs} |`,
        `| Latency p50 / p90 / p95 / p99 (ms) | ${l.p50} / ${l.p90} / ${l.p95} / ${l.p99} |`,
        `| Latency avg / min / max (ms) | ${l.avg} / ${l.min} / ${l.max} |`,
        `| Non-2xx rate | ${(result.nonSuccessRate * 100).toFixed(3)} % |`,
        `| Unexpected error rate (no response, or any 5xx except 503 ${CONCURRENCY_LIMIT_CODE}) | ${(result.unexpectedErrorRate * 100).toFixed(3)} % |`,
        `| Status 2xx / 429 / 503 concurrency limit / other 503 / other 5xx / other 4xx / none | ${s['2xx']} / ${s['429']} / ${s['503_concurrency_limit']} / ${s['503_other']} / ${s['5xx_other']} / ${s['4xx_other']} / ${s.no_response} |`,
        `| X-RateLimit max Remaining / max Limit (fresh bucket: Remaining = Limit - 1) | ${result.rateLimitHeaders.remainingMax} / ${result.rateLimitHeaders.limitMax} |`,
        `| Thresholds failed | ${result.thresholdsFailed.length ? result.thresholdsFailed.join(', ') : 'none'} |`,
        '',
    ];
    if (result.stages.length) {
        md.push('## Per stage', '', '| Stage | Target rps | Seconds | Requests | Achieved rps | p50 | p95 | p99 | max (ms) | Non-2xx | Unexpected |',
            '|---|---|---|---|---|---|---|---|---|---|---|');
        for (const st of result.stages) {
            md.push(`| ${st.name} | ${st.targetRate === undefined ? '' : st.targetRate} | ${st.seconds} | ${st.requests} | ${st.requestsPerSecond} | ${st.p50} | ${st.p95} | ${st.p99} | ${st.max} | ${(st.nonSuccessRate * 100).toFixed(2)} % | ${(st.unexpectedErrorRate * 100).toFixed(2)} % |`);
        }
        md.push('');
    }
    const text = md.join('\n');
    return {
        [`${RESULTS_DIR}/summary.json`]: JSON.stringify(result, null, 2),
        [`${RESULTS_DIR}/summary.md`]: text,
        stdout: text + '\n',
    };
}
