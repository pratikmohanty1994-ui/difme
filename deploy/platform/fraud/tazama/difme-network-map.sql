-- Velocity weights (cluster run 67): the public sample gave each rule's normal band (.01) weight 100, so 901 + 902 summed
-- to the alert threshold (200) on every first payment, and real-time card checkout cancelled every purchase. Normal
-- velocity weighs 0; elevated (.02) 100 each, high (.03) 200 each: both elevated alert, both high interdict.
-- DIFME configuration (ADR-023): a typology from public rules 901 + 902 and one from DIFME's fraud-model rule D01, and a
-- network map routing pacs.002.001.12 to both, pain.001.001.11 (3-D Secure risk; A2A mandate instructions, ADR-040) to the
-- fraud model and to intent divergence, and
-- pain.013.001.09 (task awards, ADR-037) to agent integrity only. Loaded after vendor/tazama/stack-postgres/config/00-public-base.sql.
\connect configuration;
insert into typology (configuration) values ('{
  "typology_name": "DIFME-test-901-902", "id": "typology-processor", "cfg": "difme-901-902@1.0.0", "tenantId": "DEFAULT",
  "workflow": {"alertThreshold": 200, "interdictionThreshold": 400},
  "rules": [
    {"id": "901@4.0.0", "cfg": "4.0.0", "termId": "v901at400at400", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x00", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "100"}, {"ref": ".03", "wght": "200"}]},
    {"id": "902@4.0.0", "cfg": "4.0.0", "termId": "v902at400at400", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x00", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "100"}, {"ref": ".03", "wght": "200"}]}
  ],
  "expression": ["Add", "v901at400at400", "v902at400at400"]
}');


-- DIFME rule D01 (services/fraud-rules/rule-d01): the ONNX fraud model's probability x1000, banded like the scorer's own
-- decision (ALLOW < 0.15, REVIEW < 0.5, BLOCK).
insert into rule (configuration) values ('{
  "id": "D01@1.0.0", "cfg": "1.0.0", "tenantId": "DEFAULT", "desc": "ONNX fraud model (DIFME fraud scorer)",
  "config": {
    "parameters": {"timeoutMs": 300, "unknownDeviceId": "unknown"},
    "exitConditions": [{"subRuleRef": ".x00", "reason": "Incoming transaction is unsuccessful"}],
    "bands": [
      {"subRuleRef": ".01", "upperLimit": 150, "reason": "Model: low fraud probability (ALLOW)"},
      {"subRuleRef": ".02", "lowerLimit": 150, "upperLimit": 500, "reason": "Model: elevated fraud probability (REVIEW)"},
      {"subRuleRef": ".03", "lowerLimit": 500, "reason": "Model: high fraud probability (BLOCK)"}
    ]
  }
}');
-- DIFME rule D02 (services/fraud-rules/rule-d02): PDF §7.4 L1, amount z-score against the debtor's earlier payments
-- (90 days, at least 5): x100, banded at 2 and 3 standard deviations; too little history gives .x01 (no weight).
insert into rule (configuration) values ('{
  "id": "D02@1.0.0", "cfg": "1.0.0", "tenantId": "DEFAULT", "desc": "Amount anomaly vs the debtor history (PDF 7.4 L1)",
  "config": {
    "parameters": {"minHistory": 5, "maxQueryRange": 7776000000},
    "exitConditions": [{"subRuleRef": ".x00", "reason": "Incoming transaction is unsuccessful"},
                       {"subRuleRef": ".x01", "reason": "Insufficient payment history for an amount comparison"}],
    "bands": [
      {"subRuleRef": ".01", "upperLimit": 200, "reason": "Amount usual for the debtor"},
      {"subRuleRef": ".02", "lowerLimit": 200, "upperLimit": 300, "reason": "Amount 2-3 standard deviations above usual"},
      {"subRuleRef": ".03", "lowerLimit": 300, "reason": "Amount over 3 standard deviations above usual (z > 3)"}
    ]
  }
}');

-- DIFME rule D03 (services/fraud-rules/rule-d03): the authentication's context from DIFME's ACS and agentic-commerce role
-- (DifmeCtx in the pain.001's supplementary data): 3-D Secure device signals, agent purchases. Points, banded.
insert into rule (configuration) values ('{
  "id": "D03@1.0.0", "cfg": "1.0.0", "tenantId": "DEFAULT", "desc": "Authentication context: 3-D Secure device, agent purchases",
  "config": {
    "exitConditions": [{"subRuleRef": ".x01", "reason": "No DIFME authentication context"}],
    "bands": [
      {"subRuleRef": ".01", "upperLimit": 200, "reason": "Usual context"},
      {"subRuleRef": ".02", "lowerLimit": 200, "upperLimit": 400, "reason": "Unusual context (device mismatch, unknown device without a method): step up"},
      {"subRuleRef": ".03", "lowerLimit": 400, "reason": "Risky context"}
    ]
  }
}');

-- DIFME rule D04 (services/fraud-rules/rule-d04): agent integrity on the task market (ADR-037 §1, ADR-038 §2): the
-- exchange's facts about an award (DifmeAgentCtx in a pain.013's supplementary data): self-dealing, links to the buyer,
-- wash bidding, award concentration and velocity, evaluator anomaly. Points, banded.
insert into rule (configuration) values ('{
  "id": "D04@1.0.0", "cfg": "1.0.0", "tenantId": "DEFAULT", "desc": "Agent integrity: self-dealing, wash bidding, award velocity, evaluator anomaly",
  "config": {
    "exitConditions": [{"subRuleRef": ".x01", "reason": "No DIFME task-award context"}],
    "bands": [
      {"subRuleRef": ".01", "upperLimit": 200, "reason": "Usual award"},
      {"subRuleRef": ".02", "lowerLimit": 200, "upperLimit": 400, "reason": "Award linked to the buyer or concentrated: review"},
      {"subRuleRef": ".03", "lowerLimit": 400, "reason": "Award looks collusive"}
    ]
  }
}');

-- DIFME rule D05 (services/fraud-rules/rule-d05): intent divergence of an agent's account-to-account instruction
-- (ADR-040 C4; DifmeIntentCtx in the pain.001's supplementary data, sent by the A2A mandate rail). Points, banded.
insert into rule (configuration) values ('{
  "id": "D05@1.0.0", "cfg": "1.0.0", "tenantId": "DEFAULT", "desc": "Intent divergence: an agent instruction against the signed A2A mandate",
  "config": {
    "exitConditions": [{"subRuleRef": ".x01", "reason": "No DIFME A2A mandate context"}],
    "bands": [
      {"subRuleRef": ".01", "upperLimit": 150, "reason": "Within the signed intent"},
      {"subRuleRef": ".02", "lowerLimit": 150, "upperLimit": 300, "reason": "Unusual for the signed intent: review"},
      {"subRuleRef": ".03", "lowerLimit": 300, "reason": "STEP_UP_REQUIRED: strays from the signed intent"}
    ]
  }
}');

-- REVIEW alerts (200), BLOCK interdicts (400); no score (.err) carries no weight.
insert into typology (configuration) values ('{
  "typology_name": "DIFME-fraud-model", "id": "typology-processor", "cfg": "difme-fraud-model@1.0.0", "tenantId": "DEFAULT",
  "workflow": {"alertThreshold": 200, "interdictionThreshold": 400},
  "rules": [
    {"id": "D01@1.0.0", "cfg": "1.0.0", "termId": "vD01at100at100", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x00", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "200"}, {"ref": ".03", "wght": "400"}]},
    {"id": "D02@1.0.0", "cfg": "1.0.0", "termId": "vD02at100at100", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x00", "wght": "0"}, {"ref": ".x01", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "100"}, {"ref": ".03", "wght": "200"}]}
  ],
  "expression": ["Add", "vD01at100at100", "vD02at100at100"]
}');

-- 3-D Secure risk (ADR-027): the ACS sends a payment initiation (pain.001) before the payment exists; only the fraud
-- model scores it, so velocity rules (pacs.002) and D02 (pacs.008) never count an authentication as a payment.
insert into typology (configuration) values ('{
  "typology_name": "DIFME-3DS-risk", "id": "typology-processor", "cfg": "difme-3ds-risk@1.0.0", "tenantId": "DEFAULT",
  "workflow": {"alertThreshold": 200, "interdictionThreshold": 400},
  "rules": [
    {"id": "D01@1.0.0", "cfg": "1.0.0", "termId": "vD01at100at100", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x00", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "200"}, {"ref": ".03", "wght": "400"}]},
    {"id": "D03@1.0.0", "cfg": "1.0.0", "termId": "vD03at100at100", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x01", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "200"}, {"ref": ".03", "wght": "400"}]}
  ],
  "expression": ["Add", "vD01at100at100", "vD03at100at100"]
}');

-- Task-market integrity (ADR-037 §1): the exchange sends a creditor payment activation request (pain.013: creditor the
-- winning provider, debtor the buyer) when it awards a task; only D04 scores it. The result flags the award for review;
-- it never blocks the award (the verifier's receipt still decides payment).
insert into typology (configuration) values ('{
  "typology_name": "DIFME-agent-integrity", "id": "typology-processor", "cfg": "difme-agent-integrity@1.0.0", "tenantId": "DEFAULT",
  "workflow": {"alertThreshold": 200, "interdictionThreshold": 400},
  "rules": [
    {"id": "D04@1.0.0", "cfg": "1.0.0", "termId": "vD04at100at100", "wghts": [{"ref": ".err", "wght": "0"}, {"ref": ".x01", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "200"}, {"ref": ".03", "wght": "400"}]}
  ],
  "expression": ["Add", "vD04at100at100", 0]
}');

-- A2A mandates (ADR-040 C4): the rail reads this typology alone. An alert holds the instruction until the customer
-- confirms it on the trusted surface; review (.02) is recorded and does not hold. A 3-D Secure pain.001 exits .x01.
insert into typology (configuration) values ('{
  "typology_name": "DIFME-intent-divergence", "id": "typology-processor", "cfg": "difme-intent-divergence@1.0.0", "tenantId": "DEFAULT",
  "workflow": {"alertThreshold": 200, "interdictionThreshold": 400},
  "rules": [
    {"id": "D05@1.0.0", "cfg": "1.0.0", "termId": "vD05at100at100", "wghts": [{"ref": ".err", "wght": "200"}, {"ref": ".x01", "wght": "0"}, {"ref": ".01", "wght": "0"}, {"ref": ".02", "wght": "100"}, {"ref": ".03", "wght": "200"}]}
  ],
  "expression": ["Add", "vD05at100at100", 0]
}');

insert into network_map (configuration) values ('{
  "active": true, "name": "DIFME test network map", "cfg": "1.0.0", "tenantId": "DEFAULT",
  "messages": [{"id": "004@4.0.0", "cfg": "4.0.0", "txTp": "pacs.002.001.12",
    "typologies": [{"id": "typology-processor", "cfg": "difme-901-902@1.0.0",
      "rules": [{"id": "901@4.0.0", "cfg": "4.0.0"}, {"id": "902@4.0.0", "cfg": "4.0.0"}]},
     {"id": "typology-processor", "cfg": "difme-fraud-model@1.0.0",
      "rules": [{"id": "D01@1.0.0", "cfg": "1.0.0"}, {"id": "D02@1.0.0", "cfg": "1.0.0"}]}]},
   {"id": "004@4.0.0", "cfg": "4.0.0", "txTp": "pain.001.001.11",
    "typologies": [{"id": "typology-processor", "cfg": "difme-3ds-risk@1.0.0",
      "rules": [{"id": "D01@1.0.0", "cfg": "1.0.0"}, {"id": "D03@1.0.0", "cfg": "1.0.0"}]},
     {"id": "typology-processor", "cfg": "difme-intent-divergence@1.0.0",
      "rules": [{"id": "D05@1.0.0", "cfg": "1.0.0"}]}]},
   {"id": "004@4.0.0", "cfg": "4.0.0", "txTp": "pain.013.001.09",
    "typologies": [{"id": "typology-processor", "cfg": "difme-agent-integrity@1.0.0",
      "rules": [{"id": "D04@1.0.0", "cfg": "1.0.0"}]}]}]
}');
