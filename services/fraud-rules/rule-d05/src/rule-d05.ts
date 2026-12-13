// SPDX-License-Identifier: Apache-2.0
// DIFME rule D05 `difme-intent-divergence` (ADR-040 C4): how far an agent-initiated account-to-account instruction
// strays from the intent the human signed (the mandate's amount, payee, category and time window), weighed with the
// instruction's velocity against the mandate policy and changes of payee, device or agent. The rule never approves:
// its top band means STEP_UP_REQUIRED, and the rail (A2AMandateRail) holds the instruction until a trusted-surface
// confirmation arrives or the hold expires and the instruction is refused.
// The rail sends the customer credit transfer (pain.001) with the facts only it knows in
// CstmrCdtTrfInitn.PmtInf.CdtTrfTxInf.SplmtryData.Envlp.Doc.DifmeIntentCtx:
//   {channel: "a2a-mandate", intent: {amountMinor, payee, category, notBeforeMs, notAfterMs},
//    instruction: {amountMinor, payee, category, atMs}, periodCount, periodLimit, payeeChanged, deviceChanged,
//    agentChanged}
// The score (points) is banded by the rule configuration (default .01 below 150, .02 from 150 = review,
// .03 from 300 = STEP_UP_REQUIRED); a message without DifmeIntentCtx exits .x01 (no weight). Points:
//   amount     above the signed amount: 100 up to 10 % over, 200 up to 50 %, 400 beyond (over the cap is never usual);
//              below it: nothing (a smaller debit is within the intent)
//   payee      not the signed payee: 300
//   category   not the signed category: 150
//   window     outside the signed time window: 150
//   velocity   the period's instructions, this one included, at or above 80 % of the policy's count: 50; above it: 300
//   changes    a payee, device or agent different from the mandate's last instruction: 75 each
// So an instruction matching its intent scores 0; a different device alone is reviewed only with another sign
// (75 + 75 = 150); a new payee, or an amount 50 % over, steps up at once.
import { isPain001Transaction } from '@tazama-lf/frms-coe-lib';
import type { DatabaseManagerInstance, LoggerService, ManagerConfig } from '@tazama-lf/frms-coe-lib';
import type { OutcomeResult, RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';

export const RULE_ID = 'D05';

export interface Intent {
  amountMinor?: number;
  payee?: string;
  category?: string;
  notBeforeMs?: number;
  notAfterMs?: number;
}

export interface Instruction {
  amountMinor?: number;
  payee?: string;
  category?: string;
  atMs?: number;
}

export interface DifmeIntentCtx {
  channel?: string;
  intent?: Intent;
  instruction?: Instruction;
  periodCount?: number;
  periodLimit?: number;
  payeeChanged?: boolean;
  deviceChanged?: boolean;
  agentChanged?: boolean;
}

const num = (n: unknown): number | undefined => (typeof n === 'number' && Number.isFinite(n) ? n : undefined);
const text = (s: unknown): string | undefined => (typeof s === 'string' && s.length > 0 ? s : undefined);

export function score(c: DifmeIntentCtx): number {
  const want = c.intent ?? {};
  const got = c.instruction ?? {};
  let s = 0;
  const cap = num(want.amountMinor);
  const amount = num(got.amountMinor);
  // a missing amount on either side cannot be shown to match: treated as far over
  if (cap === undefined || amount === undefined || cap <= 0) s += 400;
  else if (amount > cap) s += amount <= cap * 1.1 ? 100 : amount <= cap * 1.5 ? 200 : 400;
  const payee = text(want.payee);
  if (payee === undefined || text(got.payee) !== payee) s += 300;
  const category = text(want.category);
  if (category !== undefined && text(got.category) !== category) s += 150;
  const at = num(got.atMs);
  const from = num(want.notBeforeMs);
  const to = num(want.notAfterMs);
  if (at === undefined || (from !== undefined && at < from) || (to !== undefined && at > to)) s += 150;
  const limit = num(c.periodLimit);
  const count = num(c.periodCount);
  if (limit !== undefined && limit > 0 && count !== undefined) {
    if (count > limit) s += 300;
    else if (count >= 0.8 * limit) s += 50;
  }
  for (const changed of [c.payeeChanged, c.deviceChanged, c.agentChanged]) if (changed === true) s += 75;
  return s;
}

const exit = (ruleRes: RuleResult, ruleConfig: RuleConfig, ref: string, fallback: string): RuleResult => {
  const c = ruleConfig.config.exitConditions?.find((b: OutcomeResult) => b.subRuleRef === ref);
  return { ...ruleRes, subRuleRef: ref, reason: c?.reason ?? fallback };
};

export async function handleTransaction(
  req: RuleRequest,
  determineOutcome: (value: number, ruleConfig: RuleConfig, ruleResult: RuleResult) => RuleResult,
  ruleRes: RuleResult,
  loggerService: LoggerService,
  ruleConfig: RuleConfig,
  _databaseManager?: DatabaseManagerInstance<ManagerConfig>,
): Promise<RuleResult> {
  if (!isPain001Transaction(req.transaction)) {
    return { ...ruleRes, subRuleRef: '.err', reason: 'Unsupported transaction type' };
  }
  const tx = req.transaction.CstmrCdtTrfInitn.PmtInf.CdtTrfTxInf as unknown as { SplmtryData?: { Envlp?: { Doc?: { DifmeIntentCtx?: DifmeIntentCtx } } } };
  const ctx = tx.SplmtryData?.Envlp?.Doc?.DifmeIntentCtx;
  if (!ctx || ctx.channel !== 'a2a-mandate') {
    return exit(ruleRes, ruleConfig, '.x01', 'No DIFME A2A mandate context');
  }
  const s = score(ctx);
  // the payee is a handle the rail already pseudonymised; amounts and flags only otherwise
  loggerService.trace(`intent divergence ${s}`, `Rule-${ruleConfig.id}`);
  return determineOutcome(s, ruleConfig, ruleRes);
}
