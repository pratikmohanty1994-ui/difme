// SPDX-License-Identifier: Apache-2.0
// Rule D04 with Tazama's banding function.
import type { RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';
import { determineOutcome } from '@tazama-lf/frms-coe-lib/lib/tests/mocks/mock-rule-executor';
import { createMessageBuffer, decodeMessageBuffer } from '@tazama-lf/frms-coe-lib/lib/helpers/protobuf';
import { Pain013Sample } from '@tazama-lf/frms-coe-lib/lib/tests/data';
import Ajv from 'ajv';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { handleTransaction, score } from '../src';

const ruleConfig = {
  id: 'D04@1.0.0',
  cfg: '1.0.0',
  tenantId: 'DEFAULT',
  config: {
    exitConditions: [{ subRuleRef: '.x01', reason: 'No DIFME task-award context' }],
    bands: [
      { subRuleRef: '.01', upperLimit: 200, reason: 'Usual award' },
      { subRuleRef: '.02', lowerLimit: 200, upperLimit: 400, reason: 'Award linked to the buyer: review' },
      { subRuleRef: '.03', lowerLimit: 400, reason: 'Award looks collusive' },
    ],
  },
} as unknown as RuleConfig;

const logger = { trace: jest.fn(), log: jest.fn(), warn: jest.fn(), error: jest.fn(), debug: jest.fn(), fatal: jest.fn() };
const result = (): RuleResult => ({ id: 'D04@1.0.0', cfg: '1.0.0', subRuleRef: '.err', tenantId: 'DEFAULT' }) as RuleResult;
const request = (ctx?: object): RuleRequest =>
  ({
    transaction: {
      TxTp: 'pain.013.001.09',
      TenantId: 'DEFAULT',
      CdtrPmtActvtnReq: {
        GrpHdr: { MsgId: 'm' },
        PmtInf: { CdtTrfTxInf: { PmtId: { EndToEndId: 'e' }, SplmtryData: { Envlp: { Doc: ctx ? { DifmeAgentCtx: ctx } : {} } } } },
      },
    },
    networkMap: {},
    DataCache: {},
  }) as unknown as RuleRequest;
const run = async (ctx?: object) => handleTransaction(request(ctx), determineOutcome, result(), logger as never, ruleConfig);
const award = (c: object) => ({ channel: 'task-award', ...c });

test.each([
  [{}, '.01', 0],
  [{ selfAward: true }, '.01', 150],
  [{ linked: true }, '.01', 100],
  [{ selfAward: true, linked: true }, '.01', 150],
  [{ selfAward: true, linkedBids: 1 }, '.02', 250],
  [{ linkedBids: 3 }, '.02', 200],
  [{ linkedBids: 9 }, '.02', 300],
  [{ buyerAwards30d: 5, winnerShare30d: 0.8 }, '.01', 100],
  [{ buyerAwards30d: 4, winnerShare30d: 1 }, '.01', 0],
  [{ buyerAwards30d: 20, winnerShare30d: 0.79 }, '.01', 0],
  [{ providerAwards24h: 9 }, '.01', 0],
  [{ providerAwards24h: 10 }, '.01', 100],
  [{ providerAwards24h: 30 }, '.02', 200],
  [{ affirmZ: 2.99 }, '.01', 0],
  [{ affirmZ: 3 }, '.01', 150],
  [{ linked: true, linkedBids: 2, buyerAwards30d: 6, winnerShare30d: 0.9 }, '.02', 350],
  [{ selfAward: true, linkedBids: 2, buyerAwards30d: 6, winnerShare30d: 0.9 }, '.03', 400],
])('context %j -> %s (%i points)', async (ctx, band, points) => {
  const r = await run(award(ctx));
  expect(r.subRuleRef).toBe(band);
  expect(r.indpdntVarbl).toBe(points);
});

test('malformed counts score nothing', () => {
  expect(score({ linkedBids: -4, providerAwards24h: Number.NaN, affirmZ: Number.POSITIVE_INFINITY, winnerShare30d: 2, buyerAwards30d: 2.9 })).toBe(0);
  expect(score({ selfAward: 'true' as unknown as boolean })).toBe(0);
});

test('no DIFME task-award context: no weight', async () => {
  expect((await run()).subRuleRef).toBe('.x01');
  expect((await run({ channel: 'agent', selfAward: true })).subRuleRef).toBe('.x01');
});

test('a pain.001 is not this rule\'s', async () => {
  const req = { transaction: { TxTp: 'pain.001.001.11', TenantId: 'DEFAULT', CstmrCdtTrfInitn: { GrpHdr: {}, PmtInf: {} } }, networkMap: {}, DataCache: {} } as unknown as RuleRequest;
  expect((await handleTransaction(req, determineOutcome, result(), logger as never, ruleConfig)).subRuleRef).toBe('.err');
});

// The facts must survive the way here: TMS drops every member its schema does not name, and the services exchange
// protobuf messages. In the cluster both lost them, and the rule saw no context (cluster-verify, 2026-12-24).
describe('through TMS and the message bus', () => {
  const trip = (doc: Record<string, unknown>): RuleRequest => {
    const transaction = structuredClone(Pain013Sample) as unknown as Record<string, never>;
    ((transaction as never as { CdtrPmtActvtnReq: { PmtInf: { CdtTrfTxInf: object } } }).CdtrPmtActvtnReq.PmtInf.CdtTrfTxInf as unknown as { SplmtryData: { Envlp: { Doc: Record<string, unknown> } } }).SplmtryData.Envlp.Doc = {
      ...((transaction as never as { CdtrPmtActvtnReq: { PmtInf: { CdtTrfTxInf: object } } }).CdtrPmtActvtnReq.PmtInf.CdtTrfTxInf as unknown as { SplmtryData: { Envlp: { Doc: Record<string, unknown> } } }).SplmtryData.Envlp.Doc,
      ...doc,
    };
    // the validator TMS builds (vendor/tazama/tms-service/src/clients/fastify.ts)
    const ajv = new Ajv({ removeAdditional: 'all', useDefaults: true, coerceTypes: 'array', strictTuples: false, strict: false });
    const { TenantId: _tenant, ...body } = JSON.parse(JSON.stringify(transaction)); // TMS sets the tenant itself
    const valid = ajv.compile(JSON.parse(readFileSync(join(__dirname, '../../../../vendor/tazama/tms-service/src/schemas/pain.013.json'), 'utf8')));
    if (!valid(body)) throw new Error(ajv.errorsText(valid.errors));
    const sent = createMessageBuffer({ transaction: { ...body, TxTp: 'pain.013.001.09', TenantId: 'DEFAULT' }, networkMap: {}, DataCache: {} });
    return decodeMessageBuffer(sent!) as unknown as RuleRequest;
  };
  const through = async (doc: Record<string, unknown>) => handleTransaction(trip(doc), determineOutcome, result(), logger as never, ruleConfig);

  test('every fact arrives as it was sent', async () => {
    const ctx = { channel: 'task-award', selfAward: true, linked: false, linkedBids: 2, buyerAwards30d: 6, winnerShare30d: 0.9, providerAwards24h: 3, affirmZ: 0 };
    const tx = trip({ DifmeAgentCtx: ctx }).transaction as unknown as { CdtrPmtActvtnReq: { PmtInf: { CdtTrfTxInf: { SplmtryData: { Envlp: { Doc: object } } } } } };
    expect(tx.CdtrPmtActvtnReq.PmtInf.CdtTrfTxInf.SplmtryData.Envlp.Doc).toMatchObject({ DifmeAgentCtx: ctx });
    expect(await through({ DifmeAgentCtx: ctx })).toMatchObject({ subRuleRef: '.03', indpdntVarbl: 400 });
  });
  test('no context stays no context', async () => {
    expect((await through({})).subRuleRef).toBe('.x01');
  });
});
