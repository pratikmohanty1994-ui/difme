import { describe, expect, it } from "vitest";
import { climbed, GOALS, keepGoal, onTrail, readGoal, TRAIL } from "./goal";

describe("the goal", () => {
  it("is kept on the phone and survives an unreadable store", () => {
    const m = new Map<string, string>();
    const store = { getItem: (k: string) => m.get(k) ?? null, setItem: (k: string, v: string) => void m.set(k, v) };
    expect(readGoal(store)).toEqual(GOALS[0]);
    keepGoal({ name: "First home", target: 250_000_000 }, store);
    expect(readGoal(store)).toEqual({ name: "First home", target: 250_000_000 });
    for (const bad of ["{", "null", '{"name":"x","target":-1}', '{"name":"","target":5}', '{"name":"x","target":"9"}']) {
      expect(readGoal({ getItem: () => bad })).toEqual(GOALS[0]);
    }
    expect(() => keepGoal(GOALS[0]!, { setItem: () => { throw new Error("full"); } })).not.toThrow();
  });

  it("goes from the valley to the summit and no further", () => {
    expect(climbed(5, 10)).toBe(0.5);
    expect(climbed(30, 10)).toBe(1);
    expect(climbed(-1, 10)).toBe(0);
    expect(climbed(5, 0)).toBe(0);
    expect(onTrail(0).at).toEqual(TRAIL[0]);
    expect(onTrail(1).at).toEqual(TRAIL.at(-1));
    expect(onTrail(1).walked).toEqual(TRAIL);
    const [a, b] = [onTrail(0.3), onTrail(0.6)];
    expect(b.at[0]).toBeGreaterThan(a.at[0]);
    expect(b.walked.length).toBeGreaterThan(a.walked.length);
  });
});
