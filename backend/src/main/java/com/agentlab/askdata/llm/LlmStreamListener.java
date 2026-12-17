package com.agentlab.askdata.llm;

/**
 * 流式调用时，模型每吐出一小段文字就回调一次。
 * 注意：content 在流的过程中还不知道是“最终回答”还是“调用工具前说的话”，要等流结束看有没有 tool_calls 才知道。
 */
public interface LlmStreamListener {
    /** 推理模型的思考过程片段（reasoning_content） */
    default void onReasoningDelta(String delta) {}

    /** 正文片段（content） */
    default void onContentDelta(String delta) {}
}
