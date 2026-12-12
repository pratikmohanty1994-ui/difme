package dev.difme.core.saga.lending;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fineract's built-in portfolio reports for the back-office (ADR-025), read-only, behind the back-office-lending route:
 * portfolio at risk, ageing (detail and summary by months in arrears) and expected payments by date. Only these named
 * reports run, with fixed parameters (the head office and everything under it); the dates are the only input.
 */
@Path("/v1/lending/reports")
@Produces(MediaType.APPLICATION_JSON)
public class LendingReports {
    @Inject dev.difme.core.saga.WorkerSetup temporal;

    /** A report as columns and rows (values as Fineract gives them). */
    public record Table(String report, List<String> columns, List<List<Object>> rows) {}

    record Spec(String fineractName, Map<String, String> params, boolean dated) {}

    static final Map<String, Spec> REPORTS = Map.of(
            // PAR type 4: principal, interest, fees and penalties overdue over outstanding
            "portfolio-at-risk", new Spec("Portfolio at Risk", Map.of("R_currencyId", "-1", "R_fundId", "-1", "R_loanOfficerId", "-1",
                    "R_loanProductId", "-1", "R_loanPurposeId", "-1", "R_parType", "4"), false),
            "aging-detail", new Spec("Aging Detail", Map.of(), false),
            "aging-summary", new Spec("Aging Summary (Arrears in Months)", Map.of("R_currencyId", "-1"), false),
            "expected-payments", new Spec("Expected Payments By Date - Basic", Map.of("R_loanOfficerId", "-1"), true));

    @GET
    @Path("/{name}")
    public Table run(@PathParam("name") String name, @QueryParam("from") String from, @QueryParam("to") String to) {
        Spec s = REPORTS.get(name);
        if (s == null) throw new WebApplicationException("reports: " + String.join(", ", new java.util.TreeSet<>(REPORTS.keySet())), 404);
        FineractBook.Api api = temporal.fineract();
        LendingPolicy p = temporal.policy();
        if (api == null || p == null) throw new WebApplicationException("not started", 503);
        Map<String, String> q = new LinkedHashMap<>(s.params());
        q.put("R_officeId", Long.toString(p.gl().officeId()));
        if (s.dated()) {
            LocalDate a, b;
            try {
                a = from == null ? LocalDate.now(PortfolioWorkflowImpl.ZONE) : LocalDate.parse(from);
                b = to == null ? a.plusDays(30) : LocalDate.parse(to);
            } catch (java.time.format.DateTimeParseException e) {
                throw new WebApplicationException("from, to: yyyy-MM-dd", 400);
            }
            if (b.isBefore(a) || b.isAfter(a.plusDays(366))) throw new WebApplicationException("to: after from, within a year", 400);
            q.put("R_startDate", a.toString());
            q.put("R_endDate", b.toString());
        }
        try {
            return table(name, api.call("GET", path(s.fineractName(), q), null));
        } catch (java.io.IOException e) {
            // Fineract's answer in the body (a plain WebApplicationException message is not sent): status and error only
            String why = String.valueOf(e.getMessage());
            throw new WebApplicationException(jakarta.ws.rs.core.Response.status(502).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "Fineract report " + name, "detail", why.length() > 500 ? why.substring(0, 500) : why)).build());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebApplicationException(503);
        }
    }

    static String path(String report, Map<String, String> params) {
        StringBuilder b = new StringBuilder("runreports/").append(URLEncoder.encode(report, StandardCharsets.UTF_8).replace("+", "%20"))
                // the generic result set carries columnHeaders even with no rows; =false answers a bare array of row objects
                .append("?genericResultSet=true");
        new java.util.TreeMap<>(params).forEach((k, v) -> b.append('&').append(k).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        return b.toString();
    }

    static Table table(String name, JsonNode r) {
        List<String> cols = new ArrayList<>();
        for (JsonNode h : r.path("columnHeaders")) cols.add(h.path("columnName").asText());
        List<List<Object>> rows = new ArrayList<>();
        for (JsonNode d : r.path("data")) {
            List<Object> row = new ArrayList<>();
            for (JsonNode v : d.path("row")) row.add(v.isNull() ? null : v.isNumber() ? v.numberValue() : v.asText());
            rows.add(row);
        }
        return new Table(name, cols, rows);
    }
}
