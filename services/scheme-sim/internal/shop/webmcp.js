// The checkout page's tools for a browser's agent (WebMCP, https://webmachinelearning.github.io/webmcp/, draft).
// None of them pays or reads a card field: a person presses Pay, or an agent with a budget its cardholder approved pays
// at the signed UCP endpoint.
(() => {
  'use strict';
  // the draft's window.toolManager; document.modelContext is an earlier draft, which browsers shipped behind a flag
  const manager = window.toolManager || document.modelContext;
  if (!manager) return;

  const fields = { recipient: 'ship_name', address_line: 'ship_line', city: 'ship_city', postal_code: 'ship_pin', phone: 'ship_phone' };
  const field = name => document.querySelector(`input[name="${name}"]`);
  const text = id => document.getElementById(id)?.textContent ?? null;
  const object = (properties, required) => ({ type: 'object', properties, required, additionalProperties: false });
  const string = description => ({ type: 'string', maxLength: 200, description });

  function checkout() {
    const result = document.getElementById('result');
    if (result) return { state: result.dataset.status, message: result.textContent, order: text('order') };
    return {
      state: 'open', item: text('item'), total: text('total'),
      delivery_missing: Object.keys(fields).filter(k => !field(fields[k]).value.trim()),
      next: 'The person checks the total and pays on this page. No tool here pays.',
    };
  }

  const checkoutOut = object({
    state: { type: 'string', enum: ['open', 'succeeded', 'failed', 'challenge'] },
    item: { type: 'string' }, total: { type: 'string' }, delivery_missing: { type: 'array', items: { type: 'string' } },
    next: { type: 'string' }, message: { type: 'string' }, order: { type: ['string', 'null'] },
  }, ['state']);

  const tools = [{
    name: 'find_products', title: 'Find products', effect: 'none',
    description: "Search this shop's products by words in their title or category. Open a product's checkout_url to buy it.",
    inputSchema: object({ query: string('Words to look for. Empty: the first products.') }, []),
    outputSchema: object({ products: { type: 'array', items: { type: 'object' } } }, ['products']),
    async execute(input, options) {
      const r = await fetch('/products?q=' + encodeURIComponent(String(input?.query ?? '').slice(0, 200)), { signal: options?.signal });
      if (!r.ok) throw new Error('The shop could not search now (HTTP ' + r.status + ').');
      return r.json();
    },
  }, {
    name: 'view_checkout', title: 'View this checkout', effect: 'none',
    description: 'What this page is selling, its total, which delivery fields are still empty, or how the payment ended.',
    inputSchema: object({}, []), outputSchema: checkoutOut,
    execute: async () => checkout(),
  }];

  if (field('ship_name')) tools.push({
    name: 'fill_delivery', title: 'Fill in the delivery address', effect: 'modifies',
    description: "Fill the delivery fields of this checkout with the buyer's address. It sends nothing: the form goes to the shop when the person pays.",
    inputSchema: object({
      recipient: string('Who receives it'), address_line: string('House and street'), city: string('City'),
      postal_code: { type: 'string', pattern: '^[1-9][0-9]{5}$', description: 'Six-digit PIN code' }, phone: string('Phone number'),
    }, ['recipient', 'address_line', 'city', 'postal_code']),
    outputSchema: checkoutOut,
    async execute(input) {
      const given = Object.keys(fields).filter(k => input?.[k] !== undefined);
      for (const k of given) {
        if (typeof input[k] !== 'string' || input[k].length > 200) throw new TypeError(k + ' must be a short text.');
      }
      if (input?.postal_code !== undefined && !/^[1-9][0-9]{5}$/.test(input.postal_code)) throw new TypeError('postal_code must be a six-digit PIN code.');
      for (const k of given) {
        const f = field(fields[k]);
        f.value = input[k];
        f.dispatchEvent(new Event('input', { bubbles: true }));
        f.dispatchEvent(new Event('change', { bubbles: true }));
      }
      return checkout();
    },
  });

  const registered = Promise.allSettled(tools.map(async t => manager.registerTool({
    name: t.name,
    execute: t.execute,
    naturalLanguageProperties: {
      title: t.title, description: t.description, inputSchema: t.inputSchema, outputSchema: t.outputSchema,
      annotations: { effectHint: t.effect, outputTrustHint: 'trusted', audienceHint: 'user' },
    },
    // the earlier draft reads these from the tool itself
    title: t.title, description: t.description, inputSchema: t.inputSchema, annotations: { readOnlyHint: t.effect === 'none' },
  }))).then(all => {
    for (const x of all) if (x.status === 'rejected') console.warn('tool not registered:', x.reason);
  });
  manager.waitForToolsUntil?.(registered);
})();
