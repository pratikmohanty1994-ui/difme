// Exchange OME in the back-office (ADR-020): the operator's read-only view of the order matching engine. Auctions and
// their ranked sealed bids, mandates, buying partners and the settings in force, from exchange-svc's read APIs.
// Nothing here places, amends or cancels a bid: bids reach the engine over Aeron or FIX only (ADR-032).
import "./styles.css";
import { useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import { session } from "@difme/auth";
import { QueryClient, QueryClientProvider, useQuery } from "@tanstack/react-query";
import { Badge, Button, Card, DataTable } from "@difme/ui";
import {
  exchange, formatMinor, formatTime, isOpen, parseId, PACKS,
  type AuctionResult, type EvidenceView, type MandateState, type OrderRow, type PartnerRow,
} from "@difme/exchange-api";

/** 4xx answers are final (unknown id, not allowed); only transient failures are retried, once. */
export const retryTransient = (n: number, e: unknown) => n < 1 && !((e as { status?: number }).status! >= 400 && (e as { status?: number }).status! < 500);

type Tab = "live" | "orders" | "auction" | "partners" | "mandate" | "settings";
const TABS: { id: Tab; label: string }[] = [
  { id: "live", label: "Live" },
  { id: "orders", label: "Auctions" },
  { id: "auction", label: "Auction detail" },
  { id: "partners", label: "Buying partners" },
  { id: "mandate", label: "Mandate" },
  { id: "settings", label: "Settings in force" },
];

const STATES = ["", "AWARDED", "NO_AWARD", "EXECUTED", "FAILED", "DELIVERED", "SETTLED", "RETURNED"];

export const stateTone = (s: string): "ok" | "warn" | "danger" | "muted" =>
  /SETTLED|DELIVERED|EXECUTED|AWARDED|ACTIVE/.test(s) ? "ok" : /FAIL|REVOKED|NO_AWARD/.test(s) ? "danger" : /PAUSED|RETURN/.test(s) ? "warn" : "muted";

function errorText(e: unknown) {
  const s = (e as { status?: number }).status;
  return s === 404 ? "Not found." : s === 403 || s === 401 ? "Not allowed for your groups." : `Failed to load (${(e as Error).message}).`;
}

function Loadable<T>({ q, children }: { q: { isLoading: boolean; error: unknown; data: T | undefined }; children: (d: T) => ReactNode }) {
  if (q.isLoading) return <p className="text-muted">Loading…</p>;
  if (q.error) return <p className="text-danger" role="alert">{errorText(q.error)}</p>;
  return q.data === undefined ? null : <>{children(q.data)}</>;
}

function IdForm({ label, initial, onSubmit }: { label: string; initial?: number | null; onSubmit: (id: number) => void }) {
  const [v, setV] = useState(initial ? String(initial) : "");
  const id = parseId(v);
  return (
    <form className="flex items-end gap-2" onSubmit={(e: FormEvent) => { e.preventDefault(); if (id) onSubmit(id); }}>
      <label className="flex flex-col text-sm">
        <span className="text-muted">{label}</span>
        <input aria-label={label} className="w-56 rounded-md border border-border bg-bg px-2 py-1 font-mono" value={v} onChange={(e) => setV(e.target.value)} />
      </label>
      <Button type="submit" disabled={!id}>Open</Button>
    </form>
  );
}

function Orders({ pack, onAuction }: { pack: string; onAuction: (id: number) => void }) {
  const [state, setState] = useState("");
  const q = useQuery({ queryKey: ["orders", pack, state], queryFn: () => exchange.orders({ pack, state, limit: 200 }), refetchInterval: 5_000 });
  return (
    <Loadable q={q}>{(d) => (
      <div className="space-y-4">
        <div className="grid grid-cols-4 gap-4">
          <Card title="Auctions"><p className="text-2xl font-semibold">{d.totals.orders}</p></Card>
          <Card title="Bought (A)"><p className="text-2xl font-semibold">{formatMinor(d.totals.boughtMinor)}</p></Card>
          <Card title="Buyers saved"><p className="text-2xl font-semibold">{formatMinor(d.totals.buyersSavedMinor)}</p></Card>
          <Card title="Partner yield"><p className="text-2xl font-semibold">{formatMinor(d.totals.partnerYieldMinor)}</p></Card>
        </div>
        <Card title="Auctions, newest first" actions={
          <select aria-label="state" className="rounded-md border border-border bg-bg px-2 py-1 text-sm" value={state} onChange={(e) => setState(e.target.value)}>
            {STATES.map((s) => <option key={s} value={s}>{s || "All states"}</option>)}
          </select>
        }>
          <DataTable<OrderRow> rows={d.orders} rowKey={(r) => String(r.auctionId)} empty="No auctions yet" columns={[
            { key: "auctionId", label: "Auction", render: (r) => <button className="font-mono text-accent" onClick={() => onAuction(r.auctionId)}>{r.auctionId}</button> },
            { key: "closedAtMs", label: "Closed", render: (r) => formatTime(r.closedAtMs) },
            { key: "state", label: "State", render: (r) => <Badge tone={stateTone(r.state)}>{r.state}</Badge> },
            { key: "ranked", label: "Bids ranked", align: "right" },
            { key: "winnerNode", label: "Winner node", align: "right", render: (r) => r.winnerNode ?? "—" },
            { key: "mandateId", label: "Mandate", align: "right", render: (r) => r.mandateId ?? "—" },
            { key: "aMinor", label: "A (paid)", align: "right", render: (r) => formatMinor(r.aMinor) },
            { key: "yieldMinor", label: "Yield", align: "right", render: (r) => formatMinor(r.yieldMinor) },
            { key: "escrow", label: "Escrow", render: (r) => r.escrow?.state ?? "—" },
          ]} />
        </Card>
      </div>
    )}</Loadable>
  );
}

function AuctionDetail({ id, onMandate }: { id: number; onMandate: (id: number) => void }) {
  const a = useQuery({ queryKey: ["auction", id], queryFn: () => exchange.auction(id), refetchInterval: (q) => (q.state.data && isOpen(q.state.data) ? 1_000 : false) });
  const ev = useQuery({ queryKey: ["evidence", id], queryFn: () => exchange.evidence(id), enabled: !!a.data && !isOpen(a.data) });
  return (
    <Loadable q={a}>{(v) => isOpen(v) ? (
      <Card title={`Auction ${id}`}><Badge tone="warn">OPEN</Badge> <span className="text-sm text-muted">The sealed-bid window is running; bids are not visible until it closes.</span></Card>
    ) : <Closed r={v} ev={ev} onMandate={onMandate} />}</Loadable>
  );
}

function Closed({ r, ev, onMandate }: { r: AuctionResult; ev: { isLoading: boolean; error: unknown; data: EvidenceView | undefined }; onMandate: (id: number) => void }) {
  return (
    <div className="space-y-4">
      <Card title={`Auction ${r.auctionId} · ${r.pack}`}>
        <p className="text-sm">Closed {formatTime(r.closedAtMs)} · {r.ranked} bid(s) ranked · {r.award ? <Badge tone="ok">awarded</Badge> : <Badge tone="danger">no award</Badge>}</p>
        {r.award && (
          <dl className="mt-3 grid grid-cols-3 gap-2 text-sm">
            <div><dt className="text-muted">Winner node</dt><dd className="font-mono">{r.award.winner.nodeRef}</dd></div>
            <div><dt className="text-muted">Tier</dt><dd>{r.award.tier ?? "—"}</dd></div>
            <div><dt className="text-muted">Mandate</dt><dd>{r.award.mandateId ? <button className="font-mono text-accent" onClick={() => onMandate(r.award!.mandateId!)}>{r.award.mandateId}</button> : "—"}</dd></div>
            <div><dt className="text-muted">Buyer pays (B)</dt><dd>{formatMinor(r.award.split.b)}</dd></div>
            <div><dt className="text-muted">Partner pays (A)</dt><dd>{formatMinor(r.award.split.a)}</dd></div>
            <div><dt className="text-muted">Yield</dt><dd>{formatMinor(r.award.split.yield)}</dd></div>
            <div><dt className="text-muted">Fee</dt><dd>{formatMinor(r.award.split.fee)}</dd></div>
            <div><dt className="text-muted">Buyer saves</dt><dd>{formatMinor(r.award.split.buyerSaves)}</dd></div>
            <div><dt className="text-muted">Collateral</dt><dd>{formatMinor(r.award.collateralMinor)}</dd></div>
          </dl>
        )}
      </Card>
      <Card title="Ranked bids (sealed until close; admitted over Aeron / FIX)">
        <DataTable rows={r.top.map((b, i) => ({ rank: i + 1, ...b }))} rowKey={(b) => String(b.rank)} empty="No eligible bids" columns={[
          { key: "rank", label: "Rank", align: "right" },
          { key: "nodeRef", label: "Node", align: "right" },
          { key: "askMinor", label: "Ask", align: "right", render: (b) => formatMinor(b.askMinor) },
          { key: "score", label: "Score", align: "right", render: (b) => b.score.toFixed(4) },
        ]} />
      </Card>
      <Card title="Evidence chain">
        <Loadable q={ev}>{(e) => (
          <div className="flex flex-wrap gap-2 text-sm">
            <span className="font-mono text-xs text-muted">{e.chain}</span>
            <Badge tone={e.sealed ? "ok" : "warn"}>{e.sealed ? "sealed" : "not sealed"}</Badge>
            {(["hashes", "links", "seal", "witnesses"] as const).map((k) => <Badge key={k} tone={e.verdict[k] ? "ok" : "danger"}>{k} {e.verdict[k] ? "✓" : "✗"}</Badge>)}
            <span className="text-muted">{e.artifacts?.length ?? 0} artifact(s) — full chain in the Audit module</span>
          </div>
        )}</Loadable>
      </Card>
    </div>
  );
}

function Partners({ pack }: { pack: string }) {
  const q = useQuery({ queryKey: ["partners", pack], queryFn: () => exchange.partners(pack), refetchInterval: 10_000 });
  const [node, setNode] = useState<number | null>(null);
  const p = useQuery({ queryKey: ["partner", pack, node], queryFn: () => exchange.partner(pack, node!), enabled: node !== null });
  return (
    <div className="space-y-4">
      <Card title={`Buying partners · ${pack}`}>
        <Loadable q={q}>{(d) => (
          <DataTable<PartnerRow> rows={d.partners} rowKey={(r) => String(r.nodeRef)} empty="No partners with mandates" columns={[
            { key: "nodeRef", label: "Node", render: (r) => <button className="font-mono text-accent" onClick={() => setNode(r.nodeRef)}>{r.nodeRef}</button> },
            { key: "partnerRef", label: "Partner" },
            { key: "tier", label: "Tier", render: (r) => <Badge tone={r.tier === "PROBATION" ? "warn" : "muted"}>{r.tier}</Badge> },
            { key: "reputation", label: "Reputation", align: "right", render: (r) => (r.reputation === null ? "untracked" : r.reputation.toFixed(3)) },
            { key: "verifiedDeliveries", label: "Verified deliveries", align: "right" },
            { key: "activeMandates", label: "Active / all mandates", align: "right", render: (r) => `${r.activeMandates} / ${r.mandates}` },
            { key: "awards", label: "Awards", align: "right" },
            { key: "yieldEarnedMinor", label: "Yield earned", align: "right", render: (r) => formatMinor(r.yieldEarnedMinor) },
            { key: "budgetLeftMinor", label: "Budget left", align: "right", render: (r) => formatMinor(r.budgetLeftMinor) },
            { key: "depositMinor", label: "Deposit", align: "right", render: (r) => formatMinor(r.depositMinor) },
          ]} />
        )}</Loadable>
      </Card>
      {node !== null && (
        <Card title={`Partner node ${node}: exchange state`}>
          <Loadable q={p}>{(s) => (
            <p className="text-sm">Tier <Badge tone="muted">{s.tier}</Badge> · FR-16 reputation {s.tracked ? s.reputation?.toFixed(4) : "not tracked yet"} · {s.verifiedDeliveries} verified deliveries</p>
          )}</Loadable>
        </Card>
      )}
    </div>
  );
}

function Mandate({ pack, id }: { pack: string; id: number }) {
  const q = useQuery({ queryKey: ["mandate", pack, id], queryFn: () => exchange.mandate(pack, id), refetchInterval: 10_000 });
  return (
    <Loadable<MandateState> q={q}>{(m) => (
      <div className="space-y-4">
        <Card title={`Mandate ${m.mandateId} · ${m.partnerRef}`} actions={<Badge tone={stateTone(m.status)}>{m.status}</Badge>}>
          <dl className="grid grid-cols-4 gap-2 text-sm">
            <div><dt className="text-muted">Node</dt><dd className="font-mono">{m.nodeRef}</dd></div>
            <div><dt className="text-muted">Tier</dt><dd>{m.tier}</dd></div>
            <div><dt className="text-muted">Standing bids</dt><dd>{m.standing ? "yes" : "no"}</dd></div>
            <div><dt className="text-muted">Age / validity</dt><dd>{m.ageDays} / {m.validityDays} days</dd></div>
            <div><dt className="text-muted">Budget left</dt><dd>{formatMinor(m.budgetLeftMinor)} of {formatMinor(m.budgetTotalMinor)}</dd></div>
            <div><dt className="text-muted">Awards</dt><dd>{m.awards}</dd></div>
            <div><dt className="text-muted">Yield earned</dt><dd>{formatMinor(m.yieldEarnedMinor)}</dd></div>
            <div><dt className="text-muted">Yield floor</dt><dd>{m.minYieldPct}%</dd></div>
          </dl>
        </Card>
        <Card title="Net yield per IST day (last 30 days)">
          <DataTable rows={Object.entries(m.yieldByDay ?? {}).map(([day, v]) => ({ day, v }))} rowKey={(r) => r.day} empty="No yield yet" columns={[
            { key: "day", label: "Day" },
            { key: "v", label: "Yield", align: "right", render: (r) => formatMinor(r.v) },
          ]} />
        </Card>
      </div>
    )}</Loadable>
  );
}


/** One live event from exchange-svc's ops stream (OpsStream.java). */
export interface LiveEvent { type: "opened" | "closed"; auctionId: number; pack: string; atMs: number; closesAtMs?: number; ranked?: number;
  winnerNode?: number; askMinor?: number; score?: number; aMinor?: number; buyerSavesMinor?: number }
export interface LiveStats { opened: number; closed: number; awarded: number; dropped: number; atMs: number }

/** The stream URL: same origin, wss, token as a query parameter (browsers can't set headers on a WebSocket). */
export const streamUrl = (loc: { protocol: string; host: string }, token?: string) =>
  `${loc.protocol === "https:" ? "wss" : "ws"}://${loc.host}/api/exchange/stream${token ? `?access_token=${encodeURIComponent(token)}` : ""}`;

/**
 * Live blotter: one persistent WebSocket, pushed 50 ms batches (no polling), newest first, capped at 500 rows, with
 * throughput from the engine's counters. Reconnects with backoff. Rendering is batched per frame, not per event.
 */
function Live() {
  const [rows, setRows] = useState<LiveEvent[]>([]);
  const [stats, setStats] = useState<{ s: LiveStats; rate: number } | null>(null);
  const [state, setState] = useState("connecting");
  const last = useRef<LiveStats | null>(null);
  useEffect(() => {
    let ws: WebSocket | null = null, stop = false, delay = 500, timer: ReturnType<typeof setTimeout> | undefined;
    const connect = () => {
      ws = new WebSocket(streamUrl(window.location, session.getState().user?.access_token));
      ws.onopen = () => { delay = 500; setState("live"); ws!.send(JSON.stringify({ op: "sub", topics: ["auctions", "stats"] })); };
      ws.onmessage = (m) => {
        const f = JSON.parse(m.data as string);
        if (f.type === "auctions") setRows((r) => [...(f.events as LiveEvent[]).slice().reverse(), ...r].slice(0, 500));
        if (f.type === "stats") {
          const p = last.current, s = f as LiveStats;
          setStats({ s, rate: p ? ((s.closed - p.closed) * 1000) / Math.max(1, s.atMs - p.atMs) : 0 });
          last.current = s;
        }
      };
      ws.onclose = () => { if (stop) return; setState("reconnecting"); timer = setTimeout(connect, delay); delay = Math.min(delay * 2, 10_000); };
    };
    connect();
    return () => { stop = true; clearTimeout(timer); ws?.close(); };
  }, []);
  return (
    <div className="space-y-3">
      <div className="flex gap-4 font-mono text-sm">
        <Badge tone={state === "live" ? "ok" : "warn"}>{state}</Badge>
        {stats && <>
          <span>opened {stats.s.opened}</span><span>closed {stats.s.closed}</span><span>awarded {stats.s.awarded}</span>
          <span>{stats.rate.toFixed(1)} auctions/s</span>{stats.s.dropped > 0 && <Badge tone="danger">dropped {stats.s.dropped}</Badge>}
        </>}
      </div>
      <DataTable rows={rows} rowKey={(r) => `${r.type}-${r.auctionId}`} empty="Waiting for auctions…" columns={[
        { key: "atMs", label: "Time", render: (r) => formatTime(r.atMs) },
        { key: "type", label: "Event", render: (r) => <Badge tone={r.type === "opened" ? "warn" : r.winnerNode !== undefined ? "ok" : "muted"}>{r.type === "opened" ? "OPEN" : r.winnerNode !== undefined ? "AWARD" : "NO AWARD"}</Badge> },
        { key: "auctionId", label: "Auction", align: "right" },
        { key: "pack", label: "Pack" },
        { key: "ranked", label: "Bids", align: "right", render: (r) => r.ranked ?? "" },
        { key: "winnerNode", label: "Winner", align: "right", render: (r) => r.winnerNode ?? "" },
        { key: "askMinor", label: "Ask", align: "right", render: (r) => (r.askMinor !== undefined ? formatMinor(r.askMinor) : "") },
        { key: "aMinor", label: "Price A", align: "right", render: (r) => (r.aMinor !== undefined ? formatMinor(r.aMinor) : "") },
        { key: "buyerSavesMinor", label: "Buyer saves", align: "right", render: (r) => (r.buyerSavesMinor !== undefined ? formatMinor(r.buyerSavesMinor) : "") },
      ]} />
    </div>
  );
}

function Settings({ pack }: { pack: string }) {
  const q = useQuery({ queryKey: ["settings", pack], queryFn: () => exchange.settings(pack) });
  return (
    <Loadable q={q}>{(s) => (
      <div className="space-y-4">
        <Card title={`Settings v${s.version} · ${pack} (change them in the Exchange OME PWA)`}>
          <DataTable rows={Object.entries(s.settings).map(([k, v]) => ({ k, v, d: (s.defaults as unknown as Record<string, number>)[k] }))} rowKey={(r) => r.k} columns={[
            { key: "k", label: "Setting" },
            { key: "v", label: "In force", align: "right", render: (r) => String(r.v) },
            { key: "d", label: "Pack default", align: "right", render: (r) => (r.d === r.v ? String(r.d) : <Badge tone="warn">{String(r.d)}</Badge>) },
          ]} />
        </Card>
        <Card title="Change log">
          <DataTable rows={s.log} rowKey={(r) => `${r.version}-${r.field}`} empty="Pack defaults, never changed" columns={[
            { key: "version", label: "Version", align: "right" },
            { key: "atMs", label: "At", render: (r) => formatTime(r.atMs) },
            { key: "by", label: "By" },
            { key: "field", label: "Field" },
            { key: "from", label: "From" },
            { key: "to", label: "To" },
          ]} />
        </Card>
      </div>
    )}</Loadable>
  );
}

export function ExchangeOme() {
  const [tab, setTab] = useState<Tab>("orders");
  const [pack, setPack] = useState<string>(PACKS[0]);
  const [auction, setAuction] = useState<number | null>(null);
  const [mandate, setMandate] = useState<number | null>(null);
  const openAuction = (id: number) => { setAuction(id); setTab("auction"); };
  const openMandate = (id: number) => { setMandate(id); setTab("mandate"); };
  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between">
        <nav className="flex gap-1" role="tablist">
          {TABS.map((t) => (
            <button key={t.id} role="tab" aria-selected={tab === t.id} onClick={() => setTab(t.id)}
              className={`rounded-md px-3 py-1.5 text-sm ${tab === t.id ? "bg-accent/15 text-accent" : "text-fg hover:bg-border/40"}`}>{t.label}</button>
          ))}
        </nav>
        <select aria-label="vertical pack" className="rounded-md border border-border bg-bg px-2 py-1 text-sm" value={pack} onChange={(e) => setPack(e.target.value)}>
          {PACKS.map((p) => <option key={p}>{p}</option>)}
        </select>
      </div>
      <p className="text-xs text-muted">Read-only. Bids are placed over FIX or the engine's Aeron stream only (ADR-032), never from here.</p>
      {tab === "live" && <Live />}
      {tab === "orders" && <Orders pack={pack} onAuction={openAuction} />}
      {tab === "auction" && (
        <div className="space-y-4">
          <IdForm key={auction ?? 0} label="Auction id" initial={auction} onSubmit={setAuction} />
          {auction !== null && <AuctionDetail id={auction} onMandate={openMandate} />}
        </div>
      )}
      {tab === "partners" && <Partners pack={pack} />}
      {tab === "mandate" && (
        <div className="space-y-4">
          <IdForm key={mandate ?? 0} label="Mandate id" initial={mandate} onSubmit={setMandate} />
          {mandate !== null && <Mandate pack={pack} id={mandate} />}
        </div>
      )}
      {tab === "settings" && <Settings pack={pack} />}
    </div>
  );
}

export default function App() {
  const [client] = useState(() => new QueryClient({ defaultOptions: { queries: { staleTime: 2_000, retry: retryTransient } } }));
  return <QueryClientProvider client={client}><ExchangeOme /></QueryClientProvider>;
}
