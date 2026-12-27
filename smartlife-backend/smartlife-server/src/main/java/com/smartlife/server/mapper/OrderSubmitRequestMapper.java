package com.smartlife.server.mapper;

import lombok.Data;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OrderSubmitRequestMapper {

    enum Status {
        PROCESSING, SUCCESS, FAILED_RETRYABLE, FAILED_FINAL
    }

    @Data
    class SubmitRequest {
        private String requestHash;
        private Status status;
        private long attempt;
        private Long orderId;
        private String failureMessage;
        private boolean expired;

        public boolean canClaim() {
            return status == Status.FAILED_RETRYABLE || (status == Status.PROCESSING && expired);
        }
    }

    String SELECT_REQUEST = """
            SELECT request_hash, status, attempt, order_id, failure_message,
                   COALESCE(lease_until <= CURRENT_TIMESTAMP(6), FALSE) AS expired
            FROM tb_order_submit_request
            WHERE user_id = #{userId} AND request_id = #{requestId}
            """;

    @Select(SELECT_REQUEST)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    SubmitRequest find(@Param("userId") Long userId, @Param("requestId") String requestId);

    @Select(SELECT_REQUEST + "FOR UPDATE")
    SubmitRequest lock(@Param("userId") Long userId, @Param("requestId") String requestId);

    @Select(SELECT_REQUEST + "FOR UPDATE SKIP LOCKED")
    SubmitRequest tryLock(@Param("userId") Long userId, @Param("requestId") String requestId);

    @Insert("""
            INSERT INTO tb_order_submit_request (user_id, request_id, request_hash, status, lease_until)
            VALUES (#{userId}, #{requestId}, #{requestHash}, 'PROCESSING',
                    TIMESTAMPADD(SECOND, #{leaseSeconds}, CURRENT_TIMESTAMP(6)))
            """)
    void insert(@Param("userId") Long userId, @Param("requestId") String requestId,
                @Param("requestHash") String requestHash, @Param("leaseSeconds") int leaseSeconds);

    @Update("""
            UPDATE tb_order_submit_request
            SET status = 'PROCESSING', attempt = attempt + 1, failure_message = NULL,
                lease_until = TIMESTAMPADD(SECOND, #{leaseSeconds}, CURRENT_TIMESTAMP(6))
            WHERE user_id = #{userId} AND request_id = #{requestId}
            """)
    void claimLocked(@Param("userId") Long userId, @Param("requestId") String requestId,
                     @Param("leaseSeconds") int leaseSeconds);

    @Update("""
            UPDATE tb_order_submit_request
            SET status = 'SUCCESS', order_id = #{orderId}, lease_until = NULL
            WHERE user_id = #{userId} AND request_id = #{requestId}
              AND status = 'PROCESSING' AND attempt = #{attempt}
            """)
    int markSuccess(@Param("userId") Long userId, @Param("requestId") String requestId,
                    @Param("attempt") long attempt, @Param("orderId") Long orderId);

    @Update("""
            UPDATE tb_order_submit_request
            SET status = #{status}, failure_message = #{message}, lease_until = NULL
            WHERE user_id = #{userId} AND request_id = #{requestId}
              AND status = 'PROCESSING' AND attempt = #{attempt}
            """)
    int markFailure(@Param("userId") Long userId, @Param("requestId") String requestId,
                    @Param("attempt") long attempt, @Param("status") Status status,
                    @Param("message") String message);
}
