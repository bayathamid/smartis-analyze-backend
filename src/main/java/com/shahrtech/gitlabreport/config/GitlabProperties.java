package com.shahrtech.gitlabreport.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gitlab")
public class GitlabProperties {

    private String baseUrl;
    private String token;
    private boolean allGroups = true;
    private boolean includeSubgroups = true;
    private int perPage = 100;
    private int connectTimeoutMs = 5000;
    private int readTimeoutMs = 30000;
    private Lifecycle lifecycle = new Lifecycle();

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public boolean isAllGroups() { return allGroups; }
    public void setAllGroups(boolean allGroups) { this.allGroups = allGroups; }
    public boolean isIncludeSubgroups() { return includeSubgroups; }
    public void setIncludeSubgroups(boolean includeSubgroups) { this.includeSubgroups = includeSubgroups; }
    public int getPerPage() { return perPage; }
    public void setPerPage(int perPage) { this.perPage = perPage; }
    public int getConnectTimeoutMs() { return connectTimeoutMs; }
    public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }
    public int getReadTimeoutMs() { return readTimeoutMs; }
    public void setReadTimeoutMs(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }
    public Lifecycle getLifecycle() { return lifecycle; }
    public void setLifecycle(Lifecycle lifecycle) { this.lifecycle = lifecycle; }

    public static class Lifecycle {
        private String sitTargetBranch = "sit";
        private boolean sitSourceAny = true;
        private String sitToUatSourceBranch = "sit";
        private String sitToUatTargetBranch = "uat";
        private String uatToProdSourceBranch = "uat";
        private String uatToProdTargetBranch = "prod";

        public String getSitTargetBranch() { return sitTargetBranch; }
        public void setSitTargetBranch(String sitTargetBranch) { this.sitTargetBranch = sitTargetBranch; }
        public boolean isSitSourceAny() { return sitSourceAny; }
        public void setSitSourceAny(boolean sitSourceAny) { this.sitSourceAny = sitSourceAny; }
        public String getSitToUatSourceBranch() { return sitToUatSourceBranch; }
        public void setSitToUatSourceBranch(String value) { this.sitToUatSourceBranch = value; }
        public String getSitToUatTargetBranch() { return sitToUatTargetBranch; }
        public void setSitToUatTargetBranch(String value) { this.sitToUatTargetBranch = value; }
        public String getUatToProdSourceBranch() { return uatToProdSourceBranch; }
        public void setUatToProdSourceBranch(String value) { this.uatToProdSourceBranch = value; }
        public String getUatToProdTargetBranch() { return uatToProdTargetBranch; }
        public void setUatToProdTargetBranch(String value) { this.uatToProdTargetBranch = value; }
    }
}
