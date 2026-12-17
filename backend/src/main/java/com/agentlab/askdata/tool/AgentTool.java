package com.agentlab.askdata.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 一个可以被模型调用的工具（function）。
 * 模型看到的只有 name + description + parameters(JSON Schema)，
 * 所以 description 要写清楚“什么时候用、返回什么”，这直接决定模型会不会用对。
 */
public interface AgentTool {

    String name();

    String description();

    /** 参数的 JSON Schema，例如 {"type":"object","properties":{"sql":{"type":"string"}},"required":["sql"]} */
    ObjectNode parameters();

    ToolResult execute(JsonNode args);
}
