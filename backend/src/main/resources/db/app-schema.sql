-- 长期记忆：业务口径、用户偏好、纠错经验等，跨会话保留（示例口径由 SampleMemorySeeder 写入）
CREATE TABLE IF NOT EXISTS agent_memory (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    category    VARCHAR(32)   NOT NULL,          -- glossary 业务口径 / preference 偏好 / lesson 经验
    content     VARCHAR(2000) NOT NULL,
    keywords    VARCHAR(500)  NOT NULL DEFAULT '',
    hit_count   INT           NOT NULL DEFAULT 0,
    created_at  TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
