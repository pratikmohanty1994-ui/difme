// Closed-mandate checks under load (ADR-034 budget: p99 <= 400 ms). Run by ci/vc-check.py --k6 RATE:SECONDS.
// Open model (constant arrival rate), so a slow service is measured, not hidden. The closed mandates are signed
// beforehand by vc-check.py with the agent key it holds in memory: this script holds no key, only single-use tokens
// (each has its own mandate_id and nonce, and is useless once checked).
import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { SharedArray } from 'k6/data';

const TARGET = __ENV.TARGET || 'http://127.0.0.1:18095';
const RATE = parseInt(__ENV.RATE || '20');
const SECONDS = parseInt(__ENV.SECONDS || '45');
const WARMUP = parseInt(__ENV.WARMUP || '5');
const PER_WARM = Math.max(1, Math.floor(RATE / 4));
const tokens = new SharedArray('closed mandates', () => JSON.parse(open(__ENV.TOKENS || '/work/tokens.json')));

export const options = {
  discardResponseBodies: true,
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    warmup: { executor: 'constant-arrival-rate', rate: PER_WARM, timeUnit: '1s', duration: `${WARMUP}s`,
              preAllocatedVUs: 10, maxVUs: 50, tags: { phase: 'warmup' } },
    steady: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: `${SECONDS}s`, startTime: `${WARMUP}s`,
              preAllocatedVUs: 100, maxVUs: 200, tags: { phase: 'steady' } },
    // plain reads beside the checks: slow in the same seconds, it is the machine or the database that stalled
    reads: { executor: 'constant-arrival-rate', exec: 'reads', rate: 5, timeUnit: '1s', duration: `${SECONDS}s`, startTime: `${WARMUP}s`,
             preAllocatedVUs: 20, maxVUs: 50, tags: { phase: 'reads' } },
  },
  thresholds: {
    'http_req_duration{phase:steady}': ['p(99)<400'],
    'checks{phase:steady}': ['rate==1'],
    'http_req_duration{phase:reads}': ['max>=0'],   // named so the summary has it
  },
};

function slow(what, res) {
  if (res.timings.duration > 400) console.error(`slow ${what}: ${Math.round(res.timings.duration)} ms, ended ${Math.round(exec.instance.currentTestRunDuration)} ms into the run`);
}

export default function () {
  // One token per iteration across both phases: never the same closed mandate twice. A phase may run one iteration more
  // than its rate times its length, so the steady phase starts a second's worth further on.
  const i = exec.scenario.iterationInTest + (exec.scenario.name === 'warmup' ? 0 : PER_WARM * (WARMUP + 1));
  const t = tokens[i];
  if (!t) return;
  const res = http.post(`${TARGET}/v1/mandates/${t.mandate}/closed`, JSON.stringify({ jws: t.jws }),
    { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': t.key }, responseType: 'text' });
  check(res, { 'allowed (200)': (r) => r.status === 200 });
  if (res.status !== 200) console.error(`closed mandate ${i}: HTTP ${res.status} ${res.error || ''} ${(res.body || '').slice(0, 200)}`);
  slow('check', res);
}

export function reads() {
  slow('read', http.get(`${TARGET}/v1/mandates/${tokens[exec.scenario.iterationInTest % tokens.length].mandate}`));
}
