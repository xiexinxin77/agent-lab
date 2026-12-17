package com.agentlab.askdata.web;

import com.agentlab.askdata.config.AskDataProperties;
import com.agentlab.askdata.memory.LongTermMemory;
import com.agentlab.askdata.memory.MemoryItem;
import com.agentlab.askdata.sql.SchemaService;
import com.agentlab.askdata.tool.ToolRegistry;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 侧边栏用到的辅助接口：配置状态、表列表、工具定义、长期记忆管理 */
@RestController
@RequestMapping("/api")
public class MetaController {

    private final AskDataProperties props;
    private final SchemaService schema;
    private final ToolRegistry tools;
    private final LongTermMemory memory;

    public MetaController(AskDataProperties props, SchemaService schema, ToolRegistry tools, LongTermMemory memory) {
        this.props = props;
        this.schema = schema;
        this.tools = tools;
        this.memory = memory;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("baseUrl", props.getLlm().getBaseUrl());
        m.put("model", props.getLlm().getModel());
        String key = props.getLlm().getApiKey();
        m.put("apiKeyConfigured", key != null && !key.trim().isEmpty());
        m.put("dialect", schema.dialect());
        return m;
    }

    @GetMapping("/tables")
    public List<Map<String, Object>> tables() {
        return schema.listTables();
    }

    /** 发给模型的 tools 定义，原样展示，方便学习 function calling 的 JSON Schema */
    @GetMapping("/tools")
    public ArrayNode toolSchemas() {
        return tools.schemas();
    }

    @GetMapping("/memories")
    public List<MemoryItem> memories() {
        return memory.list();
    }

    public static class MemoryRequest {
        public String category;
        public String content;
        public String keywords;
    }

    @PostMapping("/memories")
    public MemoryItem addMemory(@RequestBody MemoryRequest req) {
        return memory.save(req.category == null ? "glossary" : req.category, req.content, req.keywords);
    }

    @DeleteMapping("/memories/{id}")
    public void deleteMemory(@PathVariable long id) {
        memory.delete(id);
    }
}
