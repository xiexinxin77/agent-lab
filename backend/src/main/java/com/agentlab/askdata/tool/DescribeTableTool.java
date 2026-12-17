package com.agentlab.askdata.tool;

import com.agentlab.askdata.sql.SchemaService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
@Order(2)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class DescribeTableTool implements AgentTool {

    private final SchemaService schema;
    private final ObjectMapper mapper;

    public DescribeTableTool(SchemaService schema, ObjectMapper mapper) {
        this.schema = schema;
        this.mapper = mapper;
    }

    @Override
    public String name() { return "describe_table"; }

    @Override
    public String description() {
        return "查看一张或多张表的字段（名称、类型、注释）和 3 行样例数据。写 SQL 前必须先确认用到的字段确实存在。";
    }

    @Override
    public ObjectNode parameters() {
        return Schema.object()
                .stringArray("tables", "要查看的表名列表，例如 [\"orders\", \"customer\"]", true)
                .build();
    }

    @Override
    public ToolResult execute(JsonNode args) {
        List<Object> out = new ArrayList<>();
        for (JsonNode t : args.path("tables")) {
            try {
                out.add(schema.describeTable(t.asText()));
            } catch (Exception e) {
                out.add(java.util.Collections.singletonMap("error", e.getMessage()));
            }
        }
        if (out.isEmpty()) {
            return ToolResult.error("参数 tables 不能为空");
        }
        try {
            return ToolResult.ok(mapper.writeValueAsString(out), out);
        } catch (Exception e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
