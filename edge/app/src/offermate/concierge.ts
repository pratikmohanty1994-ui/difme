// What the concierge books, by its names and icons, and how it finds and ranks what a person asks for.
import type { Component } from "vue";
import { BedDouble, Bus, Car, Clapperboard, Luggage, Plane, TrainFront, UtensilsCrossed } from "@lucide/vue";
import type { BookingSort, Catalog, When } from "./model";
import { landed, trusted, bestWay, type Best } from "./best";
import { arrives, booked, whenProblem, type Wish } from "./bookings";

export type Kind = BookingSort | "trip";
export const KINDS: { id: Kind; name: string; icon: Component; title: string }[] = [
  { id: "flight", name: "Flights", icon: Plane, title: "Flights" },
  { id: "train", name: "Trains", icon: TrainFront, title: "Trains" },
  { id: "bus", name: "Buses", icon: Bus, title: "Buses" },
  { id: "stay", name: "Hotels", icon: BedDouble, title: "Hotels" },
  { id: "movie", name: "Movies", icon: Clapperboard, title: "Movies" },
  { id: "dining", name: "Dining", icon: UtensilsCrossed, title: "Tables for tonight" },
  { id: "ride", name: "Cabs", icon: Car, title: "Cabs and autos" },
  { id: "trip", name: "Plan a trip", icon: Luggage, title: "Plan a trip" },
];
export const kindOfBooking = (k: Kind) => KINDS.find((x) => x.id === k)!;
export const travels = (k: Kind): boolean => k === "flight" || k === "train" || k === "bus" || k === "trip";

/** One departure, room or show, at every site that sells it, the cheapest first. */
export interface Choice { key: string; ways: Best[] }
export type Order = "price" | "time" | "rating";

export function choices(c: Catalog, banks: string[], sort: BookingSort, want: Wish & When, by: Order = "price", now = Date.now()): Choice[] {
  const groups = new Map<string, Best[]>();
  const when: When = { date: want.date, people: want.people, ...(sort === "stay" && { nights: want.nights ?? 1 }) };
  for (const p of c.products) {
    const b = p.booking;
    if (b?.sort !== sort || (b.from ? b.from !== want.from || b.to !== want.to : b.place !== want.to) || whenProblem(b, when, now)) continue;
    const key = p.model ?? p.id;
    groups.set(key, [...(groups.get(key) ?? []), bestWay(booked(p, when), c, banks, now)]);
  }
  const price = (x: Best, y: Best) => landed(x) - landed(y);
  const time = (x: Best) => x.product.booking!.time ?? "";
  const rank = { price, time: (x: Best, y: Best) => time(x).localeCompare(time(y)) || price(x, y), rating: (x: Best, y: Best) => trusted(y.product) - trusted(x.product) || price(x, y) };
  return [...groups].map(([key, ways]) => ({ key, ways: ways.sort(price) })).sort((x, y) => rank[by](x.ways[0], y.ways[0]));
}

/** The cities the catalogue books in, in the order it names them. */
export const cities = (c: Catalog | null, sort?: BookingSort): string[] => [...new Set((c?.products ?? []).flatMap((p) => (p.booking && (!sort || p.booking.sort === sort) ? [p.booking.from ?? p.booking.place!] : [])))];

export interface TripWish { from: string; to: string; date: string; nights: number; people: number; by: "flight" | "train" | "bus"; dinner: boolean; cabs: boolean; maxMinor?: number }
export interface Leg { id: string; label: string; way: Best }
const plus = (date: string, days: number) => new Date(Date.parse(date) + days * 86_400_000).toISOString().slice(0, 10);

/** Everything a trip needs, each at its best price: there, a well-rated room, a dinner, the cabs, and back. */
export function planTrip(c: Catalog, banks: string[], w: TripWish, now = Date.now()): Leg[] {
  const back = plus(w.date, w.nights), out: Leg[] = [];
  const way = (x: Choice) => x.ways[0].product;
  const add = (id: string, label: string, sort: BookingSort, want: Wish & When, good = (_: Choice) => true) => {
    const all = choices(c, banks, sort, want, "price", now), pick = all.find(good) ?? all[0];
    if (pick) out.push({ id, label, way: pick.ways[0] });
  };
  const at = { people: w.people, to: w.to };
  const liked = (x: Choice) => trusted(way(x)) >= 4;
  const go = choices(c, banks, w.by, { ...at, sort: w.by, from: w.from, date: w.date }, "price", now)[0], home = choices(c, banks, w.by, { people: w.people, sort: w.by, from: w.to, to: w.from, date: back }, "price", now)[0];
  // a cab once they have arrived, on the day they do, and one with time to spare before they leave
  const [there, night] = go ? arrives(way(go).booking!).split(" +") : ["", undefined];
  add("out", "Getting there", w.by, { ...at, sort: w.by, from: w.from, date: w.date });
  if (w.cabs && go) add("cab-in", "Cab on arrival", "ride", { ...at, sort: "ride", date: plus(w.date, Number(night ?? 0)) }, (x) => way(x).booking!.time! >= there);
  add("stay", nightsLabel(w.nights), "stay", { ...at, sort: "stay", date: w.date, nights: w.nights }, liked);
  if (w.dinner) add("dinner", "Dinner out", "dining", { ...at, sort: "dining", date: w.nights > 1 ? plus(w.date, 1) : w.date }, liked);
  if (w.cabs && home) add("cab-out", "Cab back", "ride", { ...at, sort: "ride", date: back }, (x) => minutes(way(x).booking!.time!) + 180 <= minutes(way(home).booking!.time!));
  add("back", "Coming home", w.by, { people: w.people, sort: w.by, from: w.to, to: w.from, date: back });
  return out;
}
const minutes = (hhmm: string) => Number(hhmm.slice(0, 2)) * 60 + Number(hhmm.slice(3));
const nightsLabel = (n: number) => `Your stay, ${n} ${n === 1 ? "night" : "nights"}`;
