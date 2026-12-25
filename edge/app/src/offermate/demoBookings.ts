// The demo's bookable things: made-up departures, rooms, shows, tables and rides between four cities, at made-up prices,
// marked Example like every product of the demo. Real ones come from the operator's catalogue.
import type { Booking, Coupon, Offer, Payable, Product, ProductKind } from "./model";

const r = (rupees: number) => rupees * 100;
export const CITIES = ["Mumbai", "Goa", "Bengaluru", "Delhi"] as const;
/** Road kilometres. */
const KM: Record<string, number> = { "Goa-Mumbai": 590, "Bengaluru-Mumbai": 980, "Delhi-Mumbai": 1420, "Bengaluru-Goa": 560, "Delhi-Goa": 1910, "Bengaluru-Delhi": 2150 };
const km = (a: string, b: string) => KM[[a, b].sort().join("-")];
const round = (x: number, to: number) => Math.round(x / to) * to;

const out: Product[] = [];
let n = 0;
/** One thing at several sites: [store, price in rupees]. */
function add(name: string, category: string, kind: ProductKind, booking: Booking, sites: [string, number][], rating: number, ratings: number) {
  const model = `bk-${++n}`;
  sites.forEach(([store, rupees], i) => out.push({ id: `${model}-${i + 1}`, name, category, store, listMinor: r(rupees), kind, model, rating, ratings: Math.round(ratings / (i + 1)), booking }));
}

for (const from of CITIES) for (const to of CITIES) {
  if (from === to) continue;
  const d = km(from, to), air = round(60 + d / 13, 5);
  const fare = round(2400 + d * 1.55, 50);
  ([["06:15", 1, "Example Air 214, non-stop"], ["11:40", 1.16, "Sample Jet 507, non-stop"], ["20:05", 0.93, "Example Air 288, non-stop"]] as const).forEach(([time, x, detail], i) => {
    const f = round(fare * x, 10);
    add(`${from} to ${to} flight`, "Flights", "plane", { sort: "flight", from, to, time, minutes: air, detail, refund: i === 1 ? "Change for ₹1,500, no refund" : "No refund if you cancel" },
      [["makemytrip", f], ["goibibo", f + 90], ["skyscanner", f - 60]], 4.2 + (i === 0 ? 0.2 : 0), 8400);
  });
  add(`${from} to ${to} train`, "Trains", "train", { sort: "train", from, to, time: "16:35", minutes: round((d / 68) * 60, 5), detail: "Sample Express, 3-tier AC", refund: "Railway cancellation charges apply" },
    [["irctc", round(420 + d * 1.12, 5)], ["makemytrip", round(440 + d * 1.12, 5)], ["redbus", round(445 + d * 1.12, 5)]], 4.1, 15300);
  if (d < 1100) ([["21:30", "Example Travels, AC sleeper"], ["18:45", "Sample Coaches, AC seater"]] as const).forEach(([time, detail], i) =>
    add(`${from} to ${to} bus`, "Buses", "bus", { sort: "bus", from, to, time, minutes: round((d / 52) * 60, 5), detail, refund: "Free to cancel up to 12 h before" },
      [["redbus", round((i ? 780 : 1150) + d * 0.7, 10)], ["makemytrip", round((i ? 810 : 1190) + d * 0.7, 10)]], i ? 3.9 : 4.4, 5200));
}
const AREAS: Record<string, [string, string]> = { Mumbai: ["Bandra", "Colaba"], Goa: ["Calangute", "Panaji"], Bengaluru: ["Indiranagar", "MG Road"], Delhi: ["Connaught Place", "Aerocity"] };
for (const city of CITIES) {
  const [one, two] = AREAS[city];
  add(`Example Bay Hotel, ${one}`, "Hotels", "bed", { sort: "stay", place: city, time: "14:00", detail: `${one}. Breakfast, pool, free wifi`, refund: "Free to cancel until the day before" }, [["makemytrip", 5400], ["goibibo", 5250]], 4.4, 3900);
  add(`Sample Suites, ${two}`, "Hotels", "bed", { sort: "stay", place: city, time: "13:00", detail: `${two}. Breakfast, gym`, refund: "Free to cancel until the day before" }, [["makemytrip", 3650], ["goibibo", 3590]], 4.1, 2700);
  add(`Cosy Example Rooms, ${one}`, "Hotels", "bed", { sort: "stay", place: city, time: "12:00", detail: `${one}. Clean and simple, near the centre`, refund: "No refund" }, [["goibibo", 1890], ["makemytrip", 1960]], 3.8, 1400);
  for (const [film, time, minutes, price] of [["The Last Monsoon", "18:30", 142, 380], ["Orbit Nine, 3D", "21:15", 128, 460], ["Chai at Midnight", "15:45", 117, 290]] as const)
    add(film, "Movies", "film", { sort: "movie", place: city, time, minutes, detail: `Sample Cinema, ${one}. Recliner row`, refund: "No refund" }, [["bookmyshow", price], ["district", price + 10]], film === "Orbit Nine, 3D" ? 4.5 : 4.1, 22100);
  add(`The Example Table, ${one}`, "Dining", "dining", { sort: "dining", place: city, time: "20:00", detail: `${one}. Set dinner, 5 courses, coastal`, refund: "Free to cancel up to 2 h before" }, [["district", 1450], ["dineout", 1399]], 4.6, 4100);
  add(`Sample Rooftop Kitchen, ${two}`, "Dining", "dining", { sort: "dining", place: city, time: "19:30", detail: `${two}. Buffet with a view, veg and non-veg`, refund: "Free to cancel up to 2 h before" }, [["dineout", 899], ["district", 949]], 4.3, 6800);
  for (const [what, time, detail, price] of [["Airport cab", "09:00", "Sedan for 4, tolls included", 780], ["Airport cab, late", "22:30", "Sedan for 4, tolls included", 860], ["Auto across town", "10:00", "Auto for 3, fixed fare", 210]] as const)
    add(`${what} in ${city}`, "Rides", "cab", { sort: "ride", place: city, time, minutes: price > 500 ? 55 : 30, detail: `${detail}. Driver found on the open network`, refund: "Free to cancel until the driver sets off" }, [["ondc", price]], 4.3, 9700);
}

/** Groceries in minutes: ordinary goods, delivered by the quick stores. */
const quick = (id: string, name: string, model: string, prices: [string, number, number][], rating: number) =>
  prices.map(([store, rupees, delivery], i): Product => ({ id: `${id}-${i + 1}`, name, category: "Groceries", store, listMinor: r(rupees), kind: "grocery", model, rating, ratings: 5400 - i * 900, deliveryMinor: r(delivery) }));
export const QUICK_GOODS: Product[] = [
  ...quick("q1", "Week's basics: milk, bread, eggs, fruit", "qk-basics", [["blinkit", 742, 0], ["zepto", 728, 15], ["instamart", 755, 0], ["bigbasket", 719, 30]], 4.4),
  ...quick("q2", "Rice, dal, atta and oil for a month", "qk-staples", [["blinkit", 1980, 0], ["zepto", 1995, 0], ["bigbasket", 1899, 0]], 4.5),
  ...quick("q3", "Movie night: popcorn, juice, ice cream", "qk-movie", [["zepto", 610, 0], ["blinkit", 625, 0], ["instamart", 699, 0]], 4.3),
  ...quick("q4", "Cleaning kit for the home", "qk-clean", [["instamart", 1180, 0], ["bigbasket", 1120, 0], ["blinkit", 1210, 0]], 4.2),
];
const drug = (id: string, name: string, prices: [string, number, number][], rating: number) =>
  quick(id, name, `rx-${id}`, prices, rating).map((p): Product => ({ ...p, category: "Medicines", kind: "medicine" }));
/** Health goods anyone may buy; prescription medicines are never in the catalogue. */
export const HEALTH_GOODS: Product[] = [
  ...drug("m1", "Vitamin D and calcium, 3 months", [["apollo", 1140, 0], ["pharmeasy", 1085, 0], ["onemg", 1110, 0]], 4.4),
  ...drug("m2", "Blood pressure monitor", [["onemg", 2190, 0], ["apollo", 2240, 0], ["pharmeasy", 2149, 49]], 4.5),
  ...drug("m3", "First-aid kit for the family", [["pharmeasy", 899, 0], ["apollo", 925, 0], ["onemg", 910, 0]], 4.3),
  ...drug("m4", "Protein powder, 1 kg", [["onemg", 2650, 0], ["pharmeasy", 2590, 0], ["apollo", 2720, 0]], 4.2),
];

const payable = (id: string, name: string, bill: Payable, rupees: number, gap = 0): Product[] =>
  ["paytm", "mobikwik", "freecharge"].map((store, i) => ({ id: `${id}-${i + 1}`, name, category: BILL_CATEGORY[bill.sort], store, listMinor: r(rupees + i * gap), kind: "bill", model: `pay-${id}`, bill }));
const BILL_CATEGORY = { mobile: "Mobile recharge", dth: "DTH recharge", broadband: "Broadband", electricity: "Electricity", gas: "Gas", water: "Water" } as const;
const mobile = { sort: "mobile", account: "mobile number", min: 10, max: 10, digits: true } as const, dth = { sort: "dth", account: "subscriber ID", min: 8, max: 11, digits: true } as const, net = { sort: "broadband", account: "account ID", min: 6, max: 16 } as const;
const due = { account: "consumer number", min: 6, max: 16, open: true, detail: "Pay the amount on this month's bill" } as const;
export const PAYABLES: Product[] = [
  ...payable("u1", "Example Mobile, 28 days", { ...mobile, detail: "2 GB a day, unlimited calls" }, 349),
  ...payable("u2", "Example Mobile, 84 days", { ...mobile, detail: "1.5 GB a day, unlimited calls" }, 859),
  ...payable("u3", "Example Mobile, a full year", { ...mobile, detail: "2.5 GB a day, unlimited calls" }, 3599),
  ...payable("u4", "Sample DTH, 1 month HD pack", { ...dth, detail: "212 channels, 44 in HD" }, 499),
  ...payable("u5", "Sample DTH, 6 months HD pack", { ...dth, detail: "212 channels, 44 in HD" }, 2799),
  ...payable("u6", "Example Fibre, 3 months, 100 Mbps", { ...net, detail: "Unlimited, with 12 streaming apps" }, 2397),
  ...payable("u7", "Example Fibre, 1 year, 200 Mbps", { ...net, detail: "Unlimited, with 15 streaming apps" }, 11988),
  ...payable("u8", "Example Power Company", { ...due, sort: "electricity" }, 1),
  ...payable("u9", "Sample City Gas", { ...due, sort: "gas" }, 1),
  ...payable("u10", "Sample Water Board", { ...due, sort: "water" }, 1),
];
export const BOOKABLE: Product[] = out;

export const BOOKING_OFFERS: Offer[] = [
  { id: "t1", store: "makemytrip", bank: "HDFC Bank", pct: 12, capMinor: r(3000), minOrderMinor: r(3000) },
  { id: "t2", store: "makemytrip", bank: "ICICI Bank", pct: 10, capMinor: r(1500), minOrderMinor: r(2000) },
  { id: "t3", store: "goibibo", bank: "Axis Bank", pct: 12, capMinor: r(2500), minOrderMinor: r(1500) },
  { id: "t4", store: "goibibo", bank: "SBI Card", pct: 10, capMinor: r(2000), minOrderMinor: r(2500) },
  { id: "t5", store: "redbus", bank: "HDFC Bank", pct: 15, capMinor: r(400), minOrderMinor: r(700) },
  { id: "t6", store: "redbus", bank: "Axis Bank", pct: 12, capMinor: r(300), minOrderMinor: r(500) },
  { id: "t7", store: "bookmyshow", bank: "ICICI Bank", pct: 25, capMinor: r(350), minOrderMinor: r(250) },
  { id: "t8", store: "bookmyshow", bank: "Axis Bank", pct: 20, capMinor: r(250), minOrderMinor: r(250) },
  { id: "t9", store: "district", bank: "HDFC Bank", pct: 20, capMinor: r(600), minOrderMinor: r(700) },
  { id: "t10", store: "dineout", bank: "HDFC Bank", pct: 20, capMinor: r(500), minOrderMinor: r(800) },
  { id: "t11", store: "dineout", bank: "Kotak Bank", pct: 15, capMinor: r(400), minOrderMinor: r(800) },
  { id: "t12", store: "ondc", bank: "Axis Bank", pct: 15, capMinor: r(120), minOrderMinor: r(200) },
  { id: "h1", store: "apollo", bank: "HDFC Bank", pct: 15, capMinor: r(500), minOrderMinor: r(800) },
  { id: "h2", store: "pharmeasy", bank: "ICICI Bank", pct: 15, capMinor: r(450), minOrderMinor: r(800) },
  { id: "h3", store: "onemg", bank: "Axis Bank", pct: 12, capMinor: r(400), minOrderMinor: r(800) },
  { id: "u1", store: "paytm", bank: "HDFC Bank", pct: 10, capMinor: r(500), minOrderMinor: r(300) },
  { id: "u2", store: "paytm", bank: "SBI Card", pct: 5, capMinor: r(250), minOrderMinor: r(300) },
  { id: "u3", store: "mobikwik", bank: "Axis Bank", pct: 12, capMinor: r(600), minOrderMinor: r(1000) },
  { id: "u4", store: "freecharge", bank: "ICICI Bank", pct: 8, capMinor: r(300), minOrderMinor: r(300) },
  { id: "t13", store: "ondc", bank: "ICICI Bank", pct: 12, capMinor: r(100), minOrderMinor: r(200) },
];
export const BOOKING_COUPONS: Coupon[] = [
  { id: "tc1", store: "makemytrip", code: "FLY400", capMinor: r(400), minOrderMinor: r(8000), category: "Flights", withBankOffer: true },
  { id: "tc2", store: "goibibo", code: "STAY10", pct: 10, capMinor: r(800), minOrderMinor: r(4000), category: "Hotels", withBankOffer: true },
  { id: "tc3", store: "bookmyshow", code: "SHOW75", capMinor: r(75), minOrderMinor: r(700), category: "Movies", withBankOffer: true },
  { id: "tc4", store: "redbus", code: "FIRSTBUS", capMinor: r(250), minOrderMinor: r(900), withBankOffer: false },
];
