package com.agentlab.askdata.tool;

import com.agentlab.askdata.memory.LongTermMemory;
import com.agentlab.askdata.memory.MemoryItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 主动检索记忆。和“每次提问自动召回”形成对比：
 * 自动召回 = 框架替模型决定看什么；工具检索 = 模型自己决定什么时候查、查什么。
 */
@Component
@Order(5)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class SearchMemoryTool implements AgentTool {

    private final LongTermMemory memory;

    public SearchMemoryTool(LongTermMemory memory) {
        this.memory = memory;
    }

    @Override
    public String name() { return "search_memory"; }

    @Override
    public String description() {
        return "按关键词检索长期记忆中的业务口径、用户偏好和经验。遇到不确定含义的业务名词（如某个指标的计算口径）时使用。";
    }

    @Override
    public ObjectNode parameters() {
        return Schema.object().string("query", "检索词，如 “复购率”", true).build();
    }

    @Override
    public ToolResult execute(JsonNode args) {
        List<MemoryItem> hits = memory.search(args.path("query").asText(""), 5);
        if (hits.isEmpty()) {
            return ToolResult.ok("没有找到相关记忆", hits);
        }
        StringBuilder sb = new StringBuilder();
        for (MemoryItem m : hits) {
            sb.append("- [").append(m.getCategory()).append("] ").append(m.getContent()).append('\n');
        }
        return ToolResult.ok(sb.toString(), hits);
    }
}
