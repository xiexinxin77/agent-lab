package com.agentlab.askdata.llm;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/** 一次 chat/completions 调用的结果（只取 choices[0]）。 */
public class LlmResponse {
    /** 原样的 assistant 消息，要追加回对话历史 */
    private final ObjectNode assistantMessage;
    private final String content;
    /** DeepSeek-R1 / QwQ 等推理模型会返回思考过程，其他模型为 null */
    private final String reasoningContent;
    private final List<ToolCall> toolCalls;
    /** stop / tool_calls / length / content_filter */
    private final String finishReason;
    private final int promptTokens;
    private final int completionTokens;

    public LlmResponse(ObjectNode assistantMessage, String content, String reasoningContent,
                       List<ToolCall> toolCalls, String finishReason, int promptTokens, int completionTokens) {
        this.assistantMessage = assistantMessage;
        this.content = content;
        this.reasoningContent = reasoningContent;
        this.toolCalls = toolCalls;
        this.finishReason = finishReason;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
    }

    public boolean hasToolCalls() { return toolCalls != null && !toolCalls.isEmpty(); }
    public ObjectNode getAssistantMessage() { return assistantMessage; }
    public String getContent() { return content; }
    public String getReasoningContent() { return reasoningContent; }
    public List<ToolCall> getToolCalls() { return toolCalls; }
    public String getFinishReason() { return finishReason; }
    public int getPromptTokens() { return promptTokens; }
    public int getCompletionTokens() { return completionTokens; }
}
