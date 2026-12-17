package com.agentlab.askdata.agent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent 运行过程中推给前端的事件，前端据此画出“思考链路”。
 * type 取值：
 *   memory_recall  召回了哪些长期记忆
 *   compaction     短期记忆被压缩成摘要
 *   step           第 N 次调用模型
 *   reasoning_delta 流式：思考过程片段
 *   content_delta  流式：正文片段（之后由 text 或 answer 定性）
 *   reasoning      推理模型的思考过程（reasoning_content，完整）
 *   text           模型在调用工具前说的话
 *   tool_call      模型请求调用工具
 *   tool_result    工具执行结果
 *   answer         最终回答
 *   error          出错
 *   done           结束（带 token 用量）
 */
public class AgentEvent {
    private final String type;
    private final Map<String, Object> data = new LinkedHashMap<>();

    private AgentEvent(String type) {
        this.type = type;
    }

    public static AgentEvent of(String type) {
        return new AgentEvent(type);
    }

    public AgentEvent with(String key, Object value) {
        data.put(key, value);
        return this;
    }

    public String getType() { return type; }
    public Map<String, Object> getData() { return data; }
}
