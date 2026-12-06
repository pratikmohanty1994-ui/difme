// Collections queue (ADR-025): the daily portfolio run's open cases from saga-orchestrator (route back-office-lending,
// groups collections / ops), most urgent first, and recording a borrower's promise to pay (contact pauses until the date;
// the next run marks it kept or broken). Loans are shown by id only.
import { useState, type FormEvent } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api, hasGroup } from "@difme/auth";
import { Badge, Button, Card, DataTable, formatMinor } from "@difme/ui";

export type QueueRow = {
  loanId: string; asset: string; action: string; promise: string; dpd: number; outstandingMinor: number;
  promisedMinor: number | null; promisedBy: string | null;
};
export type QueueView = { date: string | null; open: number; outstandingMinor: number; grossNpaBps: number; rows: QueueRow[] };

const BASE = "/v1/lending/collections";
const CURRENCY = "INR";

export const actionTone = (a: string): "ok" | "warn" | "danger" | "muted" =>
  a === "LEGAL" || a === "SARFAESI" ? "danger" : a === "FIELD_VISIT" || a === "TELE_CALL" ? "warn" : a === "REMINDER" ? "ok" : "muted";

/** A rupee amount typed by a collector → minor units (paise); null when not a positive amount with ≤ 2 decimals. */
export function parseRupees(s: string): number | null {
  const t = s.trim().replace(/,/g, "");
  if (!/^\d+(\.\d{1,2})?$/.test(t)) return null;
  const minor = Math.round(Number(t) * 100);
  return minor > 0 ? minor : null;
}

function PromiseForm({ loanId, onDone }: { loanId: string; onDone: () => void }) {
  const [amount, setAmount] = useState("");
  const [by, setBy] = useState("");
  const qc = useQueryClient();
  const minor = parseRupees(amount);
  const m = useMutation({
    mutationFn: () => api<void>(`${BASE}/${encodeURIComponent(loanId)}/promise`, { method: "POST", body: JSON.stringify({ amountMinor: minor, by }) }),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["collections"] }); onDone(); },
  });
  return (
    <form className="flex items-end gap-2" onSubmit={(e: FormEvent) => { e.preventDefault(); if (minor && by) m.mutate(); }}>
      <label className="flex flex-col text-sm"><span className="text-muted">Promised (₹)</span>
        <input aria-label="Promised amount" className="w-32 rounded-md border border-border bg-bg px-2 py-1" value={amount} onChange={(e) => setAmount(e.target.value)} />
      </label>
      <label className="flex flex-col text-sm"><span className="text-muted">By</span>
        <input aria-label="Promised by" type="date" className="rounded-md border border-border bg-bg px-2 py-1" value={by} onChange={(e) => setBy(e.target.value)} />
      </label>
      <Button type="submit" disabled={!minor || !by || m.isPending}>Record promise</Button>
      <Button type="button" variant="ghost" onClick={onDone}>Cancel</Button>
      {m.error ? <span className="text-danger text-sm" role="alert">Refused: {(m.error as { body?: string }).body ?? (m.error as Error).message}</span> : null}
    </form>
  );
}

/** Restructuring (ops only): new terms from an instalment date; the loan is an NPA through the specified period. */
function RestructureForm({ loanId, onDone }: { loanId: string; onDone: () => void }) {
  const [from, setFrom] = useState("");
  const [extraTerms, setExtraTerms] = useState("");
  const [grace, setGrace] = useState("");
  const [rate, setRate] = useState("");
  const qc = useQueryClient();
  const num = (s: string) => (s.trim() === "" ? undefined : Number(s));
  const body = { from, extraTerms: num(extraTerms), graceOnPrincipal: num(grace), newInterestRate: num(rate) };
  const valid = !!from && [body.extraTerms, body.graceOnPrincipal, body.newInterestRate].some((v) => v !== undefined && !Number.isNaN(v));
  const m = useMutation({
    mutationFn: () => api<{ npaThrough: string }>(`${BASE}/${encodeURIComponent(loanId)}/restructure`, { method: "POST", body: JSON.stringify(body) }),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ["collections"] }); },
  });
  const field = (label: string, v: string, set: (s: string) => void, type = "text") => (
    <label className="flex flex-col text-sm"><span className="text-muted">{label}</span>
      <input aria-label={label} type={type} className="w-32 rounded-md border border-border bg-bg px-2 py-1" value={v} onChange={(e) => set(e.target.value)} />
    </label>
  );
  return (
    <form className="flex flex-wrap items-end gap-2" onSubmit={(e: FormEvent) => { e.preventDefault(); if (valid) m.mutate(); }}>
      {field("From instalment", from, setFrom, "date")}
      {field("Extra instalments", extraTerms, setExtraTerms)}
      {field("Principal grace", grace, setGrace)}
      {field("New rate %", rate, setRate)}
      <Button type="submit" disabled={!valid || m.isPending}>Restructure</Button>
      <Button type="button" variant="ghost" onClick={onDone}>Close</Button>
      {m.data ? <span className="text-sm" role="status">Restructured: an NPA through {m.data.npaThrough}</span> : null}
      {m.error ? <span className="text-danger text-sm" role="alert">Refused: {(m.error as { body?: string }).body ?? (m.error as Error).message}</span> : null}
    </form>
  );
}

export function Collections() {
  const q = useQuery({ queryKey: ["collections"], queryFn: () => api<QueueView>(BASE), refetchInterval: 60_000 });
  const [promiseFor, setPromiseFor] = useState<string | null>(null);
  const [restructureFor, setRestructureFor] = useState<string | null>(null);
  const credit = hasGroup("ops");
  const qc = useQueryClient();
  const loss = useMutation({
    mutationFn: (loanId: string) => api<void>(`${BASE}/${encodeURIComponent(loanId)}/loss`, { method: "POST" }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["collections"] }),
  });
  const v = q.data;
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-3 gap-4">
        <Card title="Open cases"><p className="text-2xl font-semibold">{v ? v.open : "—"}</p></Card>
        <Card title="Outstanding in collections"><p className="text-2xl font-semibold">{v ? formatMinor(v.outstandingMinor, CURRENCY) : "—"}</p></Card>
        <Card title="Gross NPA"><p className="text-2xl font-semibold">{v ? `${(v.grossNpaBps / 100).toFixed(2)}%` : "—"}</p></Card>
      </div>
      <Card title={v?.date ? `Collections queue (run of ${v.date})` : "Collections queue"}>
        {q.isLoading ? <p className="text-muted">Loading…</p> : q.error ? <p className="text-danger" role="alert">Failed to load the queue</p> : !v?.date ? (
          <p className="text-muted">No portfolio run yet.</p>
        ) : (
          <>
            <DataTable rows={v.rows} rowKey={(r) => r.loanId} empty="No open cases" columns={[
              { key: "loanId", label: "Loan" },
              { key: "asset", label: "Class" },
              { key: "dpd", label: "DPD", align: "right" },
              { key: "outstandingMinor", label: "Outstanding", align: "right", render: (r) => formatMinor(r.outstandingMinor, CURRENCY) },
              { key: "action", label: "Action", render: (r) => <Badge tone={actionTone(r.action)}>{r.action.replace("_", " ")}</Badge> },
              { key: "promise", label: "Promise", render: (r) => r.promisedMinor != null
                  ? <Badge tone={r.promise === "BROKEN" ? "danger" : "muted"}>{`${r.promise} ${formatMinor(r.promisedMinor, CURRENCY)} by ${r.promisedBy}`}</Badge>
                  : <Button variant="ghost" onClick={() => setPromiseFor(r.loanId)}>Record promise</Button> },
              ...(credit ? [{ key: "promisedBy" as const, label: "Credit", render: (r: QueueRow) => (
                <span className="flex gap-1">
                  <Button variant="ghost" onClick={() => setRestructureFor(r.loanId)}>Restructure</Button>
                  {r.asset !== "LOSS" ? <Button variant="ghost" disabled={loss.isPending}
                    onClick={() => { if (window.confirm(`Identify loan ${r.loanId} as loss? It is charged off on the next daily run.`)) loss.mutate(r.loanId); }}>Identify loss</Button> : null}
                </span>) }] : []),
            ]} />
            {restructureFor ? <div className="mt-3"><p className="text-sm">Restructure loan <span className="font-mono">{restructureFor}</span></p>
              <RestructureForm loanId={restructureFor} onDone={() => setRestructureFor(null)} /></div> : null}
            {promiseFor ? <div className="mt-3"><p className="text-sm">Promise to pay on loan <span className="font-mono">{promiseFor}</span></p>
              <PromiseForm loanId={promiseFor} onDone={() => setPromiseFor(null)} /></div> : null}
          </>
        )}
      </Card>
    </div>
  );
}
