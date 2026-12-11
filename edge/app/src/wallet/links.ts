// How offer links reach the standalone wallet (ADR-039): the OS opens it with an openid-credential-offer:// link (deep
// link, handed over by the shell once and then as "credential-offer-link" events), or the holder scans a QR code.
// Outside the app, a page opened with ?offer=<link> stands in for the deep link (simulation and tests).
import { invoke, isTauri } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";

export const OFFER = /^openid-credential-offer:\/\/\?credential_offer(_uri)?=/;

export interface LinkSource {
  /** The link the wallet was opened with, once. */
  initial(): Promise<string | null>;
  /** Later links (the wallet already running); returns a stop function. */
  watch(on: (link: string) => void): Promise<() => void>;
}

const tauri: LinkSource = {
  initial: () => invoke<string | null>("wallet_launch_link"),
  watch: (on) => listen<string>("credential-offer-link", (e) => { if (OFFER.test(e.payload)) on(e.payload); }),
};

export function queryLinks(search = typeof location === "undefined" ? "" : location.search): LinkSource {
  return {
    initial: async () => {
      const l = new URLSearchParams(search).get("offer");
      return l && OFFER.test(l) ? l : null;
    },
    watch: async () => () => {},
  };
}

export const links: LinkSource = isTauri() ? tauri : queryLinks();

/** A QR code's text from an image, where the web view can read barcodes (BarcodeDetector); null otherwise. */
export interface QrReader {
  available(): boolean;
  read(image: Blob): Promise<string | null>;
}

interface Detector { detect(source: ImageBitmapSource): Promise<{ rawValue: string }[]> }
type DetectorCtor = new (o: { formats: string[] }) => Detector;

export const qr: QrReader = {
  available: () => typeof globalThis !== "undefined" && "BarcodeDetector" in globalThis && typeof createImageBitmap === "function",
  read: async (image) => {
    const Ctor = (globalThis as unknown as { BarcodeDetector: DetectorCtor }).BarcodeDetector;
    const codes = await new Ctor({ formats: ["qr_code"] }).detect(await createImageBitmap(image));
    return codes.map((c) => c.rawValue).find((v) => OFFER.test(v)) ?? null;
  },
};
