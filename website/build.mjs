// Builds the site into dist/: `node website/build.mjs [brand.json] [out]`. Node 22, no packages.
// Everything a company changes is in brand.json (name, logo, colours, links, legal details); the words are in
// content/*.json and below. Text is escaped, links are https or mailto, and the colours must be readable, or it stops.
import { cpSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { basename, dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const brandFile = resolve(process.argv[2] ?? join(here, "brand.json"));
const out = resolve(process.argv[3] ?? join(here, "dist"));
const brand = JSON.parse(readFileSync(brandFile, "utf8"));
const fail = (m) => { throw new Error(`${basename(brandFile)}: ${m}`); };

// ── the brand, checked ──────────────────────────────────────────────────────────────────────────────────────────────

const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
const link = (u, what) => (!u || /^(https:\/\/|mailto:)[^\s"'<>]+$/.test(u) ? u : fail(`${what}: an https or mailto link`));
for (const k of ["company", "tagline", "product", "growProduct", "agent", "logo", "language"]) if (typeof brand[k] !== "string" || !brand[k].trim()) fail(`${k} is missing`);
if (!/^[\w.-]+\.(svg|png|webp)$/.test(brand.logo)) fail("logo: a file name in assets/ (svg, png or webp)");
const links = { app: link(brand.links?.app, "links.app"), source: link(brand.links?.source, "links.source"), social: (brand.links?.social ?? []).map((s) => ({ name: s.name, url: link(s.url, s.name) })) };
const legal = brand.legal ?? {};
link(legal.termsUrl, "legal.termsUrl");
link(legal.privacyUrl, "legal.privacyUrl");
link(brand.siteUrl, "siteUrl");

const rgb = (h, name) => (/^#[0-9a-f]{6}$/i.test(h ?? "") ? [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16)) : fail(`colors.${name}: like #0b5a44`));
const lum = (c) => c.map((v) => v / 255).map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)).reduce((a, v, i) => a + v * [0.2126, 0.7152, 0.0722][i], 0);
const contrast = (a, b) => { const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p); return (x + 0.05) / (y + 0.05); };
const C = Object.fromEntries(["ink", "primary", "accent", "paper"].map((k) => [k, rgb(brand.colors?.[k], k)]));
const WHITE = [255, 255, 255];
for (const [a, b, what] of [["ink", "paper", "ink on paper"], ["ink", "accent", "ink on accent"]]) if (contrast(C[a], C[b]) < 4.5) fail(`${what} is hard to read (needs 4.5:1)`);
if (contrast(C.primary, WHITE) < 4.5) fail("white on primary is hard to read (needs 4.5:1)");
if (contrast(C.primary, C.paper) < 4.5) fail("primary on paper is hard to read (needs 4.5:1)");

// ── words ───────────────────────────────────────────────────────────────────────────────────────────────────────────

const fill = (s) => s.replace(/\{\{(\w+)\}\}/g, (_, k) => (typeof brand[k] === "string" ? brand[k] : fail(`{{${k}}} is not in the brand`)));
const t = (s) => esc(fill(s));
const read = (f) => JSON.parse(readFileSync(join(here, "content", f), "utf8"));
const faq = read("faq.json"), services = read("services.json");
const { company, product, growProduct, agent } = Object.fromEntries(["company", "product", "growProduct", "agent"].map((k) => [k, esc(brand[k])]));

const NAV = [["solutions.html", "Solutions"], ["app.html", esc(brand.product)], ["how-it-works.html", "How it works"], ["partners.html", "Buying partners"], ["companies.html", "For companies"], ["faq.html", "FAQ"]];
const ext = (u, text, cls = "") => `<a${cls && ` class="${cls}"`} href="${esc(u)}" rel="noopener">${text}</a>`;
const tryIt = (cls = "btn") => (links.app ? ext(links.app, `Try ${product}`, cls) : `<a class="${cls}" href="app.html#savings">See what you'd save</a>`);
const check = '<svg viewBox="0 0 20 20" aria-hidden="true"><path d="M4.5 10.5l3.6 3.6 7.4-8"/></svg>';

function page(file, title, description, body) {
  const nav = NAV.map(([h, n]) => `<a href="${h}"${h === file ? ' aria-current="page"' : ""}>${n}</a>`).join("");
  const url = brand.siteUrl ? `${brand.siteUrl.replace(/\/$/, "")}/${file === "index.html" ? "" : file}` : "";
  return `<!doctype html>
<html lang="${esc(brand.language)}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src 'self'; style-src 'self'; font-src 'self'; script-src 'self'; base-uri 'none'; form-action 'none'">
<title>${esc(title)}</title>
<meta name="description" content="${esc(description)}">
<meta property="og:title" content="${esc(title)}">
<meta property="og:description" content="${esc(description)}">
${url ? `<link rel="canonical" href="${esc(url)}">\n<meta property="og:url" content="${esc(url)}">\n` : ""}<meta name="theme-color" content="${esc(brand.colors.primary)}">
<link rel="icon" href="assets/${esc(brand.logo)}">
<link rel="preload" href="assets/hanken-grotesk-latin-wght-normal.woff2" as="font" type="font/woff2" crossorigin>
<link rel="stylesheet" href="assets/brand.css">
<link rel="stylesheet" href="assets/site.css">
<script src="assets/site.js" defer></script>
</head>
<body>
<a class="skip" href="#main">Skip to content</a>
${brand.preview ? `<p class="preview">${esc(brand.preview)}</p>` : ""}
<header class="top"><div class="wrap bar">
<a class="logo" href="index.html"><img src="assets/${esc(brand.logo)}" alt="${company}" height="32"></a>
<details class="menu"><summary>Menu</summary><nav aria-label="Main">${nav}</nav></details>
<nav class="wide" aria-label="Main">${nav}</nav>
${tryIt("btn small")}
</div></header>
<main id="main">
${body}
</main>
<footer><div class="wrap foot">
<div><img src="assets/${esc(brand.logo)}" alt="" height="28" class="chip"><p>${esc(brand.tagline)}.</p></div>
<nav aria-label="Footer">${nav}<a href="legal.html">Terms, privacy and complaints</a></nav>
<nav aria-label="Elsewhere">${links.source ? ext(links.source, "Source code") : ""}${links.social.map((s) => ext(s.url, esc(s.name))).join("")}${legal.email ? `<a href="mailto:${esc(legal.email)}">${esc(legal.email)}</a>` : ""}</nav>
</div><div class="wrap fine">${legal.entity ? `${esc(legal.entity)}${legal.address ? `, ${esc(legal.address)}` : ""}. ` : ""}Built on the open source DIFME platform, Apache License 2.0.</div></footer>
</body>
</html>
`;
}

// ── pages ───────────────────────────────────────────────────────────────────────────────────────────────────────────

const questions = (list) => list.map((x) => `<details><summary>${t(x.q)}</summary><p>${t(x.a)}</p></details>`).join("\n");

const LIMITS = [["Per order", "₹15,000"], ["Per month", "₹75,000"], ["Buys only if it saves", "₹100"], ["Only from", "3 shops you picked"], ["Rated at least", "4 out of 5"], ["Pays with", "Your card •• 4417"], ["Sends to", "Home, Kolkata"], ["Valid for", "90 days"]];
const mandate = `<figure class="mandate" aria-label="An example budget">
<figcaption>Your budget for ${agent}</figcaption>
<dl>${LIMITS.map(([k, v]) => `<div><dt>${k}</dt><dd>${v}</dd></div>`).join("")}</dl>
<p class="signed">${check}Approved once, on your phone and with your card</p></figure>`;

// one request, as the engine sees it: found, checked, and who did it
const TRACE = [["Asked", "Headphones, at least 5% off, delivered home"], ["Found", "A buying partner whose card takes 10% off"], ["Checked", "Inside the budget you signed. Partner known, deposit held."], ["Carried out by", "The partner's agent"], ["Checked again", "Delivered. The partner is paid after the return window."]];
const trace = `<figure class="mandate trace" aria-label="An example request">
<figcaption>One request, start to finish</figcaption>
<ol>${TRACE.map(([k, v]) => `<li><b>${k}</b><span>${v}</span></li>`).join("")}</ol></figure>`;

const at = (where) => services.filter((s) => s.where === where);
const GROUPS = [["app", `Solved by ${product} today`, `Open the app and ask. The app and its agent, ${agent}, do the rest.`], ["grow", `Solved by ${growProduct} today`, "The app for your money. You sign the limits, and it works inside them."], ["exchange", `On the ${company} exchange`, `Providers send quotes, and the result is checked before they are paid. Our apps don't offer these yet.`]];
for (const s of services) if (!GROUPS.some(([g]) => g === s.where)) fail(`services.json: ${s.name}: where is app, grow or exchange`);
const covers = (s) => (s.covers ? `<ul class="covers" aria-label="What it covers">${s.covers.map((c) => `<li>${t(c)}</li>`).join("")}</ul>` : "");
const solution = (s) => `<article class="solution"><h3>${t(s.name)}</h3><p>${t(s.gives)}</p>${covers(s)}
<dl><div><dt>Finds</dt><dd>${t(s.finds)}</dd></div><div><dt>Checks</dt><dd>${t(s.checks)}</dd></div><div><dt>Carried out by</dt><dd>${t(s.does)}</dd></div></dl></article>`;

const pages = {
  "index.html": [`${brand.company}: find who can do it, prove it was done`, fill(`{{company}} finds the best offer or provider for what you ask, keeps agents inside limits you signed, and checks the result. When it also runs the agent, it carries out the job.`), `
<section class="hero"><div class="wrap split">
<div><h1>Find who can do it. Prove it was done.</h1>
<p class="lead">${company} is a discovery and verification engine for work done by AI agents. It finds the best offer or provider for what you ask, keeps the agent inside limits you signed, and checks the result.</p>
<p class="actions"><a class="btn" href="solutions.html">See the solutions</a><a class="btn ghost" href="app.html">Meet ${product}</a></p></div>
${trace}</div></section>

<section class="wrap rule"><h2>What the engine does</h2>
<div class="parts"><div><h3>Discover</h3><p>Compares prices, coupons and card offers. When someone else can do it better, their agents compete with sealed bids, quotes or standing offers.</p></div>
<div><h3>Verify</h3><p>Checks who the agent is, what you allowed it to do, and whether the job was really done. The checking is separate from the agent that does the work.</p></div>
<div class="some"><h3>Carry out, when we run the agent</h3><p>Sometimes the agent is ours. Then the engine also buys, books or pays, under the same checks as everyone else's.</p></div></div></section>

<section class="wrap rule"><h2>Who does the work</h2>
<div class="edges">
<div class="out"><h3>Another agent does it</h3><p>We find it and check it.</p><ul><li>A buying partner's agent with the right card</li><li>A provider who won the task</li><li>A seller's own agent</li></ul><p class="then">It is paid once the result is checked.</p></div>
<div class="in"><h3>Our agent does it</h3><p>We find, check and carry out.</p><ul><li>${agent} buys with your own card</li><li>It pays a bill inside your limit</li><li>It prepares an account or investment for you to sign</li></ul><p class="then">It has no way around your limits.</p></div>
</div></section>

<section class="band"><div class="wrap split">
<div><h2>First on the engine: ${product}</h2><p>It began with "buy it for me". Now it books too: tickets, stays, dining, cabs and whole trips. And it pays: recharges and household bills. It finds the best price and pays inside a budget you approve once. If you have good cards, you can earn by buying for others.</p>
<p class="actions"><a class="btn light" href="app.html">See ${product}</a></p></div>
${mandate}</div></section>

<section class="wrap rule"><h2>For your money: ${growProduct}</h2>
<p class="lead">Mutual funds, monthly plans and new accounts, inside limits you sign. ${growProduct} prepares and places the orders. It gives no advice, and only you can sign.</p>
<p><a href="solutions.html#grow">What ${growProduct} finds and checks</a></p></section>

<section class="wrap rule"><h2>What people can ask for</h2>
<ul class="names">${services.map((s) => `<li><b>${t(s.name)}${s.where === "exchange" ? "" : ` <span class="tag ready">In ${s.where === "app" ? product : growProduct}</span>`}</b><span>${t(s.gives)}</span></li>`).join("")}</ul>
<p><a href="solutions.html">What each one finds, checks and carries out</a></p></section>`],

  "solutions.html": [`Solutions | ${brand.company}`, "What each solution finds, what it checks, and who carries out the job.", `
<section class="wrap page"><h1>Ask for it. Get it done, and checked.</h1>
<p class="lead">Every solution runs on the same engine. They differ in what is found, what is checked, and who does the job.</p>
${GROUPS.map(([g, title, about]) => `<h2 id="${g}">${title}</h2><p>${about}</p><div class="solutions">${at(g).map(solution).join("\n")}</div>`).join("\n")}
<p class="note">Shops, banks, card networks and providers in this preview are simulators. Real ones need their approval and the licences that go with them.</p>
<p class="actions"><a class="btn" href="app.html">See ${product}</a><a class="btn ghost" href="companies.html">Run it at your company</a></p></section>`],

  "app.html": [`${brand.product} | ${brand.company}`, fill(`Approve a budget once. {{agent}} finds the card offer, buys inside your limits and tells you. No card for the offer? A buying partner has it.`), `
<section class="hero"><div class="wrap split">
<div><h1>Buy it, book it, pay it for me.</h1>
<p class="lead">One agent for everything you pay for. ${agent} finds the best price and pays inside a budget you approve once. No card for that offer? A buying partner has one.</p>
<p class="actions">${tryIt()}<a class="btn ghost" href="how-it-works.html">How it works</a></p></div>
${mandate}</div></section>

<section class="wrap rule"><h2>What it does today</h2>
<ul class="jobs">${at("app").map((s) => `<li><h3>${t(s.name)}</h3><p>${t(s.gives)}</p>${covers(s)}<p class="ask"><span>You ask</span>${t(s.ask)}</p></li>`).join("")}</ul></section>

<section class="wrap rule"><h2>One approval, with edges you can see</h2>
<div class="edges">
<div class="in"><h3>Inside your budget</h3><p>${agent} goes ahead.</p><ul><li>Headphones at ₹14,200, saving ₹780</li><li>Sent to your home address</li><li>Paid with the card you chose</li></ul><p class="then">Bought. You get a notice.</p></div>
<div class="out"><h3>Outside it</h3><p>${agent} stops and asks.</p><ul><li>A phone at ₹32,000</li><li>A saving of only ₹40</li><li>A different address or card</li></ul><p class="then">Nothing happens until you say yes.</p></div>
</div></section>

<section class="wrap rule"><h2>Four ways to pay less, side by side</h2>
<p class="lead">${agent} checks the coupons and card offers it can read, then shows what each way costs. Pick one, or leave it to take the best one inside your budget.</p>
<ul class="plain"><li><b>Use my card.</b> Your own card has the offer, so it pays.</li><li><b>Buying partner's card.</b> Someone who holds the right card buys it for you.</li><li><b>I have this card.</b> Add the card that has the offer and save more.</li><li><b>Watch the price.</b> Name your price. ${agent} buys when it gets there.</li></ul><p>A recharge or bill has one price, so it has the first three.</p></section>

<section class="band" id="savings"><div class="wrap split">
<div><h2>See what you'd save</h2><p>Move the price and the card offer. You always keep at least half of the discount. The rest pays the partner who buys it and our fee.</p>
<div class="field"><label for="price">Shop price</label><output id="price-out" for="price">₹10,000</output><input id="price" type="range" min="2000" max="100000" step="500" value="10000"></div>
<div class="field"><label for="offer">Card offer</label><output id="offer-out" for="offer">10%</output><input id="offer" type="range" min="5" max="25" step="1" value="10"></div>
<p class="note">An example. Real offers have their own limits and minimum order.</p></div>
<div class="receipt" aria-live="polite">
<dl><div><dt>Shop price</dt><dd id="r-list">₹10,000</dd></div><div><dt>Card discount</dt><dd id="r-disc">−₹1,000</dd></div>
<div><dt>Partner earns, at most</dt><dd id="r-yield">₹400</dd></div><div><dt>Our fee</dt><dd id="r-fee">₹100</dd></div>
<div class="total"><dt>You pay, at most</dt><dd id="r-pay">₹9,500</dd></div><div class="save"><dt>You save, at least</dt><dd id="r-save">₹500</dd></div></dl></div>
</div></section>

<section class="wrap rule"><h2>Why an agent can't go past your limits</h2>
<ul class="plain"><li><b>Your phone signs them.</b> If anyone changes even one rupee, the signature no longer matches and nothing is bought.</li><li><b>Your card's passkey approves them.</b> Only you can do that.</li><li><b>The card network checks twice.</b> It compares the purchase with what you approved, then checks the one-time credential again when the payment is made.</li><li><b>Agents have to be known.</b> Each is registered with its own key, much like KYC for people. One that isn't registered can't pay.</li><li><b>Your bank can still say no.</b> It is told that an agent is paying.</li></ul>
<p class="note">The card network in this preview is a simulator. These checks work with a real one only once that network has approved the company.</p><p><a href="how-it-works.html#limits">See it step by step</a></p></section>

<section class="wrap sides"><div class="side"><h2>I want to pay less</h2><p>Ask for a product, a ticket, a table or a bill to be paid. ${agent} compares your own cards with what buying partners offer and takes the cheaper way inside your budget.</p><a href="how-it-works.html">Follow one order</a></div>
<div class="side alt"><h2>I have cards with good offers</h2><p>Set your limits once and pick what to earn from: shopping, travel, dining, bills and more. Your own agent bids and buys for shoppers, and you earn on every completed order.</p><a href="partners.html">What to know first</a></div></section>

<section class="wrap narrow"><h2>Common questions</h2>${questions([faq[1], ...faq.slice(4, 8)])}<p><a href="faq.html">All questions</a></p></section>`],

  "how-it-works.html": [`How it works | ${brand.company}`, "One order from the budget you approve to the money being released.", `
<section class="wrap page"><h1>One order, start to finish</h1>
<p class="lead">You take part once, at the start. Each later step is checked by a part of the system that cannot skip it.</p>
<ol class="journey">
<li id="limits"><h2>You approve a budget</h2><p>Say it in your own words, such as "up to 15,000 an order, 75,000 a month, for 3 months". The app shows each limit it understood, and says so when something is unclear. You can change any of them. Then your phone signs it with a key that never leaves the phone, and your card approves it with your passkey. It names the limits, the card and one delivery address.</p></li>
<li><h2>You ask</h2><p>In words, with a link from a shop, or from the catalogue. A booking needs a day and people, a bill its number. ${agent} finds the product and every card offer on it.</p></li>
<li><h2>The cheaper way wins</h2><p>If your own card has the offer, ${agent} pays with that. If not, partners who hold the right card bid for half a second. Price, record and speed decide.</p></li>
<li><h2>The budget is checked</h2><p>A separate service compares this purchase with what you signed: amount, total, store, product, how often, dates, address. Outside it, the purchase stops and comes to you.</p></li>
<li><h2>It is bought</h2><p>${agent} pays through the shop's agent connection where there is one, or at shops the company has set up, in a browser of its own. With a buying partner, your card is held. The partner's agent buys with the partner's own card, and only that partner gets your address. If their card is declined, the next partner takes over.</p></li>
<li><h2>It arrives, then people are paid</h2><p>The proof of delivery is checked. After a 7-day dispute window, escrow pays the partner; for a recharge or a bill, one day after the biller confirms it. If you return the item in time, the money comes back to you.</p></li>
</ol>
<h2>What stays with you</h2><ul class="plain"><li>If a shop asks you to sign in or for a one-time code, ${agent} stops before the order and tells you. It never reads the code.</li><li>Agents never sign legal documents or pass identity checks for you.</li><li>You can pause a budget or end it at any time.</li><li>Every order keeps a record that shows if anyone changed it.</li></ul>
<p class="actions">${tryIt()}</p></section>`],

  "partners.html": [`Buying partners | ${brand.company}`, "Set your limits once. Your agent buys for shoppers with your card, and you earn on completed orders.", `
<section class="wrap page"><h1>Your card offers, earning while you do something else</h1>
<p class="lead">You approve one budget for your own agent. It bids for orders your card has an offer on, and buys inside your limits. You are not asked for each order.</p>
<div class="edges"><div class="in"><h2>What you set</h2><ul><li>Your total budget and the most per order</li><li>What to earn from: shopping, groceries, travel, hotels, outings, cabs, recharges or bills</li><li>The least you want to earn</li><li>Your own rules, such as shops or products to skip</li><li>How many days it runs</li></ul></div>
<div class="out"><h2>What to know first</h2><ul><li>Many banks issue cards for personal use only. Yours may refuse an offer or block the card if it buys often for others.</li><li>The shop's bill is in your name.</li><li>What you earn may be taxable.</li><li>You are repaid after delivery and the dispute window; for a recharge or a bill, one day after the biller confirms it.</li><li>A deposit stands behind your bids, and part of it is lost if your card is declined.</li></ul></div></div>
<p>You confirm that you have read this before your agent starts.</p></section>`],

  "companies.html": [`For companies | ${brand.company}`, "Run the platform under your own name: open source, one brand file, your own licences and payment partners.", `
<section class="wrap page"><h1>Run it under your own name</h1>
<p class="lead">The discovery and verification engine, the agents, the apps and this website are open source. Put your name on them.</p>
<h2>This website takes one file</h2>
<div class="split top-align"><ol class="plain numbered"><li>Put your logo in <code>website/assets</code>.</li><li>Change <code>website/brand.json</code>: name, colours, links, legal details.</li><li>Run <code>node website/build.mjs</code> and publish <code>website/dist</code> on any web host.</li></ol>
<pre><code>{
  "company": "Your company",
  "product": "Your app",
  "logo": "your-logo.svg",
  "colors": {
    "primary": "#0b5a44",
    "accent": "#f0a45d"
  }
}</code></pre></div>
<p>The build stops if a colour is hard to read or a link is unsafe.</p>
<h2>What you bring</h2><ul class="plain"><li>Your payment licences, or a partner that holds them. Escrow and card payments are regulated.</li><li>Agreements with card networks, banks and shops. The platform includes simulators so you can build before you have them.</li><li>Your own terms, privacy policy and grievance officer, reviewed by a lawyer.</li><li>A security review before real money moves.</li></ul>
<h2>What you get</h2><ul class="plain"><li>A matching engine, budgets that agents cannot exceed, and evidence for every order.</li><li>Apps for Android, desktop and web.</li><li><a href="solutions.html">${services.length} solutions</a> on one engine, from buying to custody.</li><li>Apache License 2.0: use it, change it, sell it.</li></ul>
${links.source ? `<p class="actions">${ext(links.source, "Get the source", "btn")}</p>` : ""}</section>`],

  "faq.html": [`Questions | ${brand.company}`, "Budgets, cards, bills, returns and what is stored.", `
<section class="wrap page narrow"><h1>Questions</h1>${questions(faq)}</section>`],

  "legal.html": [`Terms, privacy and complaints | ${brand.company}`, "Who runs this site, what is kept, and who to write to.", `
<section class="wrap page narrow"><h1>Terms, privacy and complaints</h1>
<h2>This website</h2><p>It has no forms, sets no cookies and loads nothing from other companies.</p>
<h2>What the ${product} app keeps</h2><ul class="plain"><li>Your name and a masked phone number.</li><li>Your delivery addresses, encrypted. One goes only to whoever buys your order.</li><li>For each card: the bank, the network, the first six and last four digits, and a reference. Never the full number.</li><li>Your requests, orders, budgets and notifications.</li><li>For buying partners: that you are a verified adult and a code that stands for you. Never your Aadhaar number.</li></ul>
<h2>Published documents</h2>${legal.termsUrl ? `<p>${ext(legal.termsUrl, "Terms of use")}</p>` : ""}${legal.privacyUrl ? `<p>${ext(legal.privacyUrl, "Privacy policy")}</p>` : ""}${legal.termsUrl && legal.privacyUrl ? "" : `<p class="note">The ${[!legal.termsUrl && "terms of use", !legal.privacyUrl && "privacy policy"].filter(Boolean).join(" and ")} are not published yet. Do not use this service for real orders until they are.</p>`}
<h2>Complaints</h2>${legal.grievanceOfficer && legal.grievanceEmail ? `<p>Grievance officer: ${esc(legal.grievanceOfficer)}, <a href="mailto:${esc(legal.grievanceEmail)}">${esc(legal.grievanceEmail)}</a></p>` : `<p class="note">A grievance officer is not named yet.</p>`}</section>`],
};

// ── write ───────────────────────────────────────────────────────────────────────────────────────────────────────────

rmSync(out, { recursive: true, force: true });
mkdirSync(out, { recursive: true });
cpSync(join(here, "assets"), join(out, "assets"), { recursive: true });
writeFileSync(join(out, "assets", "brand.css"), `:root{${Object.keys(C).map((k) => `--${k}:${brand.colors[k]}`).join(";")}}\n`);
for (const [file, [title, description, body]] of Object.entries(pages)) writeFileSync(join(out, file), page(file, title, description, body));
if (brand.siteUrl) {
  const base = brand.siteUrl.replace(/\/$/, "");
  writeFileSync(join(out, "sitemap.xml"), `<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">${Object.keys(pages).map((f) => `<url><loc>${esc(`${base}/${f === "index.html" ? "" : f}`)}</loc></url>`).join("")}</urlset>\n`);
}
console.log(`${Object.keys(pages).length} pages for ${brand.company} in ${out}`);
