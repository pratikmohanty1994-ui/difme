package dev.difme.core.saga;

import dev.difme.core.common.process.AccountProvisioningWorkflow;
import dev.difme.core.common.saga.PaymentWorkflow;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.WorkerFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class WorkerSetup {
    @ConfigProperty(name = "difme.temporal.target") String target;
    @ConfigProperty(name = "difme.temporal.namespace") String namespace;
    private WorkerFactory factory;
    private dev.difme.core.saga.lending.LoanEventsConsumer loanEvents;
    private volatile WorkflowClient client;
    private volatile LoanActivitiesImpl accounts;
    /** The PAN authority, the phone network and the KYC registry (ADR-035): the simulator, until a bank puts its own here. */
    private final dev.difme.core.saga.kyc.OutsideChecks outside = new dev.difme.core.saga.kyc.OutsideChecks.Simulated(
            System.getenv().getOrDefault("KYC_SIM_URL", "http://kyc-sim.rails.svc:8080"));

    public dev.difme.core.saga.kyc.OutsideChecks outside() { return outside; }

    /** The applicants' files in the core, with the account-opening sign-in. */
    public dev.difme.core.saga.kyc.IdentityFile identities() {
        return new dev.difme.core.saga.kyc.IdentityFile((method, path, body) -> {
            LoanActivitiesImpl core = accounts;
            if (core == null) throw new java.io.IOException("not connected");
            return core.call(method, path, body);
        });
    }

    /** The Temporal client (null until started): the lending resource queries and signals through it. */
    public WorkflowClient client() { return client; }

    private volatile dev.difme.core.saga.lending.FineractBook.Api fineract;
    private volatile dev.difme.core.saga.lending.LendingPolicy policy;

    /** Fineract, as the loan activities call it (null until started): the lending resource restructures through it. */
    public dev.difme.core.saga.lending.FineractBook.Api fineract() { return fineract; }

    /**
     * As {@link #loanSetting}, with the sign-in of the client that opens accounts (Secret account-opening-oauth). Never the
     * lending one instead: without its own, the calls fail and say so.
     */
    static String accountSetting(String name) {
        return switch (name) {
            case "FINERACT_CLIENT_ID" -> loanSetting("ACCOUNTS_CLIENT_ID");
            case "FINERACT_CLIENT_SECRET" -> loanSetting("ACCOUNTS_CLIENT_SECRET");
            default -> loanSetting(name);
        };
    }

    /** Mounted loan-origination ConfigMap and Secret (optional volumes the kubelet fills in once the rails profile ships them). */
    static final java.nio.file.Path[] LOAN_SETTINGS = { java.nio.file.Path.of("/etc/difme/loan-origination/config"),
            java.nio.file.Path.of("/etc/difme/loan-origination/oauth") };

    /** The rails profile, and Kafka's address with it, may come after this service: `made` from the first setting there is, until then `before`. */
    static <T> java.util.function.Consumer<T> whenSet(java.util.function.Supplier<String> setting, java.util.function.Consumer<T> before,
                                                      java.util.function.Function<String, java.util.function.Consumer<T>> made) {
        var now = new java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<T>>();
        return x -> {
            var c = now.get();
            if (c == null) {
                synchronized (now) {
                    String v = now.get() == null ? setting.get() : null;
                    if (v != null && !v.isBlank()) now.set(made.apply(v));
                    c = now.get();
                }
            }
            (c == null ? before : c).accept(x);
        };
    }

    /** A loan-origination setting: the start-up environment first, then the mounted files (read on every call). */
    static String loanSetting(String name) {
        String v = System.getenv(name);
        if (v != null && !v.isBlank()) return v;
        for (java.nio.file.Path d : LOAN_SETTINGS) {
            java.nio.file.Path f = d.resolve(name);
            try {
                if (java.nio.file.Files.isRegularFile(f)) return java.nio.file.Files.readString(f).trim();
            } catch (java.io.IOException ignored) {
                // not readable now: the next call tries again
            }
        }
        return null;
    }

    public dev.difme.core.saga.lending.LendingPolicy policy() { return policy; }

    void start(@Observes StartupEvent ev) {
        WorkflowServiceStubs stubs = WorkflowServiceStubs.newServiceStubs(
                WorkflowServiceStubsOptions.newBuilder().setTarget(target).build());
        WorkflowClient client = WorkflowClient.newInstance(stubs, WorkflowClientOptions.newBuilder().setNamespace(namespace).build());
        this.client = client;
        factory = WorkerFactory.newInstance(client);
        factory.newWorker(PaymentWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(PaymentWorkflowImpl.class);
        factory.newWorker(AccountProvisioningWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(AccountProvisioningWorkflowImpl.class);
        // Loan origination (ADR-025): workflows and their Fineract/Tazama activities
        factory.newWorker(dev.difme.core.common.process.LoanScreeningWorkflow.TASK_QUEUE).registerWorkflowImplementationTypes(
                LoanWorkflowsImpl.Screening.class, LoanWorkflowsImpl.Booking.class);
        var env = System.getenv();
        LoanActivitiesImpl loans = new LoanActivitiesImpl(WorkerSetup::loanSetting, Long.parseLong(env.getOrDefault("LOAN_PRODUCT_ID", "0")))
                .productNamed(env.getOrDefault("LOAN_PRODUCT_NAME", "DIFME term loan")).kycRoutes(id -> {
                    try { // a capped customer's workflow runs for as long as they are capped
                        return client.newWorkflowStub(dev.difme.core.common.process.KycOnboardingWorkflow.class, id).state().path();
                    } catch (io.temporal.client.WorkflowNotFoundException e) {
                        return null;
                    }
                });
        factory.newWorker(dev.difme.core.common.process.LoanActivities.TASK_QUEUE).registerActivitiesImplementations(loans);
        // Portfolio (ADR-025): the daily IRAC / provisioning / collections run over the Fineract book
        var policy = dev.difme.core.saga.lending.LendingPolicy.load();
        this.policy = policy;
        this.fineract = loans::call;
        var portfolio = factory.newWorker(dev.difme.core.saga.lending.PortfolioWorkflow.TASK_QUEUE);
        portfolio.registerWorkflowImplementationTypes(dev.difme.core.saga.lending.PortfolioWorkflowImpl.class);
        portfolio.registerActivitiesImplementations(new dev.difme.core.saga.lending.PortfolioActivities(policy,
                loans::call, env.getOrDefault("LOAN_CURRENCY", "INR")));   // also the co-lending pay-out (Settlement) and Refresh
        // KYC routes (ADR-035): account opening with V-CIP / OTP e-KYC caps / non-face-to-face EDD
        factory.newWorker(dev.difme.core.common.process.KycOnboardingWorkflow.TASK_QUEUE)
                .registerWorkflowImplementationTypes(dev.difme.core.saga.kyc.KycOnboardingWorkflowImpl.class, dev.difme.core.saga.kyc.KycRegistryWorkflow.Impl.class);
        // ADR-037 Tier 4 (schema and saga only): the saga runs; its activities fail visibly until they are wired
        factory.newWorker(dev.difme.core.common.process.PhysicalVerificationWorkflow.TASK_QUEUE)
                .registerWorkflowImplementationTypes(dev.difme.core.saga.verification.PhysicalVerificationWorkflowImpl.class);
        factory.newWorker(dev.difme.core.common.process.PhysicalVerificationActivities.TASK_QUEUE)
                .registerActivitiesImplementations(new dev.difme.core.saga.verification.UnwiredPhysicalActivities());
        var stepUps = whenSet(() -> loanSetting("KAFKA_BOOTSTRAP"), dev.difme.core.saga.kyc.KycActivitiesImpl::log,
                kafka -> new dev.difme.core.saga.kyc.StepUpPublisher(kafka, env.getOrDefault("KYC_STEPUP_TOPIC", "kyc.stepup.v1")));
        // its own user in Fineract: the lending one may not open, freeze or close customers' accounts
        accounts = new LoanActivitiesImpl(WorkerSetup::accountSetting, 0);
        factory.newWorker(dev.difme.core.common.process.KycActivities.TASK_QUEUE).registerActivitiesImplementations(
                new dev.difme.core.saga.kyc.KycActivitiesImpl(accounts::call, env.getOrDefault("VC_MANDATE_URL", "http://vc-mandate-svc.vc.svc:8095"),
                        env.getOrDefault("KYC_SAVINGS_PRODUCT", "DIFME Savings (KYC)"), stepUps)
                        .asking(outside)
                        // the opening is screened on Tazama like a loan application (a zero-value pain.001 from the applicant)
                        .screenedBy(app -> loans.screen(new dev.difme.core.common.process.LoanApplication(null, "kyc-" + app.applicationId(),
                                app.customerRef(), 0, 0, 0, "account-opening")))
                        // the applicant's bank sign-in, linked once the account is usable (Keycloak client kyc-onboarding)
                        .linkingSignInWith(env.getOrDefault("KYC_KEYCLOAK_CLIENT_SECRET", "").isBlank() ? null
                                : new dev.difme.core.saga.kyc.SignInLink(env.getOrDefault("KYC_KEYCLOAK_URL", "http://keycloak.security.svc:8080"),
                                        env.getOrDefault("KYC_KEYCLOAK_REALM", "difme"), env.getOrDefault("KYC_KEYCLOAK_CLIENT_ID", "kyc-onboarding"),
                                        env.get("KYC_KEYCLOAK_CLIENT_SECRET"))));
        factory.start();
        // Fineract's loan events (ADR-025): changed loans refresh the collections queue between daily runs
        loanEvents = new dev.difme.core.saga.lending.LoanEventsConsumer(() -> loanSetting("KAFKA_BOOTSTRAP"), () -> loanSetting("LOAN_EVENTS_TOPIC"), this::client,
                account -> deposited(accounts, client, account));
        Thread.ofPlatform().daemon().name("loan-events").start(loanEvents);
        try { // the registry's updates, daily; one schedule per namespace
            WorkflowClient.start(client.newWorkflowStub(dev.difme.core.saga.kyc.KycRegistryWorkflow.class, io.temporal.client.WorkflowOptions.newBuilder()
                    .setTaskQueue(dev.difme.core.common.process.KycOnboardingWorkflow.TASK_QUEUE).setWorkflowId(dev.difme.core.saga.kyc.KycRegistryWorkflow.ID)
                    .setCronSchedule(env.getOrDefault("KYC_REGISTRY_CRON", dev.difme.core.saga.kyc.KycRegistryWorkflow.CRON)).build())::run);
        } catch (io.temporal.client.WorkflowExecutionAlreadyStarted e) {
            // already scheduled
        }
        if (Boolean.parseBoolean(env.getOrDefault("LENDING_PORTFOLIO_RUN", "true"))) {
            try { // one run per namespace: an existing one is left alone
                WorkflowClient.start(client.newWorkflowStub(dev.difme.core.saga.lending.PortfolioWorkflow.class, io.temporal.client.WorkflowOptions.newBuilder()
                        .setTaskQueue(dev.difme.core.saga.lending.PortfolioWorkflow.TASK_QUEUE).setWorkflowId(dev.difme.core.saga.lending.PortfolioWorkflow.ID).build())::run,
                        (dev.difme.core.saga.lending.PortfolioWorkflow.State) null);
            } catch (io.temporal.client.WorkflowExecutionAlreadyStarted e) {
                // already running
            }
        }
    }

    /** A deposit into an account that a KYC route opened: its workflow checks the account's limits now. */
    private static void deposited(LoanActivitiesImpl core, WorkflowClient client, String account) {
        try {
            String ext = core.call("GET", "savingsaccounts/" + account, null).path("externalId").asText("");
            if (ext.startsWith("kyc-")) client.newWorkflowStub(dev.difme.core.common.process.KycOnboardingWorkflow.class, ext).ledgerChanged();
        } catch (io.temporal.client.WorkflowNotFoundException e) {
            // the route has ended: fully verified, or closed
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void stop(@Observes ShutdownEvent ev) {
        if (loanEvents != null) loanEvents.stop();
        if (factory != null) factory.shutdown();
    }
}
