package com.example.aiops.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.knowledge")
public class KnowledgeProperties {
    private boolean enabled = true;
    private String indexName = "aiops-knowledge-v1";
    private int chunkSize = 1200;
    private int chunkOverlap = 150;
    private int maxDocumentCharacters = 200000;
    private long maxUploadBytes = 20L * 1024 * 1024;
    private int defaultTopK = 5;
    private int maxTopK = 10;
    private int candidateK = 30;
    private Embedding embedding = new Embedding();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public String getIndexName() { return indexName; }
    public void setIndexName(String value) { indexName = value; }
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
    public Embedding getEmbedding() { return embedding; }
    public void setEmbedding(Embedding value) { embedding = value; }

    public static class Embedding {
        private String baseUrl = "https://api.openai.com/v1";
        private String apiKey = "";
        private String model = "text-embedding-3-small";
        private int dimensions = 1536;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String value) { baseUrl = value; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String value) { apiKey = value; }
        public String getModel() { return model; }
        public void setModel(String value) { model = value; }
        public int getDimensions() { return dimensions; }
        public void setDimensions(int value) { dimensions = value; }
    }
}
