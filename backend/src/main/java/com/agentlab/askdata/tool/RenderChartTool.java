package com.agentlab.askdata.tool;

import com.agentlab.askdata.sql.QueryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 生成图表。关键设计：模型只给“SQL + 图表配置”，<b>数据由后端执行 SQL 后直接发给前端</b>，
 * 不经过模型——模型没机会编造或抄错图上的数字，也省 token。
 *
 * 模型拿到图表 id 后，在最终回答里写 {{chart:id}}，前端就把图表渲染在那个位置，
 * 多张图 + 文字解读就组成了一份“报表”。
 *
 * 常见的图表错误在这里直接拦截（而不是只靠提示词）：饼图块数过多、系列过多、数据点过多等。
 */
@Component
@Order(4)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class RenderChartTool implements AgentTool {

    static final int MAX_POINTS = 500;
    static final int MAX_SERIES = 8;
    static final int MAX_PIE_SLICES = 6;
    private static final int PREVIEW_ROWS = 50;

    private final QueryService queries;
    private final ObjectMapper mapper;

    public RenderChartTool(QueryService queries, ObjectMapper mapper) {
        this.queries = queries;
        this.mapper = mapper;
    }

    @Override
    public String name() { return "render_chart"; }

    @Override
    public String description() {
        return "执行一条 SELECT 并把结果画成图表展示给用户（图表数据由系统直接取自数据库）。"
                + "用户要图表/报表/趋势/占比/对比时使用。选型：时间趋势用 line；分类对比、排名用 bar"
                + "（分类名较长或较多时设 horizontal=true）；占比且分类不超过 6 个用 pie；单个核心数字用 kpi（指标卡）。"
                + "一张图里的所有 y 列必须是同一单位，量纲不同的指标请分成多张图。"
                + "返回图表 id，在最终回答中写 {{chart:id}} 把图表放到相应位置。";
    }

    @Override
    public ObjectNode parameters() {
        return Schema.object()
                .string("sql", "取图表数据的 SELECT 语句，结果应已聚合好、排好序", true)
                .stringEnum("chart_type", "图表类型", true, "line", "bar", "pie", "kpi")
                .string("title", "图表标题，如“近 6 个月 GMV 趋势（元）”", true)
                .string("x", "作为横轴/分类/饼图标签的列名（kpi 不需要）", false)
                .stringArray("y", "数值列名列表，至少一个；kpi 和 pie 只用第一个", true)
                .string("series", "可选：分组列名。结果是“长表”（如 月份, 品类, 金额）时用它拆成多条线/多组柱，此时 y 只能有一个", false)
                .string("unit", "可选：数值单位，如 元、万元、单、%", false)
                .bool("horizontal", "可选：bar 是否画成横向条形图", false)
                .build();
    }

    @Override
    public ToolResult execute(JsonNode args) {
        String type = args.path("chart_type").asText("");
        String title = args.path("title").asText("").trim();
        if (title.isEmpty()) {
            return ToolResult.error("title 不能为空");
        }

        Map<String, Object> data;
        try {
            data = queries.query(args.path("sql").asText(null), MAX_POINTS);
        } catch (IllegalArgumentException e) {
            return ToolResult.error("SQL 未通过安全检查：" + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("SQL 执行失败：" + QueryService.rootMessage(e));
        }
        @SuppressWarnings("unchecked")
        List<String> columns = (List<String>) data.get("columns");
        @SuppressWarnings("unchecked")
        List<List<Object>> rows = (List<List<Object>>) data.get("rows");

        if (rows.isEmpty()) {
            return ToolResult.error("查询结果为空，没有可画的数据。请检查过滤条件，或直接告诉用户没有数据。");
        }
        if (Boolean.TRUE.equals(data.get("truncated"))) {
            return ToolResult.error("数据点超过 " + MAX_POINTS + " 个，图上看不清。请在 SQL 里进一步聚合（如按周/月汇总、只取 Top N）。");
        }

        // —— 解析并校验列名（大小写不敏感，统一成结果集里的真实列名）——
        List<String> y = new ArrayList<>();
        for (JsonNode n : args.path("y")) {
            String col = resolve(columns, n.asText());
            if (col == null) return ToolResult.error("y 列 " + n.asText() + " 不在查询结果中，结果列为 " + columns);
            y.add(col);
        }
        if (y.isEmpty()) {
            return ToolResult.error("y 至少要有一个数值列");
        }
        String x = null;
        if (!"kpi".equals(type)) {
            x = resolve(columns, args.path("x").asText(""));
            if (x == null) return ToolResult.error(type + " 图需要 x 列，结果列为 " + columns);
        }
        String series = null;
        if (args.hasNonNull("series") && !args.path("series").asText("").isEmpty()) {
            series = resolve(columns, args.path("series").asText());
            if (series == null) return ToolResult.error("series 列 " + args.path("series").asText() + " 不在结果中，结果列为 " + columns);
        }

        List<String> hints = new ArrayList<>();
        switch (type) {
            case "kpi":
                if (rows.size() > 1) hints.add("kpi 只展示第一行的值，其余 " + (rows.size() - 1) + " 行被忽略");
                break;
            case "pie":
                if (rows.size() > MAX_PIE_SLICES) {
                    return ToolResult.error("饼图有 " + rows.size() + " 块，超过 " + MAX_PIE_SLICES
                            + " 块就难以比较。请改用 bar（horizontal=true），或在 SQL 里只保留前 5 名、其余合并为“其他”。");
                }
                int idx = columns.indexOf(y.get(0));
                for (List<Object> r : rows) {
                    Object v = r.get(idx);
                    if (!(v instanceof Number) || ((Number) v).doubleValue() < 0) {
                        return ToolResult.error("饼图的值必须是非负数字，" + y.get(0) + " 列中有 " + v);
                    }
                }
                break;
            case "bar":
            case "line":
                int seriesCount = y.size();
                if (series != null) {
                    if (y.size() != 1) return ToolResult.error("使用 series 分组时 y 只能有一个列");
                    seriesCount = distinct(rows, columns.indexOf(series)).size();
                }
                if (seriesCount > MAX_SERIES) {
                    return ToolResult.error("有 " + seriesCount + " 个系列，超过 " + MAX_SERIES
                            + " 个颜色就分不清了。请只保留最重要的几个，其余合并为“其他”，或拆成多张图。");
                }
                if (rows.size() == 1 && seriesCount == 1) {
                    hints.add("只有一个数据点，用 kpi 指标卡展示会更清楚");
                }
                break;
            default:
                return ToolResult.error("不支持的 chart_type：" + type);
        }

        String id = UUID.randomUUID().toString().substring(0, 6);
        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("id", id);
        chart.put("chart_type", type);
        chart.put("title", title);
        chart.put("x", x);
        chart.put("y", y);
        chart.put("series", series);
        chart.put("unit", args.path("unit").asText(""));
        chart.put("horizontal", args.path("horizontal").asBoolean(false));
        chart.put("columns", columns);
        chart.put("rows", rows);

        // 给模型的回执：图表 id + 数据预览（让它能写解读），但图上的数字它碰不到
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("columns", columns);
        preview.put("rows", rows.size() > PREVIEW_ROWS ? rows.subList(0, PREVIEW_ROWS) : rows);
        preview.put("row_count", rows.size());
        StringBuilder sb = new StringBuilder();
        sb.append("图表已生成，id=").append(id).append("。在最终回答中写 {{chart:").append(id)
                .append("}} 来放置它（单独占一行）。\n");
        for (String h : hints) sb.append("提示：").append(h).append('\n');
        try {
            sb.append("数据：").append(mapper.writeValueAsString(preview));
        } catch (Exception e) {
            return ToolResult.error(e.getMessage());
        }
        return ToolResult.ok(sb.toString(), chart);
    }

    private static String resolve(List<String> columns, String name) {
        if (name == null || name.isEmpty()) return null;
        for (String c : columns) {
            if (c.equalsIgnoreCase(name.trim())) return c;
        }
        return null;
    }

    private static Set<Object> distinct(List<List<Object>> rows, int idx) {
        Set<Object> s = new LinkedHashSet<>();
        for (List<Object> r : rows) s.add(r.get(idx));
        return s;
    }
}
