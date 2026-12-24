/* What OfferMate does on the bank's own page while a partner pays for an order they won (MainActivity.kt runs it with
   the hosts that count as a bank's and the order's amount in paise, ADR-045): it compares the amount the bank shows with
   the order's, lets the phone's keyboard offer the code that just arrived, and once the partner has filled in a complete
   code it presses the page's own confirm button, one time. It runs in the page's top frame only. The code is never
   returned, kept or typed; there is no permission to read messages. Returns one JSON string: whether this is a bank's
   page, the amount ("same", "other" or "none") and whether it confirmed. */
(function (hosts, minor, mayConfirm) {
  var out = function (bank, amount, confirmed) { return JSON.stringify({ bank: bank, amount: amount, confirmed: !!confirmed }); };
  var host = location.hostname.toLowerCase();
  if (location.protocol !== 'https:' || !hosts.some(function (h) { return host.slice(-h.length - 1) === '.' + h || host === h; })) return out(false, 'none');

  /* every amount on the page has to be the order's: one that is not is for the partner to look at */
  var said = String(document.body ? document.body.innerText : '').match(/(₹|\b(rs|inr)\b\.?)\s*\d[\d,]*(\.\d{1,2})?|\b\d[\d,]*(\.\d{1,2})?\s*(inr\b|₹)/gi) || [];
  var paise = said.map(function (s) { return Math.round(Number(/\d[\d,]*(\.\d{1,2})?/.exec(s)[0].replace(/,/g, '')) * 100); });
  var amount = !paise.length ? 'none' : paise.every(function (p) { return p === minor; }) ? 'same' : 'other';

  /* exactly one field that says it takes a one-time code; a password, PIN or CVV is never touched */
  var names = function (el) { return [el.name, el.id, el.placeholder, el.getAttribute('aria-label')].join(' '); };
  var codes = Array.prototype.filter.call(document.querySelectorAll('input'), function (el) {
    return /^(text|tel|number|password)$/.test(el.type) && !el.disabled && !el.readOnly
      && (el.autocomplete === 'one-time-code' || /otp|one.?time.?(pass|code)/i.test(names(el))) && !/cvv|cvc|\bpin\b/i.test(names(el));
  });
  if (codes.length !== 1) return out(true, amount);
  var field = codes[0];
  if (field.autocomplete !== 'one-time-code') field.autocomplete = 'one-time-code';

  /* complete: as many digits as the page asks for; when it doesn't say, the partner confirms by themselves */
  if (!mayConfirm || amount !== 'same' || !field.form || field.maxLength < 4 || field.maxLength > 8) return out(true, amount);
  if (!/^\d+$/.test(field.value) || field.value.length !== field.maxLength) return out(true, amount);
  var go = Array.prototype.filter.call(field.form.querySelectorAll('button,input[type=submit]'), function (b) {
    return !b.disabled && b.type === 'submit' && /^\s*(submit|confirm|verify|pay|continue|proceed|authenticate)\b/i.test(b.value || b.textContent);
  });
  if (go.length !== 1) return out(true, amount);
  go[0].click();
  return out(true, amount, true);
})
