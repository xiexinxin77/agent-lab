# 会话持久化方案：把短期记忆存进数据库

> 状态：方案，尚未实现。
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

### 5.1 分层

```
web/ChatController          接收请求，SSE 推事件（基本不改）
   │
agent/DataAgent             占用会话 → 读上下文 → 压缩 → ReAct 循环 → 写回（改动集中在入口和 finish）
   │
memory/ConversationRepository   接口：会话的读写
   ├── JdbcConversationRepository     默认：存应用库（新增）
   └── InMemoryConversationRepository 可选：单测和“不想落库”的演示用（由现在的 ConversationStore 改来，加上数量上限和过期）
```

用接口隔开有两个好处：Agent 不关心存在哪里；单测不需要数据库。

### 5.2 领域对象

现在的 `Session` 是一个长期驻留、到处共享、靠 `synchronized` 保护的对象。改完后它变成**一次请求内的快照**：

```java
/** 一次请求从数据库读出来的会话上下文。请求结束就丢弃，不在请求之间共享。 */
public class SessionContext {
    private final String sessionId;
    private String summary;            // 可能为空
    private int compactedSeq;
    private final int turnCount;       // 读出时的已完成轮数，新一轮的 seq = turnCount + 1
    private final List<Turn> activeTurns;   // seq > compactedSeq 的轮次，按 seq 升序

    public List<ObjectNode> buildMessages(String systemPrompt, Turn current) { ... }  // 拼接逻辑和现在的 Session 一样
}
```

`Turn` 基本不变，增加 `seq`、`events`（要回放的事件）和 token 字段。

### 5.3 仓储接口

```java
public interface ConversationRepository {

    /**
     * 占用会话：会话不存在就新建，然后尝试获取运行租约。
     * @return true 表示占用成功；false 表示这个会话已经有请求在处理
     */
    boolean tryAcquire(String sessionId, Duration lease);

    /** 释放租约（出错或中途断开时调用；正常结束时在 appendTurn 里顺带释放） */
    void release(String sessionId);

    /** 读出发给模型需要的上下文：summary + 未压缩的轮次 */
    SessionContext load(String sessionId);

    /** 压缩：更新摘要，并把 seq <= compactedSeq 的轮次标记为已压缩 */
    void compact(String sessionId, String summary, int compactedSeq);

    /** 写入完成的一轮，turn_count + 1，释放租约。同一个事务。 */
    void appendTurn(String sessionId, Turn turn);

    // —— 给界面用 ——
    List<SessionSummary> listSessions(String userId, int limit);   // 侧边栏会话列表
    List<Turn> history(String sessionId);                           // 全部轮次，含已压缩的，用于回放
    void delete(String sessionId);                                  // 删除会话及其所有轮次
    int purgeOlderThan(Duration age);                               // 定时清理
}
```

### 5.4 关键 SQL（JdbcConversationRepository）

```sql
-- tryAcquire：先确保会话存在（并发下两个请求可能同时插入同一个 id，失败的那个吞掉主键冲突即可）
INSERT INTO chat_session (id, title) VALUES (?, ?);

-- 再抢租约：没人在跑，或者上一个租约已过期（进程崩溃等），才能抢到。更新 1 行 = 成功
UPDATE chat_session
   SET running_until = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP
 WHERE id = ?
   AND (running_until IS NULL OR running_until < CURRENT_TIMESTAMP);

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

JSON 字段用 Spring 容器里的 `ObjectMapper` 序列化和反序列化。`messages_json` 读回来是 `List<ObjectNode>`，可以原样放进请求。

### 5.5 DataAgent 的改动

只改入口和收尾，ReAct 循环本身不动：

```java
public void chat(String sessionId, String question, AgentListener listener) {
    if (!repo.tryAcquire(sessionId, LEASE)) {
        listener.onEvent(AgentEvent.error("上一条消息还在处理中，请稍候"));
        return;
    }
    boolean saved = false;
    try {
        SessionContext ctx = repo.load(sessionId);
        compactIfNeeded(ctx, listener);            // ContextCompactor 改为读写 ctx，再调用 repo.compact(...)
        Turn turn = runReactLoop(ctx, question, listener);   // 即现在 doChat 的主体
        repo.appendTurn(sessionId, turn);          // 写入并释放租约
        saved = true;
    } catch (Exception e) {
        log.warn("agent failed", e);
        listener.onEvent(AgentEvent.error(e.getMessage()));
    } finally {
        if (!saved) repo.release(sessionId);       // 失败的轮次不写入，保持历史合法（和现在的语义一致）
    }
}
```

要点：

- 原来的 `synchronized (session)` 删掉，换成数据库租约（见第 6 节）。
- `finish()` 里的 `session.addTurn(turn)` 换成 `repo.appendTurn(...)`。`done` 事件里的 `sessionTurns` 改为 `ctx.getTurnCount() + 1`。
- 收集回放事件：在 `AgentListener` 外面包一层，把除 `*_delta` 以外的事件存进 `turn.events`。
  只存完整事件，体积可控，回放效果也一样。
- `ContextCompactor.compactIfNeeded(SessionContext)`：判断逻辑不变（未压缩轮次 ≥ 10 就压缩到只剩最近 4 轮）。
  不再调用 `popOldest`，改为算出新的 `compactedSeq` 和摘要，先调用 `repo.compact(...)`，再从 `ctx` 里移除这几轮。

### 5.6 ConversationStore 的去留

- 删除 `ConversationStore`，所有用到它的地方改为注入 `ConversationRepository`：
  - `DataAgent`
  - `ChatController` 的 `GET` 和 `DELETE /api/sessions/{id}`
- 现在的内存实现改名为 `InMemoryConversationRepository`，并**必须**加上数量上限和闲置过期（Caffeine 的 `maximumSize` + `expireAfterAccess`）。
  只在 `askdata.conversation.store=memory` 时启用，供演示和单测使用。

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
| POST | `/api/chat` | 不变 |
| GET | `/api/sessions` | **新增**：会话列表（id、标题、轮数、更新时间），按更新时间倒序 |
| GET | `/api/sessions/{id}` | 改为从数据库读，返回所有轮次（包括已压缩的）以及各轮的 `events` |
| DELETE | `/api/sessions/{id}` | 改为删除数据库里的记录 |

### 7.2 前端

1. sessionId 存进 `localStorage`，刷新后继续用同一个会话，不再每次新建。新会话的 id 用 `crypto.randomUUID()` 生成，更不容易撞。
2. 启动时，如果有保存的 sessionId，就请求 `GET /api/sessions/{id}`，把每轮的 `question` 放成用户消息，
   再把 `events` 逐条喂给现有的 `onAgentEvent()`，还原执行过程、图表和回答。
3. 侧边栏增加“历史会话”列表，可以切换和删除。
4. “新对话”按钮：只生成新 id 并清空界面，**不再删除**旧会话（旧会话留在历史列表里）。

## 8. 改动清单与工作量

| 文件 | 改动 | 约多少行 |
|---|---|---|
| `db/app-schema.sql` | 新增两张表 | 30 |
| `application.yml`、`AskDataProperties` | `askdata.conversation.store`、`retention-days`；应用库改成文件库或 MySQL（见第 10 节） | 20 |
| `memory/ConversationRepository.java` | 新增接口 | 30 |
| `memory/JdbcConversationRepository.java` | 新增实现 | 180 |
| `memory/InMemoryConversationRepository.java` | 由 `ConversationStore` 改来，加上限和过期 | 60 |
| `memory/SessionContext.java`、`Turn.java` | `Session` 改为请求内快照；`Turn` 加字段 | 40 |
| `agent/DataAgent.java` | 入口改为租约 + load + appendTurn；收集回放事件 | 40 |
| `agent/ContextCompactor.java` | 改为基于 `compactedSeq` | 20 |
| `web/ChatController.java` | 会话列表、历史、删除改用仓储 | 40 |
| `config/DataSourceConfig.java` | 显式事务管理器 | 10 |
| 定时清理任务 | `@Scheduled` + `@EnableScheduling` | 25 |
| 前端 `App.vue`、`api.js` | localStorage、历史回放、会话列表 | 120 |
| 测试 | 见第 11 节 | 200 |

后端约 500 行，前端约 120 行，测试约 200 行。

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
    store: jdbc              # jdbc | memory
    retention-days: 90       # 会话保留天数，0 = 不清理
    lease-seconds: 360       # 运行租约，略大于一次请求的超时时间
```

同时记得把 `data/` 加进 `.gitignore`。

## 11. 测试方案

| 测试 | 验证什么 |
|---|---|
| `JdbcConversationRepositoryTest`（H2 内存库） | 新建/读取/写入轮次；`compact` 后 `load` 只返回 `seq > compactedSeq` 的轮次，`history` 仍返回全部；`delete` 删干净 |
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
