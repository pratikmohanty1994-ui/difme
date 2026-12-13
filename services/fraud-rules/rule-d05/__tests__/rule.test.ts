// SPDX-License-Identifier: Apache-2.0
// Rule D05 with Tazama's banding function.
import type { RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';
import { determineOutcome } from '@tazama-lf/frms-coe-lib/lib/tests/mocks/mock-rule-executor';
import { handleTransaction, score } from '../src';

const ruleConfig = {
  id: 'D05@1.0.0',
  cfg: '1.0.0',
  tenantId: 'DEFAULT',
  config: {
    exitConditions: [{ subRuleRef: '.x01', reason: 'No DIFME A2A mandate context' }],
    bands: [
      { subRuleRef: '.01', upperLimit: 150, reason: 'Within the signed intent' },
      { subRuleRef: '.02', lowerLimit: 150, upperLimit: 300, reason: 'Diverges from the intent: review' },
      { subRuleRef: '.03', lowerLimit: 300, reason: 'STEP_UP_REQUIRED: hold for a trusted-surface confirmation' },
    ],
  },
} as unknown as RuleConfig;

const logger = { trace: jest.fn(), log: jest.fn(), warn: jest.fn(), error: jest.fn(), debug: jest.fn(), fatal: jest.fn() };
const result = (): RuleResult => ({ id: 'D05@1.0.0', cfg: '1.0.0', subRuleRef: '.err', tenantId: 'DEFAULT' }) as RuleResult;
const request = (ctx?: object, txTp = 'pain.001.001.11'): RuleRequest =>
  ({
    transaction: {
      TxTp: txTp,
      TenantId: 'DEFAULT',
      CstmrCdtTrfInitn: {
        GrpHdr: { MsgId: 'm' },
        PmtInf: { CdtTrfTxInf: { PmtId: { EndToEndId: 'e' }, SplmtryData: { Envlp: { Doc: ctx ? { DifmeIntentCtx: ctx } : {} } } } },
      },
    },
    networkMap: {},
    DataCache: {},
  }) as unknown as RuleRequest;
const run = async (ctx?: object, txTp?: string) => handleTransaction(request(ctx, txTp), determineOutcome, result(), logger as never, ruleConfig);

const intent = { amountMinor: 100_000, payee: 'payee-h1', category: 'utilities', notBeforeMs: 1_000, notAfterMs: 9_000 };
const ok = { amountMinor: 100_000, payee: 'payee-h1', category: 'utilities', atMs: 5_000 };
const mandate = (instruction: object, more: object = {}) => ({ channel: 'a2a-mandate', intent, instruction: { ...ok, ...instruction }, ...more });

test.each([
  ['matches its intent', mandate({}), 0, '.01'],
  ['a smaller debit is within the intent', mandate({ amountMinor: 40_000 }), 0, '.01'],
  ['up to 10 % over', mandate({ amountMinor: 110_000 }), 100, '.01'],
  ['up to 50 % over', mandate({ amountMinor: 150_000 }), 200, '.02'],
  ['far over the cap', mandate({ amountMinor: 150_001 }), 400, '.03'],
  ['another payee', mandate({ payee: 'payee-h2' }), 300, '.03'],
  ['another category', mandate({ category: 'travel' }), 150, '.02'],
  ['before the window', mandate({ atMs: 999 }), 150, '.02'],
  ['after the window', mandate({ atMs: 9_001 }), 150, '.02'],
  ['near the period limit', mandate({}, { periodCount: 8, periodLimit: 10 }), 50, '.01'],
  ['over the period limit', mandate({}, { periodCount: 11, periodLimit: 10 }), 300, '.03'],
  ['a new device alone', mandate({}, { deviceChanged: true }), 75, '.01'],
  ['new device and new agent', mandate({}, { deviceChanged: true, agentChanged: true }), 150, '.02'],
  ['no amount on the instruction', mandate({ amountMinor: undefined }), 400, '.03'],
])('%s', async (_name, ctx, points, band) => {
  expect(score(ctx)).toBe(points);
  expect((await run(ctx)).subRuleRef).toBe(band);
});

test('an intent without a payee cannot be matched', () => {
  expect(score({ channel: 'a2a-mandate', intent: { ...intent, payee: undefined }, instruction: ok })).toBe(300);
});

test('without the DIFME context the rule exits with no weight', async () => {
  expect((await run()).subRuleRef).toBe('.x01');
  expect((await run({ channel: 'task-award' })).subRuleRef).toBe('.x01');
});

test('other message types are not scored', async () => {
  expect((await run(mandate({}), 'pacs.008.001.10')).subRuleRef).toBe('.err');
});

test('the log carries the score only, never the payee', async () => {
  logger.trace.mockClear();
  await run(mandate({ payee: 'payee-h2' }));
  expect(JSON.stringify(logger.trace.mock.calls)).not.toContain('payee-h');
});
