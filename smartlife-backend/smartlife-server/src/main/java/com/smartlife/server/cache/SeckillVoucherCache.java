package com.smartlife.server.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.smartlife.pojo.entity.SeckillVoucher;
import com.smartlife.pojo.entity.Voucher;
import com.smartlife.server.mapper.SeckillVoucherMapper;
import com.smartlife.server.mapper.VoucherMapper;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 秒杀券元数据本地缓存：只缓存券状态与时间窗，库存仍以 Redis 为准。
 * 上下架/删券主动失效，另有 5 秒过期兜底；快照里的其余字段可能过期，勿用于展示。
 */
@Component
public class SeckillVoucherCache {

    private final Cache<Long, Snapshot> cache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(Duration.ofSeconds(5))
            .build();

    private final VoucherMapper voucherMapper;
    private final SeckillVoucherMapper seckillVoucherMapper;

    public SeckillVoucherCache(VoucherMapper voucherMapper, SeckillVoucherMapper seckillVoucherMapper) {
        this.voucherMapper = voucherMapper;
        this.seckillVoucherMapper = seckillVoucherMapper;
    }

    public Snapshot get(Long voucherId) {
        return cache.get(voucherId, this::load);
    }

    public void invalidate(Long voucherId) {
        cache.invalidate(voucherId);
    }

    /** 查不到也缓存 5 秒（防止不存在的 id 反复打库），由调用方区分是哪种缺失 */
    private Snapshot load(Long voucherId) {
        return new Snapshot(voucherMapper.selectById(voucherId),
                seckillVoucherMapper.selectById(voucherId));
    }

    public record Snapshot(Voucher voucher, SeckillVoucher seckillVoucher) {
    }
}
