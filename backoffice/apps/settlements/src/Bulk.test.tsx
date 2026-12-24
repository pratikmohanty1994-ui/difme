import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { session } from "@difme/auth";
import { Bulk, formatOf, totalsText, type BulkFile } from "./Bulk";

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const FILE: BulkFile = {
  fileId: "f1", name: "march.csv", format: "csv", sizeBytes: 10, status: "VALIDATED", uploadedBy: "asha", uploadedAt: "2026-12-24T10:00:00Z",
  decidedBy: null, decidedAt: null, valid: 2, rejected: 1, totals: '{"INR":235100}', accepted: null, refused: null, error: null,
};
let calls: { url: string; method: string; body: unknown; type: string }[];
let files: BulkFile[];
let refuse: { status: number; detail: string } | null;
let root: Root;
let host: HTMLElement;

beforeEach(() => {
  calls = [];
  files = [structuredClone(FILE)];
  refuse = null;
  vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    if (method === "GET") return new Response(JSON.stringify(files), { status: 200 });
    calls.push({ url, method, body: init?.body, type: (init?.headers as Record<string, string>)["Content-Type"] });
    if (refuse) return new Response(JSON.stringify({ detail: refuse.detail }), { status: refuse.status });
    files = [{ ...files[0], status: "RELEASED", decidedBy: "ravi" }];
    return new Response(JSON.stringify(files[0]), { status: 200 });
  }));
  host = document.body.appendChild(document.createElement("div"));
});
afterEach(() => { act(() => root.unmount()); host.remove(); vi.unstubAllGlobals(); });

const settle = () => act(async () => { for (let i = 0; i < 5; i++) await new Promise((r) => setTimeout(r, 5)); });
async function open(user: string) {
  session.setState({ user: { profile: { preferred_username: user }, access_token: "t" } as never, groups: ["ops"], ready: true });
  root = createRoot(host);
  act(() => root.render(<QueryClientProvider client={new QueryClient()}><Bulk /></QueryClientProvider>));
  await settle();
}
const button = (label: string) => [...host.querySelectorAll("button")].find((b) => b.textContent === label);
const press = async (label: string) => { act(() => button(label)!.click()); await settle(); };
async function choose(name: string) {
  const input = host.querySelector<HTMLInputElement>('input[type="file"]')!;
  Object.defineProperty(input, "files", { configurable: true, value: [new File(["a"], name)] });
  act(() => { input.dispatchEvent(new Event("change", { bubbles: true })); });
  await settle();
}

it("a second person releases, after seeing what is paid", async () => {
  await open("ravi");
  expect(host.textContent).toContain("2 to pay");
  await press("Release");
  expect(calls).toEqual([]);
  expect(host.textContent).toContain("Pay 2 records, ₹2,351.00?");
  await press("Yes, pay them");
  expect(calls).toMatchObject([{ url: "/api/process/v1/bulk/files/f1/decision", method: "POST", body: '{"decision":"RELEASE"}' }]);
  expect(host.textContent).toContain("released by ravi");
});

it("who uploaded a file cannot release it", async () => {
  await open("asha");
  expect(button("Release")!.disabled).toBe(true);
  expect(host.textContent).toContain("Someone else must release");
});

it("a file with nothing to pay has no release", async () => {
  files[0].valid = 0;
  await open("ravi");
  expect(button("Release")).toBeUndefined();
  expect(button("Discard")).toBeDefined();
});

it("uploads the file itself, and shows why one was refused", async () => {
  await open("ravi");
  await choose("April salaries.CSV");
  expect(calls[0]).toMatchObject({ url: "/api/process/v1/bulk/files?name=April+salaries.CSV&format=csv", type: "application/octet-stream" });
  expect(calls[0].body).toBeInstanceOf(File);
  refuse = { status: 409, detail: "this file was uploaded before" };
  await choose("again.csv");
  expect(host.querySelector('[role="alert"]')!.textContent).toBe("this file was uploaded before");
  calls = [];
  await choose("notes.pdf");
  expect(calls).toEqual([]);
  expect(host.querySelector('[role="alert"]')!.textContent).toContain("Choose a CSV");
});

it("reads formats and totals", () => {
  expect(["a.csv", "b.XLSX", "c.jsonl", "d", "e.xls"].map(formatOf)).toEqual(["csv", "xlsx", "json", null, null]);
  expect(totalsText('{"INR":100,"USD":250}')).toBe(`${totalsText('{"INR":100}')} + ${totalsText('{"USD":250}')}`);
  expect(totalsText("{}")).toBe("—");
});
