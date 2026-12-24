package dev.difme.spec.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import dev.difme.spec.audit.Audit;
import dev.difme.spec.front.FrontDoor;
import dev.difme.spec.front.Ports;
import dev.difme.spec.pack.Packs;
import dev.difme.spec.smt.Direct;
import dev.difme.spec.smt.Normal;
import dev.difme.spec.smt.Solvers;
import dev.difme.spec.store.Db;
import dev.difme.spec.store.Intents;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import java.net.URI;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Builds the front door from configuration; the ports are default beans, so tests can put their own in place. */
@ApplicationScoped
public class Wiring {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ConfigProperty(name = "difme.spec.db.url") String dbUrl;
    @ConfigProperty(name = "difme.spec.db.user") String dbUser;
    @ConfigProperty(name = "difme.spec.db.password") Optional<String> dbPassword;
    @ConfigProperty(name = "difme.spec.db.pool", defaultValue = "4") int dbPool;
    @ConfigProperty(name = "difme.spec.packs") List<String> packIds;
    @ConfigProperty(name = "difme.spec.z3") String z3;
    @ConfigProperty(name = "difme.spec.cvc5") String cvc5;
    @ConfigProperty(name = "difme.spec.ethos") String ethos;
    @ConfigProperty(name = "difme.spec.cpc-signature") String cpc;
    @ConfigProperty(name = "difme.spec.solver-timeout-s", defaultValue = "20") int solverTimeout;
    @ConfigProperty(name = "difme.spec.kernel.smt-model") Optional<String> kernelDigest;
    @ConfigProperty(name = "difme.spec.max-ttl-s", defaultValue = "2592000") long maxTtl;
    @ConfigProperty(name = "difme.spec.vc-url") String vcUrl;
    @ConfigProperty(name = "difme.spec.exchange-url") String exchangeUrl;

    @Produces
    @ApplicationScoped
    Db db() throws SQLException {
        return new Db(dbUrl, dbUser, dbPassword.orElse(""), dbPool);
    }

    void close(@Disposes Db db) {
        db.close();
    }

    // bean types come from the return types, so one Http class serves both ports without making them ambiguous
    @Produces
    @ApplicationScoped
    @DefaultBean
    Ports.Mandates mandates() {
        return new Ports.Http(URI.create(vcUrl), URI.create(exchangeUrl));
    }

    @Produces
    @ApplicationScoped
    @DefaultBean
    Ports.Providers providers() {
        return new Ports.Http(URI.create(vcUrl), URI.create(exchangeUrl));
    }

    /** The configured digest, else what the exchange says its verifier serves. */
    @Produces
    @ApplicationScoped
    @DefaultBean
    Ports.Kernels kernels() {
        Ports.Kernels asked = new Ports.Http(URI.create(vcUrl), URI.create(exchangeUrl));
        return kernelDigest.isPresent() ? name -> kernelDigest.get() : asked;
    }

    @Produces
    @ApplicationScoped
    Packs packs() {
        return Packs.load(packIds, Wiring.class.getClassLoader());
    }

    @Produces
    @ApplicationScoped
    FrontDoor frontDoor(Packs packs, Ports.Mandates mandates, Ports.Providers providers, Ports.Kernels kernels, Db db) {
        Solvers solvers = new Solvers(new Solvers.Paths(Path.of(z3), Path.of(cvc5), Path.of(ethos), Path.of(cpc)), Duration.ofSeconds(solverTimeout));
        return new FrontDoor(packs, mandates, providers, new Audit(solvers, new Direct(), new Normal()), new Intents(db), taskSpecSchema(),
                new FrontDoor.Config(kernels, maxTtl), () -> System.currentTimeMillis() / 1000);
    }

    /** Validation against api/jsonschema/difme.task.spec.v1.json, bundled on the class path; nothing is fetched. */
    public static Function<Map<String, Object>, List<String>> taskSpecSchema() {
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                b -> b.schemaIdResolvers(r -> r.mapPrefix("https://schemas.difme.local/", "classpath:jsonschema/")));
        Schema taskSpec = registry.getSchema(SchemaLocation.of("https://schemas.difme.local/difme.task.spec.v1.json"));
        return spec -> taskSpec.validate(JSON.valueToTree(spec)).stream().map(Error::getMessage).toList();
    }
}
