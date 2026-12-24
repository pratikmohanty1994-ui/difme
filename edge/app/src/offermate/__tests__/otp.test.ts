// The script the Android shell runs on a bank's page while a partner pays (android/offermate/otp.js): it confirms a
// complete code only on a bank's host and for the order's amount, and never gives the code back.
import { readFileSync } from "node:fs";
import { beforeEach, describe, expect, it } from "vitest";

const script = readFileSync("android/offermate/otp.js", "utf8");
const at = window as unknown as { happyDOM: { setURL(url: string): void } };
let pressed: number;

function page(body: string, url = "https://acs.example.bank.in/otp") {
  at.happyDOM.setURL(url);
  document.body.innerHTML = body;
  pressed = 0;
  document.querySelectorAll("button,input[type=submit]").forEach((b) => b.addEventListener("click", (e) => { e.preventDefault(); pressed++; }));
}
const run = (minor = 23_990_00, may = true) => JSON.parse((0, eval)(script)(["bank.in"], minor, may) as string) as { bank: boolean; amount: string; confirmed: boolean };
const form = (code: string, more = "", field = 'name="otpValue" type="password" maxlength="6"') =>
  `<p>Pay Flipkart ₹23,990.00</p>${more}<form><input ${field} value="${code}"><button type="button">Resend</button><button>Submit</button></form>`;

describe("the bank's page while a partner pays", () => {
  beforeEach(() => page(""));

  it("confirms a complete code for the order's amount, and says nothing about the code", () => {
    page(form("482913"));
    const answer = run();
    expect(answer).toEqual({ bank: true, amount: "same", confirmed: true });
    expect(pressed).toBe(1);
    expect(document.querySelector("input")!.autocomplete).toBe("one-time-code");
  });

  it("waits for the partner while the code is not complete, or once it has confirmed", () => {
    page(form("4829"));
    expect(run().confirmed).toBe(false);
    page(form("482913"));
    expect(run(23_990_00, false).confirmed).toBe(false);
    expect(pressed).toBe(0);
  });

  it("does nothing for another amount, or when the page shows none", () => {
    page(form("482913"));
    expect(run(23_989_00)).toEqual({ bank: true, amount: "other", confirmed: false });
    page(form("482913", "<p>Fee Rs. 99</p>"));
    expect(run().amount).toBe("other");
    page(form("482913").replace("₹23,990.00", ""));
    expect(run()).toEqual({ bank: true, amount: "none", confirmed: false });
    expect(pressed).toBe(0);
  });

  it("reads no page but a bank's, over https", () => {
    for (const url of ["https://shop.example/otp", "https://notbank.in/otp", "https://bank.in.evil.example/otp", "http://acs.example.bank.in/otp"]) {
      page(form("482913"), url);
      expect(run()).toEqual({ bank: false, amount: "none", confirmed: false });
    }
    expect(pressed).toBe(0);
  });

  it("leaves passwords, PINs, CVVs, split boxes and unclear buttons to the partner", () => {
    for (const field of ['name="password" type="password" maxlength="6"', 'name="otpPin" aria-label="ATM PIN" type="password" maxlength="6"', 'name="cvv" autocomplete="one-time-code" type="tel" maxlength="6"',
      'name="otp" type="tel"']) {
      page(form("482913", "", field));
      expect(run().confirmed).toBe(false);
    }
    page(form("482913", '<input name="otp2" type="tel" maxlength="6">'));
    expect(run().confirmed).toBe(false);
    page(form("482913").replace("Submit", "Cancel"));
    expect(run().confirmed).toBe(false);
    expect(pressed).toBe(0);
  });
});
