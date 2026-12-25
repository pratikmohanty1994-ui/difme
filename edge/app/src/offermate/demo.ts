// The demo's stand-in for the phone's own screens: the fingerprint prompt, the card company's page and the wallet.
// Each asks the person, as the real ones do, and says it is a demo; saying no does nothing.
import { bankCard } from "./money";
import type { OfferMateApi } from "./api";
import type { Device, SurfaceAction } from "./device";
import { ApiError } from "./model";

export interface Prompt {
  title: string;
  detail: string;
  /** What the person picks from; without choices they only say yes. */
  choices?: { id: string; label: string; note?: string }[];
  yes: string;
}
/** The id picked ("yes" without choices), or null when the person closed it. */
export type Ask = (p: Prompt) => Promise<string | null>;

const CONFIRM: Record<SurfaceAction, Prompt> = {
  register: { title: "Confirm your budget", detail: "Your fingerprint signs these limits. Your agents can't change them.", yes: "Use fingerprint" },
  approve: { title: "Confirm this purchase", detail: "Your fingerprint approves this one order and nothing else.", yes: "Use fingerprint" },
  revoke: { title: "End your budget?", detail: "Your agents can't buy anything after this.", yes: "Use fingerprint" },
  pause: { title: "Pause your budget?", detail: "Your agents buy nothing until you resume it.", yes: "Use fingerprint" },
  resume: { title: "Resume your budget?", detail: "Your agents can buy again, inside the same limits.", yes: "Use fingerprint" },
};
const CANCELLED = "You closed it, so nothing was done.";

export function demoDevice(device: Device, api: OfferMateApi, ask: Ask): Device {
  const need = async (p: Prompt) => {
    if (!(await ask(p))) throw new ApiError(0, CANCELLED);
  };
  return {
    ...device,
    async confirm(action, subject, digest) {
      await need(CONFIRM[action]);
      return device.confirm(action, subject, digest);
    },
    async present(link) {
      await need({ title: "Share from your wallet", detail: "OfferMate asks for two things: that you are over 18, and your masked ID. Your Aadhaar number is not shared.", yes: "Share these two" });
      return device.present(link);
    },
    async open(url) {
      await need({ title: "Your card company's page", detail: "Approve this with your card's passkey. Only you can do this, never your agents.", yes: "Approve with passkey" });
      await api.demo?.approve(url);
    },
    async openBank(url) {
      await need({ title: "Your bank's app", detail: "Your bank shows the monthly limit and asks for your fingerprint. This one is simulated: no real bank, biller or money.", yes: "Allow this limit" });
      await api.demo?.approve(url);
    },
  };
}

/** Picks a sample card and adds it; `bank` limits the choice to that bank's. False when the person closed it. */
export async function addDemoCard(api: OfferMateApi, ask: Ask, bank?: string): Promise<boolean> {
  const cards = api.demo!.cards().filter((c) => !bank || c.bank === bank);
  if (!cards.length) throw new ApiError(409, "All the sample cards are already added.");
  const last4 = await ask({
    title: bank ? `Add your ${bankCard(bank)}` : "Add a card", detail: "The card company takes the number on its own page. OfferMate only gets the bank and the last four digits.",
    choices: cards.map((c) => ({ id: c.last4, label: `${c.bank} ${c.network}`, note: `•• ${c.last4}` })), yes: "Add this card",
  });
  if (!last4) return false;
  await api.demo!.addCard(last4);
  return true;
}
