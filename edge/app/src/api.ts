// The wallet core (edge/core) through Tauri commands (src-tauri/src/lib.rs). Outside Tauri (browser dev server,
// tests) a stand-in with the same behaviour answers, so the UI can be developed and tested without the native shell.
import { invoke, isTauri } from "@tauri-apps/api/core";

export interface Payment {
  id: string;
  payee: string;
  amountMinor: number;
  currency: string;
  createdMs: number;
  status: string;
}

export interface WalletStatus {
  walletId: string;
  deviceId: string;
  currency: string;
  ledgerBalance: number;
  rightsAvailable: number;
  offlineSpent: number;
  pendingCount: number;
  payments: Payment[];
  hubConfigured: boolean;
  /** As edge/core SyncReport: what waits for the next sync is in retryLater, and why in lastError; refusedLater counts
   *  payments the bank had taken and then refused, catchUpError says why it could not be asked about them. */
  lastSync: { attempted: number; accepted: number; duplicate: number; rejected: number; retryLater: number; lastError: string | null; refusedLater: number; catchUpError: string | null } | null;
  rule: string;
  fraudModel: string;
}

export interface Attestation {
  deviceId: string;
  securityLevel: string;
  eatProfile: string;
  ruleSha256: string;
  selfCheck: boolean;
  caveats: string[];
}

/** WAITING: a phone that is linked already has to approve this one; both show the code. freeAt: from then on it needs no phone's word. */
export type Linking = { state: "LINKED"; status: WalletStatus } | { state: "WAITING"; code: string; freeAt: string | null };

export interface WalletApi {
  status(): Promise<WalletStatus>;
  payOffline(payee: string, amountMinor: number): Promise<Payment>;
  sync(): Promise<WalletStatus>;
  /** Gives up rights to spend offline; the bank puts the money back into the account. */
  giveBack(amountMinor: number): Promise<WalletStatus>;
  /** Asks the bank to let this phone pay from the signed-in customer's account. While it waits, asking again tells what became of it. */
  link(): Promise<Linking>;
  /** This phone's signed yes or no to another one; code: the one the human compared. */
  answerPhone(request: string, code: string, approve: boolean): Promise<void>;
  attestation(): Promise<Attestation>;
  /** Opens an embedded DiscountAI role app in its own window (ADR-020). */
  openApp(name: RoleApp): Promise<void>;
}

/** The DiscountAI role apps the wallet embeds (scripts/embed-pwas.sh): ShopBot (buyer) and Buying Partner (investor). */
export type RoleApp = "shopbot" | "investor";
export const ROLE_APPS: { name: RoleApp; title: string }[] = [
  { name: "shopbot", title: "ShopBot AI" },
  { name: "investor", title: "Buying Partner" },
];

const tauri: WalletApi = {
  status: () => invoke("wallet_status"),
  payOffline: (payee, amountMinor) => invoke("pay_offline", { payee, amountMinor }),
  sync: () => invoke("sync"),
  giveBack: (amountMinor) => invoke("give_back", { amountMinor }),
  link: () => invoke("link_phone"),
  answerPhone: (request, code, approve) => invoke("answer_phone", { request, code, approve }),
  attestation: () => invoke("attestation"),
  openApp: (name) => invoke("open_app", { name }),
};

/** Browser stand-in: the same rules as the core's demo provisioning (offline rights 2,000.00, limit per payment). */
export function standIn(): WalletApi {
  const s: WalletStatus = {
    walletId: "wallet-demo", deviceId: "browser", currency: "INR", ledgerBalance: 1_000_000, rightsAvailable: 200_000,
    offlineSpent: 0, pendingCount: 0, payments: [], hubConfigured: false, lastSync: null,
    rule: "offline-limit (stand-in)", fraudModel: "none",
  };
  return {
    status: async () => structuredClone(s),
    payOffline: async (payee, amountMinor) => {
      if (!payee.trim() || !Number.isInteger(amountMinor) || amountMinor <= 0) throw new Error("payee and a positive amount are required");
      if (amountMinor > s.rightsAvailable) throw new Error(`not enough offline spending rights: need ${amountMinor}, hold ${s.rightsAvailable}`);
      const p: Payment = { id: `pay-${s.payments.length + 1}`, payee, amountMinor, currency: s.currency, createdMs: Date.now(), status: "PENDING" };
      s.payments.unshift(p);
      s.rightsAvailable -= amountMinor;
      s.offlineSpent += amountMinor;
      s.pendingCount++;
      return p;
    },
    sync: async () => {
      throw new Error("no hub configured (stand-in)");
    },
    giveBack: async () => {
      throw new Error("not in the stand-in");
    },
    link: async () => {
      throw new Error("a phone is linked in the DIFME wallet app");
    },
    answerPhone: async () => {
      throw new Error("only a linked phone can answer");
    },
    attestation: async () => ({ deviceId: "browser", securityLevel: "none", eatProfile: "stand-in", ruleSha256: "", selfCheck: false, caveats: ["not running in the app: no key store"] }),
    openApp: async () => {
      throw new Error("the shopping apps open inside the DIFME wallet app");
    },
  };
}

/** A wallet belongs to an account once the bank has named one (a UUID); before that it only shows how it works. */
export const linked = (s: WalletStatus): boolean => /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(s.walletId);

/** Keeps a linked phone up to date while the app is open: at the start, when the network is back, when the app is looked at
 * again. A sync that fails is tried at the next of these. Returns how to stop. */
export function keepSynced(w: WalletApi, everyMs = 30_000): () => void {
  let last = -Infinity;
  const go = async () => {
    if (document.visibilityState === "hidden" || Date.now() - last < everyMs) return;
    last = Date.now();
    const s = await w.status();
    if (s.hubConfigured && linked(s)) await w.sync();
  };
  const on = () => void go().catch(() => {});
  window.addEventListener("online", on);
  document.addEventListener("visibilitychange", on);
  on();
  return () => {
    window.removeEventListener("online", on);
    document.removeEventListener("visibilitychange", on);
  };
}

export const api: WalletApi = isTauri() ? tauri : standIn();

export function money(minor: number, currency: string): string {
  return new Intl.NumberFormat("en-IN", { style: "currency", currency }).format(minor / 100);
}
