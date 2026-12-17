# agent-lab · 智能问数

一个用来**学习 Agent 系统**的项目：用自然语言问数据库，Agent 自己看表结构、写 SQL、执行、纠错并回答。

围绕它可以把这几个概念一次学透：

| 概念 | 在本项目里是什么 | 代码入口 |
|---|---|---|
| Agent 主循环 | 模型 → 调工具 → 看结果 → 再决策，直到给出答案 | `agent/DataAgent.java` |
| Function Calling | 6 个工具：`list_tables` `describe_table` `run_sql` `render_chart` `search_memory` `save_memory` | `tool/` |
| 短期记忆 | 会话上下文，超长自动压缩成摘要 | `memory/Session.java` `agent/ContextCompactor.java` |
| 长期记忆 | 业务口径/偏好，跨会话保存，提问时自动召回 | `memory/LongTermMemory.java` |
| 问答 (NL2SQL) | 提示词 + 工具 + SQL 安全校验 | `agent/Prompts.java` `sql/SqlGuard.java` |
| 可视化报表 | 模型给“SQL + 图表配置”，数据直接从库到图；多张图 + 指标卡 + 解读组成报表，可导出 PDF | `tool/RenderChartTool.java` `frontend/src/charts.js` |

👉 **先读 [docs/learning-guide.md](docs/learning-guide.md)**，里面按顺序讲了每个概念和对应代码，还有练习题。

## 技术栈

- 后端：Java 8 + Spring Boot 2.7 + JdbcTemplate + H2（内置电商示例数据）
- 前端：Vue 3 + Vite + ECharts（无 UI 框架，代码少、好读）
- 大模型：任意 **OpenAI 兼容接口** —— DeepSeek、通义千问、Kimi、智谱、Ollama 本地模型……
  没有用任何 SDK，HTTP 请求是手写的，方便你看清 function calling 的报文。

## 快速开始

需要：JDK 8+、Maven 3.6+、Node 18+。

**1. 启动后端**（以 DeepSeek 为例）

```bash
cd backend
export LLM_API_KEY=sk-你的key
mvn spring-boot:run
```

换其他模型只需改环境变量：

| 厂商 | LLM_BASE_URL | LLM_MODEL | 备注 |
|---|---|---|---|
| DeepSeek（默认） | `https://api.deepseek.com` | `deepseek-chat` | |
| 通义千问 | `https://dashscope.aliyuncs.com/compatible-mode` | `qwen-plus` | |
| Kimi | `https://api.moonshot.cn` | `moonshot-v1-32k` | |
| 智谱 | `https://open.bigmodel.cn/api/paas/v4` | `glm-4-plus` | 另设 `LLM_CHAT_PATH=/chat/completions` |
| Ollama 本地 | `http://localhost:11434` | `qwen2.5:14b` | Key 随便填；需选支持 tools 的模型 |

**2. 启动前端**

```bash
cd frontend
npm install
npm run dev
```

打开 http://localhost:5173 ，点示例问题试试，比如“生成一份最近 6 个月的销售报表”。

**3. 跑测试**（不需要 API Key，用 Mockito 模拟大模型）

```bash
cd backend
mvn test
```

## 连接自己的数据库

不用改代码，设置环境变量即可（已在 MySQL 8.0 上验证）。

**1. 建一个只读账号**（最重要的安全措施，SQL 校验只是第一道防线）

```sql
CREATE USER 'askdata_ro'@'%' IDENTIFIED BY '强密码';
GRANT SELECT ON your_db.* TO 'askdata_ro'@'%';
```

**2. 设置环境变量后启动后端**

```bash
export BIZ_DB_URL='jdbc:mysql://localhost:3306/your_db?useUnicode=true&characterEncoding=utf8'
export BIZ_DB_USER=askdata_ro
export BIZ_DB_PASSWORD=强密码
export BIZ_DB_INIT_SAMPLE=false            # 不再灌示例数据，也不预置示例的业务口径
export BIZ_DB_TABLES=orders,customer,product   # 可选：只让 Agent 看这些表，留空 = 全部
```

**3. 效果好不好，主要看这几点**

- **表和字段注释**：Agent 靠 `COMMENT` 理解业务含义。`status` 字段写上“1=已支付 2=已退款”，比任何提示词都管用。
- **表不要太多**：几百张表时用 `BIZ_DB_TABLES` 圈定范围；更好的做法是 Schema 向量检索（见学习指南的练习）。
- **把业务口径教给它**：在侧边栏“长期记忆”里添加，或者直接在对话里告诉它（“以后销售额指 pay_amount 之和”）。
- MySQL 5.7 不支持 `WITH`（CTE）语句，模型能从系统提示词里的版本号看出来，但 8.0 更省心。

**其他数据库**：PostgreSQL 等加上对应的 JDBC 驱动依赖即可（`describe_table` 取样例用的是 `LIMIT 3`，Oracle / SQL Server 需要改这一处）。这些我没有实测。

## 目录结构

```
backend/src/main/java/com/agentlab/askdata/
├── agent/      Agent 主循环、提示词、上下文压缩、事件
├── llm/        OpenAI 兼容客户端（手写 HTTP）、消息构造
├── tool/       工具接口、注册表、6 个工具实现（含图表）
├── memory/     短期记忆（会话）+ 长期记忆（数据库）
├── sql/        SQL 安全校验、查询执行、表结构读取
├── config/     配置、双数据源（应用库 / 业务库）
└── web/        SSE 对话接口、侧边栏接口
backend/src/main/resources/db/   示例库建表和数据、记忆表
frontend/src/                    Vue 3 页面
docs/learning-guide.md           学习指南
```

## 接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/chat` | `{sessionId, message}`，返回 SSE 事件流 |
| GET | `/api/sessions/{id}` | 查看会话短期记忆，含原始协议消息 |
| DELETE | `/api/sessions/{id}` | 清空会话 |
| GET | `/api/tools` | 发给模型的工具定义（JSON Schema） |
| GET/POST/DELETE | `/api/memories` | 长期记忆管理 |
| GET | `/api/tables` `/api/config` | 表列表、配置状态 |
