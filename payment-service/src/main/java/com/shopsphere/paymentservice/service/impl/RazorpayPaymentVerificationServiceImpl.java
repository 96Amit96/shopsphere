package com.shopsphere.paymentservice.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import com.shopsphere.paymentservice.dto.event.PaymentEvent;
import com.shopsphere.paymentservice.dto.request.RazorpayPaymentVerificationRequest;
import com.shopsphere.paymentservice.dto.response.PaymentResponse;
import com.shopsphere.paymentservice.entity.OutboxEvent;
import com.shopsphere.paymentservice.entity.Payment;
import com.shopsphere.paymentservice.enums.OutboxStatus;
import com.shopsphere.paymentservice.enums.PaymentMethod;
import com.shopsphere.paymentservice.enums.PaymentStatus;
import com.shopsphere.paymentservice.exception.PaymentNotFoundException;
import com.shopsphere.paymentservice.exception.PaymentValidationException;
import com.shopsphere.paymentservice.mapper.PaymentMapper;
import com.shopsphere.paymentservice.repository.OutboxEventRepository;
import com.shopsphere.paymentservice.repository.PaymentRepository;
import com.shopsphere.paymentservice.service.RazorpayPaymentVerificationService;
import com.shopsphere.paymentservice.service.RazorpaySignatureService;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class RazorpayPaymentVerificationServiceImpl
        implements RazorpayPaymentVerificationService {

    private static final String CURRENCY = "INR";
    private static final String EVENT_TYPE = "PAYMENT_SUCCESS";
    private static final String AGGREGATE_TYPE = "PAYMENT";

    private final PaymentRepository paymentRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final RazorpayClient razorpayClient;
    private final RazorpaySignatureService signatureService;
    private final PaymentMapper paymentMapper;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public PaymentResponse verifyPayment(
            Long paymentId,
            RazorpayPaymentVerificationRequest request
    ) {

        // 1. Load the ShopSphere payment.
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() ->
                        new PaymentNotFoundException(
                                "Payment not found with id :: " + paymentId
                        ));

        validateRequest(request);

        // 2. Ensure the supplied Razorpay order belongs to this payment.
        if (!request.razorpayOrderId().equals(payment.getRazorpayOrderId())) {
            throw new PaymentValidationException(
                    "Razorpay order ID does not match the ShopSphere payment"
            );
        }

        // 3. Verify the Razorpay Checkout signature.
        boolean signatureValid = signatureService.verifySignature(
                request.razorpayOrderId(),
                request.razorpayPaymentId(),
                request.razorpaySignature()
        );

        if (!signatureValid) {
            throw new PaymentValidationException(
                    "Invalid Razorpay payment signature"
            );
        }

        // 4. Handle an identical verification retry idempotently.
        if (payment.getPaymentStatus() == PaymentStatus.SUCCESS) {

            if (request.razorpayPaymentId().equals(
                    payment.getRazorpayPaymentId())) {

                log.info(
                        "Payment already verified. paymentId :: {}",
                        paymentId
                );

                return paymentMapper.toPaymentResponse(payment);
            }

            throw new PaymentValidationException(
                    "Payment is already completed with another Razorpay payment ID"
            );
        }

        if (payment.getPaymentStatus() != PaymentStatus.PENDING) {
            throw new PaymentValidationException(
                    "Only PENDING payments can be verified"
            );
        }

        // 5. Fetch and validate payment details directly from Razorpay.
        PaymentMethod actualPaymentMethod =
                verifyRazorpayPayment(request, payment);

        log.info("Actual razorpay details {}", actualPaymentMethod.name());
        // 6. Update the ShopSphere payment only after successful verification.
        payment.setActualPaymentMethod(actualPaymentMethod);
        payment.setRazorpayPaymentId(request.razorpayPaymentId());
        payment.setPaymentStatus(PaymentStatus.SUCCESS);

        Payment savedPayment = paymentRepository.save(payment);

        // 7. Create the event for Order Service using the outbox pattern.
        PaymentEvent paymentEvent = new PaymentEvent(
                UUID.randomUUID(),
                savedPayment.getId(),
                savedPayment.getOrderId(),
                savedPayment.getUserId(),
                savedPayment.getAmount(),
                PaymentStatus.SUCCESS,
                savedPayment.getTransactionId(),
                actualPaymentMethod.name()
        );

        savePaymentSuccessEvent(savedPayment, paymentEvent);

        log.info(
                "Payment verified successfully. paymentId :: {}, orderId :: {}",
                savedPayment.getId(),
                savedPayment.getOrderId()
        );

        return paymentMapper.toPaymentResponse(savedPayment);
    }

    private void validateRequest(
            RazorpayPaymentVerificationRequest request
    ) {

        if (request == null
                || isBlank(request.razorpayOrderId())
                || isBlank(request.razorpayPaymentId())
                || isBlank(request.razorpaySignature())) {

            throw new PaymentValidationException(
                    "Invalid Razorpay payment verification request"
            );
        }
    }


    private PaymentMethod verifyRazorpayPayment(
            RazorpayPaymentVerificationRequest request,
            Payment payment
    ) {

        String razorpayMethod;
        try {
            com.razorpay.Payment razorpayPayment =
                    razorpayClient.payments.fetch(
                            request.razorpayPaymentId()
                    );

            // Extract Razorpay payment details
            Object orderIdValue = razorpayPayment.get("order_id");
            Object amountValue = razorpayPayment.get("amount");
            Object currencyValue = razorpayPayment.get("currency");
            Object statusValue = razorpayPayment.get("status");
            Object capturedValue = razorpayPayment.get("captured");
            Object methodValue = razorpayPayment.get("method");

            String razorpayOrderId =
                    orderIdValue == null ? null : orderIdValue.toString();

            // Parse amount safely (Razorpay amount is in paise)
            long razorpayAmount;

            try {
                if (amountValue == null) {
                    throw new NumberFormatException("Amount is null");
                }

                razorpayAmount = Long.parseLong(amountValue.toString());

            } catch (RuntimeException ex) {
                throw new PaymentValidationException(
                        "Invalid amount received from Razorpay"
                );
            }

            String razorpayCurrency =
                    currencyValue == null ? null : currencyValue.toString();

            String razorpayStatus =
                    statusValue == null
                            ? ""
                            : statusValue.toString().toLowerCase(Locale.ROOT);

            boolean captured = Boolean.TRUE.equals(capturedValue)
                    || "true".equalsIgnoreCase(
                    capturedValue == null ? null : capturedValue.toString()
            );

            razorpayMethod = methodValue == null
                    ? null
                    : methodValue.toString();

            // Convert order amount from rupees to paise
            long expectedAmountInPaise = payment.getAmount()
                    .movePointRight(2)
                    .longValueExact();

            // Validate Razorpay order ID
            if (razorpayOrderId == null
                    || !request.razorpayOrderId().equals(razorpayOrderId)) {
                throw new PaymentValidationException(
                        "Razorpay payment belongs to a different order"
                );
            }

            // Validate payment amount
            if (razorpayAmount != expectedAmountInPaise) {
                throw new PaymentValidationException(
                        "Razorpay payment amount does not match the order amount"
                );
            }

            // Validate currency
            if (!CURRENCY.equalsIgnoreCase(
                    razorpayCurrency == null ? "" : razorpayCurrency
            )) {
                throw new PaymentValidationException(
                        "Invalid Razorpay payment currency"
                );
            }

            // Validate payment status
            if (!"captured".equals(razorpayStatus) || !captured) {
                throw new PaymentValidationException(
                        "Razorpay payment has not been captured"
                );
            }

        } catch (RazorpayException ex) {
            log.error(
                    "Unable to fetch Razorpay payment. razorpayPaymentId :: {}",
                    request.razorpayPaymentId(),
                    ex
            );

            throw new IllegalStateException(
                    "Unable to verify payment with Razorpay",
                    ex
            );
        }
        return mapPaymentMethod(razorpayMethod);
    }

    private PaymentMethod mapPaymentMethod(String razorpayMethod) {

        if (razorpayMethod == null || razorpayMethod.isBlank()) {
            throw new PaymentValidationException(
                    "Razorpay payment method is missing"
            );
        }

        return switch (razorpayMethod.toLowerCase(Locale.ROOT)) {
            case "card" -> PaymentMethod.CARD;
            case "upi" -> PaymentMethod.UPI;
            case "netbanking" -> PaymentMethod.NET_BANKING;

            default -> throw new PaymentValidationException(
                    "Unsupported Razorpay payment method: " + razorpayMethod
            );
        };
    }


    private void savePaymentSuccessEvent(
            Payment payment,
            PaymentEvent paymentEvent
    ) {

        try {
            OutboxEvent outboxEvent = new OutboxEvent();

            outboxEvent.setEventType(EVENT_TYPE);
            outboxEvent.setAggregateType(AGGREGATE_TYPE);
            outboxEvent.setAggregateId(payment.getId());
            outboxEvent.setPayload(
                    objectMapper.writeValueAsString(paymentEvent)
            );
            outboxEvent.setStatus(OutboxStatus.PENDING);
            outboxEvent.setCreatedAt(LocalDateTime.now());

            outboxEventRepository.save(outboxEvent);

        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(
                    "Unable to serialize PaymentEvent",
                    ex
            );
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
