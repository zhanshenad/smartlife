package com.smartlife.server.util;

import com.smartlife.common.constant.RedisConstants;
import com.smartlife.server.config.RateLimitProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * 令牌桶脚本本身的判定：用户桶、全局桶、两级都过才扣、用户间隔离、按时间补充、开关关闭。
 * 每个用例自建 limiter 实例，参数与 application.yml 解耦；key 在 AfterEach 清。
 */
@SpringBootTest
@DisplayName("秒杀入口令牌桶")
class SeckillRateLimiterTest {

    private static final Long USER_ID = 880001L;
    private static final Long OTHER_USER_ID = 880002L;
    private static final Long THIRD_USER_ID = 880003L;

    @Autowired
    private StringRedisTemplate redis;

    @AfterEach
    void cleanUp() {
        redis.delete(RedisConstants.RATE_LIMIT_USER_KEY + USER_ID);
        redis.delete(RedisConstants.RATE_LIMIT_USER_KEY + OTHER_USER_ID);
        redis.delete(RedisConstants.RATE_LIMIT_USER_KEY + THIRD_USER_ID);
        redis.delete(RedisConstants.RATE_LIMIT_GLOBAL_KEY);
    }

    private SeckillRateLimiter limiter(boolean enabled, int userCapacity, double userRate,
                                       int globalCapacity, double globalRate) {
        RateLimitProperties props = new RateLimitProperties();
        props.setEnabled(enabled);
        props.setUser(new RateLimitProperties.Bucket(userCapacity, userRate));
        props.setGlobal(new RateLimitProperties.Bucket(globalCapacity, globalRate));
        return new SeckillRateLimiter(redis, props);
    }

    @Test
    @DisplayName("用户桶：容量用完即拒，不补充时不会恢复")
    void userBucketRejectsAfterCapacity() {
        SeckillRateLimiter limiter = limiter(true, 3, 0, 100, 0);

        for (int i = 0; i < 3; i++) {
            assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(USER_ID));
        }
        assertEquals(SeckillRateLimiter.Result.USER_LIMITED, limiter.tryAcquire(USER_ID));
    }

    @Test
    @DisplayName("全局桶不足：拒绝，且用户桶不被扣（两级都过才扣）")
    void globalBucketRejectsWithoutConsumingUserToken() {
        SeckillRateLimiter limiter = limiter(true, 10, 0, 1, 0);

        assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(USER_ID));
        assertEquals(SeckillRateLimiter.Result.GLOBAL_LIMITED, limiter.tryAcquire(USER_ID));

        Object userTokens = redis.opsForHash().get(RedisConstants.RATE_LIMIT_USER_KEY + USER_ID, "tokens");
        assertEquals("9", userTokens, "被全局桶拒绝时不应消耗用户令牌");
    }

    @Test
    @DisplayName("用户隔离：A 被限流不影响 B")
    void userBucketsAreIsolated() {
        SeckillRateLimiter limiter = limiter(true, 1, 0, 100, 0);

        assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(USER_ID));
        assertEquals(SeckillRateLimiter.Result.USER_LIMITED, limiter.tryAcquire(USER_ID));
        assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(OTHER_USER_ID));
    }

    @Test
    @DisplayName("按时间补充：取空后等待一段时间恢复")
    void refillsOverTime() throws InterruptedException {
        SeckillRateLimiter limiter = limiter(true, 1, 20, 100, 0);

        assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(USER_ID));
        assertEquals(SeckillRateLimiter.Result.USER_LIMITED, limiter.tryAcquire(USER_ID));

        Thread.sleep(200);
        assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(USER_ID));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    @DisplayName("Redis 异常：放行，不让限流器故障阻断入口")
    void failsOpenOnRedisError() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        doThrow(new RedisConnectionFailureException("redis down"))
                .when(broken).execute(any(RedisScript.class), anyList(), any(Object[].class));

        SeckillRateLimiter limiter = new SeckillRateLimiter(broken, new RateLimitProperties());

        assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(USER_ID));
    }

    @Test
    @DisplayName("开关关闭：一律放行且不写 key")
    void disabledAlwaysPasses() {
        SeckillRateLimiter limiter = limiter(false, 1, 0, 1, 0);

        for (int i = 0; i < 5; i++) {
            assertEquals(SeckillRateLimiter.Result.PASSED, limiter.tryAcquire(THIRD_USER_ID));
        }
        assertFalse(Boolean.TRUE.equals(redis.hasKey(RedisConstants.RATE_LIMIT_USER_KEY + THIRD_USER_ID)));
        assertFalse(Boolean.TRUE.equals(redis.hasKey(RedisConstants.RATE_LIMIT_GLOBAL_KEY)),
                "关闭时也不应写入桶状态");
    }
}
