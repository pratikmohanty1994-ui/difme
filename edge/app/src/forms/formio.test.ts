import { describe, expect, it } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import definition from "../../../../verticals/account-open/forms/application.form.json";
import catalogue from "../../../../verticals/account-open/catalogue.json";
import FormioForm from "./FormioForm.vue";
import { initial, submission, unsupported, validate, type FormioDefinition } from "./formio";

const form = definition as FormioDefinition;

describe("Form.io definitions (account-open pack)", () => {
  it("uses only components this renderer supports, and lists the catalogue's products", () => {
    expect(unsupported(form)).toEqual([]);
    const select = form.components.find((c) => c.key === "productCode")!;
    expect(select.data!.values!.map((v) => v.value).sort()).toEqual(catalogue.products.map((p) => p.code).sort());
  });

  it("validates as Form.io does: required, pattern, options, checkboxes", () => {
    const empty = validate(form, initial(form));
    expect(Object.keys(empty).sort()).toEqual(["acceptCharges", "acceptTerms", "consentKyc", "dateOfBirth", "holderName", "mobile", "pan", "path", "productCode", "taxResidentIndiaOnly"]);
    const ok = { ...initial(form), holderName: "Priya Sharma", pan: "ABCPS1201K", dateOfBirth: "1990-01-31", mobile: "9876543210", productCode: "difme-sb-plus", path: "CAPPED_OTP_EKYC", taxResidentIndiaOnly: true, acceptCharges: true, acceptTerms: true, consentKyc: true };
    expect(validate(form, ok)).toEqual({});
    expect(validate(form, { ...ok, holderName: "Priya 2" }).holderName).toContain("no digits");
    expect(validate(form, { ...ok, mobile: "919876543210" }).mobile).toBeTruthy();
    expect(validate(form, { ...ok, productCode: "other-bank" }).productCode).toContain("choose one");
    expect(Object.keys(submission(form, ok)).sort()).toEqual(["acceptCharges", "acceptTerms", "consentKyc", "dateOfBirth", "holderName", "mobile", "otpDeclaration", "pan", "path", "productCode", "submit", "taxResidentIndiaOnly"]);
  });

  it("refuses to render a definition with an unsupported component", () => {
    const w = mount(FormioForm, { props: { definition: { components: [{ type: "file", key: "upload" }] } } });
    expect(w.get("[role=alert]").text()).toContain("upload (file)");
    expect(w.find("form").exists()).toBe(false);
  });

  it("renders, shows errors, and emits the submission only when valid", async () => {
    const w = mount(FormioForm, { props: { definition: form } });
    expect(w.find("input[type=password]").exists()).toBe(false);
    expect(w.text()).not.toMatch(/aadhaar number/i);
    await w.get("form").trigger("submit");
    expect(w.find("[data-test=err-holderName]").exists()).toBe(true);
    expect(w.emitted("submit")).toBeUndefined();
    await w.get("input[name=holderName]").setValue("Priya Sharma");
    await w.get("input[name=pan]").setValue("ABCPS1201K");
    await w.get("input[name=dateOfBirth]").setValue("1990-01-31");
    await w.get("input[name=mobile]").setValue("9876543210");
    await w.get("select[name=productCode]").setValue("difme-sb-plus");
    await w.get("input[name=path][value=FULL_KYC_VCIP]").setValue(true);
    for (const k of ["taxResidentIndiaOnly", "acceptCharges", "acceptTerms", "consentKyc"]) await w.get(`input[name=${k}]`).setValue(true);
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.emitted("submit")![0][0]).toMatchObject({ holderName: "Priya Sharma", productCode: "difme-sb-plus", path: "FULL_KYC_VCIP", consentKyc: true, submit: true });
  });
});
