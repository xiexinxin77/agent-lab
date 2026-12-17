package com.agentlab.askdata;

import com.agentlab.askdata.llm.LlmClient;
import com.agentlab.askdata.tool.RenderChartTool;
import com.agentlab.askdata.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class RenderChartToolTest {

    @MockBean
    LlmClient llm;

    @Autowired
    RenderChartTool tool;

    @Autowired
    ObjectMapper mapper;

    @Test
    void barChartWithSeriesUsesRealData() {
        ToolResult r = run("bar",
                "SELECT p.category, o.channel, SUM(oi.quantity * oi.unit_price) AS gmv "
                        + "FROM orders o JOIN order_item oi ON oi.order_id = o.id JOIN product p ON p.id = oi.product_id "
                        + "WHERE o.status = 'PAID' GROUP BY p.category, o.channel ORDER BY p.category",
                "CATEGORY", "gmv", "channel");
        assertFalse(r.isError(), r.getForModel());
        Map<?, ?> chart = (Map<?, ?>) r.getForUi();
        assertEquals("category", chart.get("x"));             // 列名大小写被规范化
        assertEquals(15, ((List<?>) chart.get("rows")).size()); // 5 个品类 × 3 个渠道
        assertTrue(((List<?>) ((List<?>) chart.get("rows")).get(0)).get(2) instanceof Number);
        assertTrue(r.getForModel().contains("{{chart:" + chart.get("id") + "}}"));
        // 发给模型的数字是普通写法，不是科学计数法
        assertFalse(r.getForModel().matches("(?s).*\\dE[+-]?\\d.*"), r.getForModel());
    }

    @Test
    void pieWithTooManySlicesIsRejected() {
        ToolResult r = run("pie", "SELECT name, price FROM product", "name", "price", null);
        assertTrue(r.isError());
        assertTrue(r.getForModel().contains("bar"));
    }

    @Test
    void unknownColumnAndWritesAreRejected() {
        assertTrue(run("line", "SELECT status, COUNT(*) c FROM orders GROUP BY status", "status", "nope", null).isError());
        assertTrue(run("bar", "DELETE FROM orders", "a", "b", null).isError());
    }

    @Test
    void kpiNeedsNoX() {
        ToolResult r = run("kpi", "SELECT SUM(amount) AS gmv FROM orders WHERE status = 'PAID'", null, "gmv", null);
        assertFalse(r.isError(), r.getForModel());
    }

    private ToolResult run(String type, String sql, String x, String y, String series) {
        ObjectNode args = mapper.createObjectNode();
        args.put("chart_type", type);
        args.put("title", "test");
        args.put("sql", sql);
        if (x != null) args.put("x", x);
        args.putArray("y").add(y);
        if (series != null) args.put("series", series);
        return tool.execute(args);
    }
}
