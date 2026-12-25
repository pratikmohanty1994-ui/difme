package dev.difme.offermate.api;

import dev.difme.offermate.agent.Allowances;
import dev.difme.offermate.agent.Bills;
import dev.difme.offermate.agent.Cashbacks;
import dev.difme.offermate.agent.Catalogue;
import dev.difme.offermate.agent.Context;
import dev.difme.offermate.agent.Model;
import dev.difme.offermate.agent.Model.AddressIn;
import dev.difme.offermate.agent.Model.AllowanceIn;
import dev.difme.offermate.agent.Model.Notice;
import dev.difme.offermate.agent.Model.Proof;
import dev.difme.offermate.agent.Orders;
import dev.difme.offermate.agent.Partners;
import dev.difme.offermate.agent.Purchases;
import dev.difme.offermate.agent.People;
import dev.difme.offermate.agent.Problem;
import dev.difme.offermate.agent.Referrals;
import dev.difme.offermate.agent.Runs;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.inject.Inject;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.resteasy.reactive.RestStreamElementType;

/** The shopper's API (api/openapi/offermate.openapi.yaml), every object scoped to the calling customer. */
@Path("/v1/offermate")
@Produces(MediaType.APPLICATION_JSON)
public class OfferMateResource {
    static final Duration STREAM_TICK = Duration.ofSeconds(3);
    static final Duration STREAM_FOR = Duration.ofMinutes(10);

    @Inject Context x;
    @Inject Catalogue catalogue;
    @Inject People people;
    @Inject Allowances allowances;
    @Inject Runs runs;
    @Inject Orders orders;
    @Inject Partners partners;
    @Inject Purchases purchases;
    @Inject Referrals referrals;
    @Inject Bills bills;
    @Inject Cashbacks cashbacks;

    record NameIn(String name) {}

    record ChoiceIn(String routeId) {}

    record ApprovalDraftIn(String addressId, String cardRef) {}

    record ProofIn(Proof proof) {}

    record RegisterIn(String mandateId, String jws, Proof proof) {}

    record ReturnIn(int fractionBps) {}

    record DisputeIn(String carrier, String trackingRef) {}

    private Response write(Api.Who who, String op, String raw, int status, java.util.function.Supplier<Object> f) {
        return Api.write(x.store(), x.clock(), who, op, raw, status, f);
    }

    // ---- profile and catalogue -----------------------------------------------------------------------------------

    @GET
    @Path("/me")
    public Response me(@BeanParam Api.Who who) {
        return Api.read(() -> people.me(who.sub(), who.phoneMasked()));
    }

    @PUT
    @Path("/me")
    public Response rename(@BeanParam Api.Who who, String raw) {
        return write(who, "rename", raw, 200, () -> people.rename(who.sub(), who.phoneMasked(), Api.body(raw, NameIn.class).name()));
    }

    @GET
    @Path("/catalog")
    public Response catalog(@BeanParam Api.Who who) {
        return Api.read(() -> {
            who.sub();
            return catalogue.shoppers();
        });
    }

    /** The shopper buys at the store by themselves: the page to open, tracked where the store pays OfferMate. */
    @POST
    @Path("/referrals")
    public Response refer(@BeanParam Api.Who who, String raw) {
        return write(who, "refer", raw, 201, () -> referrals.open(who.sub(), Api.body(raw, Referrals.OpenIn.class)));
    }

    @GET
    @Path("/referrals")
    public Response referrals(@BeanParam Api.Who who) {
        return Api.read(() -> referrals.list(who.sub()));
    }

    @GET
    @Path("/cashback")
    public Response cashback(@BeanParam Api.Who who) {
        return Api.read(() -> cashbacks.view(who.sub()));
    }

    /** Sends cashback to the shopper's own UPI ID. */
    @POST
    @Path("/cashback/withdrawals")
    public Response withdraw(@BeanParam Api.Who who, String raw) {
        return write(who, "cashback-withdraw", raw, 201, () -> cashbacks.withdraw(who.sub(), Api.body(raw, Model.WithdrawIn.class)));
    }

    // ---- household bills -------------------------------------------------------------------------------------------

    @GET
    @Path("/bills")
    public Response bills(@BeanParam Api.Who who) {
        return Api.read(() -> bills.list(who.sub()));
    }

    @POST
    @Path("/bills")
    public Response addBill(@BeanParam Api.Who who, String raw) {
        return write(who, "bill", raw, 201, () -> bills.add(who.sub(), Api.body(raw, Model.BillIn.class)));
    }

    /** The bank's app sent the shopper back; the page they land on hands its answer over here. */
    @POST
    @Path("/bills/return")
    public Response billReturn(@BeanParam Api.Who who, String raw) {
        return write(who, "bill-return", raw, 200, () -> bills.back(who.sub(), Api.body(raw, Model.BillReturnIn.class)));
    }

    @POST
    @Path("/bills/{id}/limit")
    public Response billLimit(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "bill-limit:" + id, raw, 201, () -> bills.limit(who.sub(), id, Api.body(raw, Model.BillLimitIn.class)));
    }

    @POST
    @Path("/bills/{id}/pay")
    public Response payBill(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "bill-pay:" + id, raw, 200, () -> bills.pay(who.sub(), id));
    }

    @DELETE
    @Path("/bills/{id}")
    public Response removeBill(@BeanParam Api.Who who, @PathParam("id") String id) {
        return write(who, "bill-remove:" + id, "", 204, () -> {
            bills.remove(who.sub(), id);
            return null;
        });
    }

    // ---- the agent -----------------------------------------------------------------------------------------------

    @POST
    @Path("/runs")
    public Response ask(@BeanParam Api.Who who, String raw) {
        return write(who, "ask", raw, 201, () -> runs.ask(who.sub(), Api.body(raw, Runs.AskIn.class)));
    }

    @GET
    @Path("/runs")
    public Response runs(@BeanParam Api.Who who) {
        return Api.read(() -> runs.list(who.sub()));
    }

    @GET
    @Path("/runs/{id}")
    public Response run(@BeanParam Api.Who who, @PathParam("id") String id) {
        return Api.read(() -> runs.get(who.sub(), id));
    }

    @POST
    @Path("/runs/{id}/stop")
    public Response stop(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "stop:" + id, raw, 200, () -> runs.stop(who.sub(), id));
    }

    @POST
    @Path("/runs/{id}/choice")
    public Response choose(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "choose:" + id, raw, 200, () -> runs.choose(who.sub(), id, Api.body(raw, ChoiceIn.class).routeId()));
    }

    @POST
    @Path("/runs/{id}/approval/draft")
    public Response draftApproval(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "approval-draft:" + id, raw, 201, () -> {
            ApprovalDraftIn in = Api.body(raw, ApprovalDraftIn.class);
            return runs.draft(who.sub(), id, in.addressId(), in.cardRef());
        });
    }

    @POST
    @Path("/runs/{id}/approval")
    public Response approve(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "approve:" + id, raw, 200, () -> runs.approve(who.sub(), id, Api.body(raw, ProofIn.class).proof()));
    }

    // ---- the allowance -------------------------------------------------------------------------------------------

    @GET
    @Path("/allowance")
    public Response allowance(@BeanParam Api.Who who) {
        return Api.read(() -> {
            Map<String, Object> m = new java.util.HashMap<>();
            m.put("allowance", allowances.view(who.sub()));
            return m;
        });
    }

    @POST
    @Path("/allowance/drafts")
    public Response draftAllowance(@BeanParam Api.Who who, String raw) {
        return write(who, "allowance-draft", raw, 201, () -> allowances.draft(who.sub(), Api.body(raw, AllowanceIn.class)));
    }

    @POST
    @Path("/allowance")
    public Response registerAllowance(@BeanParam Api.Who who, String raw) {
        return write(who, "allowance-register", raw, 200, () -> {
            RegisterIn in = Api.body(raw, RegisterIn.class);
            return allowances.register(who.sub(), in.mandateId(), in.jws(), in.proof());
        });
    }

    @POST
    @Path("/allowance/{id}/revoke")
    public Response revokeAllowance(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "allowance-revoke:" + id, raw, 200, () -> allowances.revoke(who.sub(), id, Api.body(raw, ProofIn.class).proof()));
    }

    @POST
    @Path("/allowance/{id}/pause")
    public Response pauseAllowance(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "allowance-pause:" + id, raw, 200, () -> allowances.pause(who.sub(), id, true, Api.body(raw, ProofIn.class).proof()));
    }

    @POST
    @Path("/allowance/{id}/resume")
    public Response resumeAllowance(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "allowance-resume:" + id, raw, 200, () -> allowances.pause(who.sub(), id, false, Api.body(raw, ProofIn.class).proof()));
    }

    @GET
    @Path("/allowances")
    public Response allowances(@BeanParam Api.Who who) {
        return Api.read(() -> Map.of("allowances", allowances.records(who.sub())));
    }

    // ---- orders --------------------------------------------------------------------------------------------------

    @GET
    @Path("/orders")
    public Response orders(@BeanParam Api.Who who) {
        return Api.read(() -> orders.list(who.sub()));
    }

    @GET
    @Path("/orders/{id}")
    public Response order(@BeanParam Api.Who who, @PathParam("id") String id) {
        return Api.read(() -> orders.get(who.sub(), id));
    }

    @GET
    @Path("/orders/{id}/evidence")
    public Response evidence(@BeanParam Api.Who who, @PathParam("id") String id) {
        return Api.read(() -> orders.evidence(who.sub(), id));
    }

    @POST
    @Path("/orders/{id}/sim/delivery")
    public Response simulateDelivery(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "sim-delivery:" + id, raw, 200, () -> {
            noBody(raw);
            return orders.simulateDelivery(who.sub(), id);
        });
    }

    @POST
    @Path("/orders/{id}/returns")
    public Response returnOrder(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "return:" + id, raw, 200, () -> orders.returnOrder(who.sub(), id, Api.body(raw, ReturnIn.class).fractionBps()));
    }

    @DELETE
    @Path("/orders/{id}/returns")
    public Response keepOrder(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "keep:" + id, raw, 200, () -> {
            noBody(raw);
            return orders.keepOrder(who.sub(), id);
        });
    }

    @POST
    @Path("/orders/{id}/returns/dispute")
    public Response disputeReturn(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "dispute:" + id, raw, 200, () -> {
            DisputeIn in = Api.body(raw, DisputeIn.class);
            return orders.disputeReturn(who.sub(), id, in.carrier(), in.trackingRef());
        });
    }

    @POST
    @Path("/orders/{id}/sim/return")
    public Response simulateReturn(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "sim-return:" + id, raw, 200, () -> {
            noBody(raw);
            return orders.simulateReturn(who.sub(), id);
        });
    }

    // ---- addresses, cards ----------------------------------------------------------------------------------------

    @GET
    @Path("/addresses")
    public Response addresses(@BeanParam Api.Who who) {
        return Api.read(() -> people.addresses(who.sub()));
    }

    @POST
    @Path("/addresses")
    public Response addAddress(@BeanParam Api.Who who, String raw) {
        return write(who, "address-add", raw, 201, () -> people.add(who.sub(), Api.body(raw, AddressIn.class)));
    }

    @DELETE
    @Path("/addresses/{id}")
    public Response removeAddress(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "address-remove:" + id, raw, 200, () -> {
            noBody(raw);
            people.remove(who.sub(), id);
            return null;
        });
    }

    @POST
    @Path("/addresses/{id}/default")
    public Response makeDefault(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "address-default:" + id, raw, 200, () -> {
            noBody(raw);
            return people.makeDefault(who.sub(), id);
        });
    }

    @GET
    @Path("/cards")
    public Response cards(@BeanParam Api.Who who) {
        return Api.read(() -> people.cards(who.sub()));
    }

    @POST
    @Path("/cards/enrolments")
    public Response startCardEnrolment(@BeanParam Api.Who who, String raw) {
        return write(who, "card-enrol", raw, 201, () -> {
            noBody(raw);
            return people.startCardEnrolment(who.sub());
        });
    }

    @DELETE
    @Path("/cards/{ref}")
    public Response removeCard(@BeanParam Api.Who who, @PathParam("ref") String ref, String raw) {
        return write(who, "card-remove:" + ref, raw, 200, () -> {
            noBody(raw);
            people.removeCard(who.sub(), ref);
            return null;
        });
    }

    // ---- the buying partner --------------------------------------------------------------------------------------

    @GET
    @Path("/partner")
    public Response partner(@BeanParam Api.Who who) {
        return Api.read(() -> partners.partner(who.sub()));
    }

    @POST
    @Path("/partner/kyc")
    public Response startKyc(@BeanParam Api.Who who, String raw) {
        return write(who, "partner-kyc", raw, 201, () -> {
            noBody(raw);
            return partners.startKyc(who.sub());
        });
    }

    @GET
    @Path("/partner/kyc/{id}")
    public Response kycResult(@BeanParam Api.Who who, @PathParam("id") String id) {
        return Api.read(() -> partners.kycResult(who.sub(), id));
    }

    @POST
    @Path("/partner/rules/check")
    public Response checkRules(@BeanParam Api.Who who, String raw) {
        return Api.read(() -> {
            Model.RuleCheckIn in = Api.body(raw, Model.RuleCheckIn.class);
            return partners.checkRules(in.table(), in.order());
        });
    }

    @POST
    @Path("/partner/mandates")
    public Response createMandate(@BeanParam Api.Who who, String raw) {
        return write(who, "partner-mandate", raw, 201, () -> partners.createMandate(who.sub(), Api.body(raw, Model.MandateIn.class)));
    }

    @POST
    @Path("/partner/mandates/{id}/status")
    public Response setMandateStatus(@BeanParam Api.Who who, @PathParam("id") long id, String raw) {
        return write(who, "partner-mandate-status:" + id, raw, 200, () -> partners.setStatus(who.sub(), id, Api.body(raw, Model.StatusIn.class).status()));
    }

    /** Orders the partner won that only they can pay for, on their own phone. */
    @GET
    @Path("/partner/purchases")
    public Response partnerPurchases(@BeanParam Api.Who who) {
        return Api.read(() -> purchases.open(who.sub()));
    }

    @POST
    @Path("/partner/purchases/{id}/start")
    public Response startPurchase(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "purchase-start:" + id, raw, 200, () -> {
            noBody(raw);
            return purchases.start(who.sub(), id);
        });
    }

    @POST
    @Path("/partner/purchases/{id}/placed")
    public Response purchasePlaced(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "purchase-placed:" + id, raw, 200, () -> purchases.placed(who.sub(), id, Api.body(raw, Model.PlacedIn.class)));
    }

    @POST
    @Path("/partner/purchases/{id}/decline")
    public Response declinePurchase(@BeanParam Api.Who who, @PathParam("id") String id, String raw) {
        return write(who, "purchase-decline:" + id, raw, 200, () -> purchases.decline(who.sub(), id, Api.body(raw, Model.DeclineIn.class)));
    }

    // ---- notices -------------------------------------------------------------------------------------------------

    @GET
    @Path("/notices")
    public Response notices(@BeanParam Api.Who who) {
        return Api.read(() -> people.notices(who.sub(), 0));
    }

    @POST
    @Path("/notices/read")
    public Response readNotices(@BeanParam Api.Who who, String raw) {
        return write(who, "notices-read", raw, 200, () -> {
            noBody(raw);
            people.readNotices(who.sub());
            return null;
        });
    }

    /** New notices as server-sent events, oldest first, for ten minutes; the app reconnects. */
    @GET
    @Path("/notices/stream")
    @Produces(MediaType.SERVER_SENT_EVENTS)
    @RestStreamElementType(MediaType.APPLICATION_JSON)
    public Multi<Notice> stream(@BeanParam Api.Who who) {
        String sub;
        try {
            sub = who.sub();
        } catch (Problem e) {
            return Multi.createFrom().failure(new jakarta.ws.rs.NotAuthorizedException("Bearer"));
        }
        AtomicLong after = new AtomicLong(x.now());
        return Multi.createFrom().ticks().every(STREAM_TICK)
                .onOverflow().drop()
                .emitOn(Infrastructure.getDefaultWorkerPool())
                .onItem().transformToIterable(t -> {
                    List<Notice> fresh = new ArrayList<>(people.notices(sub, after.get()));
                    fresh.sort(Comparator.comparingLong(Notice::atMs).thenComparing(Notice::id));
                    if (!fresh.isEmpty()) after.set(fresh.getLast().atMs());
                    return fresh;
                })
                .select().first(STREAM_FOR);
    }

    private static void noBody(String raw) {
        if (raw != null && !raw.isBlank()) throw new Problem(400, "This request takes no body.");
    }
}
