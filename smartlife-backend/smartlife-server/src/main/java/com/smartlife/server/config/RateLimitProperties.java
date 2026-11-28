package com.smartlife.server.config;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 秒杀入口令牌桶参数（§5.2.11）。
 * 容量与速率按压测结果调整：全局桶取稳定承载 QPS 的八成为宜。
 */
@Data
@Component
@ConfigurationProperties(prefix = "smartlife.rate-limit")
public class RateLimitProperties {

    /** 关闭后不做任何限流判定，压测对照或本地调试用 */
    private boolean enabled = true;

    private Bucket user = new Bucket(5, 2);

    private Bucket global = new Bucket(1000, 600);

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Bucket {

        /** 桶容量，即允许的瞬时突发量 */
        private int capacity;

        /** 每秒补充的令牌数，即长期平均速率上限 */
        private double refillPerSecond;
    }
}
