package com.artivisi.paymentgateway.dto;

import com.artivisi.paymentgateway.entity.Payment;

/**
 * What a payment notification produced. {@code replayed} is true when the notification carried a
 * bank reference already recorded on this number, so {@code payment} is the earlier one and nothing
 * changed. An adapter answers a replay in whatever way its bank expects for "already received".
 */
public record AppliedPayment(Payment payment, boolean replayed) {
}
