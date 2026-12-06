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

    /** The Temporal client (null until started): the lending resource queries and signals through it. */
    public WorkflowClient client() { return client; }

    private volatile dev.difme.core.saga.lending.FineractBook.Api fineract;
    private volatile dev.difme.core.saga.lending.LendingPolicy policy;

    /** Fineract, as the loan activities call it (null until started): the lending resource restructures through it. */
    public dev.difme.core.saga.lending.FineractBook.Api fineract() { return fineract; }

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
        LoanActivitiesImpl loans = new LoanActivitiesImpl(
                env.getOrDefault("FINERACT_URL", "http://fineract.rails.svc:8080/fineract-provider"), env.get("FINERACT_TOKEN_URL"),
                env.get("FINERACT_CLIENT_ID"), env.get("FINERACT_CLIENT_SECRET"), env.get("FINERACT_BASIC_AUTH"),
                Long.parseLong(env.getOrDefault("LOAN_PRODUCT_ID", "0")), env.get("TAZAMA_TMS_URL"), env.get("TAZAMA_ADMIN_URL"))
                .productNamed(env.getOrDefault("LOAN_PRODUCT_NAME", "DIFME term loan"));
        factory.newWorker(dev.difme.core.common.process.LoanActivities.TASK_QUEUE).registerActivitiesImplementations(loans);
        // Portfolio (ADR-025): the daily IRAC / provisioning / collections run over the Fineract book
        var policy = dev.difme.core.saga.lending.LendingPolicy.load();
        this.policy = policy;
        this.fineract = loans::call;
        var portfolio = factory.newWorker(dev.difme.core.saga.lending.PortfolioWorkflow.TASK_QUEUE);
        portfolio.registerWorkflowImplementationTypes(dev.difme.core.saga.lending.PortfolioWorkflowImpl.class);
        portfolio.registerActivitiesImplementations(new dev.difme.core.saga.lending.PortfolioActivities(policy,
                loans::call, env.getOrDefault("LOAN_CURRENCY", "INR")));   // also the co-lending pay-out (Settlement) and Refresh
        factory.start();
        // Fineract's loan events (ADR-025): changed loans refresh the collections queue between daily runs
        String kafka = env.get("KAFKA_BOOTSTRAP");
        if (kafka != null && !kafka.isBlank()) {
            loanEvents = new dev.difme.core.saga.lending.LoanEventsConsumer(kafka, env.getOrDefault("LOAN_EVENTS_TOPIC", "fineract.loan-events.v1"), this::client);
            Thread.ofPlatform().daemon().name("loan-events").start(loanEvents);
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

    void stop(@Observes ShutdownEvent ev) {
        if (loanEvents != null) loanEvents.stop();
        if (factory != null) factory.shutdown();
    }
}
