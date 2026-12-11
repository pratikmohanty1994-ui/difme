// Form.io's JSON form-definition format (https://github.com/formio/formio.js/wiki/Form-JSON-Schema), rendered by the
// bank app itself for the subset of components the packs use. Form.io's own renderer is MIT, but some of its
// dependencies are not under OSI licences, and the app's CSP forbids eval; so the definitions stay Form.io JSON (static
// files in the packs, no Form.io server) and validation follows Form.io's semantics here: required, maxLength, pattern.

export interface FormioValue { label: string; value: string }

export interface FormioComponent {
  type: string;
  key: string;
  label?: string;
  input?: boolean;
  html?: string;
  description?: string;
  action?: string;
  dataSrc?: string;
  data?: { values?: FormioValue[] };
  values?: FormioValue[];
  validate?: { required?: boolean; maxLength?: number; pattern?: string; customMessage?: string };
}

export interface FormioDefinition { title?: string; display?: string; components: FormioComponent[] }

export type Submission = Record<string, string | boolean>;

/** The component types this renderer supports; verticals/check.py keeps the packs' forms within them. */
export const SUPPORTED = new Set(["content", "textfield", "select", "radio", "checkbox", "button"]);

/** The components that are not supported (the form is not shown if there are any). */
export function unsupported(def: FormioDefinition): string[] {
  return def.components.filter((c) => !SUPPORTED.has(c.type)).map((c) => `${c.key} (${c.type})`);
}

/** The options of a select or radio. */
export function options(c: FormioComponent): FormioValue[] {
  return (c.type === "select" ? c.data?.values : c.values) ?? [];
}

/** A content component's text: its HTML with the tags dropped (never rendered as HTML). */
export function contentText(c: FormioComponent): string {
  return (c.html ?? "").replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim();
}

/** The empty submission: "" for text and choices, false for checkboxes. */
export function initial(def: FormioDefinition): Submission {
  const s: Submission = {};
  for (const c of def.components) {
    if (c.type === "checkbox") s[c.key] = false;
    else if (c.type === "textfield" || c.type === "select" || c.type === "radio") s[c.key] = "";
  }
  return s;
}

/** Errors by component key, following Form.io's rules; empty when the submission is valid. */
export function validate(def: FormioDefinition, data: Submission): Record<string, string> {
  const errs: Record<string, string> = {};
  for (const c of def.components) {
    const v = c.validate ?? {};
    const value = data[c.key];
    const label = c.label ?? c.key;
    if (c.type === "checkbox") {
      if (v.required && value !== true) errs[c.key] = v.customMessage ?? `${label} is required`;
      continue;
    }
    if (c.type !== "textfield" && c.type !== "select" && c.type !== "radio") continue;
    const text = typeof value === "string" ? value.trim() : "";
    if (!text) {
      if (v.required) errs[c.key] = v.customMessage ?? `${label} is required`;
      continue;
    }
    if (c.type !== "textfield" && !options(c).some((o) => o.value === text)) errs[c.key] = `${label}: choose one of the options`;
    else if (v.maxLength !== undefined && text.length > v.maxLength) errs[c.key] = v.customMessage ?? `${label}: at most ${v.maxLength} characters`;
    else if (v.pattern && !new RegExp(`^(?:${v.pattern})$`).test(text)) errs[c.key] = v.customMessage ?? `${label}: not in the expected format`;
  }
  return errs;
}

/** The submission Form.io would post: input components only, text trimmed, the submit button as true. */
export function submission(def: FormioDefinition, data: Submission): Submission {
  const out: Submission = {};
  for (const c of def.components) {
    if (!c.input) continue;
    if (c.type === "button") out[c.key] = true;
    else out[c.key] = typeof data[c.key] === "string" ? (data[c.key] as string).trim() : data[c.key];
  }
  return out;
}
