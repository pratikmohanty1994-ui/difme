// India Standard Time calendar days: the exchange books a partner's yield per IST day (yyyy-MM-dd).
const IST_MS = 5.5 * 3_600_000;
export const DAY_MS = 86_400_000;

export function istDay(atMs: number): string {
  return new Date(atMs + IST_MS).toISOString().slice(0, 10);
}

/** "23 Jan 2027" */
export function day(atMs: number): string {
  return new Date(atMs).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" });
}

/** The first instant of the IST day after `atMs`. */
export function nextIstDay(atMs: number): number {
  return (Math.floor((atMs + IST_MS) / DAY_MS) + 1) * DAY_MS - IST_MS;
}
