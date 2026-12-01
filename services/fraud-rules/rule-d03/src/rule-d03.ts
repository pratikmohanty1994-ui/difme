// SPDX-License-Identifier: Apache-2.0
// DIFME rule D03 (ADR-023 with ADR-027 and ADR-030): how risky an authentication is from the context only DIFME's own
// components know. The ACS (3-D Secure) and the network's agentic-commerce role (agent credentials) send a payment
// initiation (pain.001) before the payment exists, with DIFME's context in
// CstmrCdtTrfInitn.PmtInf.CdtTrfTxInf.SplmtryData.Envlp.Doc.DifmeCtx:
//   3-D Secure:  {channel: "3ds", deviceChannel, methodCompleted, browserMatch, deviceKnown, threeRI}
//   agent:       {channel: "agent", attended, verifiedNow, agentId, purchaseType, newMerchant}
// The score (points) is banded by the rule configuration (default .01 below 200, .02 from 200, .03 from 400); a message
// without DifmeCtx exits .x01 (no weight). Points:
//   3-D Secure  browser data not matching the 3DS Method's device: 300; method ran but the device has never passed a
//               challenge for this card: 100; no device data at all (method not run): 50.
//   agent       unattended (no cardholder in session): 100; first purchase of this card at this merchant: 50;
//               the cardholder verified with the passkey in this request: -100 (not below 0).
// So a mismatching browser alone alerts (challenge); an unattended agent at a new merchant (150) does not, but adds up
// with the fraud model's (D01) and the velocity typology's results in Tazama's other typologies.
import { isPain001Transaction, isStructuredTransaction } from '@tazama-lf/frms-coe-lib';
import type { DatabaseManagerInstance, LoggerService, ManagerConfig } from '@tazama-lf/frms-coe-lib';
import type { OutcomeResult, RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';

export const RULE_ID = 'D03';

export interface DifmeCtx {
  channel?: string;
  methodCompleted?: boolean;
  browserMatch?: boolean;
  deviceKnown?: boolean;
  attended?: boolean;
  verifiedNow?: boolean;
  newMerchant?: boolean;
}

export function score(c: DifmeCtx): number {
  let s = 0;
  if (c.channel === '3ds') {
    if (c.browserMatch === false) s += 300;
    if (c.methodCompleted && c.deviceKnown === false) s += 100;
    if (!c.methodCompleted) s += 50;
  } else if (c.channel === 'agent') {
    if (c.attended === false) s += 100;
    if (c.newMerchant) s += 50;
    if (c.verifiedNow) s -= 100;
  }
  return Math.max(0, s);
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
  if (!isStructuredTransaction(req.transaction) || !isPain001Transaction(req.transaction)) {
    return { ...ruleRes, subRuleRef: '.err', reason: 'Unsupported transaction type' };
  }
  const tx = req.transaction.CstmrCdtTrfInitn.PmtInf.CdtTrfTxInf as unknown as { SplmtryData?: { Envlp?: { Doc?: { DifmeCtx?: DifmeCtx } } } };
  const ctx = tx.SplmtryData?.Envlp?.Doc?.DifmeCtx;
  if (!ctx || (ctx.channel !== '3ds' && ctx.channel !== 'agent')) {
    return exit(ruleRes, ruleConfig, '.x01', 'No DIFME authentication context');
  }
  const s = score(ctx);
  loggerService.trace(`context ${JSON.stringify(ctx)} -> ${s}`, `Rule-${ruleConfig.id}`);
  return determineOutcome(s, ruleConfig, ruleRes);
}
