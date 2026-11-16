package dev.achiri.multivault.plan.dto;

import dev.achiri.multivault.plan.model.PlanCode;

import java.util.UUID;

public record PlanResponse(
        UUID id,
        PlanCode code,
        String name,
        Integer priceCents,
        Long maxStorageBytes,
        Integer maxUsers,
        Integer maxRequestsPerMinute
) {
}
