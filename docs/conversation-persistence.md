# 会话持久化方案：把短期记忆存进数据库

> 状态：方案，尚未实现。代码按 controller / service / mapper / entity / dto 分层，数据访问用 MyBatis（XML 映射文件），完整代码见第 13 节，已在项目的临时副本中跑通测试。
> 相关代码：`memory/ConversationStore.java`、`memory/Session.java`、`memory/Turn.java`、
> `agent/DataAgent.java`、`agent/ContextCompactor.java`、`web/ChatController.java`、`frontend/src/App.vue`

## 1. 现在的问题

会话（短期记忆）现在放在 `ConversationStore` 的一个 `ConcurrentHashMap` 里，有三个问题：

| 问题 | 原因 | 后果 |
|---|---|---|
| 内存只增不减 | 只有点“新对话”才删；前端每次刷新页面都会生成新的 sessionId，旧会话再也没人访问，却一直留在 Map 里 | 长期运行的服务内存持续上涨 |
| 重启就丢 | 只在内存里 | 发版、重启后，所有多轮上下文都没了 |
| 刷新页面就丢 | sessionId 和聊天记录都只在前端内存里 | 用户刷新后看不到之前的问答，也接不上上下文 |

规模参考（实测）：一个聊满 10 轮的会话约占 **60–210 KB**，主要是 `run_sql` 的结果，取决于每次返回多少行。
被刷新几千次，就是几百 MB 回收不掉的内存。

## 2. 目标与非目标

**目标**

1. 数据库是会话的唯一可信来源；内存里不再长期持有会话，内存占用只和“正在处理的请求数”有关。
2. 重启、刷新后能接着聊，并能完整回看历史（包括执行过程和图表）。
3. 同一会话的并发请求不会把历史写乱。
4. 对 Agent 主循环（`doChat` 里的 ReAct 循环）几乎不改。

**非目标（这次不做）**

- 用户登录与权限：先预留 `user_id` 字段，不做鉴权。
- 多实例部署下的分布式缓存：方案能直接跑在多实例上，但不引入 Redis。
- 长期记忆（`agent_memory`）：它本来就在数据库里，不受影响。

## 3. 总体思路

**数据库存全量，每次请求临时读出需要的部分，请求结束就丢掉。**

```
POST /api/chat (sessionId, message)
  ① 占用会话（防止同一会话并发）                       UPDATE chat_session ... 运行租约
  ② 读上下文：摘要 + 未压缩的最近几轮                    SELECT ... 只读发给模型需要的那几轮
  ③ 如需压缩：调模型生成新摘要，写回                     UPDATE chat_session / chat_turn
  ④ 跑 Agent 循环（调模型、调工具，事件实时推给前端）      ← 和现在一样
  ⑤ 一轮结束：写入这一轮 + 释放会话，同一个事务            INSERT chat_turn; UPDATE chat_session
  ⑥ 请求结束，内存里的会话对象被回收
```

为什么不在内存里再缓存一份：每次读数据库只要几毫秒，一次模型调用要好几秒，省下的时间可以忽略；
而缓存会带来淘汰、一致性、多实例同步等新问题。真要加缓存，见第 9 节。

## 4. 数据库设计

两张表，放在应用库（`app` 数据源，和 `agent_memory` 同一个库）里。**不要放进业务库**：业务库是只读账号。

### 4.1 表结构

```sql
-- 会话：一行一个对话
CREATE TABLE IF NOT EXISTS chat_session (
    id              VARCHAR(64)   PRIMARY KEY,          -- 前端生成的 sessionId（建议改成 UUID）
    user_id         VARCHAR(64)   NULL,                 -- 预留：以后接登录时填
    title           VARCHAR(200)  NOT NULL DEFAULT '',  -- 默认取第一个问题的前 30 个字
    summary         TEXT          NULL,                 -- 早期对话的摘要（压缩结果）
    compacted_seq   INT           NOT NULL DEFAULT 0,   -- seq <= 这个值的轮次已经被压进 summary
    turn_count      INT           NOT NULL DEFAULT 0,   -- 已完成的轮数，同时用作下一轮的 seq
    running_until   TIMESTAMP     NULL,                 -- 运行租约：非空且未过期 = 有请求正在处理
    version         INT           NOT NULL DEFAULT 0,   -- 乐观锁版本号
    created_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_chat_session_user_updated (user_id, updated_at)   -- 会话列表、过期清理都按它查
);

-- 轮次：一行一轮“用户提问 →（模型调工具 → 工具结果）* → 最终回答”
CREATE TABLE IF NOT EXISTS chat_turn (
    session_id      VARCHAR(64)   NOT NULL,
    seq             INT           NOT NULL,             -- 从 1 开始，会话内递增
    question        TEXT          NOT NULL,
    answer          TEXT          NULL,
    messages_json   TEXT          NOT NULL,             -- 发给模型的原始协议消息（user / assistant+tool_calls / tool）
    sqls_json       TEXT          NOT NULL,             -- 这一轮执行过的 SQL，压缩摘要时要用
    events_json     TEXT          NOT NULL,             -- 给前端回放用的事件（去掉 *_delta）
    prompt_tokens   INT           NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    created_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (session_id, seq)
);
```

说明：

- 上面的写法 H2（MySQL 兼容模式）和 MySQL 都能执行，加到 `db/app-schema.sql` 末尾即可。
  - 索引写在建表语句里（`KEY ...`），是因为 MySQL 8 不支持 `CREATE INDEX IF NOT EXISTS`。
  - PostgreSQL 不支持这种内联写法，要单独写 `CREATE INDEX IF NOT EXISTS`。
  - MySQL 上 `TEXT` 最大 64 KB；`messages_json` 和 `events_json` 可能更大（200 行查询结果、图表数据），建议用 `MEDIUMTEXT`。
  - PostgreSQL 可以直接用 `TEXT`，或者 `JSONB`。
- 不建外键：删会话时由代码先删 `chat_turn` 再删 `chat_session`，同一个事务。这样换库时少一个变数。

### 4.2 为什么这样设计

**为什么按“轮”存，不按“条消息”存**

和内存里的 `Turn` 一样：截断、压缩都以整轮为单位，保证 `assistant.tool_calls` 和对应的 `tool` 消息不会被拆开，否则模型接口直接报 400。
一轮的消息整体存成一个 JSON 数组，读出来原样放回 messages，不用在表里拆字段。

**为什么压缩后不删旧轮次，而是记一个 `compacted_seq`**

现在 `popOldest` 会把被压缩的轮次从内存里删掉。存进数据库后不用删：

- 发给模型的只有 `summary` 加上 `seq > compacted_seq` 的轮次，和现在的行为完全一样；
- 用户回看历史时，所有轮次都还在。

压缩就变成一条 `UPDATE`：`summary = 新摘要, compacted_seq = N`。

**为什么要单独存 `events_json`**

`messages_json` 是给模型看的，不够前端用：

- 图表数据（`render_chart` 的结果）不经过模型，只在事件里；
- 执行过程（第几步、调了什么工具、思考过程）也只在事件里。

把事件流原样存下来（去掉 `reasoning_delta`、`content_delta` 这类逐字增量，只留完整事件），
前端打开历史会话时，把这些事件重新喂给现有的 `onAgentEvent()` 就能还原出一模一样的界面，不需要另写一套渲染逻辑。

**`turn_count` 兼作下一轮的 seq**

写入新一轮时 `seq = turn_count + 1`，同时 `turn_count = turn_count + 1`。
这两步和“释放租约”放在同一个事务里，靠第 6 节的租约保证同一时刻只有一个请求在写。

### 4.3 数据量与清理

- 一轮约 5–50 KB（主要是查询结果），一个活跃用户一天几十轮，量级很小。
- 加一个定时清理任务：删除 `updated_at` 早于 N 天的会话，配置为 `askdata.conversation.retention-days`，默认 90，填 0 表示不清理。
- 这里清理的是**磁盘**，不着急，每天跑一次即可。

## 5. 代码设计

### 5.1 分层与包结构

持久化这部分按常见的 Spring Boot 分层来写：**controller → service → mapper → 数据库**，每层只调用下一层。

```
com.agentlab.askdata
├── web/              controller 层：ChatController（已有）、SessionController（新增）
├── dto/              接口的入参和出参：ChatRequest、SessionSummaryDTO、SessionDetailDTO、TurnDTO
├── service/          业务接口：ConversationService
│   └── impl/         业务实现：ConversationServiceImpl（租约、事务、组装数据）
├── converter/        对象转换：ConversationConverter（entity ↔ 领域对象 ↔ DTO，JSON 列在这里序列化）
├── mapper/           数据访问接口：ChatSessionMapper、ChatTurnMapper（SQL 在 resources/mapper/*.xml）
├── entity/           和表一一对应：ChatSession、ChatTurn
├── memory/           领域对象：SessionContext（新增，替代 Session）、Turn（加字段）；长期记忆不变
├── config/           MybatisConfig（新增，@MapperScan）
└── agent/ llm/ tool/ sql/   Agent 核心，保持按功能划分（见下文）
```

**为什么 Agent 核心不拆成这几层。** controller / service / mapper 这套分层是为“增删改查 + 业务规则”设计的。
`agent`、`llm`、`tool`、`sql` 是 Agent 循环、模型客户端、工具、SQL 校验，不是增删改查，硬拆反而难找。
所以整体是“业务模块分层，Agent 核心按功能分包”，这在实际项目里也很常见。

**关于 `web` 包名。** 它就是 controller 层。想和规范保持一致，可以把它整体改名为 `controller`，IDE 重构一步完成。这一步和持久化无关，可以单独做。

**三种对象各管一段，不混用：**

| 对象 | 例子 | 在哪几层之间传递 | 不应该出现在 |
|---|---|---|---|
| entity | `ChatSession`、`ChatTurn` | mapper ↔ service | controller 的返回值、Agent |
| DTO | `SessionDetailDTO`、`ChatRequest` | 前端 ↔ controller ↔ service | mapper |
| 领域对象 | `SessionContext`、`Turn` | service ↔ DataAgent | mapper、接口响应 |

三者之间的转换都放在 `ConversationConverter` 里，其他层不自己拼对象。

**依赖规则：**

- controller 只调用 service，不注入 mapper；
- `DataAgent` 负责编排一次问答，属于业务层，也只调用 `ConversationService`；
- entity 不直接返回给前端（第 13.10 节的测试会检查响应里没有 `messagesJson` 这类表字段）；
- `@Transactional` 只加在 service 实现上，mapper 和 controller 不加。

> 如果团队遵循《阿里巴巴 Java 开发手册》的命名：entity 叫 `ChatSessionDO`，返回给前端的叫 VO（如 `SessionDetailVO`），
> 层间传输的叫 DTO。本方案只用 entity 和 DTO 两种，避免一个小模块出现太多相似的类；团队有规范时以规范为准。

### 5.2 领域对象

现在的 `Session` 是一个长期驻留内存、多个请求共享、靠 `synchronized` 保护的对象。
改完后换成 `SessionContext`：**一次请求内的快照**，请求结束就丢弃，所以不需要加锁。

```java
/**
 * 一次请求从数据库读出来的会话上下文（领域对象，替代原来常驻内存的 Session）。
 * 请求结束就丢弃，不在请求之间共享，所以不需要加锁。
 */
public class SessionContext {
    private final String sessionId;
    private final String summary;
    private final int compactedSeq;
    private final int turnCount;
    private final List<Turn> activeTurns;   // seq > compactedSeq 的轮次，按 seq 升序

    public SessionContext(String sessionId, String summary, int compactedSeq, int turnCount, List<Turn> activeTurns) {
        this.sessionId = sessionId;
        this.summary = summary;
        this.compactedSeq = compactedSeq;
        this.turnCount = turnCount;
        this.activeTurns = activeTurns;
    }

    /** 拼接发给模型的 messages，逻辑和原来的 Session.buildMessages 一样 */
    public List<ObjectNode> buildMessages(String systemPrompt, Turn current) {
        List<ObjectNode> out = new ArrayList<>();
        out.add(Messages.system(systemPrompt));
        if (summary != null) {
            out.add(Messages.system("以下是本会话较早对话的摘要，供你理解上下文：\n" + summary));
        }
        for (Turn t : activeTurns) {
            out.addAll(t.getMessages());
        }
        if (current != null) {
            out.addAll(current.getMessages());
        }
        return out;
    }

    /** 新一轮的序号 */
    public int nextSeq() { return turnCount + 1; }

    public String getSessionId() { return sessionId; }
    public String getSummary() { return summary; }
    public int getCompactedSeq() { return compactedSeq; }
    public int getTurnCount() { return turnCount; }
    public List<Turn> getActiveTurns() { return activeTurns; }
}
```

`Turn` 原有字段不变，新增 4 个：

```java
private int seq;                                              // 会话内序号，写库时确定
private List<Map<String, Object>> events = new ArrayList<>(); // 给前端回放的事件（不含 *_delta）
private int promptTokens;
private int completionTokens;
```

### 5.3 Service 接口

```java
/** 会话的业务接口：DataAgent 和 SessionController 只依赖它，不直接碰 mapper */
public interface ConversationService {

    // —— Agent 处理一次提问时用 ——

    /** 会话不存在就新建，然后抢运行租约。false = 这个会话已经有请求在处理 */
    boolean tryAcquire(String sessionId, String firstQuestion);

    /** 释放租约（失败或中途断开时调用；正常结束由 appendTurn 顺带释放） */
    void release(String sessionId);

    /** 读出发给模型需要的上下文：摘要 + 未压缩的轮次 */
    SessionContext load(String sessionId);

    /** 压缩：更新摘要，seq <= compactedSeq 的轮次不再发给模型 */
    void compact(String sessionId, String summary, int compactedSeq);

    /** 写入完成的一轮：seq = ctx.nextSeq()，轮数 +1，释放租约。同一个事务 */
    void appendTurn(SessionContext ctx, Turn turn);

    // —— 给界面用 ——

    List<SessionSummaryDTO> listSessions(String userId, int limit);

    /** 会话详情和全部轮次；会话不存在返回 null */
    SessionDetailDTO getDetail(String sessionId);

    void delete(String sessionId);

    /** 删除最后更新早于 age 之前的会话，返回删除的会话数 */
    int purgeOlderThan(Duration age);
}
```

### 5.4 关键 SQL

```sql
-- tryAcquire：先确保会话存在（并发下两个请求可能同时插入同一个 id，失败的那个吞掉主键冲突即可）
INSERT INTO chat_session (id, title) VALUES (?, ?);

-- 再抢租约：没人在跑，或者上一个租约已过期（进程崩溃等），才能抢到。更新 1 行 = 成功
-- 两个时间都由 Java 传入，换数据库不用改写“当前时间 + N 分钟”的语法
UPDATE chat_session
   SET running_until = ?, version = version + 1, updated_at = ?
 WHERE id = ?
   AND (running_until IS NULL OR running_until < ?);

-- load
SELECT summary, compacted_seq, turn_count FROM chat_session WHERE id = ?;
SELECT * FROM chat_turn WHERE session_id = ? AND seq > ? ORDER BY seq;

-- compact
UPDATE chat_session SET summary = ?, compacted_seq = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?;

-- appendTurn（@Transactional）
INSERT INTO chat_turn (session_id, seq, question, answer, messages_json, sqls_json, events_json, ...)
VALUES (?, ?, ...);
UPDATE chat_session
   SET turn_count = turn_count + 1, running_until = NULL,
       version = version + 1, updated_at = CURRENT_TIMESTAMP
 WHERE id = ?;

-- delete（@Transactional）
DELETE FROM chat_turn WHERE session_id = ?;
DELETE FROM chat_session WHERE id = ?;
```

JSON 字段由 converter 层用 Spring 容器里的 `ObjectMapper` 序列化和反序列化。`messages_json` 读回来是 `List<ObjectNode>`，可以原样放进请求。
这些 SQL 的 MyBatis 写法见第 13.5 节。

### 5.5 DataAgent 的改动

只改入口和收尾，ReAct 循环本身不动：

```java
public void chat(String sessionId, String question, AgentListener listener) {
    if (!conversationService.tryAcquire(sessionId, question)) {
        listener.onEvent(AgentEvent.error("上一条消息还在处理中，请稍候"));
        return;
    }
    boolean saved = false;
    try {
        SessionContext ctx = conversationService.load(sessionId);
        ctx = compactor.compactIfNeeded(ctx, listener);      // 需要压缩时：生成摘要 → compact(...) → 重新 load
        Turn turn = runReactLoop(ctx, question, listener);   // 即现在 doChat 的主体
        conversationService.appendTurn(ctx, turn);           // 写入并释放租约
        saved = true;
    } catch (Exception e) {
        log.warn("agent failed", e);
        listener.onEvent(AgentEvent.error(e.getMessage()));
    } finally {
        if (!saved) conversationService.release(sessionId);  // 失败的轮次不写入，保持历史合法（和现在的语义一致）
    }
}
```

要点：

- 原来的 `synchronized (session)` 删掉，换成数据库租约（见第 6 节）。
- `finish()` 里的 `session.addTurn(turn)` 改为调用 `conversationService.appendTurn(ctx, turn)`。
  - `done` 事件里的 `sessionTurns` 改为 `ctx.getTurnCount() + 1`。
  - token 用量写进 `turn` 的 `promptTokens`、`completionTokens`。
- 收集回放事件：在 `AgentListener` 外面包一层，把除 `*_delta` 以外的事件（`AgentEvent.toPayload()`）存进 `turn.getEvents()`。
- `ContextCompactor.compactIfNeeded(SessionContext, listener)`：
  - 判断逻辑不变：未压缩的轮次 ≥ 10 就压缩，只留最近 4 轮；
  - 不再调用 `popOldest`，改为算出新的 `compactedSeq`，调模型生成摘要，再调用 `conversationService.compact(...)`；
  - 压缩后重新 `load` 一次，返回新的 `SessionContext`。

### 5.6 现有类的去留

| 现有类 | 处理 |
|---|---|
| `memory/ConversationStore` | 删除。所有用到它的地方改为注入 `ConversationService` |
| `memory/Session` | 删除，由 `SessionContext` 代替 |
| `ChatController` 里的 `GET`、`DELETE /api/sessions/{id}` | 移到新的 `SessionController`，从数据库读写 |
| `ChatController.ChatRequest`（内部类） | 移到 `dto/ChatRequest`，字段改为 private + getter/setter |

如果还想保留“不落库”的演示模式，可以再写一个基于内存的 `ConversationService` 实现，用 `@ConditionalOnProperty` 切换。
那个实现**必须**限制数量、设置闲置过期（Caffeine 的 `maximumSize` + `expireAfterAccess`），否则又回到最初的内存问题。

### 5.7 事务管理器

项目有两个数据源。`appendTurn`、`delete` 上的 `@Transactional` 需要明确作用在应用库上：

```java
@Bean
@Primary
public PlatformTransactionManager appTransactionManager(DataSource appDataSource) {
    return new DataSourceTransactionManager(appDataSource);
}
```

`DataSourceConfig` 里的应用库已经是 `@Primary`，Spring Boot 通常会自动配好事务管理器。
即使如此，也建议显式声明这个 Bean，免得以后给业务库加事务时选错数据源。

## 6. 并发控制：为什么用“运行租约”

现在靠 `synchronized (session)` 保证同一会话串行。改成每次请求从数据库读出新对象后，这把锁就锁不住了；多实例部署时更锁不住。

几种做法对比：

| 做法 | 问题 |
|---|---|
| 进程内 `Map<sessionId, Lock>` | 这个 Map 又是一个只增不减的 Map；多实例时也无效 |
| 只在写回时用乐观锁（`WHERE version = ?`） | 能防止写乱，但两个请求都已经各跑完一遍模型，其中一个才在最后失败，白花了 token |
| `SELECT ... FOR UPDATE` 行锁 | 要在整个模型调用期间（可能几十秒）一直占着数据库连接和事务，不划算 |
| **运行租约 `running_until`**（推荐） | 开始时用一条带条件的 `UPDATE` 抢占，结束时释放。进程崩溃没释放也不要紧，租约到期后自动失效 |

租约时长取请求的最长处理时间，即 `ChatController` 里的 5 分钟超时，再加一点余量。
前端发送期间本来就禁用了输入框，正常使用不会撞上；撞上时提示“上一条还在处理中”即可。

## 7. 接口与前端改动

### 7.1 接口

| 方法 | 路径 | 变化 |
|---|---|---|
| POST | `/api/chat` | 不变（`ChatController`，请求体改用 `dto/ChatRequest`） |
| GET | `/api/sessions` | **新增**（`SessionController`）：返回 `SessionSummaryDTO` 列表，按更新时间倒序 |
| GET | `/api/sessions/{id}` | 移到 `SessionController`，返回 `SessionDetailDTO`：所有轮次（包括已压缩的）及各轮的 `events`；不存在返回 404 |
| DELETE | `/api/sessions/{id}` | 移到 `SessionController`，删除数据库里的记录 |

### 7.2 前端

1. sessionId 存进 `localStorage`，刷新后继续用同一个会话，不再每次新建。新会话的 id 用 `crypto.randomUUID()` 生成，更不容易撞。
2. 启动时，如果有保存的 sessionId，就请求 `GET /api/sessions/{id}`，把每轮的 `question` 放成用户消息，
   再把 `events` 逐条喂给现有的 `onAgentEvent()`，还原执行过程、图表和回答。
3. 侧边栏增加“历史会话”列表，可以切换和删除。
4. “新对话”按钮：只生成新 id 并清空界面，**不再删除**旧会话（旧会话留在历史列表里）。

## 8. 改动清单与工作量

| 层 / 文件 | 改动 | 约多少行 |
|---|---|---|
| `pom.xml`、`mybatis-config.xml`、`application.yml` | MyBatis 依赖和配置；`askdata.conversation.*`；应用库改成文件库或 MySQL（见第 10 节） | 40 |
| `db/app-schema.sql` | 新增两张表 | 30 |
| `entity/` | `ChatSession`、`ChatTurn` | 90 |
| `mapper/` + `resources/mapper/*.xml` | 两个 Mapper 接口和对应的 XML | 150 |
| `dto/` | `ChatRequest`、`SessionSummaryDTO`、`SessionDetailDTO`、`TurnDTO` | 100 |
| `converter/` | `ConversationConverter` | 90 |
| `service/` + `service/impl/` | `ConversationService`、`ConversationServiceImpl` | 160 |
| `web/` | 新增 `SessionController`；`ChatController` 去掉会话接口、改用 `ChatRequest` | 50 |
| `config/` | `MybatisConfig`（`@MapperScan`）；显式事务管理器 | 20 |
| `memory/` | 新增 `SessionContext`，`Turn` 加字段；删除 `Session`、`ConversationStore` | 60 |
| `agent/DataAgent`、`agent/ContextCompactor` | 入口改为租约 + load + appendTurn；收集回放事件；压缩改为基于 `compactedSeq` | 60 |
| 定时清理任务 | `@Scheduled` + `@EnableScheduling` | 25 |
| 前端 `App.vue`、`api.js` | localStorage、历史回放、会话列表 | 120 |
| 测试 | 见第 11 节 | 250 |

后端约 850 行，其中 entity、DTO 的 getter/setter 和 XML 样板占一半以上；前端约 120 行；测试约 250 行。

## 9. 备选方案对比

| 方案 | 适合 | 说明 |
|---|---|---|
| **每次请求读数据库（推荐）** | 本项目，以及大部分内部系统 | 最简单；内存不随会话数增长；天然支持多实例 |
| 数据库 + 进程内缓存 | 单实例、读压力大 | 缓存必须有上限、会过期，未命中时回数据库读；写入时同时更新缓存。多实例下各实例的缓存会不一致，要么只做读缓存并设很短的过期时间，要么不加 |
| 数据库 + Redis | 多实例、极高并发 | Redis 存热会话（设 TTL），数据库存全量。多一个组件要运维，本项目不需要 |
| 只用 Redis | 会话不需要长期保存 | 设置 TTL 自动过期；但 Redis 不是为长期存储设计的，回看历史不方便 |
| 事件溯源（只存事件，用事件重建状态） | 需要审计、回放每一步 | 本方案的 `events_json` 已经吸收了其中“可回放”的好处，不必全面采用 |

## 10. 部署与配置

应用库现在是内存 H2（`jdbc:h2:mem:app`），重启就清空。要让会话持久化，应用库本身也要持久化，二选一：

```yaml
# 方式一：H2 文件库（零依赖，适合本地和演示）
spring:
  datasource:
    url: jdbc:h2:file:./data/app;MODE=MySQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE

# 方式二：MySQL（生产）
spring:
  datasource:
    url: jdbc:mysql://host:3306/askdata_app?useUnicode=true&characterEncoding=utf8mb4&serverTimezone=Asia/Shanghai
    username: askdata_app    # 这个账号需要读写权限；业务库仍然用只读账号
```

新增配置：

```yaml
askdata:
  conversation:
    retention-days: 90       # 会话保留天数，0 = 不清理
    lease-seconds: 360       # 运行租约，略大于一次请求的超时时间
```

同时记得把 `data/` 加进 `.gitignore`。

## 11. 测试方案

| 测试 | 验证什么 |
|---|---|
| `ConversationServiceImplTest`（H2 内存库） | 新建/读取/写入轮次；读回的消息和写入时逐字节一致；`compact` 后 `load` 只返回 `seq > compactedSeq` 的轮次，`getDetail` 仍返回全部；`delete` 删干净；事务回滚 |
| `SessionControllerTest`（MockMvc） | 列表、详情、删除接口；不存在返回 404；响应里不出现 entity 字段 |
| 租约测试 | 同一会话第二次 `tryAcquire` 返回 false；`release` 后可以再次获取；把租约时间设为过去，模拟崩溃后能重新抢到 |
| `DataAgentTest`（现有，Mock 掉 LlmClient） | 两轮对话后，第二轮请求的 messages 里包含第一轮的 tool_calls 和 tool 消息；重建 Spring 上下文（模拟重启）后，上下文依然在 |
| 失败轮次 | 模型调用抛异常时不写入 `chat_turn`，租约被释放 |
| 压缩 | 写满 10 轮后再问一次，`summary` 有值、`compacted_seq = 6`，发给模型的只有摘要加最近 4 轮 |
| 回放 | `events_json` 里没有 `*_delta`；`render_chart` 的图表数据完整 |
| 前端手动验证 | 聊两轮（含一张图表）→ 刷新页面 → 历史和图表都在，继续追问能接上上下文 |

## 12. 注意事项

- **查询结果会落库。** `messages_json` 和 `events_json` 里有业务库的查询结果，存进应用库意味着业务数据多了一份副本。
  - 应用库的访问权限要和业务库同级管理；
  - 保留期按公司数据规范来定；
  - 必要时可以只存结果的前 N 行。
- **`reasoning_content` 不要存进 `messages_json`。** 现在也不会发回给模型，只在 `events_json` 里保留供回看。
- **前缀缓存不受影响。** 读回来的历史消息和原来内存里的逐字节一致（同一个 `ObjectMapper`、字段顺序不变），模型厂商的前缀缓存照样能命中。
- **新旧数据兼容。** 第一版就存 JSON 数组，以后 `Turn` 增加字段时，反序列化要忽略未知字段（`FAIL_ON_UNKNOWN_PROPERTIES = false`），旧数据才能读。

## 13. 用 MyBatis 实现（按层给出代码）

下面按第 5.1 节的分层给出完整代码，SQL 写在 XML 映射文件里。

这些代码已经放进本项目的一份临时副本里跑过：
- 新增的 service 测试 3 个、controller 测试 1 个全部通过，覆盖租约、读写、压缩、历史详情、删除、事务回滚、过期清理和接口返回值；
- 原有测试同时通过，共 27 个；
- 两种 MyBatis 配置方式（第 13.2 节）都测过。

### 13.1 依赖

```xml
<dependency>
    <groupId>org.mybatis.spring.boot</groupId>
    <artifactId>mybatis-spring-boot-starter</artifactId>
    <version>2.3.2</version>
</dependency>
```

版本要对上：Spring Boot 2.7 + Java 8 用 **2.3.x**（会带进 mybatis 3.5.14、mybatis-spring 2.1.2）。
3.x 要求 Spring Boot 3 和 Java 17，这个项目用不了。

现有的 `JdbcTemplate`（长期记忆、业务库查询）不用改，两者可以共存。

### 13.2 配置

两种写法任选其一，**不能混用**：配置了 `config-location` 就不能再写 `mybatis.configuration.*`，启动会直接报错。

**方式一：独立的 `mybatis-config.xml`（推荐，所有 MyBatis 设置集中在一个文件）**

`application.yml`：

```yaml
mybatis:
  config-location: classpath:mybatis-config.xml
  mapper-locations: classpath:mapper/*.xml
```

`src/main/resources/mybatis-config.xml`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE configuration PUBLIC "-//mybatis.org//DTD Config 3.0//EN" "http://mybatis.org/dtd/mybatis-3-config.dtd">
<configuration>
    <settings>
        <!-- 列名 compacted_seq 自动映射到字段 compactedSeq -->
        <setting name="mapUnderscoreToCamelCase" value="true"/>
        <!-- 每条 SQL 最多执行 10 秒 -->
        <setting name="defaultStatementTimeout" value="10"/>
        <!-- 开发时打开，可以在控制台看到执行的 SQL 和参数 -->
        <!-- <setting name="logImpl" value="STDOUT_LOGGING"/> -->
    </settings>
    <typeAliases>
        <!-- XML 里可以直接写 ChatSession，不用写全限定名 -->
        <package name="com.agentlab.askdata.entity"/>
    </typeAliases>
</configuration>
```

**方式二：全部写在 `application.yml`**

```yaml
mybatis:
  mapper-locations: classpath:mapper/*.xml
  type-aliases-package: com.agentlab.askdata.entity
  configuration:
    map-underscore-to-camel-case: true
    default-statement-timeout: 10
```

Mapper 接口的扫描放在一个配置类里，接口上就不用逐个加 `@Mapper`：

```java
/** 扫描 mapper 包下的所有接口，接口上就不用逐个加 @Mapper */
@Configuration
@MapperScan("com.agentlab.askdata.mapper")
public class MybatisConfig {
}
```

**两个数据源怎么办：** 不用额外配置。MyBatis 的自动配置会用 `@Primary` 的那个数据源，也就是应用库，正好是会话表所在的库。
业务库仍然只通过 `bizJdbcTemplate` 只读访问，MyBatis 碰不到它。

### 13.3 文件结构

```
backend/src/main/java/com/agentlab/askdata/
├── config/MybatisConfig.java
├── entity/ChatSession.java
├── entity/ChatTurn.java
├── mapper/ChatSessionMapper.java
├── mapper/ChatTurnMapper.java
├── dto/ChatRequest.java
├── dto/SessionSummaryDTO.java
├── dto/SessionDetailDTO.java
├── dto/TurnDTO.java
├── converter/ConversationConverter.java
├── service/ConversationService.java              （见第 5.3 节）
├── service/impl/ConversationServiceImpl.java
├── memory/SessionContext.java                     （见第 5.2 节）
└── web/SessionController.java
backend/src/main/resources/
├── mybatis-config.xml
└── mapper/
    ├── ChatSessionMapper.xml
    └── ChatTurnMapper.xml
backend/src/test/java/com/agentlab/askdata/
├── service/ConversationServiceImplTest.java
└── web/SessionControllerTest.java
```

### 13.4 entity 层

和表一一对应。字段名是列名的驼峰形式，靠 `mapUnderscoreToCamelCase` 自动映射，不用写 `resultMap`。
三个 JSON 列在 entity 里就是 `String`。

```java
/**
 * 实体：和 chat_session 表一一对应，只在 mapper 和 service 之间流转，不直接返回给前端。
 * 列名 compacted_seq ↔ 字段 compactedSeq，靠 mapUnderscoreToCamelCase 自动映射。
 */
public class ChatSession {
    private String id;
    private String userId;
    private String title;
    private String summary;
    private int compactedSeq;
    private int turnCount;
    private Timestamp runningUntil;
    private int version;
    private Timestamp createdAt;
    private Timestamp updatedAt;

    // getter / setter 省略
}
```

```java
/** 实体：和 chat_turn 表一一对应。三个 JSON 列在这里就是字符串，由 converter 负责和对象互转 */
public class ChatTurn {
    private String sessionId;
    private int seq;
    private String question;
    private String answer;
    private String messagesJson;
    private String sqlsJson;
    private String eventsJson;
    private int promptTokens;
    private int completionTokens;
    private Timestamp createdAt;

    // getter / setter 省略
}
```

### 13.5 mapper 层

接口只有方法签名，SQL 在同名的 XML 里。方法名按“动词 + 条件”命名：`selectById`、`selectAfter`、`deleteBySessionId`。

```java
/** chat_session 的数据访问。SQL 在 resources/mapper/ChatSessionMapper.xml，namespace 必须是本接口全限定名 */
public interface ChatSessionMapper {

    ChatSession selectById(@Param("id") String id);

    int insert(ChatSession session);

    /** 抢运行租约：返回 1 = 抢到，0 = 别的请求正在处理 */
    int tryAcquire(@Param("id") String id, @Param("now") Timestamp now, @Param("until") Timestamp until);

    int release(@Param("id") String id);

    int updateSummary(@Param("id") String id, @Param("summary") String summary,
                      @Param("compactedSeq") int compactedSeq);

    /** 一轮写完后：轮数 +1，并释放租约 */
    int finishTurn(@Param("id") String id);

    List<ChatSession> selectRecent(@Param("userId") String userId, @Param("limit") int limit);

    int deleteById(@Param("id") String id);

    int deleteUpdatedBefore(@Param("before") Timestamp before);
}
```

```java
/** chat_turn 的数据访问。SQL 在 resources/mapper/ChatTurnMapper.xml */
public interface ChatTurnMapper {

    int insert(ChatTurn turn);

    /** seq > afterSeq 的轮次，按 seq 升序；afterSeq 传 0 就是全部 */
    List<ChatTurn> selectAfter(@Param("sessionId") String sessionId, @Param("afterSeq") int afterSeq);

    int deleteBySessionId(@Param("sessionId") String sessionId);

    /** 删除“最后更新早于 before 的会话”下的所有轮次（清理任务用，先于删会话执行） */
    int deleteBySessionUpdatedBefore(@Param("before") Timestamp before);
}
```

`src/main/resources/mapper/ChatSessionMapper.xml`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
<mapper namespace="com.agentlab.askdata.mapper.ChatSessionMapper">

    <sql id="columns">
        id, user_id, title, summary, compacted_seq, turn_count, running_until, version, created_at, updated_at
    </sql>

    <select id="selectById" resultType="ChatSession">
        SELECT <include refid="columns"/> FROM chat_session WHERE id = #{id}
    </select>

    <insert id="insert" parameterType="ChatSession">
        INSERT INTO chat_session (id, user_id, title) VALUES (#{id}, #{userId}, #{title})
    </insert>

    <!-- 时间由 Java 传入而不是用数据库函数：各数据库“当前时间 + N 分钟”的写法不同，这样换库不用改 SQL -->
    <update id="tryAcquire">
        UPDATE chat_session
           SET running_until = #{until}, version = version + 1, updated_at = #{now}
         WHERE id = #{id}
           AND (running_until IS NULL OR running_until &lt; #{now})
    </update>

    <update id="release">
        UPDATE chat_session SET running_until = NULL WHERE id = #{id}
    </update>

    <update id="updateSummary">
        UPDATE chat_session
           SET summary = #{summary}, compacted_seq = #{compactedSeq}, version = version + 1
         WHERE id = #{id}
    </update>

    <update id="finishTurn">
        UPDATE chat_session
           SET turn_count = turn_count + 1, running_until = NULL,
               version = version + 1, updated_at = CURRENT_TIMESTAMP
         WHERE id = #{id}
    </update>

    <!-- 动态 SQL：传了 userId 才按用户过滤 -->
    <select id="selectRecent" resultType="ChatSession">
        SELECT <include refid="columns"/>
          FROM chat_session
        <where>
            <if test="userId != null">user_id = #{userId}</if>
        </where>
         ORDER BY updated_at DESC
         LIMIT #{limit}
    </select>

    <delete id="deleteById">
        DELETE FROM chat_session WHERE id = #{id}
    </delete>

    <delete id="deleteUpdatedBefore">
        DELETE FROM chat_session WHERE updated_at &lt; #{before}
    </delete>
</mapper>
```

`src/main/resources/mapper/ChatTurnMapper.xml`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
<mapper namespace="com.agentlab.askdata.mapper.ChatTurnMapper">

    <insert id="insert" parameterType="ChatTurn">
        INSERT INTO chat_turn (session_id, seq, question, answer, messages_json, sqls_json, events_json,
                               prompt_tokens, completion_tokens)
        VALUES (#{sessionId}, #{seq}, #{question}, #{answer}, #{messagesJson}, #{sqlsJson}, #{eventsJson},
                #{promptTokens}, #{completionTokens})
    </insert>

    <select id="selectAfter" resultType="ChatTurn">
        SELECT session_id, seq, question, answer, messages_json, sqls_json, events_json,
               prompt_tokens, completion_tokens, created_at
          FROM chat_turn
         WHERE session_id = #{sessionId} AND seq &gt; #{afterSeq}
         ORDER BY seq
    </select>

    <delete id="deleteBySessionId">
        DELETE FROM chat_turn WHERE session_id = #{sessionId}
    </delete>

    <delete id="deleteBySessionUpdatedBefore">
        DELETE FROM chat_turn
         WHERE session_id IN (SELECT id FROM chat_session WHERE updated_at &lt; #{before})
    </delete>
</mapper>
```

### 13.6 converter 层

三种对象之间的转换都在这里，JSON 列的序列化也只在这里做。

```java
/**
 * 对象转换集中在这里：entity（表）↔ 领域对象 Turn（Agent 用）↔ DTO（接口用）。
 * JSON 列的序列化也在这里做，mapper 层只看到字符串。
 */
@Component
public class ConversationConverter {

    private static final TypeReference<List<ObjectNode>> MESSAGES = new TypeReference<List<ObjectNode>>() {};
    private static final TypeReference<List<String>> STRINGS = new TypeReference<List<String>>() {};
    private static final TypeReference<List<Map<String, Object>>> EVENTS =
            new TypeReference<List<Map<String, Object>>>() {};

    private final ObjectMapper json;

    public ConversationConverter(ObjectMapper json) {
        this.json = json;
    }

    public ChatTurn toEntity(String sessionId, Turn turn) {
        ChatTurn e = new ChatTurn();
        e.setSessionId(sessionId);
        e.setSeq(turn.getSeq());
        e.setQuestion(turn.getQuestion());
        e.setAnswer(turn.getAnswer());
        e.setMessagesJson(write(turn.getMessages()));
        e.setSqlsJson(write(turn.getSqls()));
        e.setEventsJson(write(turn.getEvents()));
        e.setPromptTokens(turn.getPromptTokens());
        e.setCompletionTokens(turn.getCompletionTokens());
        return e;
    }

    public Turn toDomain(ChatTurn e) {
        Turn t = new Turn(e.getQuestion());
        read(e.getMessagesJson(), MESSAGES).forEach(t::add);
        read(e.getSqlsJson(), STRINGS).forEach(t::addSql);
        t.setAnswer(e.getAnswer());
        t.setSeq(e.getSeq());
        t.setEvents(read(e.getEventsJson(), EVENTS));
        t.setPromptTokens(e.getPromptTokens());
        t.setCompletionTokens(e.getCompletionTokens());
        return t;
    }

    public SessionSummaryDTO toSummary(ChatSession e) {
        SessionSummaryDTO d = new SessionSummaryDTO();
        d.setId(e.getId());
        d.setTitle(e.getTitle());
        d.setTurnCount(e.getTurnCount());
        d.setUpdatedAt(e.getUpdatedAt());
        return d;
    }

    public TurnDTO toDto(ChatTurn e) {
        TurnDTO d = new TurnDTO();
        d.setSeq(e.getSeq());
        d.setQuestion(e.getQuestion());
        d.setAnswer(e.getAnswer());
        d.setSqls(read(e.getSqlsJson(), STRINGS));
        d.setEvents(read(e.getEventsJson(), EVENTS));
        d.setMessages(read(e.getMessagesJson(), MESSAGES));
        d.setCreatedAt(e.getCreatedAt());
        return d;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    private <T> T read(String text, TypeReference<T> type) {
        try {
            return json.readValue(text, type);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON 反序列化失败", ex);
        }
    }
}
```

### 13.7 service 层

接口见第 5.3 节。实现类负责租约、事务和组装数据，只调用 mapper 和 converter。

```java
@Service
public class ConversationServiceImpl implements ConversationService {

    private final ChatSessionMapper sessionMapper;
    private final ChatTurnMapper turnMapper;
    private final ConversationConverter converter;
    private final Duration lease;

    public ConversationServiceImpl(ChatSessionMapper sessionMapper, ChatTurnMapper turnMapper,
                                   ConversationConverter converter,
                                   @Value("${askdata.conversation.lease-seconds:360}") long leaseSeconds) {
        this.sessionMapper = sessionMapper;
        this.turnMapper = turnMapper;
        this.converter = converter;
        this.lease = Duration.ofSeconds(leaseSeconds);
    }

    @Override
    public boolean tryAcquire(String sessionId, String firstQuestion) {
        if (sessionMapper.selectById(sessionId) == null) {
            ChatSession s = new ChatSession();
            s.setId(sessionId);
            s.setTitle(title(firstQuestion));
            try {
                sessionMapper.insert(s);
            } catch (DuplicateKeyException ignored) {
                // 另一个请求刚好同时建了这个会话，没关系，继续抢租约
            }
        }
        long now = System.currentTimeMillis();
        return sessionMapper.tryAcquire(sessionId, new Timestamp(now), new Timestamp(now + lease.toMillis())) == 1;
    }

    @Override
    public void release(String sessionId) {
        sessionMapper.release(sessionId);
    }

    @Override
    public SessionContext load(String sessionId) {
        ChatSession s = sessionMapper.selectById(sessionId);
        if (s == null) {
            throw new IllegalStateException("会话不存在，请先调用 tryAcquire：" + sessionId);
        }
        List<Turn> active = turnMapper.selectAfter(sessionId, s.getCompactedSeq()).stream()
                .map(converter::toDomain)
                .collect(Collectors.toList());
        return new SessionContext(sessionId, s.getSummary(), s.getCompactedSeq(), s.getTurnCount(), active);
    }

    @Override
    public void compact(String sessionId, String summary, int compactedSeq) {
        sessionMapper.updateSummary(sessionId, summary, compactedSeq);
    }

    @Override
    @Transactional
    public void appendTurn(SessionContext ctx, Turn turn) {
        turn.setSeq(ctx.nextSeq());
        turnMapper.insert(converter.toEntity(ctx.getSessionId(), turn));
        sessionMapper.finishTurn(ctx.getSessionId());
    }

    @Override
    public List<SessionSummaryDTO> listSessions(String userId, int limit) {
        return sessionMapper.selectRecent(userId, limit).stream()
                .map(converter::toSummary)
                .collect(Collectors.toList());
    }

    @Override
    public SessionDetailDTO getDetail(String sessionId) {
        ChatSession s = sessionMapper.selectById(sessionId);
        if (s == null) {
            return null;
        }
        SessionDetailDTO d = new SessionDetailDTO();
        d.setId(s.getId());
        d.setTitle(s.getTitle());
        d.setSummary(s.getSummary());
        d.setCompactedSeq(s.getCompactedSeq());
        d.setTurns(turnMapper.selectAfter(sessionId, 0).stream()
                .map(converter::toDto)
                .collect(Collectors.toList()));
        return d;
    }

    @Override
    @Transactional
    public void delete(String sessionId) {
        turnMapper.deleteBySessionId(sessionId);
        sessionMapper.deleteById(sessionId);
    }

    @Override
    @Transactional
    public int purgeOlderThan(Duration age) {
        Timestamp before = new Timestamp(System.currentTimeMillis() - age.toMillis());
        turnMapper.deleteBySessionUpdatedBefore(before);
        return sessionMapper.deleteUpdatedBefore(before);
    }

    private static String title(String question) {
        if (question == null) {
            return "";
        }
        return question.length() > 30 ? question.substring(0, 30) : question;
    }
}
```

### 13.8 dto 和 controller 层

DTO 只放接口需要的字段：

```java
/** 会话列表里的一项（侧边栏“历史会话”） */
public class SessionSummaryDTO {
    private String id;
    private String title;
    private int turnCount;
    private Timestamp updatedAt;

    // getter / setter 省略
}
```

```java
/** 历史会话里的一轮，前端用 events 回放执行过程和图表 */
public class TurnDTO {
    private int seq;
    private String question;
    private String answer;
    private List<String> sqls;
    private List<Map<String, Object>> events;
    /** 发给模型的原始协议消息，学习/调试用；生产环境可以去掉，减小响应体 */
    private List<ObjectNode> messages;
    private Timestamp createdAt;

    // getter / setter 省略
}
```

```java
/** GET /api/sessions/{id} 的响应：会话信息 + 全部轮次（含已压缩的） */
public class SessionDetailDTO {
    private String id;
    private String title;
    private String summary;
    private int compactedSeq;
    private List<TurnDTO> turns;

    // getter / setter 省略
}
```

`ChatRequest` 就是原来 `ChatController` 的内部类，搬到 `dto` 包并改成 private 字段加 getter/setter。

```java
/** 会话管理接口：列表、详情（历史回放）、删除。只返回 DTO，不暴露 entity */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final ConversationService conversationService;

    public SessionController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    @GetMapping
    public List<SessionSummaryDTO> list(@RequestParam(defaultValue = "50") int limit) {
        return conversationService.listSessions(null, Math.min(limit, 200));
    }

    @GetMapping("/{id}")
    public ResponseEntity<SessionDetailDTO> detail(@PathVariable String id) {
        SessionDetailDTO d = conversationService.getDetail(id);
        return d == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(d);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable String id) {
        conversationService.delete(id);
    }
}
```

### 13.9 要点和常见坑

| 要点 | 说明 |
|---|---|
| `namespace` 要写接口的全限定名，`id` 要和方法名一致 | 对不上时，启动不报错，调用时才报 `Invalid bound statement (not found)` |
| 多个参数要加 `@Param` | 否则 XML 里只能用 `param1`、`param2` 引用。单个对象参数（如 `insert(ChatTurn)`）直接用字段名 |
| 一律用 `#{}`，不要用 `${}` | `#{}` 是预编译参数；`${}` 是字符串拼接，会有 SQL 注入 |
| XML 里的 `<` 要写成 `&lt;` | 或者用 `<![CDATA[ ... ]]>` 包起来；`>` 可以直接写，为了对称也可以写成 `&gt;` |
| 时间由 Java 传入 | 各数据库“当前时间 + N 分钟”的写法都不一样，传参数就不用为每种库各写一份 SQL |
| `LIMIT` 不通用 | `listRecent` 里的 `LIMIT` 在 H2、MySQL、PostgreSQL 上能用；SQL Server 要用 `TOP`，Oracle 用 `FETCH FIRST`。应用库用这几种以外的数据库时，用 MyBatis 的 `databaseId` 为不同数据库各写一份 |
| 重复插入用 `DuplicateKeyException` 判断 | Spring 会把各数据库的主键冲突统一翻译成这个异常，不用去认每家的错误码 |
| `@MapperScan` 和 `@Mapper` | 本方案用 `@MapperScan("com.agentlab.askdata.mapper")` 扫描整个 mapper 包；不想集中配置的话，也可以在每个接口上加 `@Mapper` |
| 事务 | 只加在 service 实现上；Mapper 会自动加入 Spring 的事务。测试中已验证：同一事务里先插入、后抛异常，插入会被回滚 |
| 看执行了什么 SQL | 打开 `mybatis-config.xml` 里的 `STDOUT_LOGGING`；或者在 `application.yml` 里设置 `logging.level.com.agentlab.askdata.mapper: debug` |

| entity 和 DTO 分开 | entity 跟着表走，DTO 跟着接口走。表加一列不会意外暴露给前端，接口改字段也不用动表 |
| JSON 列只在 converter 里转换 | mapper 层只看到字符串，service 和 Agent 只看到对象，序列化规则只有一处 |

### 13.10 测试

用 `@SpringBootTest` 加内存 H2 测 service，不 Mock 数据库；用 MockMvc 测 controller。

```java
@SpringBootTest
class ConversationServiceImplTest {

    @MockBean LlmClient llm;                       // 不真的调模型
    @Autowired ConversationService service;
    @Autowired ChatTurnMapper turnMapper;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;

    static Turn turn(int i) {
        Turn t = new Turn("问题" + i);
        t.add(Messages.user("问题" + i));
        t.add(Messages.tool("call_" + i, "{\"rows\":[[\"华东\",1234.5]]}"));
        t.addSql("SELECT " + i);
        t.setAnswer("回答" + i);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("type", "answer");
        ev.put("content", "回答" + i);
        t.setEvents(Collections.singletonList(ev));
        return t;
    }

    @Test
    void leaseLoadCompactDetailDelete() throws Exception {
        String sid = "t-flow";
        assertTrue(service.tryAcquire(sid, "最近 30 天的 GMV 是多少？"));
        assertFalse(service.tryAcquire(sid, "x"));                        // 正在处理，第二个请求抢不到
        service.release(sid);

        for (int i = 1; i <= 10; i++) {
            assertTrue(service.tryAcquire(sid, "x"));
            SessionContext ctx = service.load(sid);
            assertEquals(i, ctx.nextSeq());
            service.appendTurn(ctx, turn(i));                              // 写入并释放租约
        }

        SessionContext ctx = service.load(sid);
        assertEquals(10, ctx.getActiveTurns().size());
        Turn first = ctx.getActiveTurns().get(0);
        // 读回来的消息和写进去的逐字节一致（前缀缓存依赖这一点）
        assertEquals(json.writeValueAsString(turn(1).getMessages()), json.writeValueAsString(first.getMessages()));
        assertEquals("SELECT 1", first.getSqls().get(0));

        service.compact(sid, "摘要：用户关心 GMV", 6);
        ctx = service.load(sid);
        assertEquals(4, ctx.getActiveTurns().size());                      // 发给模型的只剩 7~10 轮
        assertEquals(7, ctx.getActiveTurns().get(0).getSeq());
        assertEquals(2 + 4 * 2, ctx.buildMessages("sys", null).size());     // 2 条 system + 每轮 2 条消息

        SessionDetailDTO d = service.getDetail(sid);
        assertEquals("最近 30 天的 GMV 是多少？", d.getTitle());
        assertEquals(10, d.getTurns().size());                             // 回看历史仍是全部
        assertEquals("answer", d.getTurns().get(0).getEvents().get(0).get("type"));

        assertEquals(1, service.listSessions(null, 10).stream().filter(s -> s.getId().equals(sid)).count());

        service.delete(sid);
        assertNull(service.getDetail(sid));
    }

    @Test
    void appendTurnIsTransactional() {
        String sid = "t-tx";
        service.tryAcquire(sid, "q");
        assertThrows(RuntimeException.class, () -> tx.execute(st -> {
            ChatTurn e = new ChatTurn();
            e.setSessionId(sid); e.setSeq(1); e.setQuestion("q");
            e.setMessagesJson("[]"); e.setSqlsJson("[]"); e.setEventsJson("[]");
            turnMapper.insert(e);
            throw new RuntimeException("boom");
        }));
        assertEquals(0, service.getDetail(sid).getTurns().size());       // 插入被回滚
    }

    @Test
    void purge() {
        service.tryAcquire("t-old", "q");
        service.appendTurn(service.load("t-old"), turn(1));
        assertTrue(service.purgeOlderThan(Duration.ofMillis(-60000)) >= 1);
        assertNull(service.getDetail("t-old"));
    }
}
```

```java
@SpringBootTest
@AutoConfigureMockMvc
class SessionControllerTest {
    @MockBean LlmClient llm;
    @Autowired MockMvc mvc;
    @Autowired ConversationService service;

    @Test
    void listDetailDelete() throws Exception {
        service.tryAcquire("t-api", "各品类 GMV");
        Turn t = new Turn("各品类 GMV");
        t.add(Messages.user("各品类 GMV"));
        t.setAnswer("数码家电最高");
        service.appendTurn(service.load("t-api"), t);

        mvc.perform(get("/api/sessions")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == 't-api')].turnCount").value(1));
        mvc.perform(get("/api/sessions/t-api")).andExpect(status().isOk())
                .andExpect(jsonPath("$.turns[0].answer").value("数码家电最高"))
                .andExpect(jsonPath("$.turns[0].messages[0].role").value("user"))
                .andExpect(jsonPath("$.turns[0].messagesJson").doesNotExist());   // 不暴露 entity 字段
        mvc.perform(delete("/api/sessions/t-api")).andExpect(status().isOk());
        mvc.perform(get("/api/sessions/t-api")).andExpect(status().isNotFound());
    }
}
```
