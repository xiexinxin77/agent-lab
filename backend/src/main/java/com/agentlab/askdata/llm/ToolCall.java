package com.agentlab.askdata.llm;

/**
 * 模型发起的一次函数调用。对应 OpenAI 协议里 assistant 消息的 tool_calls[i]：
 * <pre>
 * {"id": "call_xxx", "type": "function",
 *  "function": {"name": "run_sql", "arguments": "{\"sql\": \"SELECT ...\"}"}}
 * </pre>
 * 注意 arguments 是一个 JSON <b>字符串</b>，需要再解析一次，而且模型可能生成不合法的 JSON。
 */
public class ToolCall {
    private final String id;
    private final String name;
    private final String arguments;

    public ToolCall(String id, String name, String arguments) {
        this.id = id;
        this.name = name;
        this.arguments = arguments;
    }

    public String getId() { return id; }
    public String getName() { return name; }
    public String getArguments() { return arguments; }
}
