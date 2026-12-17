package com.agentlab.askdata.tool;

import com.agentlab.askdata.llm.ToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具注册表：Spring 会把所有 AgentTool 实现注入进来。
 * 想加新工具？写一个 @Component 实现 AgentTool 即可，Agent 主循环不用改。
 */
@Component
public class ToolRegistry {

    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private final ObjectMapper mapper;

    public ToolRegistry(List<AgentTool> toolList, ObjectMapper mapper) {
        this.mapper = mapper;
        for (AgentTool t : toolList) {
            tools.put(t.name(), t);
        }
    }

    /** 转成 OpenAI 协议的 tools 字段 */
    public ArrayNode schemas() {
        ArrayNode arr = mapper.createArrayNode();
        for (AgentTool t : tools.values()) {
            ObjectNode item = arr.addObject();
            item.put("type", "function");
            ObjectNode fn = item.putObject("function");
            fn.put("name", t.name());
            fn.put("description", t.description());
            fn.set("parameters", t.parameters());
        }
        return arr;
    }

    public ToolResult execute(ToolCall call) {
        AgentTool tool = tools.get(call.getName());
        if (tool == null) {
            return ToolResult.error("不存在名为 " + call.getName() + " 的工具，可用工具：" + tools.keySet());
        }
        JsonNode args;
        try {
            String raw = call.getArguments();
            args = mapper.readTree(raw == null || raw.trim().isEmpty() ? "{}" : raw);
        } catch (Exception e) {
            return ToolResult.error("参数不是合法 JSON：" + e.getMessage());
        }
        try {
            return tool.execute(args);
        } catch (Exception e) {
            return ToolResult.error(tool.name() + " 执行异常：" + e.getMessage());
        }
    }

    public java.util.Set<String> names() {
        return tools.keySet();
    }
}
