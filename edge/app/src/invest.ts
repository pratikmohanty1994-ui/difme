// Mutual funds in the bank app (ADR-035): the customer's own orders and SIPs, executed through the order-routing, RTA
// and KRA simulators (mf-sim). Execution only: the app shows the scheme's facts and the riskometer, it does not advise.
// Money moves account to account over PH-EE; a SIP is debited NACH-style on its day each month. No UPI, no card.
//
// Through the gateway, the customer's identity comes from their token (the edge sets it), never from the page. In a
// browser (dev server, tests) a simulation answers, and everything it returns says `simulated`.
import type { Minor } from "./bank";

export interface Scheme {
  code: string;
  name: string;
  amc: string;
  category: string;
  riskometer: number; // 1..6, SEBI's six levels
  expenseRatioBps: number;
  navX4: number; // NAV in paise × 10^4
  plan: string;
  minOrder: Minor;
  simulated: boolean;
  isin?: string;
  /** SHA-256 of the scheme information document the investor is shown; sent with the order so a changed SID is refused. */
  sidSha256?: string;
}

export interface CredentialOffer { type: string; link: string; txCode?: string }

export interface Order {
  orderId: string;
  schemeCode: string;
  amount: Minor;
  folioRef: string;
  unitsX4: number;
  navX4: number;
  status: "allotted" | "refused" | "payment_failed" | "pending_settlement";
  reasons: string[];
  credentialOffer?: CredentialOffer;
  simulated: boolean;
}

export interface Folio { folioRef: string; amc: string; unitsX4: Record<string, number>; simulated: boolean }

export interface Sip {
  sipRef: string;
  folioRef: string;
  schemeCode: string;
  amount: Minor;
  debitDay: number;
  status: "active" | "paused";
  credentialOffer?: CredentialOffer;
}

export interface InvestApi {
  schemes(): Promise<Scheme[]>;
  order(schemeCode: string, amount: Minor): Promise<Order>;
  folio(ref: string): Promise<Folio>;
  registerSip(folioRef: string, schemeCode: string, amount: Minor, debitDay: number): Promise<Sip>;
}

/** The six levels of SEBI's product-labelling riskometer, as mf-sim names them. */
export const RISKOMETER = ["Low", "Low to moderate", "Moderate", "Moderately high", "High", "Very high"];

export function riskLabel(level: number): string {
  return RISKOMETER[level - 1] ?? "unknown";
}

export function nav(s: { navX4: number }): string {
  return (s.navX4 / 1_000_000).toFixed(4);
}

export function units(x4: number): string {
  return (x4 / 10_000).toFixed(4);
}

/** Units allotted for an amount at a NAV, rounded down to 4 places (as mf-sim does). */
export function unitsFor(amount: Minor, navX4: number): number {
  return Math.floor((amount * 100_000_000) / navX4);
}

let seq = 0;
/** A reference the simulators accept ([A-Za-z0-9_-], at most 64). */
export function newRef(prefix: string, now = Date.now()): string {
  return `${prefix}-${now.toString(36)}-${(seq++).toString(36)}`;
}

// ---- mf-sim wire format ---------------------------------------------------------------------------------------

interface WireScheme { code: string; name: string; amc: string; category: string; riskometer: number; expense_ratio_bps: number; nav_paise_x1e4: number; plan: string; min_order_minor: number; simulated: boolean; isin?: string; sid_sha256?: string }
interface WireCred { type: string; offer_link: string; tx_code?: string }
interface WireOrder { order_id: string; scheme_code: string; amount_minor: number; folio_ref: string; units_x1e4: number; nav_paise_x1e4: number; status: Order["status"]; reasons?: string[]; credential_offer?: WireCred; simulated: boolean }
interface WireFolio { folio_ref: string; amc: string; units_x1e4: Record<string, number>; simulated: boolean }
interface WireSip { sip_ref: string; folio_ref: string; scheme_code: string; amount_minor: number; debit_day: number; status: Sip["status"] }

const cred = (c?: WireCred): CredentialOffer | undefined => (c ? { type: c.type, link: c.offer_link, txCode: c.tx_code } : undefined);

export function fromWireScheme(s: WireScheme): Scheme {
  return { code: s.code, name: s.name, amc: s.amc, category: s.category, riskometer: s.riskometer, expenseRatioBps: s.expense_ratio_bps, navX4: s.nav_paise_x1e4, plan: s.plan, minOrder: s.min_order_minor, simulated: s.simulated, isin: s.isin, sidSha256: s.sid_sha256 };
}

export function fromWireOrder(o: WireOrder): Order {
  return { orderId: o.order_id, schemeCode: o.scheme_code, amount: o.amount_minor, folioRef: o.folio_ref, unitsX4: o.units_x1e4, navX4: o.nav_paise_x1e4, status: o.status, reasons: o.reasons ?? [], credentialOffer: cred(o.credential_offer), simulated: o.simulated };
}

/** A call to the bank's gateway through the shell (bank_call): the shell adds the customer's token. */
export type BankCall = (method: string, path: string, body?: unknown, idempotencyKey?: string) => Promise<{ status: number; body: string }>;

async function json<T>(r: Promise<{ status: number; body: string }>, ok: number[] = [200, 201]): Promise<T> {
  const { status, body } = await r;
  const v = body ? JSON.parse(body) : {};
  if (!ok.includes(status)) throw new Error(v.error ?? `HTTP ${status}`);
  return v as T;
}

/** mf-sim through the gateway. The investor and account are the signed-in customer's: the edge sets them from the token. */
export function gatewayInvest(call: BankCall): InvestApi {
  const sids = new Map<string, string>(); // scheme code -> the SID hash the investor was shown with the catalogue
  return {
    schemes: async () => {
      const list = (await json<WireScheme[]>(call("GET", "/mf/v1/schemes"))).map(fromWireScheme);
      for (const s of list) if (s.sidSha256) sids.set(s.code, s.sidSha256);
      return list;
    },
    order: async (schemeCode, amount) => {
      const id = newRef("ord");
      const sid = sids.get(schemeCode);
      // 422 is an answered refusal (bounds, KRA, SID, payment): the order carries the reasons; 202 settles later
      return fromWireOrder(await json<WireOrder>(call("POST", "/mf/v1/investor/orders", { order_id: id, scheme_code: schemeCode, amount_minor: amount, ...(sid ? { sid_sha256: sid } : {}) }, id), [201, 202, 422]));
    },
    folio: async (ref) => {
      const f = await json<WireFolio>(call("GET", `/rta/v1/folios/${encodeURIComponent(ref)}`));
      return { folioRef: f.folio_ref, amc: f.amc, unitsX4: f.units_x1e4, simulated: f.simulated };
    },
    registerSip: async (folioRef, schemeCode, amount, debitDay) => {
      const ref = newRef("sip");
      const r = await json<{ sip: WireSip; credential_offer?: WireCred }>(call("POST", "/mf/v1/sips", { sip_ref: ref, folio_ref: folioRef, scheme_code: schemeCode, amount_minor: amount, debit_day: debitDay, mandate_ref: newRef("nach") }, ref));
      const p = r.sip;
      return { sipRef: p.sip_ref, folioRef: p.folio_ref, schemeCode: p.scheme_code, amount: p.amount_minor, debitDay: p.debit_day, status: p.status, credentialOffer: cred(r.credential_offer) };
    },
  };
}

// ---- Simulation -----------------------------------------------------------------------------------------------

const CATALOG: Scheme[] = [
  ["SIM-LC-01", "Simulated Large Cap Fund", "amc-sim-a", "Equity: Large Cap", 6, 95, 523_412_345, 100_00],
  ["SIM-IDX-01", "Simulated Nifty-style Index Fund", "amc-sim-a", "Other: Index Fund", 6, 20, 198_220_000, 100_00],
  ["SIM-BAF-01", "Simulated Balanced Advantage Fund", "amc-sim-b", "Hybrid: Balanced Advantage", 5, 70, 312_005_500, 500_00],
  ["SIM-CB-01", "Simulated Corporate Bond Fund", "amc-sim-b", "Debt: Corporate Bond", 3, 35, 289_900_120, 500_00],
  ["SIM-LIQ-01", "Simulated Liquid Fund", "amc-sim-b", "Debt: Liquid", 2, 15, 3_456_789_000, 500_00],
  ["SIM-SC-01", "Simulated Small Cap Fund", "amc-sim-a", "Equity: Small Cap", 6, 75, 145_670_000, 100_00],
].map(([code, name, amc, category, riskometer, expenseRatioBps, navX4, minOrder]) => ({
  code, name, amc, category, riskometer, expenseRatioBps, navX4, plan: "direct", minOrder, simulated: true,
} as Scheme));

/** The same rules as mf-sim: scheme minimum, balance, one folio per fund house; the first folio offers a MutualFundFolioVC. */
export function simulatedInvest(balance = { minor: 8_425_050 }): InvestApi {
  const folios = new Map<string, Folio>();
  let n = 0;
  return {
    schemes: async () => structuredClone(CATALOG),
    order: async (schemeCode, amount) => {
      const s = CATALOG.find((x) => x.code === schemeCode);
      if (!s) throw new Error(`no scheme ${schemeCode}`);
      if (!Number.isInteger(amount) || amount <= 0) throw new Error("enter a positive amount");
      const base = { orderId: `ord-sim-${++n}`, schemeCode, amount, navX4: s.navX4, simulated: true };
      if (amount < s.minOrder) return { ...base, folioRef: "", unitsX4: 0, status: "refused", reasons: [`below the scheme minimum of ${s.minOrder / 100}`] };
      if (amount > balance.minor) return { ...base, folioRef: "", unitsX4: 0, status: "payment_failed", reasons: ["not enough balance"] };
      balance.minor -= amount;
      let f = [...folios.values()].find((x) => x.amc === s.amc);
      const first = !f;
      if (!f) {
        f = { folioRef: `SIM-FOLIO-${folios.size + 1}`, amc: s.amc, unitsX4: {}, simulated: true };
        folios.set(f.folioRef, f);
      }
      const u = unitsFor(amount, s.navX4);
      f.unitsX4[schemeCode] = (f.unitsX4[schemeCode] ?? 0) + u;
      const offer = first ? { type: "MutualFundFolioVC", link: `openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foffers%2Ffolio-${n}`, txCode: "123456" } : undefined;
      return { ...base, folioRef: f.folioRef, unitsX4: u, status: "allotted", reasons: [], credentialOffer: offer };
    },
    folio: async (ref) => {
      const f = folios.get(ref);
      if (!f) throw new Error("no such folio");
      return structuredClone(f);
    },
    registerSip: async (folioRef, schemeCode, amount, debitDay) => {
      const s = CATALOG.find((x) => x.code === schemeCode);
      const f = folios.get(folioRef);
      if (!s) throw new Error(`no scheme ${schemeCode}`);
      if (!Number.isInteger(debitDay) || debitDay < 1 || debitDay > 28) throw new Error("debit day: 1-28");
      if (amount < s.minOrder) throw new Error(`at least the scheme minimum of ${s.minOrder / 100}`);
      if (!f || f.amc !== s.amc) throw new Error(`a folio with ${s.amc} is required (make a first purchase)`);
      const sipRef = `sip-sim-${++n}`;
      return { sipRef, folioRef, schemeCode, amount, debitDay, status: "active", credentialOffer: { type: "SIPMandateVC", link: `openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foffers%2F${sipRef}`, txCode: "123456" } };
    },
  };
}
