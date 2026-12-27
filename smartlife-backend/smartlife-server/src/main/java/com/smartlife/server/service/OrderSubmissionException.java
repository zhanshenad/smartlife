package com.smartlife.server.service;

import com.smartlife.common.exception.BusinessException;

public class OrderSubmissionException extends BusinessException {

    public enum Reason {
        PROCESSING(2001), RETRYABLE(2002), FINAL_FAILURE(2003), CONFLICT(2004);

        private final int code;

        Reason(int code) {
            this.code = code;
        }
    }

    private final Reason reason;

    public OrderSubmissionException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }

    public int getCode() {
        return reason.code;
    }
}
