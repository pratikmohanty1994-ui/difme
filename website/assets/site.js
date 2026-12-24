// The savings example and the job picker. The money rule is the app's (edge/app/src/offermate/money.ts): our fee is
// 10% of the discount, at least ₹49; the shopper keeps at least half; the partner's yield is capped at what is left.
"use strict";
const $ = (id) => document.getElementById(id);
const inr = (v) => "₹" + v.toLocaleString("en-IN", { maximumFractionDigits: 2 });

function split(price, pct) {
  const discount = Math.floor(price * pct) / 100; // to the paisa
  const fee = Math.max(49, Math.round(discount * 10) / 100);
  const keep = Math.ceil(discount * 50) / 100;
  return { discount, fee, keep, earns: Math.round((discount - fee - keep) * 100) / 100, pay: price - keep };
}

if ($("price")) {
  const show = () => {
    const price = Number($("price").value), pct = Number($("offer").value), s = split(price, pct);
    $("price-out").textContent = inr(price);
    $("offer-out").textContent = pct + "%";
    $("r-list").textContent = inr(price);
    $("r-disc").textContent = "−" + inr(s.discount);
    $("r-yield").textContent = s.earns > 0 ? inr(s.earns) : "Too small to share";
    $("r-fee").textContent = s.earns > 0 ? inr(s.fee) : inr(0);
    $("r-pay").textContent = inr(s.earns > 0 ? s.pay : price);
    $("r-save").textContent = inr(s.earns > 0 ? s.keep : 0);
  };
  $("price").addEventListener("input", show);
  $("offer").addEventListener("input", show);
  show();
}

const jobs = [...document.querySelectorAll("[data-service]")];
for (const b of jobs) b.addEventListener("click", () => {
  for (const o of jobs) {
    o.setAttribute("aria-pressed", String(o === b));
    $("service-" + o.dataset.service).hidden = o !== b;
  }
});
