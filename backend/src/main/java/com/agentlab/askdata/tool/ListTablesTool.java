package com.agentlab.askdata.tool;

import com.agentlab.askdata.sql.SchemaService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@Order(1)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class ListTablesTool implements AgentTool {

    private final SchemaService schema;
    private final ObjectMapper mapper;

    public ListTablesTool(SchemaService schema, ObjectMapper mapper) {
        this.schema = schema;
        this.mapper = mapper;
    }

    @Override
    public String name() { return "list_tables"; }

    @Override
    public String description() {
        return "列出业务数据库中所有的表及其中文说明。回答数据问题前，如果还不清楚有哪些表，先调用它。";
    }

    @Override
    public ObjectNode parameters() { return Schema.object().build(); }

    @Override
    public ToolResult execute(JsonNode args) {
        try {
            List<Map<String, Object>> tables = schema.listTables();
            return ToolResult.ok(mapper.writeValueAsString(tables), tables);
        } catch (Exception e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
