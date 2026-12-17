package com.agentlab.askdata.tool;

import com.agentlab.askdata.memory.LongTermMemory;
import com.agentlab.askdata.memory.MemoryItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(6)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class SaveMemoryTool implements AgentTool {

    private final LongTermMemory memory;

    public SaveMemoryTool(LongTermMemory memory) {
        this.memory = memory;
    }

    @Override
    public String name() { return "save_memory"; }

    @Override
    public String description() {
        return "把值得长期记住的信息存入长期记忆，以后的会话也能用到。适用场景："
                + "用户定义或纠正了某个业务口径（如“活跃用户指近 30 天下过单的用户”）、"
                + "用户表达了稳定的偏好（如“金额都用万元展示”）、"
                + "你发现了容易出错的数据细节。不要保存一次性的查询结果。";
    }

    @Override
    public ObjectNode parameters() {
        return Schema.object()
                .stringEnum("category", "glossary=业务口径，preference=用户偏好，lesson=经验教训", true,
                        "glossary", "preference", "lesson")
                .string("content", "要记住的内容，写成一句完整、可独立理解的话", true)
                .string("keywords", "检索用关键词，逗号分隔，如 “活跃用户,活跃,DAU”", true)
                .build();
    }

    @Override
    public ToolResult execute(JsonNode args) {
        String content = args.path("content").asText("").trim();
        if (content.isEmpty()) {
            return ToolResult.error("content 不能为空");
        }
        MemoryItem saved = memory.save(args.path("category").asText("lesson"), content, args.path("keywords").asText(""));
        return ToolResult.ok("已保存，记忆 id=" + saved.getId(), saved);
    }
}
