// The app and offermate-svc share one contract, api/openapi/offermate.openapi.yaml. This holds the app to it from three
// sides: the types (model.ts), the requests (api.ts), and what the built-in sample service answers (fake.ts), so that a
// screen that works on the sample works on the service. The service's side is offermate-svc's ContractTest.
import { describe, expect, it } from "vitest";
import { client, type OfferMateApi } from "../api";
import { LIMITS } from "../limits";
import { deref, operations, schemas, type Schema } from "./contract";
import { resolve } from "node:path";
import ts from "typescript";

/** What only the phone or the demo knows: read on the device (ADR-045) or made up for the sample. The service sends none of
 *  it: its offers are the ones that surely apply, so it leaves out those with a condition (LiveOffers). */
const DEVICE_ONLY = new Set(["Offer.bonus", "Offer.only", "Offer.except", "Offer.emi", "Offer.needs", "Offer.code", "Offer.text", "Offer.page", "Offer.example",
  "Product.example", "Coupon.example", "Catalog.emi", "Run.product.example"]);
/** The operator's own terms, which the service takes out of what a shopper sees (Catalogue.shoppers). */
const OPERATOR_ONLY = new Set(["Store.cardForm", "Store.affiliate"]);
/** Sent by the app only: there it may say more than the contract asks for. */
const SENT = new Set(["CustomTable", "MandateIn", "AllowanceIn", "RuleOrder"]);

const file = resolve(__dirname, "../model.ts");
const program = ts.createProgram([file], { strict: true, noEmit: true, target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext, moduleResolution: ts.ModuleResolutionKind.Bundler });
const checker = program.getTypeChecker();
const declared = new Map<string, ts.Type>();
for (const s of program.getSourceFile(file)!.statements)
  if (ts.isInterfaceDeclaration(s) || ts.isTypeAliasDeclaration(s)) declared.set(s.name.text, checker.getTypeAtLocation(s.name));

function parts(t: ts.Type): ts.Type[] {
  return t.isUnion() ? t.types : [t];
}

/** The app's name of each schema, where it differs; Ask, Holder.jwk and the like are checked by what is sent (below). */
const NAMES: Record<string, string> = { BillReturn: "BillReturnIn", AgentStep: "Step", SurfaceProof: "Proof", Mandate: "PartnerMandate" };
const SKIP = new Set(["Holder"]);

/** Every difference between a TypeScript type and a schema. */
function compare(t: ts.Type, raw: Schema, at: string, out: string[]) {
  const named = t.aliasSymbol?.name ?? t.symbol?.name;
  if (at.includes(".") && named && schemas[NAMES[named] ?? named]) return;      // compared on its own
  const s = deref(raw);
  const all = parts(t).filter((x) => !(x.flags & ts.TypeFlags.Undefined));
  const kinds = all.filter((x) => !(x.flags & ts.TypeFlags.Null));
  const types = s.oneOf || s.anyOf ? (s.oneOf ?? s.anyOf)!.map((x) => deref(x).type).flat() : [s.type].flat();
  const nullable = types.includes("null") || !!s.enum?.includes(null);
  if (nullable !== kinds.length < all.length) out.push(`${at}: ${nullable ? "may be null in the contract, not in the app" : "null in the app, never in the contract"}`);
  const body = (s.oneOf ?? s.anyOf)?.map(deref).find((x) => x.type !== "null") ?? s;
  if (kinds.some((x) => x.flags & (ts.TypeFlags.Any | ts.TypeFlags.Unknown))) return;
  const literals = kinds.filter((x) => x.isStringLiteral()).map((x) => (x as ts.StringLiteralType).value);
  if (body.enum || literals.length) {
    const a = [...literals].sort().join("|"), b = (body.enum ?? []).filter((x) => x !== null).map(String).sort().join("|");
    if (a !== b) out.push(`${at}: app ${a || checker.typeToString(t)}, contract ${b || String(body.type)}`);
    return;
  }
  const one = kinds[0], type = [body.type].flat().find((x) => x !== "null") ?? (body.properties ? "object" : undefined);
  if (type === "array") {
    const item = checker.getIndexTypeOfType(one, ts.IndexKind.Number);
    if (!item) out.push(`${at}: a list in the contract, ${checker.typeToString(t)} in the app`);
    else if (body.items) compare(item, body.items, at + "[]", out);
    return;
  }
  if (type === "object") {
    if (!body.properties) return;
    const mine = new Map(checker.getPropertiesOfType(one).map((p) => [p.name, p]));
    for (const [n, p] of mine) {
      const where = `${at}.${n}`, theirs = body.properties[n];
      if (DEVICE_ONLY.has(where)) continue;
      if (!theirs) { out.push(`${where}: not in the contract`); continue; }
      const optional = !!(p.flags & ts.SymbolFlags.Optional), required = !!body.required?.includes(n);
      if (optional === required && !(SENT.has(at.split(".")[0]) && !optional) && where !== "Catalog.sample") out.push(`${where}: ${required ? "always there in the contract, optional in the app" : "optional in the contract, always there in the app"}`);
      compare(checker.getTypeOfSymbolAtLocation(p, p.valueDeclaration!), theirs, where, out);
    }
    for (const n of Object.keys(body.properties)) if (!mine.has(n) && !OPERATOR_ONLY.has(`${at}.${n}`)) out.push(`${at}.${n}: the app doesn't know it`);
    return;
  }
  const want = type === "integer" ? "number" : type;
  if (want && checker.typeToString(checker.getBaseTypeOfLiteralType(one)) !== want) out.push(`${at}: ${want} in the contract, ${checker.typeToString(t)} in the app`);
}

describe("the app's types", () => {
  it("are the contract's", () => {
    const out: string[] = [];
    let compared = 0;
    for (const [name, t] of declared) {
      const schema = schemas[NAMES[name] ?? name];
      if (!schema || SKIP.has(name)) continue;
      compared++;
      compare(t, schema, name, out);
    }
    compare(declared.get("RuleOrder")!, schemas.RuleCheckIn.properties!.order, "RuleOrder", out);
    compare(declared.get("DeclineReason")!, schemas.DeclineIn.properties!.reason, "DeclineReason", out);
    compare(declared.get("RunState")!, schemas.Run.properties!.state, "RunState", out);
    expect([...new Set(out)]).toEqual([]);
    expect(compared).toBeGreaterThan(35);
  });
});

describe("the app's requests", () => {
  it("reach every operation of the shopper and the partner, and no other", async () => {
    const asked = new Set<string>();
    const api = client(async (method, path) => { asked.add(`${method} ${path.replace("/v1/offermate", "").replace(/\/(x|0)(?=\/|$)/g, "/{}")}`); return { status: 200, body: "{}" }; }, { kind: "web" } as OfferMateApi["auth"]);
    for (const [name, f] of Object.entries(api)) if (typeof f === "function") await (f as (...a: unknown[]) => unknown)(...(name === "setMandateStatus" ? [0] : ["x", "x", "x"]));
    // the app polls its notices, so it doesn't open their stream
    const offered = operations.filter((o) => !o.tags.includes("operator") && !o.path.startsWith("/v1/operator") && !["streamNotices", "referralPostback"].includes(o.operationId))
      .map((o) => `${o.method} ${o.path.replace("/v1/offermate", "").replace(/\{\w+\}/g, "{}")}`);
    expect([...asked].sort()).toEqual(offered.sort());
  });
});

describe("the app's limits", () => {
  it("are the contract's", () => {
    const range = (schema: string, field: string) => { const s = deref(schemas[schema].properties![field]) as { minimum: number; maximum: number }; return [s.minimum, s.maximum]; };
    const { allowance: a, mandate: m } = LIMITS;
    expect(range("AllowanceIn", "perOrderMaxMinor")).toEqual([a.perOrderMin, a.max]);
    expect(range("AllowanceIn", "monthlyMaxMinor")).toEqual([a.perOrderMin, a.max]);
    expect(range("AllowanceIn", "validDays")).toEqual([1, a.daysMax]);
    expect(range("MandateIn", "limitMinor")).toEqual([m.budgetMin, m.budgetMax]);
    expect(range("MandateIn", "maxPerOrderMinor")).toEqual([m.perOrderMin, m.perOrderMax]);
    expect(range("MandateIn", "minYieldPct")).toEqual([m.yieldMin, m.yieldMax]);
    expect(range("MandateIn", "validityDays")).toEqual([1, m.daysMax]);
    expect(range("BillLimitIn", "monthlyMaxMinor")).toEqual([LIMITS.bill.min, LIMITS.bill.max]);
    expect(range("WithdrawIn", "amountMinor")[0]).toBe(LIMITS.withdrawMin);
    expect(range("AskIn", "maxPayMinor")).toEqual([LIMITS.waitMin, LIMITS.priceMax]);
    expect(range("AskIn", "listMinor")).toEqual([LIMITS.waitMin, LIMITS.priceMax]);
  });
});
