// Load on the external APIs of the 3 services through the entry of the cluster, for the SLO check (k8s/slo.py):
// queries at a constant rate, and SFO sagas at the same time. Each saga is on its own day, so all should succeed.
import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';

const EDGE = __ENV.EDGE_URL || 'https://localhost';
const DURATION = __ENV.DURATION || '60s';
const FIRST_DAY = Number(__ENV.FIRST_DAY || 1500) + Math.floor(Math.random() * 9000);   // slo.py: the warm-up uses other days

export const options = {
    insecureSkipTLSVerify: true,   // the dev CA isn't in the k6 image; Newman checks the certificates
    scenarios: {
        queries: { executor: 'constant-arrival-rate', exec: 'query', rate: Number(__ENV.RATE || 30), duration: DURATION,
                   preAllocatedVUs: 20, maxVUs: 100 },
        sagas: { executor: 'constant-arrival-rate', exec: 'saga', rate: Number(__ENV.SAGAS || 2), duration: DURATION,
                 preAllocatedVUs: 5, maxVUs: 30 },
    },
    summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

const QUERIES = [
    '/api/v3/flight-operations?aircraft=CS-TPA',
    '/api/aircraft-utilization',
    '/api/v3/aircraft/CS-TPA',
    '/api/v3/aircraft/CS-TPA/state',
    '/api/airports/OPO',
    '/api/flight-routes/route-opo-lis',
];

export function setup() {
    const res = http.post(`${EDGE}/realms/aisafe/protocol/openid-connect/token`, {
        grant_type: 'password', client_id: 'aisafe-public-cli', username: 'planner.user', password: __ENV.DEMO_USER_PASSWORD });
    if (res.status !== 200) {
        throw new Error(`no token: ${res.status} ${res.body}`);
    }
    return { headers: { Authorization: `Bearer ${res.json('access_token')}`, 'Content-Type': 'application/json' } };
}

export function query(data) {
    const path = QUERIES[exec.scenario.iterationInTest % QUERIES.length];
    const res = http.get(EDGE + path, { headers: data.headers, tags: { name: path } });
    check(res, { 'query 200': (r) => r.status === 200 });
}

export function saga(data) {
    const day = new Date(Date.now() + (FIRST_DAY + exec.scenario.iterationInTest) * 86400000).toISOString().slice(0, 10);
    const res = http.post(`${EDGE}/api/v3/flight-operations`, JSON.stringify({
        routeId: 'route-opo-lis', aircraftRegistration: 'CS-TPF',
        scheduledDeparture: `${day}T10:00:00Z`, scheduledArrival: `${day}T11:00:00Z` }),
        { headers: data.headers, tags: { name: 'POST /api/v3/flight-operations' } });
    check(res, { 'saga 202': (r) => r.status === 202 });
}
