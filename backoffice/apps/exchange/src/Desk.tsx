// Decisions & stores (ADR-042/043/046): what waits for a person. A return the store never confirmed, an order a customer
// reported, OfferMate's catalogue of stores, and what affiliate networks owe. The edge admits the ops group and gives the
// services the name of the sign-in, so nobody types who decided.
import "./styles.css";
import { useState, type FormEvent, type ReactNode } from "react";
import { api } from "@difme/auth";
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from "@tanstack/react-query";
import { Button, Card, DataTable } from "@difme/ui";
import { exchange, formatMinor, formatTime, type OrderRow } from "@difme/exchange-api";
import { retryTransient } from "./retry";

interface ReturnView { request: { fractionBps: number; dispute: { carrier: string; trackingRef: string; openedAtMs: number } | null } | null }
interface Reported { order_id: string; seller_name: string; state: string; amount_minor: number; refunded_minor: number; currency: string; tracking: string; reported: string }
interface Catalog { stores: unknown[]; offers: unknown[]; products: unknown[]; coupons: unknown[]; sample: boolean }
interface EscrowBooks { comparedSecondsAgo: number; pending: number; mismatches: Differs[] }
interface Differs { id: string; day: string; reason: string; kind: string | null; party: string | null; amountMinor: number | null; retry: boolean }
interface Total { store: string; network: string; state: string; count: number; saleMinor: number; commissionMinor: number }
interface Statement { recorded: number; notOurs: number; problems: { line: number; order: string | null; problem: string }[] }

const OPERATOR = "/v1/operator";
const input = "rounded-md border border-border bg-bg px-2 py-1 text-sm";

/** What the service said, when it said it in words. */
export function why(e: unknown) {
  const { status, body } = e as { status?: number; body?: string };
  if (status === 401 || status === 403) return "Not allowed for your groups.";
  try {
    const b = JSON.parse(body ?? "") as { message?: string; error?: string; problems?: string[] };
    const said = b.message ?? b.error;
    if (said) return [said, ...(b.problems ?? [])].join(" ");
  } catch { /* not in words */ }
  return `It didn't work (${(e as Error).message}). Try again.`;
}

/** Rupees as typed, in minor units; null when it is no amount. */
export function minor(s: string): number | null {
  const m = /^(\d{1,9})(?:\.(\d{1,2}))?$/.exec(s.trim());
  return m ? Number(m[1]) * 100 + Number((m[2] ?? "").padEnd(2, "0")) : null;
}

function useAct(key: string) {
  const client = useQueryClient();
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState<{ text: string; bad: boolean } | null>(null);
  const act = async (f: () => Promise<string>) => {
    setBusy(true);
    setNote(null);
    try {
      setNote({ text: await f(), bad: false });
    } catch (e) {
      setNote({ text: why(e), bad: true });
    } finally {
      setBusy(false);
      void client.invalidateQueries({ queryKey: [key] });
    }
  };
  return { busy, act, note: note && <p role={note.bad ? "alert" : "status"} className={note.bad ? "text-danger" : "text-ok"}>{note.text}</p> };
}

function Listed<T>({ q, children }: { q: { isLoading: boolean; error: unknown; data: T | undefined }; children: (d: T) => ReactNode }) {
  if (q.isLoading) return <p className="text-muted">Loading…</p>;
  if (q.error) return <p role="alert" className="text-danger">{why(q.error)}</p>;
  return q.data === undefined ? null : <>{children(q.data)}</>;
}

/** The reason, then a second look: a decision is final. */
function Decide({ busy, choices, label, children }: {
  busy: boolean; label: string; children?: ReactNode; choices: { text: string; sure: string; run: (reason: string) => void; off?: boolean }[];
}) {
  const [reason, setReason] = useState("");
  const [asked, setAsked] = useState<number | null>(null);
  const c = asked === null ? null : choices[asked]!;
  return (
    <div className="space-y-2">
      <label className="flex flex-col text-sm"><span className="text-muted">{label}</span>
        <input className={input} maxLength={300} value={reason} disabled={c !== null} onChange={(e) => setReason(e.target.value)} /></label>
      {children}
      {c ? (
        <div className="flex items-center gap-2">
          <span className="text-sm font-medium">{c.sure}</span>
          <Button disabled={busy} onClick={() => { c.run(reason.trim()); setAsked(null); }}>Yes, it is final</Button>
          <Button variant="ghost" onClick={() => setAsked(null)}>Go back</Button>
        </div>
      ) : (
        <div className="flex gap-2">
          {choices.map((x, i) => <Button key={x.text} disabled={busy || !reason.trim() || x.off} onClick={() => setAsked(i)}>{x.text}</Button>)}
        </div>
      )}
    </div>
  );
}

function ReturnCase({ row, busy, act }: { row: OrderRow; busy: boolean; act: (f: () => Promise<string>) => void }) {
  const q = useQuery({ queryKey: ["return", row.auctionId], queryFn: () => api<ReturnView>(`/api/exchange/auctions/${row.auctionId}/returns`) });
  const decide = (refund: boolean) => (reason: string) => act(async () => {
    await api(`/v1/exchange/auctions/${row.auctionId}/returns/decision`, { method: "POST", body: JSON.stringify({ refund, reason }) });
    return refund ? `Order ${row.auctionId}: the buyer is refunded.` : `Order ${row.auctionId}: the sale stands.`;
  });
  return (
    <Card title={`Order ${row.auctionId}`}>
      <Listed q={q}>{(d) => d.request?.dispute ? (
        <p className="mb-2 text-sm">Sent back with {d.request.dispute.carrier}, tracking <span className="font-mono">{d.request.dispute.trackingRef}</span>, reported {formatTime(d.request.dispute.openedAtMs)}.
          {d.request.fractionBps < 10_000 && ` ${d.request.fractionBps / 100}% of the order.`} The store has not confirmed it.</p>
      ) : null}</Listed>
      <Decide busy={busy} label="Why (the buyer reads this)" choices={[
        { text: "Refund the buyer", sure: "Refund the buyer from escrow?", run: decide(true) },
        { text: "Keep the sale", sure: "Refuse the return and pay the partner?", run: decide(false) },
      ]} />
    </Card>
  );
}

function Returns() {
  const q = useQuery({ queryKey: ["returns"], queryFn: () => exchange.orders({ state: "RETURN_DISPUTED", limit: 200 }), refetchInterval: 15_000 });
  const { busy, act, note } = useAct("returns");
  return (
    <div className="space-y-4">
      <p className="text-sm text-muted">The buyer sent the goods back and the store didn't confirm. The money stays in escrow until you decide.</p>
      {note}
      <Listed q={q}>{(d) => d.orders.length ? <>{d.orders.map((r) => <ReturnCase key={r.auctionId} row={r} busy={busy} act={act} />)}</> : <p>No return is waiting.</p>}</Listed>
    </div>
  );
}

function ReportCase({ o, busy, act }: { o: Reported; busy: boolean; act: (f: () => Promise<string>) => void }) {
  const left = o.amount_minor - o.refunded_minor;
  const [back, setBack] = useState("");
  const amount = minor(back);
  const fits = amount !== null && amount > 0 && amount <= left;
  const decide = (refund: number) => (reason: string) => act(async () => {
    await api(`${OPERATOR}/commerce/orders/${encodeURIComponent(o.order_id)}/resolve`, { method: "POST", body: JSON.stringify({ refund_minor: refund, reason }) });
    return refund ? `${formatMinor(refund, o.currency)} goes back for ${o.order_id}.` : `${o.order_id}: nothing goes back, the seller is paid.`;
  });
  return (
    <Card title={`${o.seller_name} · ${formatMinor(left, o.currency)}`}>
      <p className="text-sm">“{o.reported}”</p>
      <p className="mb-2 text-xs text-muted">{o.order_id}, {o.state.toLowerCase()}{o.tracking && `, tracking ${o.tracking}`}</p>
      <Decide busy={busy} label="Why (kept with the order)" choices={[
        { text: "Give this back", sure: `Give back ${fits ? formatMinor(amount, o.currency) : ""}?`, run: decide(amount ?? 0), off: !fits },
        { text: "Give everything back", sure: `Give back ${formatMinor(left, o.currency)}?`, run: decide(left) },
        { text: "Nothing goes back", sure: "Refuse the report and pay the seller?", run: decide(0) },
      ]}>
        <label className="flex flex-col text-sm"><span className="text-muted">Part of it, in {o.currency}</span>
          <input className={`${input} w-40`} inputMode="decimal" value={back} onChange={(e) => setBack(e.target.value)} /></label>
      </Decide>
    </Card>
  );
}

function Reports() {
  const q = useQuery({ queryKey: ["reported"], queryFn: () => api<{ orders: Reported[] }>(`${OPERATOR}/commerce/reported`), refetchInterval: 15_000 });
  const { busy, act, note } = useAct("reported");
  return (
    <div className="space-y-4">
      <p className="text-sm text-muted">A customer said something is wrong with an order. Its seller isn't paid until you decide.</p>
      {note}
      <Listed q={q}>{(d) => d.orders.length ? <>{d.orders.map((o) => <ReportCase key={o.order_id} o={o} busy={busy} act={act} />)}</> : <p>No report is waiting.</p>}</Listed>
    </div>
  );
}

function Escrow() {
  const q = useQuery({
    queryKey: ["escrow"], refetchInterval: 15_000,
    queryFn: () => api<EscrowBooks>("/api/exchange/escrow").catch((e: unknown) => { if ((e as { status?: number }).status === 404) return null; throw e; }),
  });
  const { busy, act, note } = useAct("escrow");
  const again = (m: Differs) => (reason: string) => act(async () => {
    await api("/v1/exchange/escrow/retries", { method: "POST", body: JSON.stringify({ id: m.id, reason }) });
    return `${formatMinor(m.amountMinor)} to ${m.party} is on its way again.`;
  });
  return (
    <div className="space-y-4">
      <p className="text-sm text-muted">The payment aggregator holds the escrow's money. What its settlement report and our ledger disagree on is listed until they agree.</p>
      {note}
      <Listed q={q}>{(d) => d === null ? <p>No payment aggregator is connected.</p> : (
        <>
          <p className="text-sm">Last compared {Math.round(d.comparedSecondsAgo / 60)} minutes ago; {d.pending} movements on their way.</p>
          {d.mismatches.length === 0 && <p>The books agree.</p>}
          {d.mismatches.map((m) => (
            <Card key={m.id} title={m.kind ? `${{ COLLECTION: "Collected from", PAYOUT: "Paid to", REFUND: "Refunded to" }[m.kind] ?? m.kind} ${m.party} · ${formatMinor(m.amountMinor)}` : m.id}>
              <p className="text-sm">{m.reason}</p>
              <p className="mb-2 text-xs text-muted">{m.id}, {m.day}</p>
              {m.retry && <Decide busy={busy} label="What was done about it (kept with the movement)" choices={[
                { text: "Send it again", sure: `Send ${formatMinor(m.amountMinor)} to ${m.party}?`, run: again(m) }]} />}
            </Card>
          ))}
        </>
      )}</Listed>
    </div>
  );
}

function Stores() {
  const q = useQuery({ queryKey: ["catalog"], queryFn: () => api<Catalog>(`${OPERATOR}/offermate/catalog`) });
  const { busy, act, note } = useAct("catalog");
  const [file, setFile] = useState<File | null>(null);
  const save = async () => {
    const url = URL.createObjectURL(new Blob([JSON.stringify(q.data, null, 2)], { type: "application/json" }));
    Object.assign(document.createElement("a"), { href: url, download: "catalogue.json" }).click();
    URL.revokeObjectURL(url);
  };
  const load = (e: FormEvent) => {
    e.preventDefault();
    if (file) void act(async () => {
      const c = await api<Catalog>(`${OPERATOR}/offermate/catalog`, { method: "PUT", body: await file.text() });
      return `In force now: ${c.stores.length} stores, ${c.offers.length} offers, ${c.products.length} products.`;
    });
  };
  return (
    <Card title="OfferMate's stores, offers and products">
      <Listed q={q}>{(d) => (
        <p className="mb-3 text-sm">{d.stores.length} stores, {d.offers.length} offers, {d.coupons.length} coupons, {d.products.length} products.
          {d.sample && <strong> This is the sample: shoppers see made-up stores until you load your own.</strong>}</p>
      )}</Listed>
      <form className="flex items-end gap-2" onSubmit={load}>
        <label className="flex flex-col text-sm"><span className="text-muted">A new catalogue (replaces all of it)</span>
          <input type="file" accept="application/json,.json" onChange={(e) => setFile(e.target.files?.[0] ?? null)} /></label>
        <Button type="submit" disabled={busy || !file}>Check and use it</Button>
        <Button type="button" variant="ghost" disabled={!q.data} onClick={() => void save()}>Download the current one</Button>
      </form>
      {note}
    </Card>
  );
}

function Affiliates() {
  const q = useQuery({ queryKey: ["referrals"], queryFn: () => api<Total[]>(`${OPERATOR}/offermate/referrals`) });
  const { busy, act, note } = useAct("referrals");
  const [file, setFile] = useState<File | null>(null);
  const [network, setNetwork] = useState("");
  const [found, setFound] = useState<Statement | null>(null);
  const load = (e: FormEvent) => {
    e.preventDefault();
    setFound(null);
    if (file) void act(async () => {
      const s = await api<Statement>(`${OPERATOR}/offermate/referrals/${encodeURIComponent(network)}/statement`, { method: "POST", headers: { "Content-Type": "text/csv" }, body: await file.text() });
      setFound(s);
      return `${s.recorded} orders are as the statement says, ${s.notOurs} are not ours, ${s.problems.length} need a look.`;
    });
  };
  return (
    <div className="space-y-4">
      <Card title="What networks reported">
        <Listed q={q}>{(d) => (
          <DataTable<Total> rows={d} rowKey={(r) => `${r.store}/${r.network}/${r.state}`} empty="No store pays for visits yet" columns={[
            { key: "store", label: "Store" }, { key: "network", label: "Network" }, { key: "state", label: "State" },
            { key: "count", label: "Number", align: "right" },
            { key: "saleMinor", label: "Sales", align: "right", render: (r) => formatMinor(r.saleMinor) },
            { key: "commissionMinor", label: "Commission", align: "right", render: (r) => formatMinor(r.commissionMinor) },
          ]} />
        )}</Listed>
      </Card>
      <Card title="Compare with a network's statement">
        <form className="flex items-end gap-2" onSubmit={load}>
          <label className="flex flex-col text-sm"><span className="text-muted">Network</span>
            <input className={input} pattern="[a-z0-9\-]{2,24}" required value={network} onChange={(e) => setNetwork(e.target.value)} /></label>
          <label className="flex flex-col text-sm"><span className="text-muted">Statement (CSV)</span>
            <input type="file" accept="text/csv,.csv" onChange={(e) => setFile(e.target.files?.[0] ?? null)} /></label>
          <Button type="submit" disabled={busy || !file || !network}>Compare</Button>
        </form>
        {note}
        {found && found.problems.length > 0 && (
          <DataTable rows={found.problems} rowKey={(r) => String(r.line)} empty="" columns={[
            { key: "line", label: "Line", align: "right" }, { key: "order", label: "Order", render: (r) => r.order ?? "—" }, { key: "problem", label: "Problem" }]} />
        )}
      </Card>
    </div>
  );
}

const TABS = [["returns", "Returns", Returns], ["reports", "Reported orders", Reports], ["escrow", "Escrow", Escrow], ["stores", "Stores", Stores], ["affiliates", "Affiliates", Affiliates]] as const;

export function Desk() {
  const [tab, setTab] = useState<(typeof TABS)[number][0]>("returns");
  const Screen = TABS.find((t) => t[0] === tab)![2];
  return (
    <div className="space-y-4">
      <nav className="flex gap-1" role="tablist">
        {TABS.map(([id, label]) => (
          <button key={id} role="tab" aria-selected={tab === id} onClick={() => setTab(id)}
            className={`rounded-md px-3 py-1.5 text-sm ${tab === id ? "bg-accent/15 text-accent" : "text-fg hover:bg-border/40"}`}>{label}</button>
        ))}
      </nav>
      <Screen />
    </div>
  );
}

export default function App() {
  const [client] = useState(() => new QueryClient({ defaultOptions: { queries: { staleTime: 2_000, retry: retryTransient } } }));
  return <QueryClientProvider client={client}><Desk /></QueryClientProvider>;
}
