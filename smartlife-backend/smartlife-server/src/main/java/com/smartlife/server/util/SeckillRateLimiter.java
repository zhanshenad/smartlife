package com.smartlife.server.util;

import com.smartlife.common.constant.RedisConstants;
import com.smartlife.common.constant.StatusConstants;
import com.smartlife.server.config.RateLimitProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 秒杀入口两级令牌桶：用户桶防刷、全局桶保护总容量，脚本见 resources/lua/rate_limit.lua。
 */
@Slf4j
@Component
public class SeckillRateLimiter {

    private static final DefaultRedisScript<Long> RATE_LIMIT_SCRIPT;

    static {
        RATE_LIMIT_SCRIPT = new DefaultRedisScript<>();
        RATE_LIMIT_SCRIPT.setLocation(new ClassPathResource("lua/rate_limit.lua"));
        RATE_LIMIT_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;

    public SeckillRateLimiter(StringRedisTemplate redis, RateLimitProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public Result tryAcquire(Long userId) {
        if (!properties.isEnabled()) {
            return Result.PASSED;
        }
        Long r;
        try {
            r = redis.execute(RATE_LIMIT_SCRIPT,
                    List.of(RedisConstants.RATE_LIMIT_USER_KEY + userId,
                            RedisConstants.RATE_LIMIT_GLOBAL_KEY),
                    String.valueOf(System.currentTimeMillis()),
                    String.valueOf(properties.getUser().getCapacity()),
                    String.valueOf(properties.getUser().getRefillPerSecond()),
                    String.valueOf(properties.getGlobal().getCapacity()),
                    String.valueOf(properties.getGlobal().getRefillPerSecond()),
                    String.valueOf(RedisConstants.RATE_LIMIT_TTL_SECONDS * 1000));
        } catch (Exception e) {
            // 限流器故障时放行，不能反把入口关掉
            log.warn("令牌桶判定失败，放行本次请求：userId={}", userId, e);
            return Result.PASSED;
        }
        if (r == null || r == StatusConstants.RateLimitCode.PASSED) {
            return Result.PASSED;
        }
        return r == StatusConstants.RateLimitCode.USER_LIMITED
                ? Result.USER_LIMITED : Result.GLOBAL_LIMITED;
    }

    public enum Result {
        /** 两级桶都有令牌 */
        PASSED,
        /** 用户桶不足：刷得太快或重复点击 */
        USER_LIMITED,
        /** 全局桶不足：服务总量已到上限，与具体用户无关 */
        GLOBAL_LIMITED
    }
}
