package com.smartlife.server.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 秒杀 WAL 中继参数（§5.2.8）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "smartlife.seckill.stream")
public class SeckillStreamProperties {

    /** 中继开关：测试环境必须关掉，否则后台线程会和用例抢流里的数据 */
    private boolean relayEnabled = true;

    /** 每轮最多读多少条 */
    private int batchSize = 16;

    /** 无消息时阻塞多久再返回 */
    private long blockMillis = 1000;

    /** 等 broker 确认的超时秒数，超时视为状态未知，留在 PEL 重投 */
    private long confirmTimeoutSeconds = 3;

    /** 待确认超过多少秒视为消费者卡住，补偿任务用 XCLAIM 抢回来重投 */
    private long reclaimIdleSeconds = 60;
}
