# 会话持久化方案：把短期记忆存进数据库

> 状态：方案，尚未实现。数据访问层给出 MyBatis（XML 映射文件）写法，见第 13 节，代码已在临时工程中跑通测试。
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
   ├── MybatisConversationRepository  默认：存应用库，MyBatis + XML 映射文件（新增，见第 13 节）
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

### 5.4 关键 SQL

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
| `memory/persist/` 下的实体、Mapper 接口、仓储实现 | 新增，MyBatis 写法见第 13 节 | 250 |
| `resources/mapper/*.xml`、`mybatis-config.xml`、`pom.xml` | 新增 MyBatis 依赖、配置和 SQL 映射文件 | 120 |
| `memory/InMemoryConversationRepository.java` | 由 `ConversationStore` 改来，加上限和过期 | 60 |
| `memory/SessionContext.java`、`Turn.java` | `Session` 改为请求内快照；`Turn` 加字段 | 40 |
| `agent/DataAgent.java` | 入口改为租约 + load + appendTurn；收集回放事件 | 40 |
| `agent/ContextCompactor.java` | 改为基于 `compactedSeq` | 20 |
| `web/ChatController.java` | 会话列表、历史、删除改用仓储 | 40 |
| `config/DataSourceConfig.java` | 显式事务管理器 | 10 |
| 定时清理任务 | `@Scheduled` + `@EnableScheduling` | 25 |
| 前端 `App.vue`、`api.js` | localStorage、历史回放、会话列表 | 120 |
| 测试 | 见第 11 节 | 200 |

后端约 700 行（其中 MyBatis 的 XML 和实体类占一半，大多是样板代码），前端约 120 行，测试约 200 行。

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

## 13. 用 MyBatis 实现（XML 映射文件）

前面的 SQL 用 MyBatis 写，就是把 SQL 放进 XML 映射文件，Java 里只留一个接口。下面的代码已经放进本项目的一份临时副本里跑过：
4 个集成测试，覆盖抢占/释放租约、压缩后只读未压缩轮次、事务回滚、动态 SQL、过期清理，全部通过；原有 23 个测试也不受影响。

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
        <!-- XML 里可以直接写 ChatSessionRow，不用写全限定名 -->
        <package name="com.agentlab.askdata.memory.persist"/>
    </typeAliases>
</configuration>
```

**方式二：全部写在 `application.yml`**

```yaml
mybatis:
  mapper-locations: classpath:mapper/*.xml
  type-aliases-package: com.agentlab.askdata.memory.persist
  configuration:
    map-underscore-to-camel-case: true
    default-statement-timeout: 10
```

**两个数据源怎么办：** 不用额外配置。MyBatis 的自动配置会用 `@Primary` 的那个数据源，也就是应用库，正好是会话表所在的库。
业务库仍然只通过 `bizJdbcTemplate` 只读访问，MyBatis 碰不到它。

### 13.3 文件结构

```
backend/src/main/java/com/agentlab/askdata/memory/persist/
├── ChatSessionRow.java                 chat_session 的一行
├── ChatTurnRow.java                    chat_turn 的一行
├── ChatSessionMapper.java              Mapper 接口（只有方法签名）
├── ChatTurnMapper.java
└── MybatisConversationRepository.java  仓储：组合两个 Mapper，管事务、JSON 转换
backend/src/main/resources/
├── mybatis-config.xml
└── mapper/
    ├── ChatSessionMapper.xml           SQL 写在这里
    └── ChatTurnMapper.xml
```

### 13.4 实体类

字段名是列名的驼峰形式，靠 `mapUnderscoreToCamelCase` 自动映射，不用写 `resultMap`。
三个 JSON 列在实体里就是 `String`，由仓储层用 `ObjectMapper` 转换，Mapper 只负责存取字符串，最简单也最不容易出错。

```java
/** chat_session 表的一行。字段名是列名的驼峰形式，靠 map-underscore-to-camel-case 自动映射 */
public class ChatSessionRow {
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

    // getter / setter 省略（IDE 生成即可）
}
```

```java
/** chat_turn 表的一行。三个 *Json 字段在仓储层用 ObjectMapper 转换，Mapper 只管存取字符串 */
public class ChatTurnRow {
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

    // getter / setter 省略（IDE 生成即可）
}
```

### 13.5 Mapper 接口

```java
/** SQL 写在 resources/mapper/ChatSessionMapper.xml，namespace 必须是这个接口的全限定名 */
@Mapper
public interface ChatSessionMapper {

    ChatSessionRow findById(@Param("id") String id);

    int insert(@Param("id") String id, @Param("userId") String userId, @Param("title") String title);

    /** 抢运行租约：返回 1 = 抢到，0 = 别的请求正在处理 */
    int tryAcquire(@Param("id") String id, @Param("now") Timestamp now, @Param("until") Timestamp until);

    int release(@Param("id") String id);

    int updateSummary(@Param("id") String id, @Param("summary") String summary,
                      @Param("compactedSeq") int compactedSeq);

    /** 一轮写完后：轮数 +1，并释放租约 */
    int finishTurn(@Param("id") String id);

    List<ChatSessionRow> listRecent(@Param("userId") String userId, @Param("limit") int limit);

    int deleteById(@Param("id") String id);

    int deleteOlderThan(@Param("before") Timestamp before);
}
```

```java
@Mapper
public interface ChatTurnMapper {

    int insert(ChatTurnRow row);

    /** seq > afterSeq 的轮次（发给模型的“未压缩部分”）；afterSeq 传 0 就是全部 */
    List<ChatTurnRow> listAfter(@Param("sessionId") String sessionId, @Param("afterSeq") int afterSeq);

    int deleteBySession(@Param("sessionId") String sessionId);

    int deleteBySessionsOlderThan(@Param("before") Timestamp before);
}
```

### 13.6 XML 映射文件

`src/main/resources/mapper/ChatSessionMapper.xml`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
<mapper namespace="com.agentlab.askdata.memory.persist.ChatSessionMapper">

    <sql id="columns">
        id, user_id, title, summary, compacted_seq, turn_count, running_until, version, created_at, updated_at
    </sql>

    <select id="findById" resultType="ChatSessionRow">
        SELECT <include refid="columns"/> FROM chat_session WHERE id = #{id}
    </select>

    <insert id="insert">
        INSERT INTO chat_session (id, user_id, title) VALUES (#{id}, #{userId}, #{title})
    </insert>

    <!-- 时间由 Java 传入而不是用数据库函数：各数据库的“当前时间 + N 分钟”写法不同，这样换库不用改 SQL -->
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
    <select id="listRecent" resultType="ChatSessionRow">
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

    <delete id="deleteOlderThan">
        DELETE FROM chat_session WHERE updated_at &lt; #{before}
    </delete>
</mapper>
```

`src/main/resources/mapper/ChatTurnMapper.xml`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
<mapper namespace="com.agentlab.askdata.memory.persist.ChatTurnMapper">

    <insert id="insert" parameterType="ChatTurnRow">
        INSERT INTO chat_turn (session_id, seq, question, answer, messages_json, sqls_json, events_json,
                               prompt_tokens, completion_tokens)
        VALUES (#{sessionId}, #{seq}, #{question}, #{answer}, #{messagesJson}, #{sqlsJson}, #{eventsJson},
                #{promptTokens}, #{completionTokens})
    </insert>

    <select id="listAfter" resultType="ChatTurnRow">
        SELECT session_id, seq, question, answer, messages_json, sqls_json, events_json,
               prompt_tokens, completion_tokens, created_at
          FROM chat_turn
         WHERE session_id = #{sessionId} AND seq &gt; #{afterSeq}
         ORDER BY seq
    </select>

    <delete id="deleteBySession">
        DELETE FROM chat_turn WHERE session_id = #{sessionId}
    </delete>

    <!-- 先删轮次再删会话（见 ChatSessionMapper.deleteOlderThan），两步放在同一个事务里 -->
    <delete id="deleteBySessionsOlderThan">
        DELETE FROM chat_turn
         WHERE session_id IN (SELECT id FROM chat_session WHERE updated_at &lt; #{before})
    </delete>
</mapper>
```

### 13.7 仓储实现

事务加在仓储上，Mapper 本身不加。`DataAgent` 只依赖第 5.3 节的接口，不直接用 Mapper。
下面只保留和数据库打交道的部分；JSON 与 `Turn` 对象之间的转换写在同一个类里，用注入的 `ObjectMapper` 完成。

```java
/** 方案里 ConversationRepository 的 MyBatis 实现（这里只保留和数据库打交道的部分） */
@Repository
public class MybatisConversationRepository {

    private final ChatSessionMapper sessions;
    private final ChatTurnMapper turns;

    public MybatisConversationRepository(ChatSessionMapper sessions, ChatTurnMapper turns) {
        this.sessions = sessions;
        this.turns = turns;
    }

    public boolean tryAcquire(String sessionId, String firstQuestion, Duration lease) {
        if (sessions.findById(sessionId) == null) {
            try {
                sessions.insert(sessionId, null, title(firstQuestion));
            } catch (DuplicateKeyException ignored) {
                // 另一个请求刚好同时建了这个会话，没关系，继续抢租约
            }
        }
        long now = System.currentTimeMillis();
        return sessions.tryAcquire(sessionId, new Timestamp(now), new Timestamp(now + lease.toMillis())) == 1;
    }

    public void release(String sessionId) {
        sessions.release(sessionId);
    }

    public ChatSessionRow session(String sessionId) {
        return sessions.findById(sessionId);
    }

    /** 发给模型的部分：已压缩之后的轮次 */
    public List<ChatTurnRow> activeTurns(ChatSessionRow s) {
        return turns.listAfter(s.getId(), s.getCompactedSeq());
    }

    public List<ChatTurnRow> history(String sessionId) {
        return turns.listAfter(sessionId, 0);
    }

    public void compact(String sessionId, String summary, int compactedSeq) {
        sessions.updateSummary(sessionId, summary, compactedSeq);
    }

    @Transactional
    public void appendTurn(ChatTurnRow row) {
        turns.insert(row);
        sessions.finishTurn(row.getSessionId());
    }

    @Transactional
    public void delete(String sessionId) {
        turns.deleteBySession(sessionId);
        sessions.deleteById(sessionId);
    }

    @Transactional
    public int purgeOlderThan(Duration age) {
        Timestamp before = new Timestamp(System.currentTimeMillis() - age.toMillis());
        turns.deleteBySessionsOlderThan(before);
        return sessions.deleteOlderThan(before);
    }

    private static String title(String q) {
        if (q == null) return "";
        return q.length() > 30 ? q.substring(0, 30) : q;
    }
}
```

### 13.8 要点和常见坑

| 要点 | 说明 |
|---|---|
| `namespace` 要写接口的全限定名，`id` 要和方法名一致 | 对不上时，启动不报错，调用时才报 `Invalid bound statement (not found)` |
| 多个参数要加 `@Param` | 否则 XML 里只能用 `param1`、`param2` 引用。单个对象参数（如 `insert(ChatTurnRow)`）直接用字段名 |
| 一律用 `#{}`，不要用 `${}` | `#{}` 是预编译参数；`${}` 是字符串拼接，会有 SQL 注入 |
| XML 里的 `<` 要写成 `&lt;` | 或者用 `<![CDATA[ ... ]]>` 包起来；`>` 可以直接写，为了对称也可以写成 `&gt;` |
| 时间由 Java 传入 | 各数据库“当前时间 + N 分钟”的写法都不一样，传参数就不用为每种库各写一份 SQL |
| `LIMIT` 不通用 | `listRecent` 里的 `LIMIT` 在 H2、MySQL、PostgreSQL 上能用；SQL Server 要用 `TOP`，Oracle 用 `FETCH FIRST`。应用库用这几种以外的数据库时，用 MyBatis 的 `databaseId` 为不同数据库各写一份 |
| 重复插入用 `DuplicateKeyException` 判断 | Spring 会把各数据库的主键冲突统一翻译成这个异常，不用去认每家的错误码 |
| `@Mapper` 和 `@MapperScan` | 接口上加 `@Mapper` 会被自动扫描；也可以在启动类上加 `@MapperScan("com.agentlab.askdata.memory.persist")`，接口上就不用每个都加 |
| 事务 | Mapper 自动加入 Spring 的 `@Transactional`。测试中已验证：同一事务里先插入、后抛异常，插入会被回滚 |
| 看执行了什么 SQL | 打开 `mybatis-config.xml` 里的 `STDOUT_LOGGING`；或者在 `application.yml` 里设置 `logging.level.com.agentlab.askdata.memory.persist: debug` |

### 13.9 测试

用 `@SpringBootTest` 加内存 H2 直接测 Mapper 和仓储，不需要 Mock 数据库。下面是测试用例的核心部分：

```java
@SpringBootTest
class MybatisConversationRepositoryTest {
    @MockBean LlmClient llm;                       // 不真的调模型
    @Autowired MybatisConversationRepository repo;
    @Autowired ChatTurnMapper turnMapper;
    @Autowired TransactionTemplate tx;

    @Test
    void leaseCompactAndDelete() {
        String sid = "t-flow";
        assertTrue(repo.tryAcquire(sid, "最近 30 天的 GMV 是多少？", Duration.ofMinutes(6)));
        assertFalse(repo.tryAcquire(sid, "x", Duration.ofMinutes(6)));       // 正在处理，第二个请求抢不到
        for (int i = 1; i <= 10; i++) {
            if (i > 1) assertTrue(repo.tryAcquire(sid, "x", Duration.ofMinutes(6)));
            repo.appendTurn(turn(sid, i));                                   // 写入并释放租约
        }
        repo.compact(sid, "摘要：用户关心 GMV", 6);
        ChatSessionRow s = repo.session(sid);
        assertEquals(4, repo.activeTurns(s).size());                          // 发给模型的只剩 7~10 轮
        assertEquals(10, repo.history(sid).size());                           // 回看历史仍是全部

        assertTrue(repo.tryAcquire(sid, "x", Duration.ofMillis(-1000)));      // 拿一个已经过期的租约
        assertTrue(repo.tryAcquire(sid, "x", Duration.ofMinutes(6)));         // 模拟崩溃后能被重新抢到

        repo.delete(sid);
        assertNull(repo.session(sid));
        assertEquals(0, repo.history(sid).size());
    }

    @Test
    void mapperJoinsSpringTransaction() {
        repo.tryAcquire("t-tx", "q", Duration.ofMinutes(6));
        assertThrows(RuntimeException.class, () -> tx.execute(st -> {
            turnMapper.insert(turn("t-tx", 1));
            throw new RuntimeException("boom");
        }));
        assertEquals(0, repo.history("t-tx").size());                         // 插入被回滚
    }
}
```
