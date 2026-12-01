"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.RULE_ID = void 0;
exports.score = score;
exports.handleTransaction = handleTransaction;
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
const frms_coe_lib_1 = require("@tazama-lf/frms-coe-lib");
exports.RULE_ID = 'D03';
function score(c) {
    let s = 0;
    if (c.channel === '3ds') {
        if (c.browserMatch === false)
            s += 300;
        if (c.methodCompleted && c.deviceKnown === false)
            s += 100;
        if (!c.methodCompleted)
            s += 50;
    }
    else if (c.channel === 'agent') {
        if (c.attended === false)
            s += 100;
        if (c.newMerchant)
            s += 50;
        if (c.verifiedNow)
            s -= 100;
    }
    return Math.max(0, s);
}
const exit = (ruleRes, ruleConfig, ref, fallback) => {
    const c = ruleConfig.config.exitConditions?.find((b) => b.subRuleRef === ref);
    return { ...ruleRes, subRuleRef: ref, reason: c?.reason ?? fallback };
};
async function handleTransaction(req, determineOutcome, ruleRes, loggerService, ruleConfig, _databaseManager) {
    if (!(0, frms_coe_lib_1.isStructuredTransaction)(req.transaction) || !(0, frms_coe_lib_1.isPain001Transaction)(req.transaction)) {
        return { ...ruleRes, subRuleRef: '.err', reason: 'Unsupported transaction type' };
    }
    const tx = req.transaction.CstmrCdtTrfInitn.PmtInf.CdtTrfTxInf;
    const ctx = tx.SplmtryData?.Envlp?.Doc?.DifmeCtx;
    if (!ctx || (ctx.channel !== '3ds' && ctx.channel !== 'agent')) {
        return exit(ruleRes, ruleConfig, '.x01', 'No DIFME authentication context');
    }
    const s = score(ctx);
    loggerService.trace(`context ${JSON.stringify(ctx)} -> ${s}`, `Rule-${ruleConfig.id}`);
    return determineOutcome(s, ruleConfig, ruleRes);
}
//# sourceMappingURL=rule-d03.js.map