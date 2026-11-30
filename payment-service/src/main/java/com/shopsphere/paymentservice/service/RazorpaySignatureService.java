package com.shopsphere.paymentservice.service;

import com.shopsphere.paymentservice.config.RazorpayProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
@RequiredArgsConstructor
public class RazorpaySignatureService {

    private static final String HMAC_SHA256 = "HmacSHA256";
    private final RazorpayProperties razorpayProperties;


    public boolean verifySignature(
            String razorpayOrderId,
            String razorpayPaymentId,
            String razorpaySignature
    ) {

        if (isBlank(razorpayOrderId)
                || isBlank(razorpayPaymentId)
                || isBlank(razorpaySignature)) {
            return false;
        }

        try {
            String payload = razorpayOrderId + "|" + razorpayPaymentId;

            Mac mac = Mac.getInstance(HMAC_SHA256);

            SecretKeySpec secretKey = new SecretKeySpec(
                    razorpayProperties.keySecret()
                            .getBytes(StandardCharsets.UTF_8),
                    HMAC_SHA256
            );

            mac.init(secretKey);

            byte[] expectedSignature = mac.doFinal(
                    payload.getBytes(StandardCharsets.UTF_8)
            );

            byte[] actualSignature;

            try {
                actualSignature = HexFormat.of().parseHex(razorpaySignature);
            } catch (IllegalArgumentException ex) {
                return false;
            }

            return MessageDigest.isEqual(
                    expectedSignature,
                    actualSignature
            );

        } catch (Exception ex) {
            throw new IllegalStateException("Unable to verify Razorpay payment signature",ex);
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
