package com.agentlab.askdata.llm;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * 大模型客户端抽象。Agent 只依赖这个接口，换模型厂商 / 写单测 mock 都很方便。
 *
 * @param messages 完整对话（system / user / assistant / tool 消息）
 * @param tools    可用工具的 JSON Schema 列表；传 null 表示这次不允许调用工具
 */
public interface LlmClient {
    LlmResponse chat(List<ObjectNode> messages, ArrayNode tools);
}
