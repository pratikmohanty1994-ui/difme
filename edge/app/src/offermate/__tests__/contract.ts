// The contract the app and offermate-svc share, api/openapi/offermate.openapi.yaml, for the tests to hold things to.
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import Ajv from "ajv/dist/2020";
import { parse } from "yaml";
import { client, type Method, type OfferMateApi } from "../api";
import { ApiError } from "../model";

export type Schema = { $ref?: string; allOf?: Schema[]; oneOf?: Schema[]; anyOf?: Schema[]; type?: string | string[]; enum?: unknown[]; properties?: Record<string, Schema>; required?: string[]; items?: Schema };
type Content = { content?: { "application/json"?: { schema: Schema } } };
interface Operation { operationId: string; tags: string[]; requestBody?: Content; responses: Record<string, Content & { $ref?: string }> }

const doc = parse(readFileSync(resolve(__dirname, "../../../../../api/openapi/offermate.openapi.yaml"), "utf8")) as { paths: Record<string, Record<string, Operation>>; components: { schemas: Record<string, Schema> } };
export const schemas = doc.components.schemas;
export const operations = Object.entries(doc.paths).flatMap(([path, ops]) => Object.entries(ops).filter(([m]) => m !== "parameters").map(([m, o]) => ({ ...o, path, method: m.toUpperCase() as Method })));

export function deref(s: Schema): Schema {
  if (s.$ref) return deref(schemas[s.$ref.split("/").pop()!]);
  if (s.allOf) return s.allOf.map(deref).reduce((a, b) => ({ ...a, ...b, properties: { ...a.properties, ...b.properties }, required: [...(a.required ?? []), ...(b.required ?? [])] }));
  return s;
}

const ajv = new Ajv({ strict: false, allErrors: true, validateFormats: false });
// the sample's ids are short and readable; that the service's are UUIDs is ContractTest's business
ajv.addSchema({ $id: "difme:contract", components: { schemas: { ...schemas, Uuid7: { type: "string" } } } });
const at = (s: Schema): Schema => JSON.parse(JSON.stringify(s).replaceAll('"#/', '"difme:contract#/'));

function problems(s: Schema, value: unknown): string {
  const v = ajv.compile(at(s));
  return v(value) ? "" : ajv.errorsText(v.errors, { dataVar: "" });
}

/** Holds a sample service to the contract: what the app sends it, what it answers, and the statuses it refuses with. */
export function checked(api: OfferMateApi): OfferMateApi {
  let sent: { method: Method; path: string; body?: string } | undefined;
  const recorder = client(async (method, path, body) => { sent = { method, path, body }; return { status: 200, body: "{}" }; }, api.auth);
  return new Proxy(api, {
    get(target, name: keyof OfferMateApi & string) {
      const f = target[name], twin = recorder[name];
      if (typeof f !== "function" || typeof twin !== "function") return f;
      return async (...args: unknown[]) => {
        void (twin as (...a: unknown[]) => unknown)(...args);       // sends before it first waits
        const { method, path, body } = sent!;
        const op = operations.filter((o) => o.method === method && new RegExp(`^${o.path.replace(/\{\w+\}/g, "[^/]+")}$`).test(path)).sort((a, b) => Number(a.path.includes("{")) - Number(b.path.includes("{")))[0];
        if (!op) throw new Error(`${name}: ${method} ${path} is not in the contract`);
        let answer: unknown;
        try {
          answer = await (f as (...a: unknown[]) => unknown).apply(target, args);
        } catch (e) {
          if (e instanceof ApiError && !op.responses[e.status]) throw new Error(`${op.operationId}: the contract knows no ${e.status} ("${e.message}")`);
          throw e;
        }
        const wants = op.requestBody?.content?.["application/json"]?.schema;
        const asked = wants ? problems(wants, JSON.parse(body ?? "null")) : "";
        if (asked) throw new Error(`${op.operationId} took what the service refuses: ${asked}`);
        const ok = Object.entries(op.responses).find(([s]) => s.startsWith("2"))![1].content?.["application/json"]?.schema;
        const plain = answer === undefined ? undefined : JSON.parse(JSON.stringify(answer));
        const got = ok ? problems(ok, name === "allowance" || name === "allowances" ? { [name]: plain } : plain) : plain === undefined ? "" : "an answer where the contract has none";
        if (got) throw new Error(`${op.operationId} answered what the service never does: ${got}`);
        return answer;
      };
    },
  });
}
