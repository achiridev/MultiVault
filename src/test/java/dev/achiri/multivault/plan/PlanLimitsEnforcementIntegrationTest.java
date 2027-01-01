package dev.achiri.multivault.plan;

import dev.achiri.multivault.apikey.model.ApiKey;
import dev.achiri.multivault.apikey.model.ApiKeyType;
import dev.achiri.multivault.apikey.repository.ApiKeyRepository;
import dev.achiri.multivault.apikey.service.ApiKeyHasher;
import dev.achiri.multivault.audit.repository.AuditLogRepository;
import dev.achiri.multivault.common.exception.AlmacenamientoPlanExcedidoException;
import dev.achiri.multivault.common.exception.LimiteUsuariosPlanExcedidoException;
import dev.achiri.multivault.plan.model.Plan;
import dev.achiri.multivault.plan.model.PlanCode;
import dev.achiri.multivault.plan.repository.PlanRepository;
import dev.achiri.multivault.support.BaseIntegrationTest;
import dev.achiri.multivault.tenant.dto.CreateTenantRequest;
import dev.achiri.multivault.tenant.dto.CreateTenantResponse;
import dev.achiri.multivault.tenant.repository.TenantRepository;
import dev.achiri.multivault.tenant.service.TenantMemberService;
import dev.achiri.multivault.tenant.service.TenantService;
import dev.achiri.multivault.tenant.usage.StorageQuotaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
class PlanLimitsEnforcementIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TenantService tenantService;

    @Autowired
    private TenantRepository tenantRepository;

    @Autowired
    private PlanRepository planRepository;

    @Autowired
    private StorageQuotaService storageQuotaService;

    @Autowired
    private TenantMemberService tenantMemberService;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    @Autowired
    private ApiKeyHasher apiKeyHasher;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<UUID> tenantIds = new ArrayList<>();
    private final List<String> schemaNames = new ArrayList<>();

    @AfterEach
    void tearDown() {
        schemaNames.forEach(schema -> jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        tenantIds.forEach(tenantId -> {
            auditLogRepository.deleteAll(auditLogRepository.findByTenantIdOrderByCreatedAtDesc(tenantId));
            tenantRepository.deleteById(tenantId);
        });
    }

    @Test
    void storageQuotaRejectsTheLosingConcurrentIncrement() throws Exception {
        Plan plan = freePlan();
        long originalStorage = plan.getMaxStorageBytes();
        plan.setMaxStorageBytes(100L);
        planRepository.saveAndFlush(plan);
        try {
            UUID tenantId = createTenant("Storage Race").tenant().id();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Callable<Boolean> task = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    storageQuotaService.addStorageBytes(tenantId, 60L);
                    return true;
                } catch (AlmacenamientoPlanExcedidoException e) {
                    return false;
                }
            };
            try {
                Future<Boolean> first = pool.submit(task);
                Future<Boolean> second = pool.submit(task);
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                List<Boolean> outcomes = List.of(
                        first.get(15, TimeUnit.SECONDS),
                        second.get(15, TimeUnit.SECONDS));
                assertThat(outcomes).containsExactlyInAnyOrder(true, false);
            } finally {
                pool.shutdownNow();
            }
            Long used = jdbcTemplate.queryForObject(
                    "SELECT storage_bytes_used FROM public.tenant_usage WHERE tenant_id = ?",
                    Long.class, tenantId);
            assertThat(used).isEqualTo(60L);
        } finally {
            plan.setMaxStorageBytes(originalStorage);
            planRepository.saveAndFlush(plan);
        }
    }

    @Test
    void provisioningCountsAdminAndTriggerEnforcesMaxUsers() throws Exception {
        Plan plan = freePlan();
        int originalMaxUsers = plan.getMaxUsers();
        plan.setMaxUsers(2);
        planRepository.saveAndFlush(plan);
        try {
            CreateTenantResponse tenant = createTenant("Users Limit");
            UUID tenantId = tenant.tenant().id();

            assertThat(activeUserCount(tenantId)).isEqualTo(1);

            tenantMemberService.upsert(tenantId, "second-user", "second@acme.com", "Second");
            assertThat(activeUserCount(tenantId)).isEqualTo(2);

            assertThatThrownBy(() ->
                    tenantMemberService.upsert(tenantId, "third-user", "third@acme.com", "Third"))
                    .isInstanceOf(LimiteUsuariosPlanExcedidoException.class);
            assertThat(activeUserCount(tenantId)).isEqualTo(2);
            assertThat(memberExists(tenantId, "third-user")).isFalse();

            assertThatThrownBy(() -> jdbcTemplate.update(
                    "INSERT INTO public.tenant_member (tenant_id, subject) VALUES (?, ?)",
                    tenantId, "direct-insert"))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("plan_user_limit_exceeded");

            jdbcTemplate.update(
                    "UPDATE public.tenant_member SET is_active = false WHERE tenant_id = ? AND subject = ?",
                    tenantId, "second-user");
            assertThat(activeUserCount(tenantId)).isEqualTo(1);

            jdbcTemplate.update(
                    "UPDATE public.tenant_member SET is_active = true WHERE tenant_id = ? AND subject = ?",
                    tenantId, "second-user");
            assertThat(activeUserCount(tenantId)).isEqualTo(2);

            String serviceKey = createServiceKey(tenantId);
            MockMultipartFile file = new MockMultipartFile(
                    "file", "Blocked.pdf", "application/pdf", "content".getBytes());
            mockMvc.perform(multipart("/api/v1/documents")
                            .file(file)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + serviceKey)
                            .param("name", "Blocked.pdf")
                            .param("mimeType", "application/pdf")
                            .param("ownerSubject", "fourth-user"))
                    .andExpect(status().isConflict());
            assertThat(memberExists(tenantId, "fourth-user")).isFalse();
            assertThat(activeUserCount(tenantId)).isEqualTo(2);
        } finally {
            plan.setMaxUsers(originalMaxUsers);
            planRepository.saveAndFlush(plan);
        }
    }

    @Test
    void concurrentMemberCreationOnlyConsumesOneSlot() throws Exception {
        Plan plan = freePlan();
        int originalMaxUsers = plan.getMaxUsers();
        plan.setMaxUsers(2);
        planRepository.saveAndFlush(plan);
        try {
            UUID tenantId = createTenant("Users Race").tenant().id();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            try {
                Future<Boolean> first = pool.submit(memberTask(tenantId, "race-a", ready, go));
                Future<Boolean> second = pool.submit(memberTask(tenantId, "race-b", ready, go));
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                List<Boolean> outcomes = List.of(
                        first.get(15, TimeUnit.SECONDS),
                        second.get(15, TimeUnit.SECONDS));
                assertThat(outcomes).containsExactlyInAnyOrder(true, false);
            } finally {
                pool.shutdownNow();
            }
            assertThat(activeUserCount(tenantId)).isEqualTo(2);
            Integer activeMembers = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM public.tenant_member WHERE tenant_id = ? AND is_active",
                    Integer.class, tenantId);
            assertThat(activeMembers).isEqualTo(2);
        } finally {
            plan.setMaxUsers(originalMaxUsers);
            planRepository.saveAndFlush(plan);
        }
    }

    @Test
    void planMaxRequestsPerMinuteIsEnforcedPerTenant() throws Exception {
        Plan plan = freePlan();
        int originalMaxRequests = plan.getMaxRequestsPerMinute();
        plan.setMaxRequestsPerMinute(2);
        planRepository.saveAndFlush(plan);
        try {
            UUID tenantId = createTenant("Plan Rate Limit").tenant().id();
            String serviceKey = createServiceKey(tenantId);
            String documentId = UUID.randomUUID().toString();

            for (int i = 0; i < 2; i++) {
                mockMvc.perform(get("/api/v1/documents/{documentId}", documentId)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + serviceKey))
                        .andExpect(status().isNotFound());
            }

            mockMvc.perform(get("/api/v1/documents/{documentId}", documentId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + serviceKey))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().string("RateLimit-Limit", "2"))
                    .andExpect(header().string("RateLimit-Remaining", "0"));
        } finally {
            plan.setMaxRequestsPerMinute(originalMaxRequests);
            planRepository.saveAndFlush(plan);
        }
    }

    private Callable<Boolean> memberTask(UUID tenantId, String subject,
                                         CountDownLatch ready, CountDownLatch go) {
        return () -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            try {
                tenantMemberService.upsert(tenantId, subject, subject + "@acme.com", subject);
                return true;
            } catch (LimiteUsuariosPlanExcedidoException e) {
                return false;
            }
        };
    }

    private int activeUserCount(UUID tenantId) {
        return jdbcTemplate.queryForObject(
                "SELECT user_count FROM public.tenant_usage WHERE tenant_id = ?",
                Integer.class, tenantId);
    }

    private boolean memberExists(UUID tenantId, String subject) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM public.tenant_member WHERE tenant_id = ? AND subject = ?",
                Integer.class, tenantId, subject);
        return count != null && count > 0;
    }

    private Plan freePlan() {
        return planRepository.findByCodeAndIsActiveTrue(PlanCode.FREE).orElseThrow();
    }

    private CreateTenantResponse createTenant(String label) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        CreateTenantResponse response = tenantService.create(new CreateTenantRequest(
                label + " " + unique,
                PlanCode.FREE,
                new CreateTenantRequest.TenantAdminDto("sub_admin_" + unique, "admin@acme.com", "Admin"),
                new CreateTenantRequest.TenantIdentityProviderDto(
                        "https://idp.acme.com",
                        "https://idp.acme.com/.well-known/jwks.json",
                        "https://api.acme.com",
                        null,
                        null)));
        tenantIds.add(response.tenant().id());
        schemaNames.add(response.tenant().schemaName());
        awaitActiveTenant(response.tenant().id());
        return response;
    }

    private String createServiceKey(UUID tenantId) {
        String rawKey = "mv_live_" + UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        ApiKey key = new ApiKey();
        key.setTenantId(tenantId);
        key.setName("Limits Test Key");
        key.setKeyPrefix(rawKey.substring(0, 12));
        key.setKeyHash(apiKeyHasher.sha256Hex(rawKey));
        key.setKeyType(ApiKeyType.SERVICE);
        key.setScopes(List.of("documents:read", "documents:write"));
        key.setCreatedByUserId(UUID.randomUUID());
        apiKeyRepository.saveAndFlush(key);
        return rawKey;
    }
}
