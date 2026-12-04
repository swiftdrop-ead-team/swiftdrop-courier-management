package com.swiftdrop.aiassistant.dto;

import java.math.BigDecimal;

public record ActivePricingRate(
        String serviceType,
        BigDecimal baseFare,
        BigDecimal perKgRate,
        BigDecimal perKmRate,
        BigDecimal baseWeightKg,
        Integer volumetricDivisor,
        BigDecimal urgencyMultiplier,
        boolean active
) {}
