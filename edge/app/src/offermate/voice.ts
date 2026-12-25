// Hearing the person on their own phone (ADR-048). The window records while the sheet listens and hands the sound to the
// Rust side, which writes the words (src-tauri/src/voice.rs). No sound is stored or sent anywhere.
import { invoke, isTauri } from "@tauri-apps/api/core";
import worklet from "./mic.worklet.js?url&no-inline";

export type Spoken = "en" | "hi";
export interface VoiceStatus { can: boolean; english: boolean; hindi: boolean; fetching: boolean }
export const SPOKEN: { id: Spoken; name: string; note: string; mb: number }[] = [
  { id: "en", name: "English", note: "Indian English, spoken naturally", mb: 57 },
  { id: "hi", name: "हिन्दी", note: "Hindi, or Hindi with English in it", mb: 181 },
];

/** What the sheet needs from the phone; the tests give their own. */
export interface Ear {
  status(): Promise<VoiceStatus>;
  fetch(lang: Spoken, progress: (part: number) => void): Promise<void>;
  forget(): Promise<void>;
  /** Listens until the person stops talking, or `stop`; `level` is how loud it is, 0 to 1. The words, or "" for none. */
  listen(lang: Spoken, names: string, level: (l: number) => void): { stop(): void; cancel(): void; words: Promise<string> };
}

const RATE = 16_000;
export const LONGEST_MS = 15_000;
/** Quiet for this long after some words, the person is done. */
const DONE_MS = 1_100;

/** When the person has finished: some speech, then quiet. Fed 100 ms at a time; the room's own noise sets the bar. */
export function endpoint() {
  let room = 0.02, loud = 0, quiet = 0, ms = 0;
  return (part: Float32Array): { level: number; done: boolean } => {
    const rms = Math.sqrt(part.reduce((n, x) => n + x * x, 0) / part.length), speaking = rms > Math.max(0.008, room * 2.5);
    ms += 100;
    if (speaking) { loud += 100; quiet = 0; } else { quiet += 100; room = room * 0.8 + rms * 0.2; }
    return { level: Math.min(1, rms * 8), done: ms >= LONGEST_MS || (loud >= 300 && quiet >= DONE_MS) || (loud < 300 && ms >= 7_000) };
  };
}

export function pcm16(parts: Float32Array[]): string {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0) * 2), view = new DataView(out.buffer);
  let at = 0;
  for (const p of parts) for (const x of p) { view.setInt16(at, Math.max(-1, Math.min(1, x)) * 32767, true); at += 2; }
  let s = "";
  for (let i = 0; i < out.length; i += 0x8000) s += String.fromCharCode(...out.subarray(i, i + 0x8000));
  return btoa(s);
}

const why = (e: unknown): Error => {
  if (e instanceof DOMException) return new Error(e.name === "NotAllowedError" ? "OfferMate can't use the microphone. Allow it in your phone's settings for this app." : "The microphone isn't free. Close the other app that uses it.");
  return new Error(typeof e === "string" ? e : e instanceof Error ? e.message : "Listening failed. Try again.");
};

function phoneEar(): Ear {
  return {
    status: () => invoke<VoiceStatus>("voice_status"),
    async fetch(lang, progress) {
      const { getCurrentWebviewWindow } = await import("@tauri-apps/api/webviewWindow");
      const off = await getCurrentWebviewWindow().listen<{ done: number; of: number }>("voice-progress", (e) => progress(e.payload.done / e.payload.of));
      try { await invoke("voice_fetch", { language: lang }); } catch (e) { throw why(e); } finally { off(); }
    },
    forget: () => invoke("voice_forget"),
    listen(lang, names, level) {
      const parts: Float32Array[] = [];
      let end!: (keep: boolean) => void;
      const ended = new Promise<boolean>((r) => { end = r; });
      void invoke("voice_ready", { language: lang }).catch(() => undefined); // loads while they speak; voice_hear says what failed
      const words = (async () => {
        let stream: MediaStream | undefined, audio: AudioContext | undefined;
        try {
          stream = await navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
          audio = new AudioContext({ sampleRate: RATE });
          await audio.audioWorklet.addModule(worklet);
          const node = new AudioWorkletNode(audio, "om-mic", { numberOfOutputs: 0 }), heard = endpoint();
          node.port.onmessage = (e: MessageEvent<Float32Array>) => {
            parts.push(e.data);
            const h = heard(e.data);
            level(h.level);
            if (h.done) end(true);
          };
          audio.createMediaStreamSource(stream).connect(node);
          await audio.resume();
          if (!(await ended)) return "";
        } catch (e) {
          throw why(e);
        } finally {
          stream?.getTracks().forEach((t) => t.stop());
          void audio?.close();
        }
        try { return await invoke<string>("voice_hear", { pcm: pcm16(parts), language: lang, names }); } catch (e) { throw why(e); }
      })();
      return { stop: () => end(true), cancel: () => end(false), words };
    },
  };
}

let given: Ear | null | undefined;
/** The phone's ear, or none where the app can't hear (a browser). */
export const ear = (): Ear | null => (given === undefined ? (given = isTauri() ? phoneEar() : null) : given);
export const useEar = (e: Ear | null | undefined): void => { given = e; };

/** The words of this app the engine should expect: how people ask, the stores and the cities. */
export function expected(stores: string[], cities: string[]): string {
  return `Book a flight to Goa on Saturday for two people. Recharge my mobile for a full year. Pay the electricity bill. Pause my mandate. Show me what I earn this month. Up to 25,000 an order and 75,000 a month. OfferMate, ${[...new Set([...stores.slice(0, 30), ...cities.slice(0, 12)])].join(", ")}.`;
}
