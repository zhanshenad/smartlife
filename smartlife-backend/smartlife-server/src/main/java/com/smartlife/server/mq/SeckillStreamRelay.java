package com.smartlife.server.mq;

import com.smartlife.common.constant.MQConstants;
import com.smartlife.common.constant.RedisConstants;
import com.smartlife.pojo.dto.SeckillMessage;
import com.smartlife.server.config.SeckillStreamProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀 WAL 中继：消费 Redis Stream 投 RabbitMQ，成功或明确拒绝后清理条目。
 * 超时/异常留在待确认列表，由补偿任务重投；重复投递由消费端幂等兜住。
 */
@Slf4j
@Component
public class SeckillStreamRelay {

    private static final String STREAM_KEY = RedisConstants.SECKILL_STREAM_KEY;
    private static final String GROUP = RedisConstants.SECKILL_STREAM_GROUP;

    /** 明确拒绝时四步原子完成：还名额、摘用户、XACK、XDEL */
    private static final DefaultRedisScript<Long> REFUND_ACK_SCRIPT;

    static {
        REFUND_ACK_SCRIPT = new DefaultRedisScript<>();
        REFUND_ACK_SCRIPT.setLocation(new ClassPathResource("lua/seckill-refund-ack.lua"));
        REFUND_ACK_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final RabbitTemplate rabbitTemplate;
    private final SeckillStreamProperties properties;

    private final String consumerName = "relay-" + UUID.randomUUID().toString().substring(0, 8);

    private volatile boolean running;
    private volatile boolean groupReady;
    private Thread worker;

    public SeckillStreamRelay(StringRedisTemplate redis, RabbitTemplate rabbitTemplate,
                              SeckillStreamProperties properties) {
        this.redis = redis;
        this.rabbitTemplate = rabbitTemplate;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!properties.isRelayEnabled()) {
            log.info("秒杀 WAL 中继未启用");
            return;
        }
        try {
            ensureGroup();
        } catch (Exception e) {
            log.warn("秒杀 WAL 消费者组创建失败，稍后重试", e);
        }
        running = true;
        worker = new Thread(this::loop, "seckill-stream-relay");
        worker.setDaemon(true);
        worker.start();
        log.info("秒杀 WAL 中继已启动：consumer={}", consumerName);
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void loop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                pollOnce();
            } catch (Exception e) {
                if (hasCauseMessage(e, "NOGROUP")) {
                    groupReady = false;
                }
                log.error("秒杀 WAL 中继循环异常，1 秒后重试", e);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** 拉一批并投递，返回本轮读取条数（测试直接调用） */
    public int pollOnce() {
        ensureGroup();
        List<MapRecord<String, Object, Object>> records = readBatch();
        if (records == null || records.isEmpty()) {
            return 0;
        }
        for (MapRecord<String, Object, Object> record : records) {
            deliver(record);
        }
        return records.size();
    }

    /** 补偿：把超过阈值仍未确认的条目认领回来重投（消费者宕机/卡死的兜底） */
    public int reclaimStale() {
        ensureGroup();
        try {
            return doReclaim();
        } catch (RuntimeException e) {
            if (!hasCauseMessage(e, "NOGROUP")) {
                throw e;
            }
            // 流被清/Redis 重启后消费组丢失，重建后再试一次
            groupReady = false;
            ensureGroup();
            return doReclaim();
        }
    }

    @Scheduled(fixedDelayString = "${smartlife.seckill.stream.reclaim-interval-millis:60000}")
    public void scheduledReclaim() {
        if (!properties.isRelayEnabled()) {
            return;
        }
        try {
            reclaimStale();
        } catch (Exception e) {
            log.error("秒杀 WAL 补偿任务异常", e);
        }
    }

    private List<MapRecord<String, Object, Object>> readBatch() {
        try {
            return doRead();
        } catch (RuntimeException e) {
            if (!hasCauseMessage(e, "NOGROUP")) {
                throw e;
            }
            groupReady = false;
            ensureGroup();
            return doRead();
        }
    }

    private List<MapRecord<String, Object, Object>> doRead() {
        return redis.opsForStream().read(
                Consumer.from(GROUP, consumerName),
                StreamReadOptions.empty()
                        .count(properties.getBatchSize())
                        .block(Duration.ofMillis(properties.getBlockMillis())),
                StreamOffset.create(STREAM_KEY, ReadOffset.lastConsumed()));
    }

    private int doReclaim() {
        Duration idle = Duration.ofSeconds(properties.getReclaimIdleSeconds());
        PendingMessages pending = redis.opsForStream().pending(
                STREAM_KEY, GROUP, Range.unbounded(), properties.getBatchSize());
        if (pending == null) {
            return 0;
        }
        List<RecordId> ids = new ArrayList<>();
        for (PendingMessage message : pending) {
            if (message.getElapsedTimeSinceLastDelivery().compareTo(idle) >= 0) {
                ids.add(message.getId());
            }
        }
        if (ids.isEmpty()) {
            return 0;
        }
        List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
                STREAM_KEY, GROUP, consumerName, idle, ids.toArray(new RecordId[0]));
        if (claimed == null || claimed.isEmpty()) {
            return 0;
        }
        for (MapRecord<String, Object, Object> record : claimed) {
            deliver(record);
        }
        log.info("秒杀 WAL 补偿重投 {} 条", claimed.size());
        return claimed.size();
    }

    private void deliver(MapRecord<String, Object, Object> record) {
        SeckillMessage msg = toMessage(record);
        if (msg == null) {
            log.error("秒杀 WAL 条目字段非法，丢弃：id={}, value={}", record.getId(), record.getValue());
            ackAndDelete(record.getId());
            return;
        }
        try {
            CorrelationData correlationData = new CorrelationData(String.valueOf(msg.getOrderId()));
            rabbitTemplate.convertAndSend(MQConstants.SECKILL_EXCHANGE, MQConstants.SECKILL_ORDER_ROUTING_KEY,
                    msg, correlationData);
            CorrelationData.Confirm confirm = correlationData.getFuture()
                    .get(properties.getConfirmTimeoutSeconds(), TimeUnit.SECONDS);
            if (confirm.isAck() && correlationData.getReturned() == null) {
                ackAndDelete(record.getId());
                return;
            }
            refundAndAck(msg, record.getId());
            log.error("秒杀 WAL 投递被 broker 拒绝，已回补名额：orderId={}, voucherId={}, userId={}",
                    msg.getOrderId(), msg.getVoucherId(), msg.getUserId());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // 中断时消息状态未知，留在 PEL 等补偿重投
            log.error("等待 broker 确认被中断，条目留待重投：orderId={}", msg.getOrderId(), e);
        } catch (Exception e) {
            // 超时/连接异常：消息可能已投递，不能回补名额，留在 PEL 重投
            log.error("秒杀 WAL 投递失败，条目留待重投：orderId={}", msg.getOrderId(), e);
        }
    }

    private SeckillMessage toMessage(MapRecord<String, Object, Object> record) {
        Map<Object, Object> value = record.getValue();
        Object orderId = value.get("orderId");
        Object userId = value.get("userId");
        Object voucherId = value.get("voucherId");
        if (orderId == null || userId == null || voucherId == null) {
            return null;
        }
        try {
            return new SeckillMessage(Long.valueOf(userId.toString()),
                    Long.valueOf(voucherId.toString()), Long.valueOf(orderId.toString()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void ackAndDelete(RecordId id) {
        redis.opsForStream().acknowledge(STREAM_KEY, GROUP, id);
        redis.opsForStream().delete(STREAM_KEY, id);
    }

    private void refundAndAck(SeckillMessage msg, RecordId id) {
        redis.execute(REFUND_ACK_SCRIPT,
                List.of(RedisConstants.SECKILL_STOCK_KEY + msg.getVoucherId(),
                        RedisConstants.SECKILL_ORDER_KEY + msg.getVoucherId(),
                        STREAM_KEY),
                msg.getUserId().toString(), GROUP, id.getValue());
    }

    /**
     * 建消费者组，起始位点取 0-0：应用重启时流里未投递的记录也要能续上。
     * BUSYGROUP 说明已存在，属正常情况。
     */
    synchronized void ensureGroup() {
        if (groupReady) {
            return;
        }
        try {
            redis.execute((RedisCallback<String>) connection -> connection.streamCommands()
                    .xGroupCreate(STREAM_KEY.getBytes(StandardCharsets.UTF_8), GROUP,
                            ReadOffset.from("0-0"), true));
            groupReady = true;
        } catch (RuntimeException e) {
            if (hasCauseMessage(e, "BUSYGROUP")) {
                groupReady = true;
                return;
            }
            throw e;
        }
    }

    /** Spring 会把 Lettuce 异常包一层，原始信息在 cause 链里 */
    private boolean hasCauseMessage(Throwable e, String keyword) {
        Throwable current = e;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(keyword)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
