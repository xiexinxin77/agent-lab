package com.agentlab.askdata.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** application.yml 里 askdata.* 的配置 */
@ConfigurationProperties(prefix = "askdata")
public class AskDataProperties {

    private final Llm llm = new Llm();
    private final Agent agent = new Agent();
    private final BizDb bizDb = new BizDb();

    public Llm getLlm() { return llm; }
    public Agent getAgent() { return agent; }
    public BizDb getBizDb() { return bizDb; }

    public static class Llm {
        private String baseUrl = "https://api.deepseek.com";
        private String chatPath = "/v1/chat/completions";
        private String apiKey = "";
        private String model = "deepseek-chat";
        private double temperature = 0.1;
        private int timeoutSeconds = 120;
        /** 是否用流式（stream: true）调用模型，逐字推送给前端 */
        private boolean stream = true;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getChatPath() { return chatPath; }
        public void setChatPath(String chatPath) { this.chatPath = chatPath; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public boolean isStream() { return stream; }
        public void setStream(boolean stream) { this.stream = stream; }
    }

    public static class Agent {
        private int maxSteps = 8;
        private int maxTurnsBeforeCompact = 10;
        private int keepRecentTurns = 4;
        private int maxResultRows = 200;
        private int recallLimit = 5;

        public int getMaxSteps() { return maxSteps; }
        public void setMaxSteps(int maxSteps) { this.maxSteps = maxSteps; }
        public int getMaxTurnsBeforeCompact() { return maxTurnsBeforeCompact; }
        public void setMaxTurnsBeforeCompact(int v) { this.maxTurnsBeforeCompact = v; }
        public int getKeepRecentTurns() { return keepRecentTurns; }
        public void setKeepRecentTurns(int keepRecentTurns) { this.keepRecentTurns = keepRecentTurns; }
        public int getMaxResultRows() { return maxResultRows; }
        public void setMaxResultRows(int maxResultRows) { this.maxResultRows = maxResultRows; }
        public int getRecallLimit() { return recallLimit; }
        public void setRecallLimit(int recallLimit) { this.recallLimit = recallLimit; }
    }

    public static class BizDb {
        private String url;
        private String username;
        private String password;
        private boolean initSampleData = true;
        private java.util.List<String> includeTables = new java.util.ArrayList<>();

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public boolean isInitSampleData() { return initSampleData; }
        public void setInitSampleData(boolean initSampleData) { this.initSampleData = initSampleData; }
        public java.util.List<String> getIncludeTables() { return includeTables; }
        public void setIncludeTables(java.util.List<String> includeTables) { this.includeTables = includeTables; }
    }
}
