package com.agentlab.askdata.memory;

import java.sql.Timestamp;

public class MemoryItem {
    private long id;
    private String category;
    private String content;
    private String keywords;
    private int hitCount;
    private Timestamp createdAt;
    /** 召回打分，仅检索时有值 */
    private transient double score;

    public long getId() { return id; }
    public void setId(long id) { this.id = id; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getKeywords() { return keywords; }
    public void setKeywords(String keywords) { this.keywords = keywords; }
    public int getHitCount() { return hitCount; }
    public void setHitCount(int hitCount) { this.hitCount = hitCount; }
    public Timestamp getCreatedAt() { return createdAt; }
    public void setCreatedAt(Timestamp createdAt) { this.createdAt = createdAt; }
    public double getScore() { return score; }
    public void setScore(double score) { this.score = score; }
}
