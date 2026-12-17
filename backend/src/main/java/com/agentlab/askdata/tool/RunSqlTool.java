package com.agentlab.askdata.tool;

import com.agentlab.askdata.config.AskDataProperties;
import com.agentlab.askdata.sql.QueryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
@Order(3)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class RunSqlTool implements AgentTool {

    private final QueryService queries;
    private final ObjectMapper mapper;
    private final int maxRows;

    public RunSqlTool(QueryService queries, ObjectMapper mapper, AskDataProperties props) {
        this.queries = queries;
        this.mapper = mapper;
        this.maxRows = props.getAgent().getMaxResultRows();
    }

    @Override
    public String name() { return "run_sql"; }

    @Override
    public String description() {
        return "在业务数据库上执行一条只读 SELECT 查询并返回结果（最多 " + maxRows + " 行）。"
                + "只允许 SELECT/WITH；出错时会返回错误信息，请根据错误修正 SQL 后重试。";
    }

    @Override
    public ObjectNode parameters() {
        return Schema.object()
                .string("sql", "要执行的 SELECT 语句", true)
                .string("purpose", "这条 SQL 想回答什么，一句话说明（展示给用户看）", false)
                .build();
    }

    @Override
    public ToolResult execute(JsonNode args) {
        Map<String, Object> result;
        try {
            result = queries.query(args.path("sql").asText(null), maxRows);
        } catch (IllegalArgumentException e) {
            return ToolResult.error("SQL 未通过安全检查：" + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("SQL 执行失败：" + QueryService.rootMessage(e));
        }
        try {
            return ToolResult.ok(mapper.writeValueAsString(result), result);
        } catch (Exception e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
