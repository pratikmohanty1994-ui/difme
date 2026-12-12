import type { DatabaseManagerInstance, LoggerService, ManagerConfig } from '@tazama-lf/frms-coe-lib';
import type { RuleConfig, RuleRequest, RuleResult } from '@tazama-lf/frms-coe-lib/lib/interfaces';
export declare const RULE_ID = "D04";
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
export declare function score(c: DifmeAgentCtx): number;
export declare function handleTransaction(req: RuleRequest, determineOutcome: (value: number, ruleConfig: RuleConfig, ruleResult: RuleResult) => RuleResult, ruleRes: RuleResult, loggerService: LoggerService, ruleConfig: RuleConfig, _databaseManager?: DatabaseManagerInstance<ManagerConfig>): Promise<RuleResult>;
