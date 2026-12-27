package com.smartlife.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartlife.common.context.BaseContext;
import com.smartlife.common.exception.BusinessException;
import com.smartlife.pojo.dto.OrdersSubmitDTO;
import com.smartlife.pojo.vo.OrderSubmitVO;
import com.smartlife.server.mapper.OrderSubmitRequestMapper;
import com.smartlife.server.mapper.OrderSubmitRequestMapper.Status;
import com.smartlife.server.mapper.OrderSubmitRequestMapper.SubmitRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.smartlife.server.service.OrderSubmissionException.Reason.CONFLICT;
import static com.smartlife.server.service.OrderSubmissionException.Reason.FINAL_FAILURE;
import static com.smartlife.server.service.OrderSubmissionException.Reason.PROCESSING;
import static com.smartlife.server.service.OrderSubmissionException.Reason.RETRYABLE;

@Slf4j
@Service
public class OrderSubmissionService {

    private static final int LEASE_SECONDS = 30;

    private final OrderSubmitRequestMapper requests;
    private final IOrderService orders;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public OrderSubmissionService(OrderSubmitRequestMapper requests, IOrderService orders,
                                  ObjectMapper json, PlatformTransactionManager manager) {
        this.requests = requests;
        this.orders = orders;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public OrderSubmitVO submit(OrdersSubmitDTO dto) {
        Long userId = BaseContext.require().getId();
        String requestId = dto.getRequestId();
        String hash = hash(dto);

        SubmitRequest request = requests.find(userId, requestId);
        if (request == null) {
            boolean inserted;
            try {
                transaction.executeWithoutResult(tx -> requests.insert(userId, requestId, hash, LEASE_SECONDS));
                inserted = true;
            } catch (DuplicateKeyException e) {
                // 另一笔请求已经登记，重新读取已提交的状态。
                inserted = false;
            }
            if (inserted) {
                return createOrder(dto, userId, 1);
            }
            request = requests.find(userId, requestId);
        }

        if (!request.getRequestHash().equals(hash)) {
            throw new OrderSubmissionException(CONFLICT, "下单参数已变化，请重新确认并提交");
        }
        if (!request.canClaim()) {
            return savedResult(request);
        }

        Long attempt = transaction.execute(tx -> {
            SubmitRequest locked = requests.tryLock(userId, requestId);
            if (locked == null || !locked.canClaim()) {
                return null;
            }
            requests.claimLocked(userId, requestId, LEASE_SECONDS);
            return locked.getAttempt() + 1;
        });
        return attempt == null
                ? savedResult(requests.find(userId, requestId))
                : createOrder(dto, userId, attempt);
    }

    private OrderSubmitVO createOrder(OrdersSubmitDTO dto, Long userId, long attempt) {
        String requestId = dto.getRequestId();
        AtomicBoolean rolledBack = new AtomicBoolean();
        try {
            return transaction.execute(tx -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        rolledBack.set(status == STATUS_ROLLED_BACK);
                    }
                });

                // 整个建单事务持有行锁。超时接管只能接手当前没有事务在执行的请求。
                SubmitRequest locked = requests.lock(userId, requestId);
                if (locked == null || locked.getStatus() != Status.PROCESSING || locked.getAttempt() != attempt) {
                    throw processing();
                }
                OrderSubmitVO result = orders.submit(dto);
                if (requests.markSuccess(userId, requestId, attempt, result.getId()) != 1) {
                    throw new IllegalStateException("下单幂等记录更新失败");
                }
                return result;
            });
        } catch (RuntimeException failure) {
            // 下单事务已经结束。提交结果不确定时，先查已提交记录。
            if (rolledBack.get()) {
                OrderSubmissionException response = classify(failure);
                if (response != null) {
                    Status status = response.getReason() == RETRYABLE ? Status.FAILED_RETRYABLE : Status.FAILED_FINAL;
                    int updated = transaction.execute(tx ->
                            requests.markFailure(userId, requestId, attempt, status, response.getMessage()));
                    if (updated == 1) {
                        throw response;
                    }
                }
            }
            if (!(failure instanceof OrderSubmissionException)) {
                log.error("下单结果待确认：userId={}, requestId={}", userId, requestId, failure);
            }
            return savedResult(requests.find(userId, requestId));
        }
    }

    private OrderSubmissionException classify(RuntimeException failure) {
        if (failure instanceof OrderSubmissionException e) {
            return e.getReason() == RETRYABLE ? e : null;
        }
        if (failure instanceof BusinessException) {
            return new OrderSubmissionException(FINAL_FAILURE, failure.getMessage());
        }
        if (failure instanceof TransientDataAccessException || failure instanceof RedisConnectionFailureException) {
            return new OrderSubmissionException(RETRYABLE, "下单暂未完成，请重试");
        }
        return null;
    }

    private OrderSubmitVO savedResult(SubmitRequest request) {
        return switch (request.getStatus()) {
            case SUCCESS -> {
                OrderSubmitVO result = new OrderSubmitVO();
                BeanUtils.copyProperties(orders.getById(request.getOrderId()), result);
                yield result;
            }
            case FAILED_FINAL -> throw new OrderSubmissionException(FINAL_FAILURE, request.getFailureMessage());
            case FAILED_RETRYABLE -> throw new OrderSubmissionException(RETRYABLE, request.getFailureMessage());
            case PROCESSING -> throw processing();
        };
    }

    private OrderSubmissionException processing() {
        return new OrderSubmissionException(PROCESSING, "订单处理中，请稍后查询结果");
    }

    private String hash(OrdersSubmitDTO dto) {
        try {
            byte[] body = json.writeValueAsBytes(new Object[]{
                    dto.getShopId(), dto.getConsignee(), dto.getPhone(), dto.getAddress(),
                    dto.getRemark(), dto.getVoucherOrderId()
            });
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法生成下单参数摘要", e);
        }
    }
}
