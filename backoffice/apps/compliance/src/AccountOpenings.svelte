<script lang="ts">
  // ADR-035: the account openings that wait for a bank officer, and the officer's decision on each: the video call
  // (V-CIP), a review (a fraud alert, or details that differ at the PAN authority or the KYC registry), or an address. The bank records who decided from the sign-in; nothing here says it.
  import { api } from "@difme/auth";

  type Waits = "vcip" | "review" | "address" | "";
  type Item = { applicationId: string; path: string; status: string; holderName: string; startedAt: string; esigned: boolean; waitingFor: Waits; reason?: string };
  type State = { path: string; status: string; esigned: boolean; vcipDone: boolean; addressConfirmed: boolean; reason: string; risk?: string };

  const BASE = "/v1/kyc/applications";
  const ROUTES: Record<string, string> = { FULL_KYC_VCIP: "Full KYC by video", CAPPED_OTP_EKYC: "OTP e-KYC, with limits", NON_F2F_EDD: "At a distance, high risk" };
  const WAITS: Record<string, string> = { vcip: "Video call", review: "Review", address: "Address" };
  const METHODS: Record<string, string> = { officer_visit: "An officer's visit", address_verification_letter: "A verification letter came back", delivery: "A delivery was received" };

  let items = $state<Item[]>([]);
  let more = $state(false);
  let error = $state("");
  let done = $state("");
  let busy = $state(false);
  let typed = $state("");
  let id = $state("");
  let app = $state<State | null>(null);
  let note = $state("");
  let obtained = $state("");
  let method = $state("officer_visit");

  const typedOk = $derived(/^[A-Za-z0-9_-]{4,64}$/.test(typed.trim()));
  const waits = $derived<Waits>(app ? waitsFor(app) : "");
  const today = new Date().toLocaleDateString("en-CA");

  function waitsFor(s: State): Waits {
    if (s.status === "AWAITING_REVIEW") return "review";
    if (["AWAITING_VCIP", "CAPPED", "FROZEN"].includes(s.status)) return s.vcipDone ? "" : "vcip";
    return s.status === "AWAITING_FIRST_CREDIT" && !s.addressConfirmed ? "address" : "";
  }

  function why(e: unknown) {
    const { status, body } = e as { status?: number; body?: string };
    if (status === 401 || status === 403) return "Not allowed for your groups.";
    if (status === 404) return "No such application.";
    if (status === 409) return "This application is already closed.";
    if (status === 422) return "The identity data is more than three working days old: the customer shares it again before the call.";
    return status === 400 ? `Refused: ${body || "check the entries"}` : "The bank did not answer. Try again.";
  }

  async function run(fn: () => Promise<void>) {
    busy = true; error = "";
    try { await fn(); } catch (e) { error = why(e); } finally { busy = false; }
  }

  /** A UUIDv7, as every changing call to the bank carries. */
  function key() {
    const b = crypto.getRandomValues(new Uint8Array(16));
    const ms = Date.now();
    for (let i = 0; i < 6; i++) b[i] = Math.floor(ms / 2 ** (8 * (5 - i))) & 0xff;
    b[6] = (b[6]! & 0x0f) | 0x70;
    b[8] = (b[8]! & 0x3f) | 0x80;
    return [...b].map((x) => x.toString(16).padStart(2, "0")).join("").replace(/^(.{8})(.{4})(.{4})(.{4})/, "$1-$2-$3-$4-");
  }

  async function load() {
    const r = await api<{ items: Item[]; more: boolean }>(BASE);
    items = r.items;
    more = r.more;
  }

  async function open(x: string) {
    await run(async () => {
      done = ""; app = null;
      app = await api<State>(`${BASE}/${encodeURIComponent(x)}`);
      id = x; note = ""; obtained = "";
    });
  }

  async function decide(step: "vcip" | "review" | "address", body: object, said: string) {
    await run(async () => {
      await api(`${BASE}/${encodeURIComponent(id)}/${step}`, { method: "POST", headers: { "Idempotency-Key": key() }, body: JSON.stringify(body) }).catch((e) => {
        if (!(e instanceof SyntaxError)) throw e;   // accepted, with nothing to read
      });
      done = `${said} (${id})`;
      app = null; id = "";
      await load();
    });
  }

  void run(load);

  const FIELD = "rounded-md border border-border bg-bg px-2 py-1";
  const BUTTON = "rounded-md border border-border px-3 py-1 text-sm font-medium disabled:opacity-50";
</script>

<section class="space-y-4">
  <form class="flex flex-wrap items-end gap-3 rounded-card border border-border bg-surface p-4" onsubmit={(e) => { e.preventDefault(); if (typedOk) void open(typed.trim()); }}>
    <label class="flex flex-col text-sm">
      <span class="text-muted">Application id</span>
      <input class="{FIELD} w-80 font-mono" bind:value={typed} />
    </label>
    <button class={BUTTON} disabled={!typedOk || busy}>Open</button>
    <button type="button" class={BUTTON} disabled={busy} onclick={() => run(load)}>Refresh the list</button>
  </form>

  {#if error}<p class="text-danger" role="alert">{error}</p>{/if}
  {#if done}<p role="status">{done}</p>{/if}

  {#if app}
    <div class="space-y-3 rounded-card border border-border bg-surface p-4">
      <h2 class="font-semibold">Application <span class="font-mono">{id}</span></h2>
      <dl class="grid grid-cols-[max-content_1fr] gap-x-4 gap-y-1 text-sm">
        <dt class="text-muted">Route</dt><dd>{ROUTES[app.path] ?? app.path}</dd>
        <dt class="text-muted">Status</dt><dd>{app.status}</dd>
        <dt class="text-muted">Documents</dt><dd>{app.esigned ? "Signed by the customer" : "Not signed yet: the customer signs them in the bank app"}</dd>
        {#if app.reason || waits === "review"}<dt class="text-muted">Reason</dt><dd>{app.reason || "The fraud screen raised an alert"}</dd>{/if}
      </dl>
      {#if waits === "vcip" || waits === "review"}
        <label class="flex flex-col text-sm"><span class="text-muted">Note (needed to refuse; no identity numbers)</span>
          <textarea class={FIELD} rows="2" maxlength="500" bind:value={note}></textarea></label>
      {/if}
      {#if waits === "vcip"}
        <label class="flex flex-col text-sm"><span class="text-muted">Identity data used in the call was obtained on</span>
          <input type="date" class="{FIELD} w-48" max={today} bind:value={obtained} /></label>
        <div class="flex gap-2">
          <button class={BUTTON} disabled={busy || !obtained} onclick={() => decide("vcip", { approved: true, note, identityObtainedOn: obtained }, "Video call approved")}>Approve the video call</button>
          <button class={BUTTON} disabled={busy || !note.trim()} onclick={() => decide("vcip", { approved: false, note }, "Video call not approved")}>Not approved</button>
        </div>
      {:else if waits === "review"}
        <div class="flex gap-2">
          <button class={BUTTON} disabled={busy} onclick={() => decide("review", { cleared: true, note }, "Review cleared")}>Clear the application</button>
          <button class={BUTTON} disabled={busy || !note.trim()} onclick={() => decide("review", { cleared: false, note }, "Application refused")}>Refuse the application</button>
        </div>
      {:else if waits === "address"}
        <div class="flex items-end gap-2">
          <label class="flex flex-col text-sm"><span class="text-muted">How the address was confirmed</span>
            <select class={FIELD} bind:value={method}>{#each Object.entries(METHODS) as [v, l] (v)}<option value={v}>{l}</option>{/each}</select></label>
          <button class={BUTTON} disabled={busy} onclick={() => decide("address", { method }, "Address confirmed")}>Confirm the address</button>
        </div>
      {:else}
        <p class="text-sm text-muted">Nothing for an officer to decide now.</p>
      {/if}
    </div>
  {/if}

  <div class="overflow-x-auto rounded-card border border-border bg-surface">
    <table class="w-full text-left text-sm">
      <thead><tr class="border-b border-border text-muted">{#each ["Applicant", "Route", "Waits for", "Documents", "Since", ""] as h (h)}<th class="p-2 font-medium">{h}</th>{/each}</tr></thead>
      <tbody>
        {#each items as x (x.applicationId)}
          <tr class="border-b border-border">
            <td class="p-2">{x.holderName}</td><td class="p-2">{ROUTES[x.path] ?? x.path}</td><td class="p-2">{WAITS[x.waitingFor] ?? x.waitingFor}</td>
            <td class="p-2">{x.esigned ? "Signed" : "Not signed"}</td><td class="p-2">{new Date(x.startedAt).toLocaleString("en-IN")}</td>
            <td class="p-2"><button class={BUTTON} disabled={busy} aria-label="Open {x.holderName}'s application" onclick={() => open(x.applicationId)}>Open</button></td>
          </tr>
        {:else}
          <tr><td class="p-4 text-muted" colspan="6">{busy ? "Loading…" : "No application waits for an officer."}</td></tr>
        {/each}
      </tbody>
    </table>
    {#if more}<p class="p-2 text-sm text-muted">There are more open applications than the newest 200 looked at here. Open an older one by its id.</p>{/if}
  </div>
</section>
