// Portfolio reports (ADR-025): Fineract's built-in reports through saga-orchestrator (route back-office-lending, groups
// collections / ops; read-only): portfolio at risk, ageing (detail, summary by months in arrears), expected payments.
import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { api } from "@difme/auth";
import { Card } from "@difme/ui";

export type Table = { report: string; columns: string[]; rows: (string | number | null)[][] };

export const REPORTS: { id: string; label: string; dated: boolean }[] = [
  { id: "portfolio-at-risk", label: "Portfolio at risk", dated: false },
  { id: "aging-summary", label: "Ageing summary (months in arrears)", dated: false },
  { id: "aging-detail", label: "Ageing detail", dated: false },
  { id: "expected-payments", label: "Expected payments by date", dated: true },
];

/** The report's URL; dates only for a dated report, and only when both are set. */
export function reportUrl(id: string, from: string, to: string): string {
  const r = REPORTS.find((x) => x.id === id);
  const q = r?.dated && from && to ? `?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}` : "";
  return `/v1/lending/reports/${encodeURIComponent(id)}${q}`;
}

export function Reports() {
  const [id, setId] = useState(REPORTS[0].id);
  const [from, setFrom] = useState("");
  const [to, setTo] = useState("");
  const url = reportUrl(id, from, to);
  const q = useQuery({ queryKey: ["lending-report", url], queryFn: () => api<Table>(url) });
  const dated = REPORTS.find((r) => r.id === id)?.dated;
  return (
    <Card title="Portfolio reports">
      <div className="mb-3 flex items-end gap-2">
        <label className="flex flex-col text-sm"><span className="text-muted">Report</span>
          <select aria-label="Report" className="rounded-md border border-border bg-bg px-2 py-1" value={id} onChange={(e) => setId(e.target.value)}>
            {REPORTS.map((r) => <option key={r.id} value={r.id}>{r.label}</option>)}
          </select>
        </label>
        {dated ? (<>
          <label className="flex flex-col text-sm"><span className="text-muted">From</span>
            <input aria-label="From" type="date" className="rounded-md border border-border bg-bg px-2 py-1" value={from} onChange={(e) => setFrom(e.target.value)} />
          </label>
          <label className="flex flex-col text-sm"><span className="text-muted">To</span>
            <input aria-label="To" type="date" className="rounded-md border border-border bg-bg px-2 py-1" value={to} onChange={(e) => setTo(e.target.value)} />
          </label>
        </>) : null}
      </div>
      {q.isLoading ? <p className="text-muted">Loading…</p> : q.error ? <p className="text-danger" role="alert">Failed to run the report</p> : !q.data?.rows.length ? (
        <p className="text-muted">No rows.</p>
      ) : (
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead><tr>{q.data.columns.map((c) => <th key={c} className="px-2 py-1 text-left text-muted">{c}</th>)}</tr></thead>
            <tbody>{q.data.rows.map((row, i) => (
              <tr key={i} className="border-t border-border">{row.map((v, j) => <td key={j} className={`px-2 py-1 ${typeof v === "number" ? "text-right" : ""}`}>{v ?? "—"}</td>)}</tr>
            ))}</tbody>
          </table>
        </div>
      )}
    </Card>
  );
}
