package com.shopsphere.paymentservice.dto.request;

public record RazorpayPaymentVerificationRequest(
        String razorpayOrderId,
        String razorpayPaymentId,
        String razorpaySignature
) {
}
