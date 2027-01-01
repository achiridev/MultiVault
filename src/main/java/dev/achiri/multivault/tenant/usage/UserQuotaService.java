package dev.achiri.multivault.tenant.usage;

import dev.achiri.multivault.common.exception.LimiteUsuariosPlanExcedidoException;
import dev.achiri.multivault.common.exception.RecursoNoEncontradoException;
import dev.achiri.multivault.plan.model.Plan;
import dev.achiri.multivault.plan.repository.PlanRepository;
import dev.achiri.multivault.tenant.model.Tenant;
import dev.achiri.multivault.tenant.model.TenantUsage;
import dev.achiri.multivault.tenant.repository.TenantRepository;
import dev.achiri.multivault.tenant.repository.TenantUsageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UserQuotaService {

    private final TenantRepository tenantRepository;
    private final PlanRepository planRepository;
    private final TenantUsageRepository tenantUsageRepository;

    @Transactional(readOnly = true)
    public void assertCapacity(UUID tenantId) {
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new RecursoNoEncontradoException("tenant", tenantId));
        if (tenant.getCurrentPlanId() == null) {
            throw new RecursoNoEncontradoException("plan", (UUID) null);
        }
        Plan plan = planRepository.findById(tenant.getCurrentPlanId())
                .orElseThrow(() -> new RecursoNoEncontradoException("plan", tenant.getCurrentPlanId()));
        TenantUsage usage = tenantUsageRepository.findByTenantId(tenantId)
                .orElseThrow(() -> new RecursoNoEncontradoException("tenant_usage", tenantId));
        if (usage.getUserCount() >= plan.getMaxUsers()) {
            throw new LimiteUsuariosPlanExcedidoException(usage.getUserCount(), plan.getMaxUsers());
        }
    }
}
