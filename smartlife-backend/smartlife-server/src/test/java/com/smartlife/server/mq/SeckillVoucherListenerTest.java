package com.smartlife.server.mq;

import com.rabbitmq.client.Channel;
import com.smartlife.common.constant.MQConstants;
import com.smartlife.pojo.dto.SeckillMessage;
import com.smartlife.server.service.IVoucherOrderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.io.IOException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 死信兜底：重试成功只 ACK；再失败转人工队列后 ACK，不再 nack 丢弃。
 * 纯 mock，不起 Spring 上下文。
 */
@DisplayName("秒杀订单消费者：死信兜底")
class SeckillVoucherListenerTest {

    private final IVoucherOrderService voucherOrderService = mock(IVoucherOrderService.class);
    private final RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
    private final SeckillVoucherListener listener = new SeckillVoucherListener(voucherOrderService, rabbitTemplate);
    private final Channel channel = mock(Channel.class);
    private final SeckillMessage msg = new SeckillMessage(1L, 2L, 3L);

    @Test
    @DisplayName("死信重试成功：只 ACK，不转人工队列")
    void deadRetrySucceeds() throws IOException {
        listener.handleDead(msg, channel, 7L);

        verify(channel).basicAck(7L, false);
        verify(rabbitTemplate, never()).convertAndSend(anyString(), anyString(), any(Object.class));
    }

    @Test
    @DisplayName("死信再失败：转人工兜底队列后 ACK")
    void deadFailureMovesToParkQueue() throws IOException {
        doThrow(new RuntimeException("db down")).when(voucherOrderService).handleSeckillMessage(msg);

        listener.handleDead(msg, channel, 7L);

        verify(rabbitTemplate).convertAndSend(MQConstants.SECKILL_PARK_EXCHANGE,
                MQConstants.SECKILL_PARK_ROUTING_KEY, msg);
        verify(channel).basicAck(7L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("转人工队列也失败：requeue 留待重试，不丢消息")
    void parkPublishFailureRequeues() throws IOException {
        doThrow(new RuntimeException("db down")).when(voucherOrderService).handleSeckillMessage(msg);
        doThrow(new AmqpException("broker down")).when(rabbitTemplate)
                .convertAndSend(MQConstants.SECKILL_PARK_EXCHANGE, MQConstants.SECKILL_PARK_ROUTING_KEY, msg);

        listener.handleDead(msg, channel, 7L);

        verify(channel).basicNack(7L, false, true);
        verify(channel, never()).basicAck(7L, false);
    }
}
