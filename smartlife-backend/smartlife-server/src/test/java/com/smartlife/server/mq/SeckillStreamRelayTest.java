package com.smartlife.server.mq;

import com.smartlife.common.constant.MQConstants;
import com.smartlife.common.constant.RedisConstants;
import com.smartlife.pojo.dto.SeckillMessage;
import com.smartlife.server.config.SeckillStreamProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * WAL 中继的路径：投递成功清流、broker 明确拒绝回补、异常/超时留 PEL、
 * 消费组丢失自愈、脏数据清理、开关关闭不动。RabbitTemplate 用 mock，Redis 用真库。
 */
@SpringBootTest
@DisplayName("秒杀 WAL 中继")
class SeckillStreamRelayTest {

    private static final Long VOUCHER_ID = 8800101L;
    private static final Long USER_ID = 8800102L;
    private static final Long ORDER_ID = 8800103L;

    @Autowired
    private StringRedisTemplate redis;

    private RabbitTemplate rabbitTemplate;
    private SeckillStreamProperties properties;
    private SeckillStreamRelay relay;

    @BeforeEach
    void setUp() {
        cleanUp();
        rabbitTemplate = mock(RabbitTemplate.class);
        properties = new SeckillStreamProperties();
        properties.setBatchSize(10);
        properties.setBlockMillis(200);
        properties.setConfirmTimeoutSeconds(1);
        relay = new SeckillStreamRelay(redis, rabbitTemplate, properties);
        relay.ensureGroup();
    }

    @AfterEach
    void cleanUp() {
        redis.delete(RedisConstants.SECKILL_STREAM_KEY);
        redis.delete(RedisConstants.SECKILL_STOCK_KEY + VOUCHER_ID);
        redis.delete(RedisConstants.SECKILL_ORDER_KEY + VOUCHER_ID);
    }

    private void xadd(String userId, String voucherId) {
        redis.opsForStream().add(RedisConstants.SECKILL_STREAM_KEY,
                Map.of("orderId", ORDER_ID.toString(), "userId", userId, "voucherId", voucherId));
    }

    private void stubConfirm(boolean ack) {
        doAnswer(invocation -> {
            CorrelationData correlationData = invocation.getArgument(3);
            correlationData.getFuture().complete(
                    new CorrelationData.Confirm(ack, ack ? null : "rejected"));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(SeckillMessage.class), any(CorrelationData.class));
    }

    private long streamLength() {
        Long length = redis.opsForStream().size(RedisConstants.SECKILL_STREAM_KEY);
        return length == null ? 0L : length;
    }

    private long pendingCount() {
        PendingMessagesSummary summary = redis.opsForStream()
                .pending(RedisConstants.SECKILL_STREAM_KEY, RedisConstants.SECKILL_STREAM_GROUP);
        return summary == null ? 0L : summary.getTotalPendingMessages();
    }

    @Test
    @DisplayName("重复建组不抛异常（BUSYGROUP 被吞掉）")
    void ensureGroupIsIdempotent() {
        relay.ensureGroup();
        relay.ensureGroup();
    }

    @Test
    @DisplayName("投递成功：发 MQ 后 ACK + XDEL，流清空")
    void deliversAndCleans() {
        stubConfirm(true);
        xadd(USER_ID.toString(), VOUCHER_ID.toString());

        assertEquals(1, relay.pollOnce());

        verify(rabbitTemplate).convertAndSend(eq(MQConstants.SECKILL_EXCHANGE),
                eq(MQConstants.SECKILL_ORDER_ROUTING_KEY), any(SeckillMessage.class),
                any(CorrelationData.class));
        assertEquals(0L, streamLength());
        assertEquals(0L, pendingCount());
    }

    @Test
    @DisplayName("broker 明确拒绝：回补名额并清流")
    void refundsWhenBrokerRejects() {
        stubConfirm(false);
        redis.opsForValue().set(RedisConstants.SECKILL_STOCK_KEY + VOUCHER_ID, "5");
        redis.opsForSet().add(RedisConstants.SECKILL_ORDER_KEY + VOUCHER_ID, USER_ID.toString());
        xadd(USER_ID.toString(), VOUCHER_ID.toString());

        assertEquals(1, relay.pollOnce());

        assertEquals("6", redis.opsForValue().get(RedisConstants.SECKILL_STOCK_KEY + VOUCHER_ID));
        assertFalse(Boolean.TRUE.equals(redis.opsForSet()
                .isMember(RedisConstants.SECKILL_ORDER_KEY + VOUCHER_ID, USER_ID.toString())));
        assertEquals(0L, streamLength());
        assertEquals(0L, pendingCount());
    }

    @Test
    @DisplayName("发送异常：条目留在 PEL，补偿任务认领后重投并清流")
    void keepsPendingAndReclaims() {
        doThrow(new AmqpException("broker down")).when(rabbitTemplate)
                .convertAndSend(anyString(), anyString(), any(SeckillMessage.class), any(CorrelationData.class));
        xadd(USER_ID.toString(), VOUCHER_ID.toString());

        relay.pollOnce();

        assertEquals(1L, streamLength(), "发送失败不能丢，条目应留在流里");
        assertEquals(1L, pendingCount(), "条目应停留在待确认列表");

        stubConfirm(true);
        properties.setReclaimIdleSeconds(0);
        assertEquals(1, relay.reclaimStale());

        assertEquals(0L, streamLength());
        assertEquals(0L, pendingCount());
    }

    @Test
    @DisplayName("confirm 超时：不回补、留 PEL")
    void timeoutKeepsPending() {
        doNothing().when(rabbitTemplate)
                .convertAndSend(anyString(), anyString(), any(SeckillMessage.class), any(CorrelationData.class));
        redis.opsForValue().set(RedisConstants.SECKILL_STOCK_KEY + VOUCHER_ID, "5");
        xadd(USER_ID.toString(), VOUCHER_ID.toString());

        relay.pollOnce();

        assertEquals("5", redis.opsForValue().get(RedisConstants.SECKILL_STOCK_KEY + VOUCHER_ID),
                "状态未知不能回补");
        assertEquals(1L, pendingCount());
    }

    @Test
    @DisplayName("消费组丢失：自动重建后继续投递")
    void recreatesGroupWhenLost() {
        stubConfirm(true);
        redis.execute((RedisCallback<Boolean>) connection -> connection.streamCommands()
                .xGroupDestroy(RedisConstants.SECKILL_STREAM_KEY.getBytes(StandardCharsets.UTF_8),
                        RedisConstants.SECKILL_STREAM_GROUP));
        xadd(USER_ID.toString(), VOUCHER_ID.toString());

        assertEquals(1, relay.pollOnce());

        assertEquals(0L, streamLength());
    }

    @Test
    @DisplayName("脏数据：字段缺失直接清掉，不投 MQ")
    void dropsInvalidRecord() {
        redis.opsForStream().add(RedisConstants.SECKILL_STREAM_KEY,
                Map.of("orderId", ORDER_ID.toString(), "voucherId", VOUCHER_ID.toString()));

        relay.pollOnce();

        verify(rabbitTemplate, never()).convertAndSend(anyString(), anyString(),
                any(SeckillMessage.class), any(CorrelationData.class));
        assertEquals(0L, streamLength());
    }

    @Test
    @DisplayName("开关关闭：定时补偿不动作")
    void scheduledReclaimSkipsWhenDisabled() {
        properties.setRelayEnabled(false);
        relay.scheduledReclaim();
        assertEquals(0L, streamLength());
    }
}
