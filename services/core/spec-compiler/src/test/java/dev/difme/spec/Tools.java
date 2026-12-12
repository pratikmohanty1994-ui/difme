package dev.difme.spec;

import dev.difme.spec.smt.Solvers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Assumptions;

/**
 * The solvers for tests that run them: SPEC_Z3, SPEC_CVC5, SPEC_ETHOS and SPEC_CPC_SIGNATURE (the directory holding
 * Cpc.eo). Without them those tests are skipped, unless SPEC_REQUIRE_SOLVERS=1 (the image build), where they fail.
 */
public final class Tools {
    private Tools() {}

    public static Solvers solvers() {
        Path z3 = path("SPEC_Z3"), cvc5 = path("SPEC_CVC5"), ethos = path("SPEC_ETHOS"), cpc = path("SPEC_CPC_SIGNATURE");
        boolean present = z3 != null && cvc5 != null && ethos != null && cpc != null && Files.isRegularFile(cpc.resolve("Cpc.eo"));
        if (!present && "1".equals(System.getenv("SPEC_REQUIRE_SOLVERS"))) throw new IllegalStateException("solvers required but not configured");
        Assumptions.assumeTrue(present, "solvers not configured (SPEC_Z3, SPEC_CVC5, SPEC_ETHOS, SPEC_CPC_SIGNATURE)");
        return new Solvers(new Solvers.Paths(z3, cvc5, ethos, cpc), Duration.ofSeconds(20));
    }

    private static Path path(String env) {
        String v = System.getenv(env);
        return v == null || v.isBlank() || !Files.exists(Path.of(v)) ? null : Path.of(v);
    }
}
