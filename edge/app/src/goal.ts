// What the person is saving for. Kept on this phone only: the bank isn't told, and nothing is worked out from it but how far
// the savings have come. No projection and no advice.
import type { Minor } from "./bank";

export interface Goal { name: string; target: Minor }

export const GOALS: Goal[] = [
  { name: "Emergency fund", target: 30_000_000 },
  { name: "Family trip", target: 20_000_000 },
  { name: "New car", target: 80_000_000 },
  { name: "First home", target: 250_000_000 },
];
export const TARGETS: Minor[] = [10_000_000, 30_000_000, 50_000_000, 100_000_000, 250_000_000];

const KEY = "crestmate.goal";

export function readGoal(store: Pick<Storage, "getItem"> = localStorage): Goal {
  try {
    const g = JSON.parse(store.getItem(KEY) ?? "null") as Partial<Goal> | null;
    if (g && typeof g.name === "string" && g.name && Number.isSafeInteger(g.target) && g.target! > 0) return { name: g.name, target: g.target! };
  } catch { /* unreadable or no storage: the first goal */ }
  return { ...GOALS[0]! };
}

export function keepGoal(g: Goal, store: Pick<Storage, "setItem"> = localStorage): void {
  try { store.setItem(KEY, JSON.stringify(g)); } catch { /* kept for this visit only */ }
}

/** How far up, 0 to 1. */
export const climbed = (saved: Minor, target: Minor): number => (target > 0 ? Math.min(1, Math.max(0, saved / target)) : 0);

/** The trail from the valley to the summit, in the picture's own units (360 × 200). */
export const TRAIL: [number, number][] = [[18, 178], [70, 166], [112, 172], [150, 146], [182, 150], [206, 118], [232, 112], [246, 82], [268, 52]];

/** The point a share of the way along the trail, and the trail walked so far. */
export function onTrail(share: number): { at: [number, number]; walked: [number, number][] } {
  const leg = (i: number) => Math.hypot(TRAIL[i + 1]![0] - TRAIL[i]![0], TRAIL[i + 1]![1] - TRAIL[i]![1]);
  const legs = TRAIL.slice(1).map((_, i) => leg(i));
  let left = Math.min(1, Math.max(0, share)) * legs.reduce((a, b) => a + b, 0);
  const walked: [number, number][] = [TRAIL[0]!];
  for (let i = 0; i < legs.length; i++) {
    const [a, b] = [TRAIL[i]!, TRAIL[i + 1]!];
    if (left < legs[i]!) {
      const f = left / legs[i]!;
      const at: [number, number] = [a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f];
      return { at, walked: [...walked, at] };
    }
    left -= legs[i]!;
    walked.push(b);
  }
  return { at: TRAIL[TRAIL.length - 1]!, walked };
}
