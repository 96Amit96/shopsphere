package com.shopsphere.paymentservice.service;

import com.shopsphere.paymentservice.dto.request.RazorpayPaymentVerificationRequest;
import com.shopsphere.paymentservice.dto.response.PaymentResponse;

public interface RazorpayPaymentVerificationService {

    PaymentResponse verifyPayment(Long paymentId, RazorpayPaymentVerificationRequest request);
}
