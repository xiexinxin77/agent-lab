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

    /** 一次性返回完整结果 */
    LlmResponse chat(List<ObjectNode> messages, ArrayNode tools);

    /**
     * 流式调用：生成过程中通过 listener 推送文字片段，结束后仍然返回拼好的完整结果
     * （工具调用要等参数全部到齐才能执行，所以 Agent 主循环的逻辑不变）。
     * 默认实现不流式，直接调用 {@link #chat(List, ArrayNode)}。
     */
    default LlmResponse chat(List<ObjectNode> messages, ArrayNode tools, LlmStreamListener listener) {
        return chat(messages, tools);
    }
}
