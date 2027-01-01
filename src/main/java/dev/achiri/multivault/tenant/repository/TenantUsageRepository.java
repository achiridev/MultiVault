package dev.achiri.multivault.tenant.repository;

import dev.achiri.multivault.tenant.model.TenantUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface TenantUsageRepository extends JpaRepository<TenantUsage, UUID> {

    Optional<TenantUsage> findByTenantId(UUID tenantId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE public.tenant_usage u
               SET storage_bytes_used = u.storage_bytes_used + :bytes,
                   updated_at = now()
              FROM public.tenant t
              JOIN public.plan p ON p.id = t.current_plan_id
             WHERE u.tenant_id = :tenantId
               AND t.id = u.tenant_id
               AND u.storage_bytes_used + :bytes <= p.max_storage_bytes
            """, nativeQuery = true)
    int incrementStorageBytesWithinLimit(@Param("tenantId") UUID tenantId, @Param("bytes") long bytes);
}
