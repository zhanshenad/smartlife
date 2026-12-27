package com.smartlife.server.service;

import com.smartlife.common.constant.RedisConstants;
import com.smartlife.common.context.BaseContext;
import com.smartlife.common.model.LoginUser;
import com.smartlife.pojo.dto.OrdersSubmitDTO;
import com.smartlife.pojo.vo.OrderSubmitVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static com.smartlife.server.service.OrderSubmissionException.Reason.CONFLICT;
import static com.smartlife.server.service.OrderSubmissionException.Reason.FINAL_FAILURE;
import static com.smartlife.server.service.OrderSubmissionException.Reason.PROCESSING;
import static com.smartlife.server.service.OrderSubmissionException.Reason.RETRYABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class OrderSubmissionServiceTest {

    @Autowired
    private OrderSubmissionService submissions;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StringRedisTemplate redis;
    @MockBean
    private RabbitTemplate rabbitTemplate;

    private long userId;
    private long dishId;
    private String requestId;

    @BeforeEach
    void createFixtures() {
        requestId = UUID.randomUUID().toString();
        userId = ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
        BaseContext.set(new LoginUser(userId, 1, "下单测试"));

        String dishName = "幂等测试-" + requestId.substring(0, 12);
        jdbc.update("""
                INSERT INTO tb_dish (shop_id, name, category_id, price, status, stock)
                VALUES (1, ?, 1, 1200, 1, 3)
                """, dishName);
        dishId = jdbc.queryForObject("SELECT id FROM tb_dish WHERE shop_id = 1 AND name = ?", Long.class, dishName);
        jdbc.update("""
                INSERT INTO tb_shopping_cart (user_id, name, dish_id, number, amount)
                VALUES (?, ?, ?, 1, 1200)
                """, userId, dishName, dishId);
    }

    @AfterEach
    void removeFixtures() {
        BaseContext.remove();
        jdbc.update("DELETE FROM tb_order_detail WHERE order_id IN (SELECT id FROM tb_orders WHERE user_id = ?)", userId);
        jdbc.update("DELETE FROM tb_order_submit_request WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM tb_orders WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM tb_shopping_cart WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM tb_dish WHERE id = ?", dishId);
        redis.delete(RedisConstants.ORDER_SUBMIT_TOKEN_KEY + userId);
    }

    @Test
    void replaysTheOrderAfterCartWasClearedAndRejectsChangedParameters() {
        OrdersSubmitDTO dto = request();

        OrderSubmitVO first = submissions.submit(dto);
        assertEquals(first, submissions.submit(dto));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_shopping_cart WHERE user_id = ?", Integer.class, userId));
        assertEquals(2, jdbc.queryForObject("SELECT stock FROM tb_dish WHERE id = ?", Integer.class, dishId));

        dto.setAddress("另一处地址");
        assertEquals(CONFLICT, assertThrows(OrderSubmissionException.class, () -> submissions.submit(dto)).getReason());
        assertEquals(1, countOrders());
    }

    @Test
    void savesTerminalFailureAfterRollback() {
        OrdersSubmitDTO dto = request();
        // 券核销发生在扣库存之后。不存在的券让事务在已扣库存后失败。
        dto.setVoucherOrderId(Long.MAX_VALUE);

        OrderSubmissionException failure = assertThrows(OrderSubmissionException.class, () -> submissions.submit(dto));
        assertEquals(FINAL_FAILURE, failure.getReason());
        assertEquals("FAILED_FINAL", requestStatus());
        assertEquals(3, jdbc.queryForObject("SELECT stock FROM tb_dish WHERE id = ?", Integer.class, dishId));
        assertEquals(failure.getMessage(),
                assertThrows(OrderSubmissionException.class, () -> submissions.submit(dto)).getMessage());
        assertEquals(0, countOrders());
    }

    @Test
    void retriesUsingTheSameRecordAfterTransientFailure() {
        OrdersSubmitDTO dto = request();
        String token = RedisConstants.ORDER_SUBMIT_TOKEN_KEY + userId;
        redis.opsForValue().set(token, "previous-attempt", Duration.ofSeconds(30));

        assertEquals(RETRYABLE, assertThrows(OrderSubmissionException.class, () -> submissions.submit(dto)).getReason());
        assertEquals("FAILED_RETRYABLE", requestStatus());
        redis.delete(token);

        OrderSubmitVO order = submissions.submit(dto);
        assertEquals(order, submissions.submit(dto));
        assertEquals(2, attempt());
        assertEquals(1, countOrders());
    }

    @Test
    void waitsForTheCurrentAttemptAndRecoversAnExpiredClaim() {
        OrdersSubmitDTO dto = request();
        String token = RedisConstants.ORDER_SUBMIT_TOKEN_KEY + userId;
        redis.opsForValue().set(token, "previous-attempt", Duration.ofSeconds(30));
        assertThrows(OrderSubmissionException.class, () -> submissions.submit(dto));
        redis.delete(token);

        jdbc.update("""
                UPDATE tb_order_submit_request
                SET status = 'PROCESSING', lease_until = TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(6))
                WHERE user_id = ? AND request_id = ?
                """, userId, requestId);
        assertEquals(PROCESSING, assertThrows(OrderSubmissionException.class, () -> submissions.submit(dto)).getReason());
        assertEquals(0, countOrders());

        jdbc.update("""
                UPDATE tb_order_submit_request SET lease_until = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP(6))
                WHERE user_id = ? AND request_id = ?
                """, userId, requestId);
        assertEquals(submissions.submit(dto), submissions.submit(dto));
        assertEquals("SUCCESS", requestStatus());
        assertEquals(2, attempt());
        assertEquals(1, countOrders());
    }

    @Test
    void concurrentSubmissionsCreateOnlyOneOrder() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<OrderSubmitVO> one = workers.submit(() -> submitConcurrently(ready, start));
            Future<OrderSubmitVO> two = workers.submit(() -> submitConcurrently(ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            OrderSubmitVO first = one.get(10, TimeUnit.SECONDS);
            OrderSubmitVO second = two.get(10, TimeUnit.SECONDS);
            assertTrue(first != null || second != null);
            OrderSubmitVO saved = submissions.submit(request());
            if (first != null) assertEquals(saved, first);
            if (second != null) assertEquals(saved, second);
            assertEquals(1, countOrders());
            assertEquals(2, jdbc.queryForObject("SELECT stock FROM tb_dish WHERE id = ?", Integer.class, dishId));
        } finally {
            workers.shutdownNow();
        }
    }

    private OrderSubmitVO submitConcurrently(CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        BaseContext.set(new LoginUser(userId, 1, "下单测试"));
        try {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return submissions.submit(request());
        } catch (OrderSubmissionException e) {
            assertEquals(PROCESSING, e.getReason());
            return null;
        } finally {
            BaseContext.remove();
        }
    }

    private OrdersSubmitDTO request() {
        OrdersSubmitDTO dto = new OrdersSubmitDTO();
        dto.setRequestId(requestId);
        dto.setShopId(1L);
        dto.setConsignee("测试顾客");
        dto.setPhone("13800000000");
        dto.setAddress("学校南门");
        return dto;
    }

    private String requestStatus() {
        return jdbc.queryForObject("SELECT status FROM tb_order_submit_request WHERE user_id = ? AND request_id = ?",
                String.class, userId, requestId);
    }

    private long attempt() {
        return jdbc.queryForObject("SELECT attempt FROM tb_order_submit_request WHERE user_id = ? AND request_id = ?",
                Long.class, userId, requestId);
    }

    private int countOrders() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tb_orders WHERE user_id = ?", Integer.class, userId);
    }
}
