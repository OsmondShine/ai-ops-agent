package com.example.aiops.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.knowledge")
public class KnowledgeProperties {
    private boolean enabled = true;
    private String indexName = "aiops-knowledge-v2";
    private String legacyIndexName = "aiops-knowledge-v1";
    private int chunkSize = 1200;
    private int chunkOverlap = 150;
    private int maxDocumentCharacters = 200000;
    private long maxUploadBytes = 20L * 1024 * 1024;
    private int defaultTopK = 5;
    private int maxTopK = 10;
    private int candidateK = 30;
    /**
     * Minimum dense-vector similarity (Elasticsearch cosine score, 0..1) for a chunk to be
     * accepted by the kNN branch. Candidates below this threshold are dropped before RRF.
     * Set to 0 to disable the gate.
     */
    private double minSimilarity = 0.72;
    /**
     * Minimum BM25 score for a chunk to be accepted by the lexical branch. BM25 scores scale
     * with query length, so this only trims the long tail; precision is primarily enforced by
     * minimum_should_match. Set to 0 to disable the gate.
     */
    private double minLexicalScore = 2.5;
    private Embedding embedding = new Embedding();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public String getIndexName() { return indexName; }
    public void setIndexName(String value) { indexName = value; }
    public String getLegacyIndexName() { return legacyIndexName; }
    public void setLegacyIndexName(String value) { legacyIndexName = value; }
    public int getChunkSize() { return chunkSize; }
    public void setChunkSize(int value) { chunkSize = value; }
    public int getChunkOverlap() { return chunkOverlap; }
    public void setChunkOverlap(int value) { chunkOverlap = value; }
    public int getMaxDocumentCharacters() { return maxDocumentCharacters; }
    public void setMaxDocumentCharacters(int value) { maxDocumentCharacters = value; }
    public long getMaxUploadBytes() { return maxUploadBytes; }
    public void setMaxUploadBytes(long value) { maxUploadBytes = value; }
    public int getDefaultTopK() { return defaultTopK; }
    public void setDefaultTopK(int value) { defaultTopK = value; }
    public int getMaxTopK() { return maxTopK; }
    public void setMaxTopK(int value) { maxTopK = value; }
    public int getCandidateK() { return candidateK; }
    public void setCandidateK(int value) { candidateK = value; }
    public double getMinSimilarity() { return minSimilarity; }
    public void setMinSimilarity(double value) { minSimilarity = value; }
    public double getMinLexicalScore() { return minLexicalScore; }
    public void setMinLexicalScore(double value) { minLexicalScore = value; }
    public Embedding getEmbedding() { return embedding; }
    public void setEmbedding(Embedding value) { embedding = value; }

    public static class Embedding {
        /** Provider identifier; provider implementations are selected by Spring configuration. */
        private String provider = "bailian";
        private String baseUrl = "https://YOUR_WORKSPACE_ID.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1";
        private String apiKey = "";
        private String model = "text-embedding-v4";
        private int dimensions = 1024;
        private int batchSize = 10;
        private int timeoutSeconds = 60;
        private int maxRetries = 3;

        public String getProvider() { return provider; }
        public void setProvider(String value) { provider = value; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String value) { baseUrl = value; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String value) { apiKey = value; }
        public String getModel() { return model; }
        public void setModel(String value) { model = value; }
        public int getDimensions() { return dimensions; }
        public void setDimensions(int value) { dimensions = value; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int value) { batchSize = value; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int value) { timeoutSeconds = value; }
        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int value) { maxRetries = value; }
    }
}
