/* What OfferMate reads on a store's page while the shopper is on it (MainActivity.kt runs it, ADR-045): on a product's
   page its name, price, delivery charge, rating, maker's code and the offers printed there. On sign-in, account, address, checkout and
   payment pages it looks at the address only. It never reads a form field, and never clicks or types.
   Returns one JSON string. */
(function () {
  var out = function (o) { return JSON.stringify(o); };
  var clean = function (s) { return String(s || '').replace(/\s+/g, ' ').trim(); };
  var num = function (s) { var m = /(\d[\d,]*)(\.\d{1,2})?/.exec(String(s || '')), n = m ? Number((m[1] + (m[2] || '')).replace(/,/g, '')) : 0; return n > 0 && n < 1e7 ? n : 0; };

  /* the path only, and whole words only: a "sign-in" page is private, a "designing" book is not */
  var path = location.pathname.toLowerCase();
  var product = /^\/\d{6,}\/?$|\/p\/|\/dp\/|\d\/buy\/?$|\/prn\/|\/prid\/|\/pn\/|\/pvid\/|\/pd\/|\/product\/|\/item\/|\/gp\/product/.test(path);
  var secret = /(^|[\/_.-])(log-?in|sign-?in|sign-?up|register|auth|otp|accounts?|profile|my-?(orders?|account|profile)|orders?|ap|(view)?-?checkout|payments?|pay|select-?address|address(es)?|order-?(confirm\w*|success|placed)|(view)?-?cart|basket|bag)([\/_.-]|$)/;
  if (!product && secret.test(path)) return out({ step: 'private' });
  if (document.querySelector('input[type=password],input[autocomplete^="cc-"],input[autocomplete="one-time-code"]')) return out({ step: 'private' });

  /* what the store publishes for search engines */
  var ld = null;
  var walk = function (x, d) {
    if (!x || typeof x !== 'object' || d > 6 || ld) return;
    if (Array.isArray(x)) { for (var i = 0; i < x.length && i < 50; i++) walk(x[i], d + 1); return; }
    if (/(^|,|\/)Product(Group)?(,|$)/.test(String(x['@type']))) {
      var o = Array.isArray(x.offers) ? x.offers[0] : x.offers, r = x.aggregateRating || {};
      ld = { title: clean(x.name), price: o ? num(o.price || o.lowPrice || (o.priceSpecification && o.priceSpecification.price)) : 0,
        ids: { gtin: x.gtin, gtin8: x.gtin8, gtin12: x.gtin12, gtin13: x.gtin13, gtin14: x.gtin14, mpn: x.mpn, brand: x.brand && (x.brand.name || x.brand) },
        delivery: (o && o.shippingDetails) || null,
        rating: num(r.ratingValue) * 5 / (num(r.bestRating) || 5), ratings: num(r.ratingCount || r.reviewCount) };
      return;
    }
    if (x['@graph']) walk(x['@graph'], d + 1);
  };
  var tags = document.querySelectorAll('script[type="application/ld+json"]');
  for (var i = 0; i < tags.length; i++) { try { walk(JSON.parse(tags[i].textContent), 0); } catch (e) { /* not valid JSON */ } }
  if (!product && (!ld || /[?&](q|query|k)=/.test(location.search))) return out({ step: 'browsing' });

  /* the biggest price a person sees near the top: not struck through */
  var best = null, els = document.querySelectorAll('span,div,p,h1,h2,h3,h4,strong,b,td');
  for (var j = 0; j < els.length && j < 6000; j++) {
    var el = els[j], s = el.childElementCount > 3 ? '' : clean(el.textContent);
    if (s.length > 14 || !/^(₹|rs\.?)\s?\d[\d,]*(\.\d{1,2})?\/?-?$/i.test(s)) continue;
    var b = el.getBoundingClientRect();
    if (!b.width || !b.height || b.top + window.scrollY > 1800) continue;
    var st = getComputedStyle(el), struck = st.visibility === 'hidden';
    for (var q = el, k = 0; q && k < 3 && !struck; q = q.parentElement, k++) struck = /line-through/.test(getComputedStyle(q).textDecorationLine) || /^(del|s|strike)$/i.test(q.tagName);
    if (struck) continue;
    var size = parseFloat(st.fontSize), v = num(s);
    if (v && (!best || size > best.size + 0.5)) best = { size: size, price: v };
  }
  var h = document.querySelectorAll('h1'), h1 = '';
  for (var n = 0; n < h.length && !h1; n++) if (h[n].getBoundingClientRect().height) h1 = clean(h[n].innerText);
  /* after a tap inside the store, the last product's published data can stay on the page: trust it only when it fits the heading */
  var low = function (t) { return t.toLowerCase().slice(0, 12); };
  var fresh = ld && ld.title && (!h1 || h1.toLowerCase().indexOf(low(ld.title)) >= 0 || ld.title.toLowerCase().indexOf(low(h1)) >= 0);
  var title = ((fresh && ld.title) || h1 || clean(document.title)).replace(/\s*(\.{3}|…)\s*more$/i, '');
  /* the published price when the page shows it too, wherever that is (an advert's price can be bigger), else the biggest
     one a person sees; sold out has none */
  var words = clean(document.body.innerText);
  var gone = /currently unavailable|out of stock|sold out|notify me/i.test(words.slice(0, 3000));
  var printed = function (n) { return (words.match(/(₹|\brs\.?)\s?\d[\d,]*(\.\d{1,2})?/gi) || []).some(function (m) { return num(m.replace(/^rs\.?/i, '')) === n; }); };
  var price = (fresh && ld.price && printed(ld.price) && ld.price) || (best && best.price) || (fresh && !gone && ld.price) || 0;

  /* the offers printed on the page: the smallest piece of it that names a bank, an amount and a discount */
  var BANK = /\b(sbi|state bank|hdfc|icici|axis|kotak|rbl|hsbc|idfc|indusind|yes bank|federal|au (small|bank)|one ?card|bob ?card|bank of baroda|canara|pnb|american express|amex)\b/i;
  var offer = function (t) { return t.length >= 12 && t.length <= 300 && /₹|%|\brs\.?\s?\d/i.test(t) && /\b(off|discount|cashback)\b/i.test(t) && BANK.test(t); };
  var offers = [], all = document.querySelectorAll('li,p,div,span,td');
  for (var a = 0; a < all.length && a < 9000 && offers.length < 30; a++) {
    var t = all[a].textContent;
    if (t.length > 600 || !offer(t = clean(t))) continue;
    var inner = false;
    for (var c = all[a].firstElementChild; c && !inner; c = c.nextElementSibling) inner = offer(clean(c.textContent));
    if (!inner && all[a].getBoundingClientRect().height && offers.indexOf(t) < 0) offers.push(t);
  }
  return out({ step: 'product', title: title.slice(0, 200), price: price, offers: offers, ids: fresh ? ld.ids : null, delivery: fresh ? ld.delivery : null, rating: fresh && ld.rating || null, ratings: fresh && ld.ratings || null });
})()
