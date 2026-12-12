package dev.difme.spec.smt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The solvers and the proof checker, each run as its own process on a script in a private scratch directory, with a
 * time limit and a bound on what it may print. Z3 (MIT) answers sat/unsat and gives models; cvc5 (BSD-3-Clause) gives
 * an unsat proof in its CPC format; Ethos (BSD-3-Clause) checks that proof against cvc5's CPC rules and against the
 * script itself ({@code --reference}), so an unsat answer is believed only once a checker that is not the solver agrees.
 */
public final class Solvers {
    /** What a solver may print before it is stopped (a CPC proof of a template-sized problem is far smaller). */
    static final int MAX_OUTPUT = 8 << 20;

    public enum Answer { SAT, UNSAT, UNKNOWN }

    public record Result(Answer answer, Map<String, Long> model, String detail) {}

    /** A checked refutation: the CPC proof (as Ethos read it) and the checker's verdict. */
    public record Proof(boolean checked, String proof, String detail) {}

    public record Paths(Path z3, Path cvc5, Path ethos, Path cpcSignature) {}

    private final Paths paths;
    private final Duration limit;

    public Solvers(Paths paths, Duration limit) {
        this.paths = paths;
        this.limit = limit;
    }

    /** Z3 on {@code script + (check-sat)}; when sat, the values of {@code consts} through {@code get-value}. */
    public Result z3(String script, List<String> consts) {
        StringBuilder s = new StringBuilder(script).append("(check-sat)\n");
        if (!consts.isEmpty()) s.append("(get-value (").append(String.join(" ", consts)).append("))\n");
        Run r = run(List.of(paths.z3().toString(), "-smt2", "-T:" + Math.max(1, limit.toSeconds()), "script.smt2"),
                Map.of("script.smt2", s.toString()));
        if (r.failure != null) return new Result(Answer.UNKNOWN, Map.of(), r.failure);
        String out = r.stdout.strip();
        if (out.startsWith("unsat")) return new Result(Answer.UNSAT, Map.of(), "z3: unsat");
        if (!out.startsWith("sat")) return new Result(Answer.UNKNOWN, Map.of(), "z3: " + first(out));
        return new Result(Answer.SAT, values(out.substring(3), consts), "z3: sat");
    }

    /** A cvc5 refutation of {@code script}, checked by Ethos with the script as the reference. */
    public Proof refute(String script, List<String> consts) {
        String reference = script + "(check-sat)\n";
        Run c = run(List.of(paths.cvc5().toString(), "--lang=smt2", "--tlimit=" + limit.toMillis(), "--dump-proofs",
                "--proof-format-mode=cpc", "script.smt2"), Map.of("script.smt2", reference));
        if (c.failure != null) return new Proof(false, null, "cvc5: " + c.failure);
        String out = c.stdout;
        // "unsat", then the proof as one parenthesised list of commands, one per line
        if (!out.startsWith("unsat\n(\n") || !out.endsWith("\n)\n")) return new Proof(false, null, "cvc5: no proof (" + first(out) + ")");
        String body = out.substring("unsat\n(\n".length(), out.length() - ")\n".length());
        // The script declares the constants and Ethos reads them from the reference; a proof that declares them again
        // makes new symbols, and its assumptions then no longer match the script's assertions.
        List<String> lines = new ArrayList<>();
        for (String line : body.split("\n", -1)) {
            Matcher m = DECLARE_INT.matcher(line);
            if (m.matches() && consts.contains(m.group(1))) continue;
            lines.add(line);
        }
        String proof = String.join("\n", lines);
        Run e = run(List.of(paths.ethos().toString(), "--include=" + paths.cpcSignature().resolve("Cpc.eo"), "--reference=script.smt2",
                "--require-proof-of-false", "proof.cpc"), Map.of("script.smt2", reference, "proof.cpc", proof));
        if (e.failure != null) return new Proof(false, proof, "ethos: " + e.failure);
        boolean ok = e.exit == 0 && e.stdout.strip().equals("correct");
        return new Proof(ok, proof, "ethos: " + first(e.stdout.isBlank() ? e.stderr : e.stdout));
    }

    private static final Pattern DECLARE_INT = Pattern.compile("\\(declare-const ([a-z][a-z0-9_]*) Int\\)");
    private static final Pattern VALUE = Pattern.compile("\\(([a-z][a-z0-9_]*) (\\d+|\\(- (\\d+)\\))\\)");

    /** Z3's {@code get-value} answer: {@code ((x 3) (y (- 2)))}. A constant it leaves out is a parse failure. */
    static Map<String, Long> values(String text, List<String> consts) {
        Map<String, Long> m = new LinkedHashMap<>();
        Matcher v = VALUE.matcher(text);
        while (v.find()) m.put(v.group(1), v.group(3) != null ? -Long.parseLong(v.group(3)) : Long.parseLong(v.group(2)));
        for (String c : consts) if (!m.containsKey(c)) throw new IllegalStateException("z3 gave no value for " + c);
        return m;
    }

    private static String first(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        t = nl < 0 ? t : t.substring(0, nl);
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }

    // ---- processes ----------------------------------------------------------------------------------------------

    private record Run(int exit, String stdout, String stderr, String failure) {}

    private Run run(List<String> cmd, Map<String, String> files) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("spec-");
            for (Map.Entry<String, String> f : files.entrySet()) Files.writeString(dir.resolve(f.getKey()), f.getValue(), StandardCharsets.UTF_8);
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
            pb.environment().clear();
            Process p = pb.start();
            p.getOutputStream().close();
            CompletableFuture<byte[]> out = CompletableFuture.supplyAsync(() -> drain(p.getInputStream()));
            CompletableFuture<byte[]> err = CompletableFuture.supplyAsync(() -> drain(p.getErrorStream()));
            // the solvers' own limits come first; this one also covers the checker and a solver that ignores its limit
            if (!p.waitFor(limit.toMillis() + 5_000, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return new Run(-1, "", "", "time limit (" + limit.toSeconds() + " s) exceeded");
            }
            byte[] o = out.join(), e = err.join();
            if (o.length > MAX_OUTPUT) return new Run(p.exitValue(), "", "", "output larger than " + MAX_OUTPUT + " bytes");
            return new Run(p.exitValue(), new String(o, StandardCharsets.UTF_8), new String(e, StandardCharsets.UTF_8), null);
        } catch (IOException e) {
            return new Run(-1, "", "", "could not run " + Path.of(cmd.get(0)).getFileName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Run(-1, "", "", "interrupted");
        } finally {
            if (dir != null) delete(dir);
        }
    }

    /** Reads to the end, keeping at most {@link #MAX_OUTPUT} + 1 bytes (one more says it was too much). */
    private static byte[] drain(InputStream in) {
        try (in) {
            byte[] kept = in.readNBytes(MAX_OUTPUT + 1);
            in.transferTo(java.io.OutputStream.nullOutputStream());
            return kept;
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private static void delete(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        } catch (IOException ignored) {
            // a scratch directory under the temp dir; the next start of the pod clears it
        }
    }
}
