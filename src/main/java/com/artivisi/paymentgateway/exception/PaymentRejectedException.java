package com.artivisi.paymentgateway.exception;

import com.artivisi.paymentgateway.dto.PaymentRejection;

/**
 * A payment refused for a reason about the charge or the amount. Extends
 * {@link InvalidPaymentException} so a caller that only knows "invalid payment" keeps working
 * unchanged.
 */
public class PaymentRejectedException extends InvalidPaymentException {

    private final PaymentRejection reason;

    public PaymentRejectedException(PaymentRejection reason, String message) {
        super(message);
        this.reason = reason;
    }

    public PaymentRejection reason() {
        return reason;
    }
}
