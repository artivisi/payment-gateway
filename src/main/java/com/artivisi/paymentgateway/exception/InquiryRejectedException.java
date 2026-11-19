package com.artivisi.paymentgateway.exception;

import com.artivisi.paymentgateway.dto.InquiryRejection;

/**
 * An inquiry with nothing payable behind it, with the reason. Extends {@link NotFoundException} so a
 * caller that only knows "not found" keeps working unchanged.
 */
public class InquiryRejectedException extends NotFoundException {

    private final InquiryRejection reason;

    public InquiryRejectedException(InquiryRejection reason, String message) {
        super(message);
        this.reason = reason;
    }

    public InquiryRejection reason() {
        return reason;
    }
}
