// What offermate-svc accepts, in paise and days: the forms say so before anything is sent, and the sample service keeps
// to it. contract.test.ts holds these to the contract.
export const LIMITS = {
  allowance: { perOrderMin: 500_00, max: 5_00_000_00, daysMax: 365 },
  mandate: { budgetMin: 1_000_00, budgetMax: 2_00_000_00, perOrderMin: 100_00, perOrderMax: 25_000_00, yieldMin: 2, yieldMax: 50, daysMax: 7 },
  /** A month, for one account with a biller. */
  bill: { min: 100_00, max: 1_00_000_00 },
  /** Cashback, for one withdrawal. */
  withdrawMin: 10_00,
  waitMin: 1_00,
  priceMax: 10_00_000_00,
  addresses: 10,
} as const;
