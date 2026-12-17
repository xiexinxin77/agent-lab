package com.agentlab.askdata.memory;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 长期记忆：跨会话保存的知识（业务口径、用户偏好、踩过的坑）。
 *
 * 检索用的是最朴素的“关键词 + 字符二元组(bigram)重叠”打分，零依赖、好理解。
 * 进阶方向：换成向量检索（embedding + 向量库），见 docs/learning-guide.md。
 */
@Service
public class LongTermMemory {

    private static final BeanPropertyRowMapper<MemoryItem> ROW = new BeanPropertyRowMapper<>(MemoryItem.class);

    private final JdbcTemplate app;

    public LongTermMemory(JdbcTemplate app) {
        this.app = app;
    }

    public MemoryItem save(String category, String content, String keywords) {
        KeyHolder kh = new GeneratedKeyHolder();
        app.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO agent_memory (category, content, keywords) VALUES (?, ?, ?)",
                    new String[]{"id"});   // 只取 id：H2 会把所有带默认值的列（如 created_at）都当成生成列返回
            ps.setString(1, category);
            ps.setString(2, content);
            ps.setString(3, keywords == null ? "" : keywords);
            return ps;
        }, kh);
        Number id = kh.getKey();
        return app.queryForObject("SELECT * FROM agent_memory WHERE id = ?", ROW, id.longValue());
    }

    public List<MemoryItem> list() {
        return app.query("SELECT * FROM agent_memory ORDER BY id DESC", ROW);
    }

    public void delete(long id) {
        app.update("DELETE FROM agent_memory WHERE id = ?", id);
    }

    /** 按相关度检索，score 为 0 的不返回 */
    public List<MemoryItem> search(String query, int limit) {
        List<MemoryItem> scored = new ArrayList<>();
        String q = normalize(query);
        Set<String> qGrams = bigrams(q);
        for (MemoryItem m : list()) {
            double score = 0;
            for (String kw : m.getKeywords().split("[,，\\s]+")) {
                String k = normalize(kw);
                if (!k.isEmpty() && q.contains(k)) {
                    score += 3;               // 关键词命中权重高
                }
            }
            Set<String> mGrams = bigrams(normalize(m.getContent() + m.getKeywords()));
            int overlap = 0;
            for (String g : qGrams) {
                if (mGrams.contains(g)) overlap++;
            }
            score += qGrams.isEmpty() ? 0 : (double) overlap / qGrams.size() * 2;
            if (score >= 0.5) {
                m.setScore(score);
                scored.add(m);
            }
        }
        scored.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));
        return scored.size() > limit ? new ArrayList<>(scored.subList(0, limit)) : scored;
    }

    /** 自动召回：检索 + 记录命中次数（可以据此淘汰从来没用过的记忆） */
    public List<MemoryItem> recall(String question, int limit) {
        List<MemoryItem> hits = search(question, limit);
        for (MemoryItem m : hits) {
            app.update("UPDATE agent_memory SET hit_count = hit_count + 1 WHERE id = ?", m.getId());
        }
        return hits;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[\\s\\p{Punct}，。、；：？！（）【】“”‘’]+", "");
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i + 2 <= s.length(); i++) {
            out.add(s.substring(i, i + 2));
        }
        return out;
    }
}
