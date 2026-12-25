// Card operations in the back-office (ADR-024): look a card up by id, see its state (masked PAN only), block or
// unblock it, queue EMV issuer scripts (delivered in the next online authorisation's tag 72, results from tag 9F5B),
// set agent payment controls, replace a lost, damaged or expiring card, check open-to-buy and close a credit card's billing cycle. Changes need the card-ops
// or ops group (the gateway enforces it too).
import "./styles.css";
import { useState, type FormEvent, type ReactNode } from "react";
import { QueryClient, QueryClientProvider, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { hasGroup } from "@difme/auth";
import { Badge, Button, Card, DataTable } from "@difme/ui";
import { cards, CHANNELS, DELIVERY, formatMinor, parseCardId, PUT_DATA_TAGS, REASONS, SCRIPTS, type AgentControls, type CardControls, type CardView, type Channel, type Delivery, type Reason } from "./api";

export const retryTransient = (n: number, e: unknown) => n < 1 && !((e as { status?: number }).status! >= 400 && (e as { status?: number }).status! < 500);

export const statusTone = (s: string): "ok" | "warn" | "danger" | "muted" =>
  s === "ACTIVE" || s === "PERFORMED" ? "ok" : s === "BLOCKED" || s === "FAILED" ? "danger" : s === "RESTRICTED" || s === "NOT_PERFORMED" ? "warn" : "muted";

function errorText(e: unknown) {
  const s = (e as { status?: number }).status;
  return s === 404 ? "Not found." : s === 403 || s === 401 ? "Not allowed for your groups." : s === 400 || s === 422 ? `Refused: ${(e as { body?: string }).body ?? ""}` : `Failed (${(e as Error).message}).`;
}

function Loadable<T>({ q, children }: { q: { isLoading: boolean; error: unknown; data: T | undefined }; children: (d: T) => ReactNode }) {
  if (q.isLoading) return <p className="text-muted">Loading…</p>;
  if (q.error) return <p className="text-danger" role="alert">{errorText(q.error)}</p>;
  return q.data === undefined ? null : <>{children(q.data)}</>;
}

function Lookup({ onOpen }: { onOpen: (id: string) => void }) {
  const [v, setV] = useState("");
  const id = parseCardId(v);
  return (
    <form className="flex items-end gap-2" onSubmit={(e: FormEvent) => { e.preventDefault(); if (id) onOpen(id); }}>
      <label className="flex flex-col text-sm">
        <span className="text-muted">Card id (not the PAN)</span>
        <input aria-label="Card id" className="w-72 rounded-md border border-border bg-bg px-2 py-1 font-mono" value={v} onChange={(e) => setV(e.target.value)} />
      </label>
      <Button type="submit" disabled={!id}>Open</Button>
    </form>
  );
}

function Row({ k, children }: { k: string; children: ReactNode }) {
  return <><dt className="text-muted">{k}</dt><dd>{children}</dd></>;
}

const day = (iso: string) => new Date(iso).toLocaleDateString("en-IN", { day: "numeric", month: "short", year: "numeric" });

function Where({ d }: { d: Delivery }) {
  return <>{DELIVERY[d.state]}, {day(d.at)}{d.reason && `: ${d.reason}`}</>;
}

/** Cards their holders won't get unless somebody does something: replace the card, or close it. */
function UndeliveredCards({ onOpen }: { onOpen: (id: string) => void }) {
  const q = useQuery({ queryKey: ["undelivered"], queryFn: cards.undelivered });
  return (
    <Card title="Cards not delivered">
      <Loadable q={q}>{(d) => (
        <DataTable rows={d.cards} rowKey={(r) => r.id} empty="Every card made has gone out, and none came back" columns={[
          { key: "id", label: "Card", render: (r) => <Button onClick={() => onOpen(r.id)}>{r.id}</Button> },
          { key: "maskedPan", label: "Number" },
          { key: "holder", label: "Holder" },
          { key: "delivery", label: "What happened", render: (r) => <Where d={r.delivery} /> },
        ]} />
      )}</Loadable>
    </Card>
  );
}

function useAction<A, R = unknown>(id: string, fn: (a: A) => Promise<R>) {
  const qc = useQueryClient();
  return useMutation({ mutationFn: fn, onSuccess: () => qc.invalidateQueries({ queryKey: ["card", id] }) });
}

function Status({ c, canWrite }: { c: CardView; canWrite: boolean }) {
  const m = useAction(c.id, (s: "ACTIVE" | "BLOCKED") => cards.setStatus(c.id, s));
  const next = c.status === "BLOCKED" ? "ACTIVE" : "BLOCKED";
  return (
    <div className="flex items-center gap-2">
      <Badge tone={statusTone(c.status)}>{c.status}</Badge>
      {canWrite && <Button onClick={() => m.mutate(next)} disabled={m.isPending}>{next === "BLOCKED" ? "Block" : "Unblock"}</Button>}
      {m.error && <span className="text-danger text-sm" role="alert">{errorText(m.error)}</span>}
    </div>
  );
}

/** In the post: the holder activates it in the bank's app or with its PIN. For one who calls, staff do it after the caller proved who they are. */
function Activate({ c }: { c: CardView }) {
  const [sure, setSure] = useState(false);
  const m = useAction(c.id, () => cards.activate(c.id));
  return (
    <span className="ml-2 inline-flex items-center gap-2">
      {sure
        ? <Button onClick={() => m.mutate(undefined)} disabled={m.isPending}>I checked who is calling: activate</Button>
        : <Button onClick={() => setSure(true)}>Activate</Button>}
      {m.error && <span className="text-danger text-sm" role="alert">{errorText(m.error)}</span>}
    </span>
  );
}

function Scripts({ c, canWrite }: { c: CardView; canWrite: boolean }) {
  const [cmd, setCmd] = useState<string>(SCRIPTS[0]);
  const [tag, setTag] = useState("9F14");
  const [value, setValue] = useState("");
  const m = useAction(c.id, () => cards.queueScript(c.id, cmd === "PUT_DATA" ? { command: cmd, tag, value } : { command: cmd }));
  const valueOk = cmd !== "PUT_DATA" || /^[0-9A-Fa-f]+$/.test(value);
  return (
    <Card title="Issuer scripts (sent with the card's next online authorisation)">
      <p className="text-sm">Pending: {c.pendingScripts?.length ? c.pendingScripts.join(", ") : "none"} · awaiting the card's result: {Object.keys(c.sentScripts ?? {}).length}</p>
      {canWrite && (
        <form className="mt-2 flex flex-wrap items-end gap-2" onSubmit={(e: FormEvent) => { e.preventDefault(); if (valueOk) m.mutate(undefined); }}>
          <select aria-label="Script" className="rounded-md border border-border bg-bg px-2 py-1 text-sm" value={cmd} onChange={(e) => setCmd(e.target.value)}>
            {SCRIPTS.map((s) => <option key={s}>{s}</option>)}
          </select>
          {cmd === "PUT_DATA" && (<>
            <select aria-label="Tag" className="rounded-md border border-border bg-bg px-2 py-1 text-sm" value={tag} onChange={(e) => setTag(e.target.value)}>
              {Object.entries(PUT_DATA_TAGS).map(([t, d]) => <option key={t} value={t}>{t} {d}</option>)}
            </select>
            <input aria-label="Value (hex)" className="w-40 rounded-md border border-border bg-bg px-2 py-1 font-mono" value={value} onChange={(e) => setValue(e.target.value)} />
          </>)}
          <Button type="submit" disabled={!valueOk || m.isPending}>Queue</Button>
          {m.error && <span className="text-danger text-sm" role="alert">{errorText(m.error)}</span>}
        </form>
      )}
      <DataTable rows={c.scriptLog ?? []} rowKey={(r) => `${r.id}-${r.at}`} empty="No script results reported yet" columns={[
        { key: "id", label: "Script id" },
        { key: "command", label: "Command" },
        { key: "result", label: "Result", render: (r) => <Badge tone={statusTone(r.result)}>{r.result}</Badge> },
        { key: "at", label: "At" },
      ]} />
    </Card>
  );
}

const rupees = (minor?: number) => (minor ? String(minor / 100) : "");
const toMinor = (s: string) => (s.trim() === "" ? undefined : Math.round(Number(s) * 100));
const isAmount = (s: string) => s.trim() === "" || /^[0-9]+(\.[0-9]{1,2})?$/.test(s.trim());
const FIELD = "rounded-md border border-border bg-bg px-2 py-1";

function Controls({ c, canWrite }: { c: CardView; canWrite: boolean }) {
  const [perTxn, setPerTxn] = useState(rupees(c.controls?.perTxnMinor));
  const [daily, setDaily] = useState(rupees(c.controls?.dailyMinor));
  const [mccs, setMccs] = useState((c.controls?.blockedMccs ?? []).join(", "));
  const names = Object.keys(CHANNELS) as Channel[];
  const [ch, setCh] = useState(() => Object.fromEntries(names.map((n) =>
    [n, { off: c.controls?.channels?.[n]?.off ?? false, limit: rupees(c.controls?.channels?.[n]?.perTxnMinor) }])) as Record<Channel, { off: boolean; limit: string }>);
  const blocked = mccs.split(",").map((s) => s.trim()).filter(Boolean);
  const valid = [perTxn, daily, ...names.map((n) => ch[n].limit)].every(isAmount) && blocked.every((m) => /^[0-9]{4}(-[0-9]{4})?$/.test(m));
  const m = useAction(c.id, (x: CardControls) => cards.setControls(c.id, x));
  return (
    <Card title="Card controls">
      <form className="grid grid-cols-2 gap-2 text-sm" onSubmit={(e: FormEvent) => {
        e.preventDefault();
        if (!valid) return;
        const channels: CardControls["channels"] = {};
        for (const n of names) if (ch[n].off || toMinor(ch[n].limit)) channels[n] = { off: ch[n].off || undefined, perTxnMinor: toMinor(ch[n].limit) };
        m.mutate({ perTxnMinor: toMinor(perTxn), dailyMinor: toMinor(daily), channels, blockedMccs: blocked });
      }}>
        <label className="flex flex-col">Per purchase limit (₹)<input aria-label="Card per purchase limit" disabled={!canWrite} className={FIELD} value={perTxn} onChange={(e) => setPerTxn(e.target.value)} /></label>
        <label className="flex flex-col">Daily limit (₹)<input aria-label="Card daily limit" disabled={!canWrite} className={FIELD} value={daily} onChange={(e) => setDaily(e.target.value)} /></label>
        {names.map((n) => (
          <div key={n} className="flex items-center gap-2">
            <label className="w-32"><input type="checkbox" aria-label={`${CHANNELS[n]} on`} checked={!ch[n].off} disabled={!canWrite}
              onChange={(e) => setCh({ ...ch, [n]: { ...ch[n], off: !e.target.checked } })} /> {CHANNELS[n]}</label>
            <input aria-label={`${CHANNELS[n]} limit`} placeholder="No limit (₹)" disabled={!canWrite || ch[n].off} className={`${FIELD} min-w-0 flex-1`} value={ch[n].limit}
              onChange={(e) => setCh({ ...ch, [n]: { ...ch[n], limit: e.target.value } })} />
          </div>
        ))}
        <label className="col-span-2 flex flex-col">Blocked merchant categories (four digits or a range, comma separated)<input aria-label="Blocked categories" disabled={!canWrite} className={`${FIELD} font-mono`} value={mccs} onChange={(e) => setMccs(e.target.value)} /></label>
        {canWrite && <div className="col-span-2"><Button type="submit" disabled={!valid || m.isPending}>Save card controls</Button>
          {m.isSuccess && <span className="ml-2 text-sm">Saved.</span>}
          {m.error && <span className="ml-2 text-danger text-sm" role="alert">{errorText(m.error)}</span>}</div>}
      </form>
    </Card>
  );
}

function Agent({ c, canWrite }: { c: CardView; canWrite: boolean }) {
  const a = c.agentControls;
  const [off, setOff] = useState(a?.off ?? false);
  const [attended, setAttended] = useState(a?.attendedOnly ?? false);
  const [perTxn, setPerTxn] = useState(rupees(a?.perTxnMinor));
  const [daily, setDaily] = useState(rupees(a?.dailyMinor));
  const [merchants, setMerchants] = useState((a?.merchants ?? []).join(", "));
  const valid = [perTxn, daily].every(isAmount);
  const m = useAction(c.id, (x: AgentControls) => cards.setAgentControls(c.id, x));
  return (
    <Card title="Agent payment controls (ADR-030)">
      <form className="grid grid-cols-2 gap-2 text-sm" onSubmit={(e: FormEvent) => {
        e.preventDefault();
        if (!valid) return;
        m.mutate({ off, attendedOnly: attended, perTxnMinor: toMinor(perTxn), dailyMinor: toMinor(daily),
          merchants: merchants.split(",").map((s) => s.trim()).filter(Boolean) });
      }}>
        <label><input type="checkbox" aria-label="No agent payments" checked={off} disabled={!canWrite} onChange={(e) => setOff(e.target.checked)} /> No agent payments</label>
        <label><input type="checkbox" aria-label="Cardholder present only" checked={attended} disabled={!canWrite} onChange={(e) => setAttended(e.target.checked)} /> Cardholder present only</label>
        <label className="flex flex-col">Per purchase cap (₹)<input aria-label="Per purchase cap" disabled={!canWrite} className="rounded-md border border-border bg-bg px-2 py-1" value={perTxn} onChange={(e) => setPerTxn(e.target.value)} /></label>
        <label className="flex flex-col">Daily cap (₹)<input aria-label="Daily cap" disabled={!canWrite} className="rounded-md border border-border bg-bg px-2 py-1" value={daily} onChange={(e) => setDaily(e.target.value)} /></label>
        <label className="col-span-2 flex flex-col">Allowed merchant ids (comma separated; empty: any)<input aria-label="Merchants" disabled={!canWrite} className="rounded-md border border-border bg-bg px-2 py-1 font-mono" value={merchants} onChange={(e) => setMerchants(e.target.value)} /></label>
        {canWrite && <div className="col-span-2"><Button type="submit" disabled={!valid || m.isPending}>Save controls</Button>
          {m.isSuccess && <span className="ml-2 text-sm">Saved.</span>}
          {m.error && <span className="ml-2 text-danger text-sm" role="alert">{errorText(m.error)}</span>}</div>}
      </form>
    </Card>
  );
}

function Reissue({ c, onOpen }: { c: CardView; onOpen: (id: string) => void }) {
  const [reason, setReason] = useState<Reason>("REPLACEMENT");
  const [sure, setSure] = useState(false);
  const m = useAction(c.id, (r: Reason) => cards.reissue(c.id, r));
  const next = m.data?.card;
  if (c.replacedBy && !next) return null;
  return (
    <Card title="Replace the card">
      {next ? (
        <p className="text-sm" role="status">
          {m.data!.samePan ? "The card will be made again with the same number." : <>New card <Button onClick={() => onOpen(next.id)}>{next.id}</Button> ({next.maskedPan}).</>}
          {m.data!.pinRequired && " The customer sets its PIN in the app."}
        </p>
      ) : (
        <form className="flex flex-wrap items-end gap-2" onSubmit={(e: FormEvent) => { e.preventDefault(); if (sure) m.mutate(reason); else setSure(true); }}>
          <label className="flex flex-col text-sm">Reason
            <select aria-label="Reason" className={FIELD} value={reason} disabled={m.isPending} onChange={(e) => { setReason(e.target.value as Reason); setSure(false); }}>
              {Object.entries(REASONS).filter(([k]) => c.status !== "BLOCKED" || k === "LOST_STOLEN" || k === reason).map(([k, r]) => <option key={k} value={k}>{r.label}</option>)}
            </select>
          </label>
          <Button type="submit" disabled={m.isPending}>{sure ? `Yes, replace ${c.maskedPan}` : "Replace"}</Button>
          <p className="basis-full text-sm text-muted">{REASONS[reason].note}</p>
          {m.error && <span className="text-danger text-sm" role="alert">{errorText(m.error)}</span>}
        </form>
      )}
    </Card>
  );
}

function Statements({ c, canWrite }: { c: CardView; canWrite: boolean }) {
  const m = useAction(c.id, () => cards.closeCycle(c.id, 30));
  if (c.product !== "CREDIT") return null;
  return (
    <Card title="Statements">
      {canWrite ? <Button onClick={() => m.mutate(undefined)} disabled={m.isPending}>Close the billing cycle (30 days)</Button> : <p className="text-sm text-muted">Read-only.</p>}
      {m.isSuccess && <span className="ml-2 text-sm">Statement issued.</span>}
      {m.error && <span className="ml-2 text-danger text-sm" role="alert">{errorText(m.error)}</span>}
    </Card>
  );
}

function Detail({ id, onOpen }: { id: string; onOpen: (id: string) => void }) {
  const q = useQuery({ queryKey: ["card", id], queryFn: () => cards.get(id) });
  const otb = useQuery({ queryKey: ["card", id, "otb"], queryFn: () => cards.openToBuy(id), enabled: !!q.data });
  const canWrite = hasGroup("card-ops") || hasGroup("ops");
  return (
    <Loadable q={q}>{(c) => (
      <div className="space-y-4">
        <Card title={`Card ${c.id}`}>
          <dl className="grid grid-cols-[max-content_1fr] gap-x-4 gap-y-1 text-sm">
            <Row k="PAN">{c.maskedPan}</Row>
            <Row k="Holder">{c.holder}</Row>
            <Row k="Product">{c.product}</Row>
            <Row k="Expiry (YYMM)">{c.expiry}{c.prevExpiry && ` (the card in use: ${c.prevExpiry})`}</Row>
            {c.bureauDue ? <Row k="Card">Waiting to be made</Row> : c.delivery && <Row k="Card"><Where d={c.delivery} /></Row>}
            {c.virtual && <Row k="Card">Virtual: a number in the app only</Row>}
            {c.activationDue && c.status === "ACTIVE" && <Row k="Activation">Pays for nothing until its holder has it{canWrite && <Activate c={c} />}</Row>}
            <Row k="Status"><Status c={c} canWrite={canWrite} /></Row>
            <Row k="Account">{c.account}</Row>
            {c.limitMinor ? <Row k="Credit limit">{formatMinor(c.limitMinor)}</Row> : null}
            <Row k="Open to buy">{otb.data ? formatMinor(otb.data.openToBuyMinor) : otb.error ? errorText(otb.error) : "…"}</Row>
            <Row k="Last chip ATC">{c.lastAtc ?? "—"}</Row>
            {c.replacedBy && <Row k="Replaced by"><Button onClick={() => onOpen(c.replacedBy!)}>{c.replacedBy}</Button></Row>}
          </dl>
        </Card>
        <Scripts c={c} canWrite={canWrite} />
        <Controls key={`c${JSON.stringify(c.controls ?? null)}`} c={c} canWrite={canWrite} />
        <Agent key={JSON.stringify(c.agentControls ?? null)} c={c} canWrite={canWrite} />
        <Statements c={c} canWrite={canWrite} />
        {canWrite && <Reissue c={c} onOpen={onOpen} />}
      </div>
    )}</Loadable>
  );
}

export function CardOps() {
  const [id, setId] = useState<string | null>(null);
  return (
    <div className="space-y-4 p-4">
      <h1 className="text-lg font-semibold">Card operations</h1>
      <p className="text-xs text-muted">Cards are looked up by card id; PANs are never entered or shown here.</p>
      <Lookup onOpen={setId} />
      {id ? <Detail key={id} id={id} onOpen={setId} /> : <UndeliveredCards onOpen={setId} />}
    </div>
  );
}

export default function App() {
  const [client] = useState(() => new QueryClient({ defaultOptions: { queries: { staleTime: 2_000, retry: retryTransient }, mutations: { retry: false } } }));
  return <QueryClientProvider client={client}><CardOps /></QueryClientProvider>;
}
