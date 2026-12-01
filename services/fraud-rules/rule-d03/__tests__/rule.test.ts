// SPDX-License-Identifier: Apache-2.0
// Rule D03 with Tazama's banding function.
import type { RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';
import { determineOutcome } from '@tazama-lf/frms-coe-lib/lib/tests/mocks/mock-rule-executor';
import { handleTransaction } from '../src';

const ruleConfig = {
  id: 'D03@1.0.0',
  cfg: '1.0.0',
  tenantId: 'DEFAULT',
  config: {
    exitConditions: [{ subRuleRef: '.x01', reason: 'No DIFME authentication context' }],
    bands: [
      { subRuleRef: '.01', upperLimit: 200, reason: 'Usual context' },
      { subRuleRef: '.02', lowerLimit: 200, upperLimit: 400, reason: 'Unusual context: step up' },
      { subRuleRef: '.03', lowerLimit: 400, reason: 'Risky context' },
    ],
  },
} as unknown as RuleConfig;

const logger = { trace: jest.fn(), log: jest.fn(), warn: jest.fn(), error: jest.fn(), debug: jest.fn(), fatal: jest.fn() };
const result = (): RuleResult => ({ id: 'D03@1.0.0', cfg: '1.0.0', subRuleRef: '.err', tenantId: 'DEFAULT' }) as RuleResult;
const request = (ctx?: object): RuleRequest =>
  ({
    transaction: {
      TxTp: 'pain.001.001.11',
      TenantId: 'DEFAULT',
      CstmrCdtTrfInitn: { GrpHdr: { MsgId: 'm' }, PmtInf: { CdtTrfTxInf: { PmtId: { EndToEndId: 'e' }, SplmtryData: { Envlp: { Doc: ctx ? { DifmeCtx: ctx } : {} } } } } },
    },
    networkMap: {},
    DataCache: {},
  }) as unknown as RuleRequest;
const run = async (ctx?: object) => handleTransaction(request(ctx), determineOutcome, result(), logger as never, ruleConfig);

test.each([
  [{ channel: '3ds', methodCompleted: true, browserMatch: true, deviceKnown: true }, '.01', 0],
  [{ channel: '3ds', methodCompleted: true, browserMatch: true, deviceKnown: false }, '.01', 100],
  [{ channel: '3ds', methodCompleted: false, browserMatch: true, deviceKnown: false }, '.01', 50],
  [{ channel: '3ds', methodCompleted: true, browserMatch: false, deviceKnown: false }, '.03', 400],
  [{ channel: '3ds', methodCompleted: false, browserMatch: false }, '.02', 350],
  [{ channel: 'agent', attended: false, newMerchant: true, verifiedNow: false }, '.01', 150],
  [{ channel: 'agent', attended: false, newMerchant: true, verifiedNow: true }, '.01', 50],
  [{ channel: 'agent', attended: true, newMerchant: false }, '.01', 0],
])('context %j -> %s (%i points)', async (ctx, band, points) => {
  const r = await run(ctx);
  expect(r.subRuleRef).toBe(band);
  expect(r.indpdntVarbl).toBe(points);
});

test('no DIFME context: no weight', async () => {
  expect((await run()).subRuleRef).toBe('.x01');
  expect((await run({ channel: 'pos' })).subRuleRef).toBe('.x01');
});

test('a pacs.002 is not this rule\'s', async () => {
  const req = { transaction: { TxTp: 'pacs.002.001.12', FIToFIPmtSts: {} }, networkMap: {}, DataCache: {} } as unknown as RuleRequest;
  expect((await handleTransaction(req, determineOutcome, result(), logger as never, ruleConfig)).subRuleRef).toBe('.err');
});
