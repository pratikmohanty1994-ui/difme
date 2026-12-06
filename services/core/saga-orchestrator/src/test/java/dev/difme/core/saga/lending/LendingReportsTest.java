package dev.difme.core.saga.lending;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LendingReportsTest {
    @Test
    void reportsRunByTheirFineractNamesWithFixedParameters() {
        var s = LendingReports.REPORTS.get("portfolio-at-risk");
        String p = LendingReports.path(s.fineractName(), Map.of("R_officeId", "1", "R_parType", "4"));
        assertEquals("runreports/Portfolio%20at%20Risk?genericResultSet=false&R_officeId=1&R_parType=4", p);
        assertTrue(LendingReports.path("Aging Summary (Arrears in Months)", Map.of()).startsWith("runreports/Aging%20Summary%20%28Arrears%20in%20Months%29?"));
    }

    @Test
    void fineractsResultSetBecomesColumnsAndRows() throws Exception {
        var r = LendingPolicy.JSON.readTree("""
            {"columnHeaders":[{"columnName":"Currency"},{"columnName":"Portfolio at Risk %"}],
             "data":[{"row":["INR","4.25"]},{"row":["USD",null]}]}""");
        var t = LendingReports.table("portfolio-at-risk", r);
        assertEquals(List.of("Currency", "Portfolio at Risk %"), t.columns());
        assertEquals(List.of("INR", "4.25"), t.rows().get(0));
        assertNull(t.rows().get(1).get(1));
    }
}
