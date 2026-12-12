// SPDX-License-Identifier: Apache-2.0
// DIFME rule D04 `difme-agent-integrity` (ADR-037 §1, ADR-038 §2): how much an award on the task market (ADR-036) looks
// like self-dealing or collusion. Anyone may bid, the buyer's own agent included; this rule makes such awards visible,
// it does not forbid them (a job won by the buyer's own agent still needs the verifier's receipt).
// When it awards a task, exchange-svc sends a creditor payment activation request (pain.013: creditor the winning
// provider, debtor the buyer) with the facts only the exchange knows in
// CdtrPmtActvtnReq.PmtInf.CdtTrfTxInf.SplmtryData.Envlp.Doc.DifmeAgentCtx:
//   {channel: "task-award", selfAward, linked, linkedBids, buyerAwards30d, winnerShare30d, providerAwards24h,
//    affirmZ}
// The score (points) is banded by the rule configuration (default .01 below 200, .02 from 200, .03 from 400); a message
// without DifmeAgentCtx exits .x01 (no weight). Points:
//   self-dealing   the winner is a workload in the buyer's own SPIFFE namespace (the buyer's own agent; the buyer
//                  itself cannot bid): 150
//   linked         otherwise, the winner is in the buyer's federated trust domain (not the market's own, which every
//                  operator shares): 100
//   wash bidding   other bids on this task from the winner's or the buyer's namespace: 100 for the first, 50 for each
//                  more, at most 300
//   concentration  the buyer awarded at least 5 tasks in 30 days and at least 80 % of them (this one included) went
//                  to this winner: 100
//   velocity       the winner won at least 10 awards in 24 hours: 100; at least 30: 200 (in place of 100)
//   evaluator      the winner's receipts are affirmed far more often than the market's (z ≥ 3 against the providers
//                  with enough history): 150
// So the buyer's own agent winning alone is usual (150); with one linked co-bidder it alerts (250); wash bidding by a
// ring of three linked workloads with concentrated awards interdicts.
import { isPain013Transaction } from '@tazama-lf/frms-coe-lib';
import type { DatabaseManagerInstance, LoggerService, ManagerConfig } from '@tazama-lf/frms-coe-lib';
import type { OutcomeResult, RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';

export const RULE_ID = 'D04';

export interface DifmeAgentCtx {
  channel?: string;
  selfAward?: boolean;
  linked?: boolean;
  linkedBids?: number;
  buyerAwards30d?: number;
  winnerShare30d?: number;
  providerAwards24h?: number;
  affirmZ?: number;
}

const count = (n: unknown): number => (typeof n === 'number' && Number.isFinite(n) && n > 0 ? Math.floor(n) : 0);
const real = (n: unknown): number => (typeof n === 'number' && Number.isFinite(n) ? n : 0);

export function score(c: DifmeAgentCtx): number {
  let s = 0;
  if (c.selfAward === true) s += 150;
  else if (c.linked === true) s += 100;
  const wash = count(c.linkedBids);
  if (wash > 0) s += Math.min(300, 100 + 50 * (wash - 1));
  if (count(c.buyerAwards30d) >= 5 && real(c.winnerShare30d) >= 0.8) s += 100;
  const velocity = count(c.providerAwards24h);
  if (velocity >= 30) s += 200;
  else if (velocity >= 10) s += 100;
  if (real(c.affirmZ) >= 3) s += 150;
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
  if (!isPain013Transaction(req.transaction)) {
    return { ...ruleRes, subRuleRef: '.err', reason: 'Unsupported transaction type' };
  }
  const tx = req.transaction.CdtrPmtActvtnReq.PmtInf.CdtTrfTxInf as unknown as { SplmtryData?: { Envlp?: { Doc?: { DifmeAgentCtx?: DifmeAgentCtx } } } };
  const ctx = tx.SplmtryData?.Envlp?.Doc?.DifmeAgentCtx;
  if (!ctx || ctx.channel !== 'task-award') {
    return exit(ruleRes, ruleConfig, '.x01', 'No DIFME task-award context');
  }
  const s = score(ctx);
  loggerService.trace(`agent integrity ${JSON.stringify(ctx)} -> ${s}`, `Rule-${ruleConfig.id}`);
  return determineOutcome(s, ruleConfig, ruleRes);
}
