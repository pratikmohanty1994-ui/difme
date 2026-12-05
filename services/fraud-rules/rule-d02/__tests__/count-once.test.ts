// SPDX-License-Identifier: Apache-2.0
// ADR-023: one card purchase is counted once by the velocity rule (901) and by D02, although Tazama hears about it
// more than once: the ACS's 3-D Secure authentication (pain.001), the payment hub's report (pacs.008 + pacs.002) and a
// re-sent hub report (a retried fraud check). Runs on a real PostgreSQL with Tazama's own event-history schema
// (vendor/tazama/stack-postgres), rows written by frms-coe-lib's own insert (the code TMS uses), and the real rule
// 901 and D02 handlers with their deployed configuration. Needs TAZAMA_EVENT_HISTORY_PG (a postgres:// URL to an empty
// scratch database: the test recreates its schema); skipped without it.
import * as fs from 'node:fs';
import * as path from 'node:path';
import { eventHistoryBuilder } from '@tazama-lf/frms-coe-lib/lib/builders/eventHistoryBuilder';
import type { RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';
import { determineOutcome } from '@tazama-lf/frms-coe-lib/lib/tests/mocks/mock-rule-executor';
import { handleTransaction as d02 } from '../src';
import { handleTransaction as r901 } from '../../../../vendor/tazama/rule-901/src/rule-901';

const ROOT = path.resolve(__dirname, '../../../..');
const PG = process.env.TAZAMA_EVENT_HISTORY_PG;
const maybe = PG ? describe : describe.skip;

/** The configuration JSON of rule `id` as inserted by a Tazama SQL file. */
const ruleConfigFrom = (file: string, id: string): RuleConfig => {
  const sql = fs.readFileSync(path.join(ROOT, file), 'utf8');
  const m = new RegExp(`'(\\{\\s*"id":\\s*"${id.replace('.', '\\.')}"[\\s\\S]*?\\})'\\s*\\)`).exec(sql);
  if (!m) throw new Error(`rule ${id} not found in ${file}`);
  return JSON.parse(m[1]) as RuleConfig;
};

/** Tazama's event_history schema: the part of 00-CREATE.sql after `\connect event_history;`. */
const eventHistorySchema = (): string => {
  const sql = fs.readFileSync(path.join(ROOT, 'vendor/tazama/stack-postgres/base/00-CREATE.sql'), 'utf8');
  return sql.split('\\connect event_history;')[1].split('\\connect')[0];
};

const logger = { trace: jest.fn(), log: jest.fn(), warn: jest.fn(), error: jest.fn(), debug: jest.fn(), fatal: jest.fn() };
const TENANT = 'DEFAULT';
const DEBTOR = 'acct-cardholder-1MSISDNdfsp001';
const MERCHANT = 'acct-merchant-1MSISDNdfsp002';

maybe('one purchase is counted once (ADR-023)', () => {
  jest.setTimeout(60_000);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const db: any = {};
  let n = 0;
  const msgId = (): string => `msg-${++n}`;

  beforeAll(async () => {
    const u = new URL(PG!);
    await eventHistoryBuilder(db, {
      host: u.hostname, port: Number(u.port || 5432), user: decodeURIComponent(u.username), password: decodeURIComponent(u.password),
      databaseName: u.pathname.slice(1), certPath: '',
    });
    await db._eventHistory.query('drop schema public cascade; create schema public;');
    await db._eventHistory.query(eventHistorySchema());
    for (const a of [DEBTOR, MERCHANT]) await db.saveAccount(a, TENANT, new Date().toISOString());
  });

  afterAll(async () => db._eventHistory?.end());

  /** What TMS stores for one card purchase: handlePain001 / handlePacs008 / handlePacs002's transaction details. */
  const purchase = async (e2e: string, amt: number, at: Date, hubReports = 1): Promise<string> => {
    const t = at.toISOString();
    // The ACS's 3-D Secure authentication (pain.001), even with the payment's own end-to-end id and debtor account.
    await db.saveTransactionDetails({ source: DEBTOR, destination: MERCHANT, Amt: amt, Ccy: 'INR', CreDtTm: t, EndToEndId: e2e,
      MsgId: msgId(), TxTp: 'pain.001.001.11', TenantId: TENANT });
    let status = '';
    for (let i = 0; i < hubReports; i++) {
      // The payment hub's report (rails-worker Tazama.evaluate): a retried fraud check sends it again, new message ids.
      await db.saveTransactionDetails({ source: DEBTOR, destination: MERCHANT, Amt: amt, Ccy: 'INR', CreDtTm: t, EndToEndId: e2e,
        MsgId: msgId(), TxTp: 'pacs.008.001.10', TenantId: TENANT });
      status = msgId();
      await db.saveTransactionDetails({ source: MERCHANT, destination: DEBTOR, CreDtTm: t, EndToEndId: e2e, MsgId: status,
        TxTp: 'pacs.002.001.12', TxSts: 'ACCC', TenantId: TENANT });
    }
    return status;
  };

  const pacs002 = (e2e: string, msg: string, at: Date, amt: number): RuleRequest =>
    ({
      transaction: { TxTp: 'pacs.002.001.12', TenantId: TENANT,
        FIToFIPmtSts: { GrpHdr: { MsgId: msg, CreDtTm: at.toISOString() }, TxInfAndSts: { OrgnlEndToEndId: e2e, TxSts: 'ACCC' } } },
      networkMap: {},
      DataCache: { dbtrAcctId: DEBTOR, cdtrAcctId: MERCHANT, instdAmt: { amt, ccy: 'INR' } },
    }) as unknown as RuleRequest;
  const result = (id: string): RuleResult => ({ id, cfg: '1.0.0', subRuleRef: '.err', tenantId: TENANT }) as RuleResult;

  test('ACS authentication + hub report + re-sent hub report: velocity 6 for 6 purchases, D02 over 5 earlier payments', async () => {
    const now = new Date();
    const amounts = [100, 110, 90, 105, 95]; // mean 100, sample sd sqrt(62.5) = 7.906
    for (const [i, a] of amounts.entries()) await purchase(`e2e-${i}`, a, new Date(now.getTime() - (10 - i) * 60_000), i % 2 === 0 ? 2 : 1);
    const status = await purchase('e2e-now', 200, now, 2);

    const kinds = await db._eventHistory.query(
      `SELECT txtp, COUNT(*)::int AS n FROM transaction WHERE (source = $1 OR destination = $1) GROUP BY txtp ORDER BY txtp`, [DEBTOR]);
    // The authentications are in the history (one per purchase), re-sent reports are not stored twice.
    expect(kinds.rows).toEqual([
      { txtp: 'pacs.002.001.12', n: 6 },
      { txtp: 'pacs.008.001.10', n: 6 },
      { txtp: 'pain.001.001.11', n: 6 },
    ]);

    const v = await r901(pacs002('e2e-now', status, now, 200), determineOutcome, result('901@4.0.0'), logger as never,
      ruleConfigFrom('vendor/tazama/stack-postgres/config/00-public-base.sql', '901@4.0.0'), db);
    expect(v.indpdntVarbl).toBe(6); // 6 purchases, not 12 (authentications) nor 9 (re-sent reports)

    const z = await d02(pacs002('e2e-now', status, now, 200), determineOutcome, result('D02@1.0.0'), logger as never,
      ruleConfigFrom('deploy/platform/fraud/tazama/difme-network-map.sql', 'D02@1.0.0'), db);
    // (200 - 100) / 7.906 = 12.65 standard deviations over the 5 earlier payments; had the authentications or re-sent
    // reports been counted, the history would be 10 to 13 entries with the same mean and a smaller spread.
    expect(z.indpdntVarbl).toBe(1265);
    expect(z.subRuleRef).toBe('.03');
  });
});
