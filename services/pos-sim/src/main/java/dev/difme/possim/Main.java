package dev.difme.possim;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.difme.hsm.HsmServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * pos-sim HTTP (:8080). DEVICE_HSM_URL (the device's own security module, with a kex-rsa key), ACQUIRER_URL (iso-adapter),
 * ACQUIRER_HSM_URL (terminal key loading), ISSUER_HSM_URL (bureau KEK), EMV_CA_PUBLIC_KEY (base64 X.509; offline data
 * authentication; or EMV_CA_CERT_URL, the network module's /v1/certs/emv-ca), TERMINAL_KSN_BASE (16 hex).
 *   POST /v1/provision          load the bureau KEK and the terminal's DUKPT Initial Key
 *   POST /v1/cards              body: a DIFME-PERSO/1 bureau file (card-issuer POST /v1/perso)
 *   POST /v1/transactions       {"pan","amountMinor","pin","cvn","contactless","capture","currency","psn","remote"}
 *                               remote: DSRP, an in-app payment with the chip cryptogram (no terminal)
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String ca = env.get("EMV_CA_PUBLIC_KEY");
        if ((ca == null || ca.isBlank()) && env.get("EMV_CA_CERT_URL") != null) { // the scheme CA key, as the network publishes it
            for (int i = 0; i < 30 && (ca == null || ca.isBlank()); i++) {
                try {
                    var r = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(env.get("EMV_CA_CERT_URL"))).timeout(java.time.Duration.ofSeconds(10)).build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() == 200) ca = HsmServer.parse(r.body()).get("x5c");
                } catch (IOException e) {
                    System.out.println("pos-sim: EMV CA key: " + e.getMessage());
                }
                if (ca == null || ca.isBlank()) Thread.sleep(2000);
            }
        }
        PosSim sim = new PosSim(env.getOrDefault("DEVICE_HSM_URL", "http://pos-sim-hsm:8080"), env.getOrDefault("ACQUIRER_URL", "http://iso-adapter.acquirer.svc:8080"),
                env.getOrDefault("ACQUIRER_HSM_URL", "http://hsm-acquirer.acquirer.svc:8700"), PosSim.caKey(ca),
                env.getOrDefault("TERMINAL_KSN_BASE", "FFFF000100000001"));
        HttpServer s = serve(sim, env.get("ISSUER_HSM_URL"), env.getOrDefault("HTTP_LISTEN", "0.0.0.0:8080"));
        System.out.println("pos-sim on " + s.getAddress());
    }

    public static HttpServer serve(PosSim sim, String issuerHsm, String listen) throws IOException {
        int i = listen.lastIndexOf(':');
        HttpServer s = HttpServer.create(new InetSocketAddress(listen.substring(0, i), Integer.parseInt(listen.substring(i + 1))), 0);
        s.createContext("/healthz", x -> reply(x, 200, "ok"));
        s.createContext("/v1/", x -> {
            try {
                if (!"POST".equals(x.getRequestMethod())) { reply(x, 405, "{\"error\":\"POST\"}"); return; }
                String body = new String(x.getRequestBody().readNBytes(1 << 20), StandardCharsets.UTF_8);
                switch (x.getRequestURI().getPath()) {
                    case "/v1/provision" -> {
                        String kcv = sim.importBureauKek(issuerHsm);
                        sim.loadTerminalKey();
                        reply(x, 200, HsmServer.toJson(Map.of("kekKcv", kcv, "terminal", "loaded")));
                    }
                    case "/v1/cards" -> reply(x, 200, "{\"loaded\":" + list(sim.loadCards(body)) + "}");
                    case "/v1/transactions" -> {
                        Map<String, String> in = HsmServer.parse(body);
                        long amount = Long.parseLong(body.replaceAll("(?s).*\"amountMinor\"\\s*:\\s*\"?(\\d+).*", "$1"));
                        var r = sim.transact(new PosSim.Txn(in.get("pan"), in.getOrDefault("psn", "00"), amount, in.get("currency"), in.get("pin"),
                                in.get("cvn"), body.matches("(?s).*\"contactless\"\\s*:\\s*true.*"), body.matches("(?s).*\"capture\"\\s*:\\s*true.*"),
                                in.get("merchantId"), in.get("terminalId"), body.matches("(?s).*\"remote\"\\s*:\\s*true.*")));
                        reply(x, 200, json(r));
                    }
                    default -> reply(x, 404, "{\"error\":\"not found\"}");
                }
            } catch (IllegalArgumentException e) {
                reply(x, 400, HsmServer.toJson(Map.of("error", String.valueOf(e.getMessage()).replace('"', '\''))));
            } catch (Exception e) {
                reply(x, 502, HsmServer.toJson(Map.of("error", String.valueOf(e.getMessage()).replace('"', '\''))));
            }
        });
        s.start();
        return s;
    }

    static String list(List<String> l) {
        return l.stream().map(v -> "\"" + v + "\"").reduce((a, b) -> a + "," + b).map(v -> "[" + v + "]").orElse("[]");
    }

    @SuppressWarnings("unchecked")
    static String json(Object o) {
        if (o instanceof Map<?, ?> m) {
            StringBuilder b = new StringBuilder("{");
            new LinkedHashMap<>((Map<String, Object>) m).forEach((k, v) -> b.append(b.length() > 1 ? "," : "").append('"').append(k).append("\":").append(json(v)));
            return b.append('}').toString();
        }
        if (o instanceof List<?> l) return l.stream().map(Main::json).reduce((a, b) -> a + "," + b).map(v -> "[" + v + "]").orElse("[]");
        if (o instanceof Boolean || o instanceof Number) return o.toString();
        return o == null ? "null" : "\"" + o.toString().replace("\"", "'") + "\"";
    }

    static void reply(HttpExchange x, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("content-type", body.startsWith("{") ? "application/json" : "text/plain");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
        x.close();
    }
}
