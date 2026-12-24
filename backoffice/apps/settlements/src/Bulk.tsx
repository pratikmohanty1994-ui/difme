// Bulk payment files (ADR-011): one person uploads a file and it is validated; another releases it, and only then are its
// records paid. process-gateway enforces both; the screen only says so before the click.
import { useRef, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useStore } from "zustand";
import { api, session } from "@difme/auth";
import { Badge, Button, Card, formatMinor } from "@difme/ui";

export type BulkFile = {
  fileId: string; name: string; format: string; sizeBytes: number; status: string; uploadedBy: string; uploadedAt: string;
  decidedBy: string | null; decidedAt: string | null; valid: number | null; rejected: number | null; totals: string | null;
  accepted: number | null; refused: number | null; error: string | null;
};

const URL_ = "/api/process/v1/bulk/files";
const LABEL: Record<string, [string, "ok" | "warn" | "danger" | "muted"]> = {
  UPLOADED: ["Waiting to be checked", "muted"], VALIDATING: ["Checking", "muted"], VALIDATED: ["Waiting for release", "warn"],
  RELEASED: ["Released", "muted"], RELEASING: ["Paying", "muted"], DONE: ["Done", "ok"], DISCARDED: ["Discarded", "muted"], FAILED: ["Could not be read", "danger"],
};
const MOVING = new Set(["UPLOADED", "VALIDATING", "RELEASED", "RELEASING"]);

/** csv, json or xlsx by the file's name; null for anything else. */
export function formatOf(name: string): string | null {
  const ext = name.toLowerCase().split(".").pop() ?? "";
  return ({ csv: "csv", json: "json", jsonl: "json", ndjson: "json", xlsx: "xlsx" } as Record<string, string>)[ext] ?? null;
}

export function totalsText(totals: string | null): string {
  if (!totals) return "—";
  const t = Object.entries(JSON.parse(totals) as Record<string, number>);
  return t.length ? t.map(([ccy, minor]) => formatMinor(minor, ccy)).join(" + ") : "—";
}

/** The service's own words when it gave any. */
export function reason(e: unknown): string {
  try { return JSON.parse((e as { body: string }).body).detail as string; } catch { return "That did not work. Try again."; }
}

export function Bulk() {
  const me = useStore(session, (s) => s.user?.profile.preferred_username);
  const client = useQueryClient();
  const input = useRef<HTMLInputElement>(null);
  const [asked, setAsked] = useState<string | null>(null);   // the file whose release is being confirmed
  const [problem, setProblem] = useState<string | null>(null);
  const files = useQuery({
    queryKey: ["bulk"], queryFn: () => api<BulkFile[]>(URL_),
    refetchInterval: (q) => (q.state.data?.some((f) => MOVING.has(f.status)) ? 3_000 : 30_000),
  });
  const after = { onMutate: () => setProblem(null), onError: (e: unknown) => setProblem(reason(e)), onSettled: () => { setAsked(null); void client.invalidateQueries({ queryKey: ["bulk"] }); } };
  const upload = useMutation({
    mutationFn: (f: File) => {
      const format = formatOf(f.name);
      if (!format) return Promise.reject({ body: JSON.stringify({ detail: "Choose a CSV, JSON lines or Excel (.xlsx) file." }) });
      return api(`${URL_}?${new URLSearchParams({ name: f.name, format })}`, { method: "POST", body: f, headers: { "Content-Type": "application/octet-stream" } });
    },
    ...after,
  });
  const decide = useMutation({
    mutationFn: (d: { id: string; decision: "RELEASE" | "DISCARD" }) => api(`${URL_}/${d.id}/decision`, { method: "POST", body: JSON.stringify({ decision: d.decision }) }),
    ...after,
  });
  const errors = useMutation({
    mutationFn: async (f: BulkFile) => {   // a link could not carry the bearer token
      const res = await fetch(`${URL_}/${f.fileId}/errors`, { headers: { Authorization: `Bearer ${session.getState().user?.access_token ?? ""}` } });
      if (!res.ok) throw { body: await res.text() };
      const a = Object.assign(document.createElement("a"), { href: URL.createObjectURL(await res.blob()), download: `rejected-${f.name}.csv` });
      a.click();
      setTimeout(() => URL.revokeObjectURL(a.href), 10_000);
    },
    onError: (e) => setProblem(reason(e)),
  });

  return (
    <div className="space-y-4">
      <Card title="Upload a payment file">
        <p className="mb-3 text-sm text-muted">
          Columns: external_ref, debit_account, credit_account, amount_minor, currency, channel. Every record is checked first. Nothing is paid until a second person releases the file.
        </p>
        <Button disabled={upload.isPending} onClick={() => input.current?.click()}>Choose a file</Button>
        <input ref={input} type="file" hidden aria-label="Payment file" accept=".csv,.json,.jsonl,.ndjson,.xlsx" disabled={upload.isPending}
          onChange={(e) => { const f = e.target.files?.[0]; if (f) upload.mutate(f); e.target.value = ""; }} />
        {upload.isPending ? <p className="mt-2 text-muted" role="status">Uploading…</p> : null}
        {problem ? <p className="mt-2 text-danger" role="alert">{problem}</p> : null}
      </Card>
      <Card title="Files">
        {files.isLoading ? <p className="text-muted">Loading…</p> : files.error ? <p className="text-danger" role="alert">Failed to load the files</p> : !files.data?.length ? <p className="text-muted">No files yet.</p> : (
          <ul className="divide-y divide-border">
            {files.data.map((f) => {
              const [label, tone] = LABEL[f.status] ?? [f.status, "muted" as const];
              const mine = f.uploadedBy === me;
              return (
                <li key={f.fileId} className="space-y-1 py-3">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-semibold">{f.name}</span><Badge tone={tone}>{label}</Badge>
                    <span className="text-sm text-muted">uploaded by {f.uploadedBy}, {new Date(f.uploadedAt).toLocaleString()}{f.decidedBy ? `; ${f.status === "DISCARDED" ? "discarded" : "released"} by ${f.decidedBy}` : ""}</span>
                  </div>
                  {f.valid !== null ? (
                    <p className="text-sm">
                      {f.valid} to pay, {totalsText(f.totals)} in all; {f.rejected} rejected
                      {f.accepted !== null ? `; ${f.accepted} accepted for payment, ${f.refused} refused` : ""}
                    </p>
                  ) : null}
                  {f.error ? <p className="text-sm text-danger">{MOVING.has(f.status) ? "Interrupted, tried again soon: " : ""}{f.error}</p> : null}
                  <div className="flex flex-wrap items-center gap-2">
                    {f.rejected ? <Button variant="ghost" disabled={errors.isPending} onClick={() => errors.mutate(f)}>Rejected records</Button> : null}
                    {f.status === "VALIDATED" && asked !== f.fileId ? (<>
                      {f.valid ? <Button disabled={mine || decide.isPending} onClick={() => setAsked(f.fileId)}>Release</Button> : null}
                      <Button variant="ghost" disabled={decide.isPending} onClick={() => decide.mutate({ id: f.fileId, decision: "DISCARD" })}>Discard</Button>
                      {mine && f.valid ? <span className="text-sm text-muted">Someone else must release a file you uploaded.</span> : null}
                    </>) : null}
                    {f.status === "VALIDATED" && asked === f.fileId ? (<>
                      <span className="text-sm">Pay {f.valid} records, {totalsText(f.totals)}? This cannot be undone.</span>
                      <Button disabled={decide.isPending} onClick={() => decide.mutate({ id: f.fileId, decision: "RELEASE" })}>Yes, pay them</Button>
                      <Button variant="ghost" onClick={() => setAsked(null)}>Back</Button>
                    </>) : null}
                  </div>
                </li>
              );
            })}
          </ul>
        )}
      </Card>
    </div>
  );
}
