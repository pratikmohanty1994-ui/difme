import type { DatabaseManagerInstance, LoggerService, ManagerConfig } from '@tazama-lf/frms-coe-lib';
import type { RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';
export declare const RULE_ID = "D03";
export interface DifmeCtx {
    channel?: string;
    methodCompleted?: boolean;
    browserMatch?: boolean;
    deviceKnown?: boolean;
    attended?: boolean;
    verifiedNow?: boolean;
    newMerchant?: boolean;
}
export declare function score(c: DifmeCtx): number;
export declare function handleTransaction(req: RuleRequest, determineOutcome: (value: number, ruleConfig: RuleConfig, ruleResult: RuleResult) => RuleResult, ruleRes: RuleResult, loggerService: LoggerService, ruleConfig: RuleConfig, _databaseManager?: DatabaseManagerInstance<ManagerConfig>): Promise<RuleResult>;
