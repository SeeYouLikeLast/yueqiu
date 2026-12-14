package com.hm.badminton.rag;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 知识库检索配置（{@code hm.knowledge.*}）。
 *
 * <p>这些配置由主控统一在 application.yml 里声明，本类只负责绑定，不提供默认值兜底之外的
 * 任何写死常量——离线入库脚本与线上检索必须共用同一套集合名、维度、RRF 参数，否则召回口径
 * 会对不上。所有超时都设得比图侧 5s 总预算更紧，保证「检索慢」不会变成「整轮对话超时」。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "hm.knowledge")
public class KnowledgeProperties {

    private Milvus milvus = new Milvus();
    private Pg pg = new Pg();
    private Embedding embedding = new Embedding();
    private Rerank rerank = new Rerank();

    /**
     * 单次检索的总耗时预算。图侧 callWithTimeout 给的是 tool-timeout-seconds（5s），
     * 这里留 500ms 余量给父块回查与映射，避免刚好卡在边界上被判超时降级。
     */
    private long retrieveBudgetMillis = 4500L;

    @Data
    public static class Milvus {
        private String uri = "http://127.0.0.1:19530";
        private String collection = "hbadminton_kb";
        /** 单路（dense / sparse）召回条数，融合前的候选池大小。 */
        private int recallLimit = 20;
        /** RRF 平滑常数，必须与离线验收脚本一致（60）。 */
        private int rrfK = 60;
        private int timeoutMillis = 2000;
    }

    @Data
    public static class Pg {
        private String url = "jdbc:postgresql://127.0.0.1:5432/hbadminton_rag";
        private String username = "insurance";
        private String password = "insurance123";
        private int connectTimeoutSeconds = 2;
        private int queryTimeoutSeconds = 2;
    }

    @Data
    public static class Embedding {
        private String url = "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings";
        private String model = "text-embedding-v4";
        private int dim = 1024;
        private String apiKey = "";
        private int timeoutMillis = 2500;
    }

    @Data
    public static class Rerank {
        private boolean enabled = true;
        private String url = "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";
        private String model = "qwen3.7-text-rerank";
        private int timeoutMillis = 2000;
        /** 精排使用的密钥；留空则复用嵌入密钥（DashScope 同一账号同一个 Key）。 */
        private String apiKey = "";
    }
}
