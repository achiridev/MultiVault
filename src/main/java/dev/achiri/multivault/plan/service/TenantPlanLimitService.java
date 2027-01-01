package dev.achiri.multivault.plan.service;

import dev.achiri.multivault.plan.repository.PlanRepository;
import dev.achiri.multivault.tenant.model.Tenant;
import dev.achiri.multivault.tenant.repository.TenantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TenantPlanLimitService {

    private final TenantRepository tenantRepository;
    private final PlanRepository planRepository;

    @Cacheable(cacheNames = "tenantPlanLimits", key = "#tenantId")
    @Transactional(readOnly = true)
    public Integer findRequestsPerMinute(UUID tenantId) {
        return tenantRepository.findById(tenantId)
                .map(Tenant::getCurrentPlanId)
                .flatMap(planRepository::findById)
                .map(plan -> plan.getMaxRequestsPerMinute())
                .orElse(null);
    }
}
