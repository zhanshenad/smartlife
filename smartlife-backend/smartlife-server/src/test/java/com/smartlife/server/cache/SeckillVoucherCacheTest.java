package com.smartlife.server.cache;

import com.smartlife.common.constant.StatusConstants;
import com.smartlife.pojo.entity.SeckillVoucher;
import com.smartlife.pojo.entity.Voucher;
import com.smartlife.server.mapper.SeckillVoucherMapper;
import com.smartlife.server.mapper.VoucherMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 本地缓存的三件事：命中不查库、失效后重查、查不到也缓存（防穿透）。
 * 纯 mock，不加载 Spring 上下文。
 */
@DisplayName("秒杀券本地缓存")
class SeckillVoucherCacheTest {

    private final VoucherMapper voucherMapper = mock(VoucherMapper.class);
    private final SeckillVoucherMapper seckillVoucherMapper = mock(SeckillVoucherMapper.class);
    private final SeckillVoucherCache cache = new SeckillVoucherCache(voucherMapper, seckillVoucherMapper);

    private Voucher onShelfVoucher() {
        Voucher v = new Voucher();
        v.setStatus(StatusConstants.Voucher.ON_SHELF);
        return v;
    }

    @Test
    @DisplayName("同一个券反复取：只查一次库")
    void secondGetHitsCache() {
        when(voucherMapper.selectById(1L)).thenReturn(onShelfVoucher());
        when(seckillVoucherMapper.selectById(1L)).thenReturn(new SeckillVoucher());

        cache.get(1L);
        cache.get(1L);

        verify(voucherMapper, times(1)).selectById(1L);
        verify(seckillVoucherMapper, times(1)).selectById(1L);
    }

    @Test
    @DisplayName("失效后重新查库")
    void invalidateReloads() {
        when(voucherMapper.selectById(2L)).thenReturn(onShelfVoucher());
        cache.get(2L);
        cache.get(2L);
        verify(voucherMapper, times(1)).selectById(2L);

        cache.invalidate(2L);
        cache.get(2L);

        verify(voucherMapper, times(2)).selectById(2L);
    }

    @Test
    @DisplayName("不存在的券也缓存，不反复打库")
    void missingVoucherIsCached() {
        when(voucherMapper.selectById(3L)).thenReturn(null);

        assertNull(cache.get(3L).voucher());
        assertNull(cache.get(3L).voucher());

        verify(voucherMapper, times(1)).selectById(3L);
    }
}
