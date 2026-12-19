package com.querysmith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LabRowEstimateTest {
    @Test
    void flagsClosedTicketScanInTheMeasuredReportPlan() throws IOException {
        var findings = readPlan("closed-tickets").rowEstimateFindings();
        assertTrue(findings.stream().anyMatch(node ->
                node.type().equals("Seq Scan") && node.planRows() == 1
                        && node.actualRows().orElseThrow() == 300_000));
    }

    @Test
    void limitedOrdersPlanHasNoRowEstimateFinding() throws IOException {
        assertTrue(readPlan("limited-orders").rowEstimateFindings().isEmpty());
    }

    private PlanNode readPlan(String name) throws IOException {
        try (var input = getClass().getResourceAsStream("/plans/" + name + ".json")) {
            assertNotNull(input);
            return PlanNode.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
