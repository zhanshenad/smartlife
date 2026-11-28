package com.smartlife.server.mq;

import com.rabbitmq.client.Channel;
import com.smartlife.common.constant.MQConstants;
import com.smartlife.pojo.dto.SeckillMessage;
import com.smartlife.server.service.IVoucherOrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 秒杀订单消费者：手动 ACK。成功 basicAck；异常 basicNack(requeue=false) 转死信，
 * 防止毒消息无限重投（§5.2.6 设计点 2）。
 * 死信消费者复用同一套落库逻辑 = "重试一次"；仍失败则转人工兜底队列，不再丢弃。
 */
@Slf4j
@Component
public class SeckillVoucherListener {

    private final IVoucherOrderService voucherOrderService;
    private final RabbitTemplate rabbitTemplate;

    public SeckillVoucherListener(IVoucherOrderService voucherOrderService, RabbitTemplate rabbitTemplate) {
        this.voucherOrderService = voucherOrderService;
        this.rabbitTemplate = rabbitTemplate;
    }

    @RabbitListener(queues = MQConstants.SECKILL_ORDER_QUEUE)
    public void handleOrder(SeckillMessage msg, Channel channel,
                            @Header(AmqpHeaders.DELIVERY_TAG) long tag) throws IOException {
        try {
            voucherOrderService.handleSeckillMessage(msg);
            channel.basicAck(tag, false);
        } catch (Exception e) {
            log.error("秒杀订单消费失败，转入死信：{}", msg, e);
            channel.basicNack(tag, false, false);
        }
    }

    /** 死信重试仍失败：转人工兜底队列后 ACK，消息不丢，也不再自动重投 */
    @RabbitListener(queues = MQConstants.SECKILL_DEAD_QUEUE)
    public void handleDead(SeckillMessage msg, Channel channel,
                           @Header(AmqpHeaders.DELIVERY_TAG) long tag) throws IOException {
        try {
            voucherOrderService.handleSeckillMessage(msg);
            channel.basicAck(tag, false);
        } catch (Exception e) {
            try {
                rabbitTemplate.convertAndSend(MQConstants.SECKILL_PARK_EXCHANGE,
                        MQConstants.SECKILL_PARK_ROUTING_KEY, msg);
                log.error("死信重试仍失败，已转人工兜底队列：{}", msg, e);
                channel.basicAck(tag, false);
            } catch (Exception publishError) {
                // 转投失败说明 broker 异常，requeue 留在死信队列，等恢复后再处理，不能丢
                log.error("死信转人工队列失败，requeue 留待重试：{}", msg, publishError);
                channel.basicNack(tag, false, true);
            }
        }
    }
}
