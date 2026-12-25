// How links reach the standalone wallet (ADR-039): the OS opens it with a bank's openid-credential-offer:// link or a
// verifier's openid4vp:// request (handed over by the shell once, then as "wallet-link" events), or the holder scans a QR code.
// Outside the app, a page opened with ?offer=<link> stands in for the deep link (simulation and tests).
import { invoke, isTauri } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";

export const LINK = /^(openid-credential-offer:\/\/\?credential_offer(_uri)?=|openid4vp:\/\/[^?]*\?.)/;

export interface LinkSource {
  /** The link the wallet was opened with, once. */
  initial(): Promise<string | null>;
  /** Later links (the wallet already running); returns a stop function. */
  watch(on: (link: string) => void): Promise<() => void>;
}

const tauri: LinkSource = {
  initial: () => invoke<string | null>("wallet_launch_link"),
  watch: (on) => listen<string>("wallet-link", (e) => { if (LINK.test(e.payload)) on(e.payload); }),
};

export function queryLinks(search = typeof location === "undefined" ? "" : location.search): LinkSource {
  return {
    initial: async () => {
      const l = new URLSearchParams(search).get("offer");
      return l && LINK.test(l) ? l : null;
    },
    watch: async () => () => {},
  };
}

export const links: LinkSource = isTauri() ? tauri : queryLinks();

/** The demo app's examples: what a bank, a fund house or a shop would send by link or QR code. */
export const DEMO = {
  code: "123456",
  tries: [
    { title: "A broker asks for your bank account", text: "You see what is asked, and only that is shared", link: "openid4vp://?client_id=demo&vct=BankAccountVC" },
    { title: "Your fund house sends a folio credential", text: "Added with the code it texted you", link: "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fvc.difme.local%2Foid4vci%2Foffers%2Ffolio-1" },
  ],
};

/** This wallet's link in a QR code on an image; null when there is none. */
export interface QrReader {
  read(image: Blob): Promise<string | null>;
}

interface Detector { detect(source: ImageBitmapSource): Promise<{ rawValue: string }[]> }
type DetectorCtor = new (o: { formats: string[] }) => Detector;

export const qr: QrReader = {
  read: async (image) => {
    const photo = await createImageBitmap(image);
    // the web view's own reader where there is one; Android's web view has none
    const Ctor = (globalThis as unknown as { BarcodeDetector?: DetectorCtor }).BarcodeDetector;
    if (Ctor) {
      const codes = await new Ctor({ formats: ["qr_code"] }).detect(photo).catch(() => []);
      const link = codes.map((c) => c.rawValue).find((v) => LINK.test(v));
      if (link) return link;
    }
    const { default: jsQR } = await import("jsqr");
    // a camera's full photo is slow to search and noisy: smaller first
    for (const side of [800, 1600]) {
      const scale = Math.min(1, side / Math.max(photo.width, photo.height));
      const canvas = document.createElement("canvas");
      canvas.width = Math.max(1, Math.round(photo.width * scale));
      canvas.height = Math.max(1, Math.round(photo.height * scale));
      const ctx = canvas.getContext("2d", { willReadFrequently: true });
      if (!ctx) return null;
      ctx.drawImage(photo, 0, 0, canvas.width, canvas.height);
      const code = jsQR(ctx.getImageData(0, 0, canvas.width, canvas.height).data, canvas.width, canvas.height);
      if (code && LINK.test(code.data)) return code.data;
    }
    return null;
  },
};
