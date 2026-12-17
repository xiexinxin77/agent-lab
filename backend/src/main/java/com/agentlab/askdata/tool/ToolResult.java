package com.agentlab.askdata.tool;

/**
 * 工具执行结果。
 * forModel 会作为 role=tool 的消息回传给模型（模型只看得到这个字符串）；
 * forUi 是给前端展示的结构化数据（比如查询结果表格），不进对话历史。
 */
public class ToolResult {
    private final String forModel;
    private final Object forUi;
    private final boolean error;

    private ToolResult(String forModel, Object forUi, boolean error) {
        this.forModel = forModel;
        this.forUi = forUi;
        this.error = error;
    }

    public static ToolResult ok(String forModel, Object forUi) { return new ToolResult(forModel, forUi, false); }

    public static ToolResult ok(String forModel) { return new ToolResult(forModel, null, false); }

    /** 错误也要回传给模型：它能读懂报错并自我修正，这是 Agent 比“一次性生成 SQL”强的地方 */
    public static ToolResult error(String message) { return new ToolResult("ERROR: " + message, null, true); }

    public String getForModel() { return forModel; }
    public Object getForUi() { return forUi; }
    public boolean isError() { return error; }
}
