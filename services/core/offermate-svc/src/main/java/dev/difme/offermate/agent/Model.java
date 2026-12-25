package dev.difme.offermate.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;

/**
 * OfferMate's contract (api/openapi/offermate.openapi.yaml; the app's edge/app/src/offermate/model.ts). Money is in
 * paise everywhere. Runs and orders are kept as documents: the mutable classes are what the service stores and,
 * through {@code view}, what the shopper sees.
 */
public final class Model {
    private Model() {}

    // ---- the operator's catalogue ----------------------------------------------------------------------------------

    /**
     * A store. {@code ucp}: its UCP shopping endpoint (the REST endpoint its /.well-known/ucp names), when the agent
     * can buy there itself with the shopper's own card; its name is then the merchant name its checkouts carry.
     * {@code phoneCheckout}: it has no agent protocol and its checkout asks for the cardholder, so a buying partner buys
     * there on their own phone (ADR-042, decision 16). {@code cardForm}: it has no agent protocol, and the agent pays on
     * its own card form with the shopper's card (route 2 of that decision).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Store(String id, String name, List<String> hosts, String ucp, Affiliate affiliate, Boolean phoneCheckout, CardForm cardForm) {
        /** Whether the shopper's agent can buy here with the shopper's own card. */
        boolean ownCard() {
            return ucp != null || cardForm != null;
        }

        /** Whether it can also book there: the day has to reach the store, which only a cart page with {date} can take. */
        boolean ownCardBooks() {
            return cardForm != null && cardForm.cart().contains("{date}");
        }
    }

    /**
     * How the agent's browser buys at a store, written and tested by the operator. {@code cart}: the checkout page of a
     * product, with {product} and, where the store takes them, {coupon}, {bin} (the card's first six digits, for the
     * bank's offer), {click} (the affiliate click id, when the agreement covers the agent's orders) and, for bookings, {date},
     * {people} and {nights}: without {date} the agent can't book there with the shopper's card. {@code hosts}: further hosts the page needs, such as its payment frame's; the browser reaches no
     * other. CSS selectors: {@code total} (the amount to pay), {@code pay} (the button), {@code done} (the order number),
     * {@code failed} and {@code bank} (the bank wants its cardholder); {@code guest}, the choice to go on without an
     * account, when the store asks first; {@code codeField} and {@code codeApply}, where the discount code is typed when
     * the cart page doesn't take it. {@code merchantId}: the store's id at its acquirer,
     * when the network matches by it rather than by name. Operator only: a shopper sees that the store has one.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CardForm(String cart, List<String> hosts, String total, String pay, String done, String failed, String bank, String merchantId,
                           String guest, String codeField, String codeApply) {}

    /**
     * The operator's agreement to be paid for purchases it sends to a store: the network that reports them, the
     * operator's id there, its tracked link ({@link Referrals#trackedLink}), and whether the agreement also covers orders
     * the agent places itself, and ({@code exchangeOrders}) orders a buying partner places for the shopper.
     * {@code cashbackPct}: the share of a confirmed commission the shopper gets; null or 0 where the store's programme
     * doesn't allow it. Operator only: the shopper's catalogue says {@code earns} and {@code cashback} instead.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Affiliate(String network, String publisherId, String link, boolean agentOrders, Boolean exchangeOrders, Integer cashbackPct) {
        int cashback() {
            return cashbackPct == null ? 0 : cashbackPct;
        }
    }

    /**
     * A card offer a store runs with a bank: pct off, at most capMinor (pct 0: capMinor off flat), on orders of at least
     * minOrderMinor. {@code untilMs}: its last moment, when stated; {@code source}: where a live one was read
     * ({@link LiveOffers}), null for the operator's own.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Offer(String id, String store, String bank, int pct, long capMinor, long minOrderMinor, Long untilMs, Source source) {
        public Offer(String id, String store, String bank, int pct, long capMinor, long minOrderMinor) {
            this(id, store, bank, pct, capMinor, minOrderMinor, null, null);
        }

        boolean runs(long now) {
            return untilMs == null || now <= untilMs;
        }
    }

    public record Source(String url, long seenAtMs) {}

    /**
     * What a store sells. {@code model}: the same for the same thing at different stores, so prices can be compared;
     * {@code rating}: out of 5, from {@code ratings} people; {@code url}: its page at the store; {@code deliveryMinor}:
     * what the store charges to deliver it, on top (0: free; null: not stated).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Product(String id, String name, String category, String store, long listMinor, String kind, String model, Double rating, Integer ratings,
                          String url, Long deliveryMinor, Booking booking, Payable bill) {}

    /**
     * What makes a product a booking (ADR-047): a departure, room, show, table or ride its store sells every day.
     * {@code from} and {@code to} for what travels, {@code place} (the city) for the rest; {@code time} is HH:mm there.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Booking(String sort, String from, String to, String place, String time, Integer minutes, String detail, String refund) {}

    /** A booking with the shopper's day and people; {@code productId} is the catalogue's. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Booked(String sort, String from, String to, String place, String time, Integer minutes, String detail, String refund,
                         String date, int people, Integer nights, String productId) {}

    /**
     * What makes a product a recharge or bill (ADR-047): {@code sort} mobile, dth, broadband, electricity, gas or water;
     * {@code account} what its number is called, {@code min} to {@code max} characters long (only digits when {@code digits}).
     * {@code open}: the amount is the one on the shopper's bill, not {@code listMinor}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Payable(String sort, String account, int min, int max, Boolean digits, Boolean open, String detail) {}

    /** A {@link Payable} for one number, of which only the last four characters are here; the whole number is kept sealed. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Billed(String sort, String account, int min, int max, Boolean digits, Boolean open, String detail, String ending, String productId) {}

    /**
     * A code a store takes off the price: pct of it, at most capMinor (no pct: capMinor off flat), from minOrderMinor on,
     * for one category when it names one. {@code withBankOffer}: whether the store takes it together with a card offer.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Coupon(String id, String store, String code, Integer pct, long capMinor, long minOrderMinor, String category, boolean withBankOffer) {}

    /** Which bank issues the cards of a BIN (the first six digits): the operator's table, so offers match enrolled cards. */
    public record Issuer(String bin, String bank) {}

    public record Catalog(List<Store> stores, List<Offer> offers, List<Product> products, List<Issuer> issuers, List<Coupon> coupons, boolean sample) {
        public Catalog {
            if (issuers == null) issuers = List.of();
            if (coupons == null) coupons = List.of();
        }
    }

    // ---- the shopper's agent ---------------------------------------------------------------------------------------

    /** The code a purchase uses and what it takes off. */
    public record CouponUse(String code, long offMinor) {}

    /** What is bought. {@code listMinor}: the store's price, with {@code coupon} already off; delivery comes on top. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(String name, String store, String kind, long listMinor, String url, CouponUse coupon, Long deliveryMinor, Booked booking, Billed bill) {
        long delivery() {
            return deliveryMinor == null ? 0 : deliveryMinor;
        }

        /** What the store asks without a bank offer: the price after the coupon, delivered. */
        long due() {
            return listMinor + delivery();
        }

        Item with(CouponUse c) {
            return new Item(name, store, kind, listMinor - c.offMinor(), url, c, deliveryMinor, booking, bill);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Step(String id, String service, String title, String detail, boolean ok, long atMs, List<List<String>> facts) {}

    /**
     * A way to buy. "exchange": partners holding the offer's card bid at most maxYieldMinor, so the shopper pays at most
     * payAtMostMinor. "own-card": the agent buys at the store with the shopper's own {@code card} (enrolled in the
     * agent PSP), which the offer is for: the shopper pays the store's discounted price, with no fee and no yield.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Route(String kind, String id, Offer offer, long discountMinor, long feeMinor, long maxYieldMinor, long payAtMostMinor,
                        long saveAtLeastMinor, CardRef card) {}

    public record Bid(int nodeRef, long askMinor, double score, String tier) {}

    public record Split(long listMinor, long discountMinor, long aMinor, long yieldMinor, long feeMinor, long bMinor, long buyerSavesMinor) {}

    public record Award(Bid winner, Split split, long collateralMinor) {}

    public record Deal(long auctionId, long closedAtMs, List<Bid> bids, Award award) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class Run {
        public String id;
        public String ask;
        public Item product;
        public String state;
        public List<Step> steps = new ArrayList<>();
        public List<Route> routes = new ArrayList<>();
        public String recommended;
        public String chosen;
        public Deal deal;
        public String orderId;
        public String note;
        /** Inside the budget the agent takes {@code recommended} at this time unless the shopper picks another way or stops it. */
        public Long goesAtMs;
        public Watch watch;                                    // the price the shopper waits for; null when they don't
    }

    /** Buy only when the shopper pays at most {@code maxPayMinor}: the agent looks again until {@code untilMs}. */
    public record Watch(long maxPayMinor, long untilMs, long checkedAtMs) {}

    /** What the shopper confirms on the phone before the agent may buy: one closed mandate, by its digest. */
    public record ApprovalDraft(String mandateId, String closedMandateId, String digest, long amountMinor) {}

    /** A confirmation the device signed in its TEE (ADR-034 §5). */
    public record Proof(String action, String subject, String eventJws, String deviceEat, Boolean simulated) {}

    /** One allowance from its signing to its end: what it allowed in all, what was bought under it and what happened to it. */
    public record AllowanceRecord(Allowance allowance, long signedAtMs, long totalMaxMinor, long totalUsedMinor, List<AllowanceEvent> events, List<Bought> purchases) {}

    /** SIGNED, CARD_APPROVED, CARD_ENDED, PAUSED, RESUMED, REMINDED (it ends soon), REVOKED, EXPIRED. */
    public record AllowanceEvent(long atMs, String kind) {}

    public record Bought(String orderId, String name, String store, String state, long amountMinor, long atMs) {}

    public record Allowance(String mandateId, String status, long perOrderMaxMinor, long monthlyMaxMinor, long spentMinor, long expiresAtMs,
                            Budget budget) {}

    /**
     * What the shopper lets their agent buy on its own, approved once: where to, with which card, and the least a purchase
     * must save. cardStatus: WAITING until the card's passkey approves the budget (at approvalUrl), ACTIVE, or ENDED.
     */
    public record Budget(String addressId, String cardRef, long minSaveMinor, String cardStatus, String approvalUrl, Rules rules) {}

    public record BudgetIn(String addressId, String cardRef, long minSaveMinor, Rules rules) {}

    /** The device's holder key (edge holder_identity): the open mandate names it as the human principal and its issuer. */
    public record Holder(com.fasterxml.jackson.databind.JsonNode jwk, String iss) {}

    public record AllowanceIn(long perOrderMaxMinor, long monthlyMaxMinor, int validDays, Holder holder, BudgetIn budget) {}

    public record AllowanceDraft(String mandateId, Object mandate) {}

    // ---- orders ----------------------------------------------------------------------------------------------------

    public record Attempt(long nodeRef, String responseCode) {}

    public record Hold(long heldMinor, long releasedMinor, long refundedMinor, String state) {}

    public record Refund(int fractionBps, long buyerRefundMinor, long merchantRefundMinor, long partnerClawbackMinor, long yieldVoidedMinor,
                         long feeReversedMinor) {}

    /** A return the shopper asked for and the store has yet to confirm; it lapses at confirmByMs. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Returning(int fractionBps, long openedAtMs, long confirmByMs, Long disputedAtMs) {}

    public record OrderEvent(String state, long atMs, String note) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderItem(String name, String store, String kind, CouponUse coupon, Long deliveryMinor, Booked booking, Billed bill) {}

    public record DeliverTo(String name, String city, String pincode) {}

    /** The card's own approval an own-card order waits for: the agent PSP's page, where the shopper uses the card's passkey. */
    public record CardApproval(String url, long expiresAtMs) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class Order {
        public String id;
        public Long auctionId;
        public String route;
        public OrderItem product;
        public String bank;
        public String state;
        public Split split;
        public Long boughtBy;
        public List<Attempt> attempts = new ArrayList<>();
        public long slashedMinor;
        /** What the shopper is paid out of the partners' deposits when none of them bought it. */
        public Long compensationMinor;
        public Hold hold;
        public DeliverTo deliverTo;
        public Long yieldReleaseAtMs;
        public Returning returning;
        public Refund refund;
        public CardApproval cardApproval;
        public String storeOrderId;
        /** The store has no connection for agents: the agent's own browser fills in its checkout page. */
        public Boolean browserCheckout;
        /** FAILED: what only the shopper can do there: SIGN_IN, ONE_TIME_CODE or BANK. */
        public String needsYou;
        public List<OrderEvent> events = new ArrayList<>();
        public long createdAtMs;
    }

    public record Artifact(int seq, String type, String signal, String hash, String prevHash, boolean postSeal) {}

    public record Verdict(boolean hashes, boolean links, boolean seal, boolean witnesses, List<String> notes) {}

    public record Evidence(String chain, boolean sealed, List<Artifact> artifacts, Verdict verdict) {}

    // ---- people --------------------------------------------------------------------------------------------------

    public record Address(String id, String label, String name, String line, String city, String pincode, String phone, boolean isDefault) {}

    public record AddressIn(String label, String name, String line, String city, String pincode, String phone) {}

    public record CardRef(String ref, String bank, String network, String last4) {}

    /** The agent PSP's page where the shopper types the card and makes the payment passkey. */
    public record CardEnrolment(String consentUrl, long expiresAtMs) {}

    public record Profile(String name, String phoneMasked, boolean devCluster) {}

    public record Notice(String id, String text, long atMs, boolean read) {}

    // ---- the buying partner's agent ------------------------------------------------------------------------------

    /** What a partner reads and accepts before each mandate; a new version must be accepted again. */
    public record PartnerNotice(String version, List<String> points) {}

    /** noticeVersion: the notice the partner accepted. customRules: the exchange's custom rules table (fields, rules, defaultAction), checked there. */
    public record MandateIn(String cardRef, long limitMinor, long maxPerOrderMinor, double minYieldPct, int validityDays, String noticeVersion,
                            com.fasterxml.jackson.databind.JsonNode customRules, List<String> areas) {}

    /**
     * {@code areas}: the only areas of spending it earns in; null when it is every one.
     * A partner's mandate. AWAITING_CARD: registered at the exchange but paused until the partner approves the standing
     * card mandate with the card's passkey on the agent PSP's page (cardApproval); then ACTIVE, PAUSED or REVOKED.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PartnerMandate(long mandateId, CardRef card, String status, long budgetTotalMinor, long budgetLeftMinor, long maxPerOrderMinor,
                                 double minYieldPct, long depositMinor, long depositHeldMinor, int awards, long yieldEarnedMinor, int ageDays, int validityDays,
                                 java.util.Map<String, Long> yieldByDay, CardApproval cardApproval, List<Activity> history, List<String> areas) {}

    public record Kyc(boolean verified, List<String> claims) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Activity(long atMs, String text, Long yieldMinor) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Partner(Kyc kyc, Integer nodeRef, String tier, Double reputation, int verifiedDeliveries, List<PartnerMandate> mandates,
                          List<Activity> activity, PartnerNotice notice) {}

    /**
     * An order a partner won at a store where only the cardholder can pay: they buy it on their own phone, for exactly
     * {@code amountMinor}, before {@code expiresAtMs}. {@code address}: the shopper's, only once the partner has started.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PartnerPurchase(String id, String state, String name, String store, String url, long amountMinor, String couponCode, CardRef card,
                                  long expiresAtMs, ShipTo address, String account) {}

    /** For a booking line, city and pincode are empty: nothing is shipped, so the partner gets the name and phone only. A bill has no address but an {@code account}. */
    public record ShipTo(String name, String line, String city, String pincode, String phone) {}

    public record PlacedIn(String storeOrderId) {}

    /** reason: CARD (the bank declined), STORE (the price or stock changed there) or OTHER (they won't). */
    public record DeclineIn(String reason) {}

    public record KycRequest(String requestId, String link) {}

    public record StatusIn(String status) {}

    public record RuleCheckIn(com.fasterxml.jackson.databind.JsonNode table, com.fasterxml.jackson.databind.JsonNode order) {}

    public record RuleOutcome(String action, String message, int rule) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RuleCheck(boolean ok, List<String> problems, RuleOutcome outcome) {}

    // ---- household bills (ADR-043) ---------------------------------------------------------------------------------

    /** {@code available}: bills can be paid here now. {@code simulated}: no real biller or bank is behind it. */
    public record Billers(boolean available, List<Biller> billers, List<Bill> bills, boolean simulated) {}

    /** {@code accountFormat}: what an account number looks like there. */
    public record Biller(String id, String name, String category, String accountFormat) {}

    /**
     * An account with a biller. {@code permission}: NONE, ASKED (the bank's app has the question), ACTIVE (the agent pays
     * inside {@code limitMinor} a month until {@code validUntilMs}) or ENDED. {@code due}: this month's bill; null when
     * nothing is due.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Bill(String id, String billerId, String billerName, String category, String account, String permission, Long limitMinor, Long validUntilMs, Due due,
                       boolean simulated) {}

    /** {@code period}: "2026-12". {@code state}: DUE, WAITING (the bank asks the shopper), PAYING, PAID or REFUSED (the money goes back). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Due(String period, long amountMinor, String dueOn, String state, String receipt, String reason) {
        Due is(String state, String receipt, String reason) {
            return new Due(period, amountMinor, dueOn, state, receipt, reason);
        }

        Due because(String reason) {
            return is(state, receipt, reason);
        }
    }

    /** One entry of the cashback ledger; {@code amountMinor} is negative when it takes back. */
    public record CashbackEntry(String store, String item, String kind, long amountMinor, long atMs) {}

    /** {@code to}: the UPI ID, masked. {@code state}: PAYING, PAID, or REFUSED (the money is back in the balance). */
    public record Withdrawal(String id, long amountMinor, String to, String state, long atMs) {}

    /** {@code balanceMinor}: all entries, less what was withdrawn; the lists hold the newest only. */
    public record Cashback(long balanceMinor, List<CashbackEntry> entries, boolean canWithdraw, long minWithdrawMinor, List<Withdrawal> withdrawals, boolean simulated) {}

    public record WithdrawIn(String upiId, long amountMinor) {}

    public record BillIn(String billerId, String account) {}

    public record BillLimitIn(long monthlyMaxMinor) {}

    /** The bank app's question, to open before {@code expiresAtMs}. */
    public record BillApproval(String approvalUrl, long expiresAtMs) {}

    /** What the bank's app sent the shopper back with: {@code code}, or none when they said no. */
    public record BillReturnIn(String state, String code, String iss) {}
}
