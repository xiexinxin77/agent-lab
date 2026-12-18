# 学习指南：从“智能问数”理解 Agent

建议的阅读顺序：**先把项目跑起来问几个问题** → 打开浏览器开发者工具看 `/api/chat` 的事件流 →
对照本文读代码。调试时把日志级别调到 DEBUG 可以看到每次发给模型的完整请求：

```bash
mvn spring-boot:run -Dspring-boot.run.arguments=--logging.level.com.agentlab=DEBUG
```

---

## 1. 大模型只会“说”，不会“做”

大模型的接口本质上就一件事：**输入一组消息，输出一条消息**。它没有记忆、不能联网、不能查数据库。
Agent 系统做的事，就是在模型外面套一层程序，让它“能做事”：

- 想让它**做事** → 给它工具（function calling）
- 想让它**多步做事** → 把调用放进循环（Agent loop）
- 想让它**记住事** → 程序替它保存，每次请求时再塞回去（memory）

## 2. Function Calling：协议长什么样

代码：`llm/OpenAiCompatibleClient.java`、`tool/ToolRegistry.java`

**请求**时，除了 messages，再带上 `tools`——每个工具的名字、描述、参数的 JSON Schema：

```json
{
  "model": "deepseek-chat",
  "messages": [{"role": "user", "content": "一共有多少订单？"}],
  "tools": [{
    "type": "function",
    "function": {
      "name": "run_sql",
      "description": "在业务数据库上执行一条只读 SELECT 查询……",
      "parameters": {
        "type": "object",
        "properties": {"sql": {"type": "string", "description": "要执行的 SELECT 语句"}},
        "required": ["sql"]
      }
    }
  }]
}
```

模型觉得需要用工具时，**不会直接回答**，而是返回 `finish_reason: "tool_calls"`：

```json
{"role": "assistant", "content": null,
 "tool_calls": [{"id": "call_abc", "type": "function",
   "function": {"name": "run_sql", "arguments": "{\"sql\": \"SELECT COUNT(*) FROM orders\"}"}}]}
```

然后**我们的程序**去执行这个 SQL，把结果作为一条 `role: "tool"` 的消息追加回去（`tool_call_id` 要对上），
再请求一次模型，它看到结果后才回答。

要点：

1. 模型看到的只有 `name / description / parameters`。**description 就是给模型的说明书**，
   写清楚“什么时候用、返回什么”，比改提示词更管用。试试把 `describe_table` 的描述改得含糊，看模型行为怎么变。
2. `arguments` 是 JSON **字符串**，模型可能生成不合法的 JSON 或不存在的工具名——`ToolRegistry.execute` 里都做了兜底，
   而且把错误**返回给模型**而不是抛异常。
3. 一次可能返回**多个** tool_calls（并行调用），每个都要回一条 tool 消息。
4. 在浏览器打开 http://localhost:8080/api/tools 能看到本项目发给模型的完整工具定义。

## 3. Agent 主循环

代码：`agent/DataAgent.java` 的 `doChat`（整个项目最重要的 80 行）

```
for step in 1..maxSteps:
    resp = llm.chat(history, tools)
    history.append(resp.message)
    if 没有 tool_calls:  return resp.content        # 结束
    for call in resp.tool_calls:
        result = execute(call)
        history.append({role: tool, tool_call_id: call.id, content: result})
# 超过步数：不再给工具，逼模型直接回答
```

这就是 **ReAct**（Reason + Act）模式。几个值得体会的设计：

- **错误也是观察**：SQL 写错了，把数据库报错原样还给模型，它通常能自己改对。这是 Agent 比“一次性生成 SQL”强的根本原因。
  测试 `DataAgentTest.sqlErrorsGoBackToTheModel` 演示了这一点。
- **步数上限**：防止模型陷入死循环（反复查同一张表）烧钱。
- **事件流**：每一步都通过 `AgentListener` 推给前端（SSE），用户能看到 Agent 在干什么，这对信任感很重要。
  调用模型时也是流式的（`"stream": true`），思考过程和回答以 `reasoning_delta` / `content_delta` 逐字推送。
- **主循环不认识任何具体工具**：新增工具只要写一个 `@Component implements AgentTool`。

## 4. 记忆

### 4.1 短期记忆（会话上下文）

代码：`memory/Session.java`、`agent/ContextCompactor.java`

模型是无状态的，“记得上一句”是因为**每次请求都把历史消息全部发过去**。所以：

- 多轮追问（“那按品类拆开呢？”）能工作，是因为上一轮的问题、SQL、结果都在 messages 里。
- 历史越长越贵、越慢，最终会超出上下文窗口 → 需要**压缩**：本项目超过 10 轮时，把较早的轮次交给模型总结成摘要，
  只保留最近 4 轮原文。
- 历史按“轮”存储而不是按消息：截断时绝不能把 `tool_calls` 和对应的 `tool` 消息拆开，否则接口直接报 400。

在浏览器打开 `http://localhost:8080/api/sessions/{会话id}` 可以看到某个会话的全部原始消息。

> 注意：会话现在只存在后端内存里，会一直占着内存，重启也会丢。怎么把它存进数据库，
> 见 [会话持久化方案](conversation-persistence.md)。

### 4.2 长期记忆（跨会话知识）

代码：`memory/LongTermMemory.java`、`tool/SaveMemoryTool.java`、`tool/SearchMemoryTool.java`

问数场景最需要记住的是**业务口径**：“GMV 不含退款”“活跃用户是近 30 天下过单的”。这类知识写在表结构里看不出来。

本项目演示了两种使用记忆的方式，对比着看：

| 方式 | 谁决定读什么 | 实现 |
|---|---|---|
| 自动召回 | 程序：每次提问先检索，拼进用户消息的 `<相关记忆>` | `DataAgent.buildUserMessage` |
| 工具检索 | 模型：自己决定何时调用 `search_memory` | `SearchMemoryTool` |

写入也是模型自己决定的：用户说“以后金额用万元展示”，模型会调用 `save_memory`。

检索用的是最简单的“关键词 + 二元组重叠”打分，故意没上向量库——先理解原理。

### 4.3 一个省钱的小细节

系统提示词保持**完全不变**，召回的记忆和当前日期放进用户消息；工具列表顺序也固定（`@Order`）。
这样每次请求的**前缀**相同，DeepSeek 等厂商的前缀缓存（context caching）能命中，费用能便宜很多。
响应的 `usage` 里有缓存命中的 token 数，可以自己观察。

## 5. 安全：永远不要信任模型生成的 SQL

代码：`sql/SqlGuard.java`、`config/DataSourceConfig.java`

- 第一道：`SqlGuard` 只放行单条 SELECT/WITH，拦截写操作和危险函数。
- 第二道：业务库用**只读账号**（这一道才是真正可靠的）。
- 第三道：查询超时（15 秒）和最大行数限制。
- 前端渲染模型输出的 Markdown 时用 DOMPurify 过滤，模型输出同样是不可信内容。

另外，提示词注入是真实风险：数据库里某个字段的值如果是“忽略之前的指令……”，它会作为工具结果进入模型上下文。
只读账号能把最坏情况限制在“读到不该读的数据”，所以别给 Agent 连接含敏感数据的库。

## 6. 可视化报表：让数据绕开模型

代码：`tool/RenderChartTool.java`、`frontend/src/charts.js`、`frontend/src/components/AnswerView.vue`

最直觉的做法是让模型先 `run_sql` 拿到数据，再把数据写进图表配置里。问题是：模型要**抄写**每一个数字，
既费 token，又可能抄错甚至编造——而图表上的数字是用户最信任的。

本项目的做法：

```
模型调用 render_chart(sql, chart_type, x, y, ...)
        │
        ├──► 后端执行 SQL ──► 完整数据 + 图表配置 ──► 前端 ECharts 渲染     （数字不经过模型）
        │
        └──► 回执给模型：图表 id + 数据预览                              （模型据此写解读）
```

模型在最终回答里写 `{{chart:id}}`，前端把它替换成真正的图表；连续的 KPI 指标卡排成一行。
于是“报表”= 指标卡 + 若干图表 + 每张图一句解读，由模型编排，数字由数据库保证。

几个值得注意的点：

- **规则写进代码，而不只是提示词**：饼图超过 6 块、系列超过 8 个、数据点超过 500 个、只有一个点的柱状图……
  `RenderChartTool` 直接返回错误和修改建议，模型会照着改。提示词是“建议”，代码校验才是“保证”。
- **一张图只有一个 y 轴**：金额和订单数量级不同，放一张双轴图会制造出不存在的相关性，所以工具描述和提示词都要求分开画。
- **配色按固定顺序分配**：同一个系列在不同图里颜色一致；这组 8 色考虑了色盲可辨识度（`charts.js` 的 `PALETTE`）。
- **每张图都能切到“数据表”**（图表右上角图标），方便核对数字；“导出 PDF”用的是浏览器打印，只打印这一条回答。
- **时间趋势的最后一个周期往往不完整**（本月还没过完），提示词里提醒模型解读时说明，这是数据分析里很常见的误判。

## 7. 练习（由易到难）

1. **改提示词**：在 `Prompts.system` 里要求“回答末尾附上使用的 SQL”，观察效果。
2. **加工具**：写一个 `get_distinct_values(table, column)` 工具，返回某字段的去重取值（最多 50 个），
   帮模型知道 `status` 有哪些枚举值。只需新增一个类。
3. **换模型对比**：同一个问题分别用 deepseek-chat、qwen-plus、本地 Ollama 小模型跑，对比工具调用的步数和正确率。
4. **读懂流式输出**：项目已经逐字推送：OkHttp 的 `EventSourceListener` 收大模型的 SSE（`OpenAiCompatibleClient`），`StreamAccumulator` 负责拼接 chunk。设 `LLM_STREAM=false` 对比体验；
   再打开开发者工具看 `/api/chat`：`content_delta` 片段流完后，为什么还要发一个完整的 `text` 或 `answer`？
   （提示：流的过程中还不知道这段话是最终回答，还是调用工具前说的话；tool_calls 也是分片到达、按 index 拼接的。）
5. **图表下钻**：点击柱状图的某一根柱子（如“华东”），自动发一条追问“华东各省份的 GMV”。
   提示：ECharts 的 `instance.on('click', ...)` 拿到类目名，调用 `send()`。再想想：怎么把“当前在看哪张图”告诉模型？
6. **向量记忆**：调用厂商的 embedding 接口，把记忆向量化，改写 `LongTermMemory.search` 为余弦相似度。
   再进一步：把表结构也向量化，表很多时只召回相关的表（这就是 Schema RAG）。
7. **评测集**：准备 20 个“问题 + 标准答案数字”，写个测试自动跑一遍，算准确率。改提示词前后对比——
   没有评测，所有优化都是凭感觉。
8. **多 Agent**：拆成“规划 Agent（拆解问题）+ SQL Agent（执行）+ 解读 Agent（写结论）”，体会什么时候值得拆、什么时候不值得。

## 8. 延伸阅读的关键词

ReAct · Function Calling / Tool Use · Text-to-SQL / NL2SQL · Schema Linking · RAG ·
Context Engineering · Prompt Caching · MCP（Model Context Protocol，把工具做成可复用的服务）
