// checkout-browser (ADR-042, decision 16, route 2): buys at a store that has no agent protocol, on its own card form, with
// the network token and one-time code of an approved mandate. Only offermate-svc may call it (mesh policy).
//
//   POST /v1/checkouts            {reference, recipe, product, coupon?, bin?, click?, totalMinor, shipTo, card}  202 {status: running}
//   GET  /v1/checkouts/{reference}  {status: running | placed | declined | challenge | refused | unknown, storeOrderId?, reason?, needs?}
//
// A reference is bought once: posted again, it answers what became of it. Jobs live in memory only: the address and the
// card are dropped when the job ends and never logged. After a restart a reference is unknown here (404), and the caller
// asks the card network, never this service again.
import http from 'node:http';
import { pathToFileURL } from 'node:url';
import { buy } from './checkout.mjs';
import { moduleKey } from './signature.mjs';

const KEEP_MS = 60 * 60_000, MAX_BODY = 16 * 1024, MAX_WAITING = 20;
const text = (v, max) => typeof v === 'string' && v.length > 0 && v.length <= max;
const optional = (v, max) => v == null || text(v, max);

/** What is wrong with a job, or null. */
export function problem(j) {
  const r = j?.recipe, c = j?.card, a = j?.shipTo;
  if (!text(j?.reference, 80) || !/^[A-Za-z0-9_-]+$/.test(j.reference)) return 'reference';
  if (!r || !text(r.cart, 500) || !/^https?:\/\/[^/{}?#@]+\//.test(r.cart) || !['total', 'pay', 'done', 'failed'].every(k => text(r[k], 200)) || !['bank', 'guest', 'codeField', 'codeApply'].every(k => optional(r[k], 200)) || !r.codeField !== !r.codeApply
    || !(r.hosts ?? []).every(h => typeof h === 'string' && /^[a-z0-9.-]{3,253}$/.test(h))) return 'recipe';
  if (!text(j.product, 100) || !optional(j.coupon, 40) || !(j.bin == null || /^\d{6}$/.test(j.bin)) || !(j.click == null || /^[0-9a-f]{32}$/.test(j.click))) return 'product';
  if (!Number.isSafeInteger(j.totalMinor) || j.totalMinor <= 0) return 'totalMinor';
  if (!a || !text(a.name, 100) || !text(a.line, 300) || !text(a.city, 100) || !/^\d{6}$/.test(a.pincode) || !/^\d{10}$/.test(a.phone)) return 'shipTo';
  if (!c || !text(c.name, 100) || !/^\d{12,19}$/.test(c.number) || !/^(0[1-9]|1[0-2])$/.test(c.expMonth) || !/^20\d\d$/.test(c.expYear) || !/^\d{3,4}$/.test(c.code)) return 'card';
  return null;
}

/** `run(job)` buys and resolves to its outcome; at most `parallel` at a time. */
export function service(run, { parallel = 2, now = Date.now, log = console.log } = {}) {
  const known = new Map(), waiting = [];
  let running = 0;
  const next = () => {
    while (running < parallel && waiting.length) {
      const job = waiting.shift(), entry = known.get(job.reference), began = now();
      running++;
      run(job).catch(e => ({ status: 'unknown', reason: e?.name ?? 'error' })).then(outcome => {
        entry.outcome = outcome;
        entry.at = now();
        running--;
        log(JSON.stringify({ msg: 'checkout', reference: job.reference, status: outcome.status, reason: outcome.reason, ms: now() - began }));
        next();
      });
    }
  };
  const answer = (res, status, body) => {
    const b = JSON.stringify(body);
    res.writeHead(status, { 'content-type': 'application/json', 'content-length': Buffer.byteLength(b), 'cache-control': 'no-store' }).end(b);
  };
  return http.createServer(async (req, res) => {
    for (const [k, v] of known) if (v.outcome && now() - v.at > KEEP_MS) known.delete(k);
    const path = req.url.split('?')[0], one = /^\/v1\/checkouts\/([A-Za-z0-9_-]{1,80})$/.exec(path);
    if (req.method === 'GET' && path === '/healthz') return answer(res, 200, { status: 'ok' });
    if (req.method === 'GET' && one) {
      const e = known.get(one[1]);
      return e ? answer(res, 200, e.outcome ?? { status: 'running' }) : answer(res, 404, { error: 'unknown reference' });
    }
    if (req.method !== 'POST' || path !== '/v1/checkouts') return answer(res, 404, { error: 'not found' });
    const chunks = [];
    let size = 0;
    try {
      for await (const c of req) {
        if ((size += c.length) > MAX_BODY) return answer(res, 413, { error: 'too large' });
        chunks.push(c);
      }
    } catch { return; }
    let job;
    try { job = JSON.parse(Buffer.concat(chunks)); } catch { return answer(res, 400, { error: 'not JSON' }); }
    const wrong = problem(job);
    if (wrong) return answer(res, 400, { error: wrong });
    if (!known.has(job.reference)) {
      if (waiting.length >= MAX_WAITING) return answer(res, 503, { error: 'busy' });
      known.set(job.reference, { outcome: null, at: now() });
      waiting.push(job);
      next();
    }
    answer(res, 202, known.get(job.reference).outcome ?? { status: 'running' });
  });
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { chromium } = await import('playwright-core');
  const { HSM_URL, WEB_KEY = 'offermate-web', CHROMIUM = '/usr/bin/chromium', PORT = '8098' } = process.env;
  let key;
  const run = async job => {
    try {
      key ??= await moduleKey(HSM_URL, WEB_KEY);
    } catch (e) {
      return { status: 'refused', reason: e.message };
    }
    return buy(job, { chromium, key, executablePath: CHROMIUM });
  };
  const server = service(run).listen(Number(PORT), () => console.log(JSON.stringify({ msg: 'checkout-browser up', port: PORT })));
  process.on('SIGTERM', () => server.close(() => process.exit(0)));
}
