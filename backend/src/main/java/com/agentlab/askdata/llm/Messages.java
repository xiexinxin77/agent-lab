package com.agentlab.askdata.llm;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 构造 OpenAI 协议消息的小工具。四种角色就是全部的“对话协议”。 */
public final class Messages {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private Messages() {}

    public static ObjectNode system(String content) { return of("system", content); }

    public static ObjectNode user(String content) { return of("user", content); }

    public static ObjectNode assistant(String content) { return of("assistant", content); }

    /** 工具执行结果，必须带上对应的 tool_call_id，模型靠它把结果和调用对上 */
    public static ObjectNode tool(String toolCallId, String content) {
        ObjectNode n = of("tool", content);
        n.put("tool_call_id", toolCallId);
        return n;
    }

    private static ObjectNode of(String role, String content) {
        ObjectNode n = F.objectNode();
        n.put("role", role);
        n.put("content", content);
        return n;
    }
}
