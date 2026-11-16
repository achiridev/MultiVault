package dev.achiri.multivault.document;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import dev.achiri.multivault.apikey.model.ApiKey;
import dev.achiri.multivault.apikey.model.ApiKeyType;
import dev.achiri.multivault.apikey.repository.ApiKeyRepository;
import dev.achiri.multivault.apikey.service.ApiKeyHasher;
import dev.achiri.multivault.audit.repository.AuditLogRepository;
import dev.achiri.multivault.common.exception.StorageException;
import dev.achiri.multivault.document.service.DocumentHashUtil;
import dev.achiri.multivault.infrastructure.storage.DocumentStorageService;
import dev.achiri.multivault.plan.model.Plan;
import dev.achiri.multivault.plan.model.PlanCode;
import dev.achiri.multivault.plan.repository.PlanRepository;
import dev.achiri.multivault.support.BaseIntegrationTest;
import dev.achiri.multivault.tenant.dto.CreateTenantRequest;
import dev.achiri.multivault.tenant.dto.CreateTenantResponse;
import dev.achiri.multivault.tenant.repository.TenantRepository;
import dev.achiri.multivault.tenant.service.TenantService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
class DocumentFlowIntegrationTest extends BaseIntegrationTest {

    @DynamicPropertySource
    static void uploadLimits(DynamicPropertyRegistry registry) {
        registry.add("multivault.upload.max-size-bytes", () -> "1024");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TenantService tenantService;

    @Autowired
    private TenantRepository tenantRepository;

    @Autowired
    private PlanRepository planRepository;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    @Autowired
    private ApiKeyHasher apiKeyHasher;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private DocumentStorageService documentStorageService;

    private final List<UUID> tenantIds = new java.util.ArrayList<>();
    private final List<String> schemaNames = new java.util.ArrayList<>();
    private UUID serviceKeyId;

    @AfterEach
    void tearDown() {
        schemaNames.forEach(schema -> jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        tenantIds.forEach(tenantId -> {
            auditLogRepository.deleteAll(auditLogRepository.findByTenantIdOrderByCreatedAtDesc(tenantId));
            tenantRepository.deleteById(tenantId);
        });
    }

    @Test
    void createsDocumentWithVersionAndOwnerPermission() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenant("Acme Docs", "sub_docs_a");
        String schema = tenant.tenant().schemaName();
        String serviceKey = createServiceKey();
        UUID ownerUserId = tenant.admin().memberId();

        MockMultipartFile file = new MockMultipartFile(
                "file", "Contract.pdf", "application/pdf", "test content".getBytes());

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Contract.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", tenant.admin().subject()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Contract.pdf"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.currentVersion.versionNumber").value(1))
                .andExpect(jsonPath("$.currentVersion.createdBy").value(ownerUserId.toString()))
                .andReturn();

        UUID documentId = UUID.fromString(body(result).get("id").asText());

        Integer documentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document WHERE id = ? AND owner_user_id = ? AND status = 'ACTIVE'",
                Integer.class, documentId, ownerUserId);
        assertThat(documentCount).isEqualTo(1);

        UUID currentVersionId = jdbcTemplate.queryForObject(
                "SELECT current_version_id FROM " + schema + ".document WHERE id = ?",
                UUID.class, documentId);
        assertThat(currentVersionId).isNotNull();

        String storedChecksum = DocumentHashUtil.sha256Hex("test content".getBytes());

        Integer versionCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_version "
                        + "WHERE document_id = ? AND version_number = 1 AND created_by = ? AND storage_key = ?",
                Integer.class, documentId, ownerUserId,
                schema + "/" + documentId + "/1/" + storedChecksum);
        assertThat(versionCount).isEqualTo(1);

        Integer ownerPermissions = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_permission "
                        + "WHERE document_id = ? AND permission_level = 'OWNER' AND user_id = ?",
                Integer.class, documentId, ownerUserId);
        assertThat(ownerPermissions).isEqualTo(1);

        List<Map<String, Object>> auditRows = jdbcTemplate.queryForList(
                "SELECT action, actor_user_id, api_key_id, resource_id FROM public.audit_log "
                        + "WHERE tenant_id = ? AND action = 'DOCUMENT_CREATED'",
                tenant.tenant().id());
        assertThat(auditRows).hasSize(1);
        assertThat(auditRows.getFirst().get("actor_user_id")).isEqualTo(ownerUserId);
        assertThat(auditRows.getFirst().get("api_key_id")).isEqualTo(serviceKeyId);
        assertThat(auditRows.getFirst().get("resource_id")).isEqualTo(documentId);

        String documentName = jdbcTemplate.queryForObject(
                "SELECT metadata ->> 'document_name' FROM public.audit_log WHERE tenant_id = ? AND action = 'DOCUMENT_CREATED'",
                String.class, tenant.tenant().id());
        assertThat(documentName).isEqualTo("Contract.pdf");
    }

    @Test
    void addsImmutableVersionAndRepointsCurrent() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenant("Acme Versions", "sub_docs_v");
        String schema = tenant.tenant().schemaName();
        String serviceKey = createServiceKey();
        UUID ownerUserId = tenant.admin().memberId();

        MockMultipartFile file = new MockMultipartFile(
                "file", "Draft.pdf", "application/pdf", "draft v1".getBytes());

        MvcResult createResult = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Draft.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", tenant.admin().subject()))
                .andExpect(status().isCreated())
                .andReturn();
        UUID documentId = UUID.fromString(body(createResult).get("id").asText());
        UUID firstVersionId = UUID.fromString(body(createResult).path("currentVersion").get("id").asText());

        MockMultipartFile fileV2 = new MockMultipartFile(
                "file", "Draft_v2.pdf", "application/pdf", "draft v2 content".getBytes());

        MvcResult versionResult = mockMvc.perform(multipart("/api/v1/documents/{documentId}/versions", documentId)
                        .file(fileV2)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Draft_v2.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", tenant.admin().subject()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.versionNumber").value(2))
                .andExpect(jsonPath("$.name").value("Draft_v2.pdf"))
                .andReturn();
        UUID versionId = UUID.fromString(body(versionResult).get("id").asText());

        Integer versionCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_version WHERE document_id = ?",
                Integer.class, documentId);
        assertThat(versionCount).isEqualTo(2);

        Integer firstVersionIntact = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_version WHERE id = ? AND version_number = 1 AND size_bytes = 8",
                Integer.class, firstVersionId);
        assertThat(firstVersionIntact).isEqualTo(1);

        Integer repointed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document d "
                        + "JOIN " + schema + ".document_version dv ON dv.id = d.current_version_id "
                        + "WHERE d.id = ? AND dv.version_number = 2",
                Integer.class, documentId);
        assertThat(repointed).isEqualTo(1);

        List<Map<String, Object>> auditRows = jdbcTemplate.queryForList(
                "SELECT action, actor_user_id, api_key_id, resource_id FROM public.audit_log "
                        + "WHERE tenant_id = ? AND action IN ('DOCUMENT_CREATED', 'DOCUMENT_VERSION_UPLOADED') "
                        + "ORDER BY created_at",
                tenant.tenant().id());
        assertThat(auditRows).extracting(row -> row.get("action"))
                .containsExactly("DOCUMENT_CREATED", "DOCUMENT_VERSION_UPLOADED");
        assertThat(auditRows.getFirst().get("actor_user_id")).isEqualTo(ownerUserId);
        assertThat(auditRows.getFirst().get("api_key_id")).isEqualTo(serviceKeyId);
        assertThat(auditRows.getLast().get("resource_id")).isEqualTo(versionId);

        String versionNumber = jdbcTemplate.queryForObject(
                "SELECT metadata ->> 'version_number' FROM public.audit_log "
                        + "WHERE tenant_id = ? AND action = 'DOCUMENT_VERSION_UPLOADED'",
                String.class, tenant.tenant().id());
        assertThat(versionNumber).isEqualTo("2");
    }

    @Test
    void getIsScopedToRequestTenant() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        String schemaA = createTenant("Acme Scope A", "sub_scope_a").tenant().schemaName();
        String keyA = createServiceKey();
        createTenant("Acme Scope B", "sub_scope_b");
        String keyB = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Secret.pdf", "application/pdf", "secret content".getBytes());

        MvcResult createResult = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + keyA)
                        .param("name", "Secret.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();
        UUID documentId = UUID.fromString(body(createResult).get("id").asText());

        mockMvc.perform(get("/api/v1/documents/{documentId}", documentId)
                        .header(AUTHORIZATION, "Bearer " + keyB))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/documents/{documentId}", documentId)
                        .header(AUTHORIZATION, "Bearer " + keyA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Secret.pdf"));

        Integer rowsInOtherSchema = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = 'document'",
                Integer.class, schemaA);
        assertThat(rowsInOtherSchema).isEqualTo(1);
    }

    @Test
    void requiresOwnerSubjectForServiceKey() throws Exception {
        createTenant("Acme No Owner", "sub_no_owner");
        String serviceKey = createServiceKey();

        MockMultipartFile file = new MockMultipartFile(
                "file", "Orphan.pdf", "application/pdf", "content".getBytes());

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Orphan.pdf")
                        .param("mimeType", "application/pdf"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createsMemberForSubjectThatNeverLoggedIn() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenant("Acme Jit", "sub_jit_admin");
        String schema = tenant.tenant().schemaName();
        String serviceKey = createServiceKey();

        MockMultipartFile file = new MockMultipartFile(
                "file", "Imported.pdf", "application/pdf", "content".getBytes());

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Imported.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", "sub_never_logged_in")
                        .param("ownerEmail", "nuevo@acme.com"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID documentId = UUID.fromString(body(result).get("id").asText());

        UUID ownerId = jdbcTemplate.queryForObject(
                "SELECT owner_user_id FROM " + schema + ".document WHERE id = ?",
                UUID.class, documentId);

        assertThat(ownerId).isNotNull().isNotEqualTo(tenant.admin().memberId());

        List<Map<String, Object>> members = jdbcTemplate.queryForList(
                "SELECT id, email, is_active FROM public.tenant_member WHERE tenant_id = ? AND subject = ?",
                tenant.tenant().id(), "sub_never_logged_in");
        assertThat(members).hasSize(1);
        assertThat(members.getFirst().get("id")).isEqualTo(ownerId);
        assertThat(members.getFirst().get("email")).isEqualTo("nuevo@acme.com");

        Integer ownerPermission = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_permission "
                        + "WHERE document_id = ? AND user_id = ? AND permission_level = 'OWNER'",
                Integer.class, documentId, ownerId);
        assertThat(ownerPermission).isEqualTo(1);
    }

    @Test
    void resolvesSubjectInsideCallerTenantOnly() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenantA = createTenant("Acme Shared A", "sub_shared_a");
        String keyA = createServiceKey();
        CreateTenantResponse tenantB = createTenant("Acme Shared B", "sub_shared_b");
        String keyB = createServiceKey();

        UUID ownerInA = uploadWithSubject(keyA, "ColisionA.pdf", "sub_colision");
        UUID ownerInB = uploadWithSubject(keyB, "ColisionB.pdf", "sub_colision");

        assertThat(ownerInA).isNotNull().isNotEqualTo(ownerInB);
        assertThat(memberId(tenantA.tenant().id(), "sub_colision")).isEqualTo(ownerInA);
        assertThat(memberId(tenantB.tenant().id(), "sub_colision")).isEqualTo(ownerInB);
    }

    @Test
    void rejectsInactiveMemberForServiceKey() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenant("Acme Inactive", "sub_inactive");
        String serviceKey = createServiceKey();
        jdbcTemplate.update(
                "UPDATE public.tenant_member SET is_active = false WHERE tenant_id = ?",
                tenant.tenant().id());

        MockMultipartFile file = new MockMultipartFile(
                "file", "Blocked.pdf", "application/pdf", "content".getBytes());

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Blocked.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", "sub_inactive"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsOwnerSubjectLongerThan255Characters() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        createTenant("Acme Long Subject", "sub_long_subject");
        String serviceKey = createServiceKey();

        MockMultipartFile file = new MockMultipartFile(
                "file", "Long.pdf", "application/pdf", "content".getBytes());

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Long.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", "x".repeat(256)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void uploadFailureRollsBackTransaction() throws Exception {
        doThrow(new StorageException("B2 upload failed"))
                .when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        createTenant("Acme Rollback", "sub_rollback");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Fail.pdf", "application/pdf", "content".getBytes());

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Fail.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isInternalServerError());

        String schema = tenantIds.isEmpty() ? null :
                jdbcTemplate.queryForObject(
                        "SELECT schema_name FROM public.tenant WHERE id = ?",
                        String.class, tenantIds.getLast());

        Integer documentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document",
                Integer.class);
        assertThat(documentCount).isEqualTo(0);

        Integer versionCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_version",
                Integer.class);
        assertThat(versionCount).isEqualTo(0);
    }

    @Test
    void usesFileOriginalFilenameWhenNameOmitted() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        createTenant("Acme Filename", "sub_filename");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "OriginalName.pdf", "application/pdf", "content".getBytes());

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("OriginalName.pdf"))
                .andReturn();
    }

    @Test
    void usesFileContentTypeWhenMimeTypeOmitted() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        createTenant("Acme Mime", "sub_mime");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Doc.txt", "text/plain", "content".getBytes());

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Doc.txt")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();

        UUID documentId = UUID.fromString(body(result).get("id").asText());
        String schema = tenantIds.isEmpty() ? null :
                jdbcTemplate.queryForObject(
                        "SELECT schema_name FROM public.tenant WHERE id = ?",
                        String.class, tenantIds.getLast());

        String storedMimeType = jdbcTemplate.queryForObject(
                "SELECT mime_type FROM " + schema + ".document_version WHERE document_id = ?",
                String.class, documentId);
        assertThat(storedMimeType).isEqualTo("text/plain");
    }

    @Test
    void checksumIsComputedServerSide() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        createTenant("Acme Checksum", "sub_checksum");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";
        byte[] fileBytes = "checksum test payload".getBytes();
        String expectedChecksum = DocumentHashUtil.sha256Hex(fileBytes);

        MockMultipartFile file = new MockMultipartFile(
                "file", "Checksum.pdf", "application/pdf", fileBytes);

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Checksum.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();

        UUID documentId = UUID.fromString(body(result).get("id").asText());
        String schema = tenantIds.isEmpty() ? null :
                jdbcTemplate.queryForObject(
                        "SELECT schema_name FROM public.tenant WHERE id = ?",
                        String.class, tenantIds.getLast());

        String storedChecksum = jdbcTemplate.queryForObject(
                "SELECT checksum FROM " + schema + ".document_version WHERE document_id = ?",
                String.class, documentId);
        assertThat(storedChecksum).isEqualTo(expectedChecksum);

        Long storedSize = jdbcTemplate.queryForObject(
                "SELECT size_bytes FROM " + schema + ".document_version WHERE document_id = ?",
                Long.class, documentId);
        assertThat(storedSize).isEqualTo((long) fileBytes.length);
    }

    @Test
    void storageKeyMatchesFormat() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenant("Acme Key", "sub_key");
        String schema = tenant.tenant().schemaName();
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";
        byte[] fileBytes = "key format test".getBytes();
        String checksum = DocumentHashUtil.sha256Hex(fileBytes);

        MockMultipartFile file = new MockMultipartFile(
                "file", "Key.pdf", "application/pdf", fileBytes);

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Key.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();

        UUID documentId = UUID.fromString(body(result).get("id").asText());

        String storageKey = jdbcTemplate.queryForObject(
                "SELECT storage_key FROM " + schema + ".document_version WHERE document_id = ?",
                String.class, documentId);
        assertThat(storageKey).isEqualTo(schema + "/" + documentId + "/1/" + checksum);
    }

    @Test
    void addVersionRejectsDeletedDocument() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenant("Acme Deleted", "sub_deleted");
        String schema = tenant.tenant().schemaName();
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "DeleteMe.pdf", "application/pdf", "content".getBytes());

        MvcResult createResult = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "DeleteMe.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();
        UUID documentId = UUID.fromString(body(createResult).get("id").asText());

        jdbcTemplate.execute("UPDATE " + schema + ".document SET deleted_at = now() WHERE id = '" + documentId + "'");

        MockMultipartFile fileV2 = new MockMultipartFile(
                "file", "DeleteMe_v2.pdf", "application/pdf", "content v2".getBytes());

        mockMvc.perform(multipart("/api/v1/documents/{documentId}/versions", documentId)
                        .file(fileV2)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "DeleteMe_v2.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isNotFound());
    }

    @Test
    void rejectsEmptyFile() throws Exception {
        createTenant("Acme Empty", "sub_empty");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Empty.pdf", "application/pdf", new byte[0]);

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Empty.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsOversizedFile() throws Exception {
        createTenant("Acme Oversize", "sub_oversize");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Big.pdf", "application/pdf", new byte[2048]);

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Big.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void rejectsDisallowedMimeType() throws Exception {
        createTenant("Acme Mime Reject", "sub_mime_reject");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Malware.exe", "application/x-msdownload", "content".getBytes());

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Malware.exe")
                        .param("mimeType", "application/x-msdownload")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void rejectsNameLongerThan500Characters() throws Exception {
        createTenant("Acme Long Name", "sub_long_name");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Long.pdf", "application/pdf", "content".getBytes());

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "x".repeat(501))
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsMissingFilePart() throws Exception {
        createTenant("Acme No File", "sub_no_file");
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        mockMvc.perform(multipart("/api/v1/documents")
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Ghost.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createIncrementsPlanStorageUsage() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenantWithPlan("Acme Usage", "sub_usage", quotaPlan());
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Usage.pdf", "application/pdf", new byte[5]);

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Usage.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated());

        Long used = jdbcTemplate.queryForObject(
                "SELECT storage_bytes_used FROM public.tenant_usage WHERE tenant_id = ?",
                Long.class, tenant.tenant().id());
        assertThat(used).isEqualTo(5L);
    }

    @Test
    void rejectsDocumentExceedingPlanStorage() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenantWithPlan("Acme Quota", "sub_quota", quotaPlan());
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile file = new MockMultipartFile(
                "file", "Big.pdf", "application/pdf", new byte[100]);

        mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "Big.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isConflict());

        String schema = jdbcTemplate.queryForObject(
                "SELECT schema_name FROM public.tenant WHERE id = ?",
                String.class, tenant.tenant().id());
        Integer documentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document", Integer.class);
        assertThat(documentCount).isZero();

        Long used = jdbcTemplate.queryForObject(
                "SELECT storage_bytes_used FROM public.tenant_usage WHERE tenant_id = ?",
                Long.class, tenant.tenant().id());
        assertThat(used).isZero();
    }

    @Test
    void rejectsVersionExceedingAccumulatedStorage() throws Exception {
        doNothing().when(documentStorageService).upload(anyString(), any(), anyString(), anyLong());

        CreateTenantResponse tenant = createTenantWithPlan("Acme Accum", "sub_accum", quotaPlan());
        String schema = tenant.tenant().schemaName();
        String serviceKey = createServiceKey();
        String ownerSubject = "sub_service_actor";

        MockMultipartFile fileV1 = new MockMultipartFile(
                "file", "V1.pdf", "application/pdf", new byte[40]);

        MvcResult createResult = mockMvc.perform(multipart("/api/v1/documents")
                        .file(fileV1)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "V1.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();
        UUID documentId = UUID.fromString(body(createResult).get("id").asText());

        MockMultipartFile fileV2 = new MockMultipartFile(
                "file", "V2.pdf", "application/pdf", new byte[40]);

        mockMvc.perform(multipart("/api/v1/documents/{documentId}/versions", documentId)
                        .file(fileV2)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", "V2.pdf")
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isConflict());

        Long used = jdbcTemplate.queryForObject(
                "SELECT storage_bytes_used FROM public.tenant_usage WHERE tenant_id = ?",
                Long.class, tenant.tenant().id());
        assertThat(used).isEqualTo(40L);

        Integer versionCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + schema + ".document_version WHERE document_id = ?",
                Integer.class, documentId);
        assertThat(versionCount).isEqualTo(1);
    }

    private Plan quotaPlan() {
        Plan free = planRepository.findAll().stream()
                .filter(p -> p.getCode() == PlanCode.FREE)
                .findFirst().orElseThrow();
        free.setMaxStorageBytes(60L);
        return planRepository.saveAndFlush(free);
    }

    private CreateTenantResponse createTenant(String name, String subject) {
        Plan plan = planRepository.findAll().stream().filter(Plan::getIsActive).findFirst().orElseThrow();
        return createTenantWithPlan(name, subject, plan);
    }

    private UUID uploadWithSubject(String serviceKey, String fileName, String ownerSubject) throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", fileName, "application/pdf", "content".getBytes());

        MvcResult result = mockMvc.perform(multipart("/api/v1/documents")
                        .file(file)
                        .header(AUTHORIZATION, "Bearer " + serviceKey)
                        .param("name", fileName)
                        .param("mimeType", "application/pdf")
                        .param("ownerSubject", ownerSubject))
                .andExpect(status().isCreated())
                .andReturn();

        return UUID.fromString(body(result).path("currentVersion").get("createdBy").asText());
    }

    private UUID memberId(UUID tenantId, String subject) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM public.tenant_member WHERE tenant_id = ? AND subject = ?",
                UUID.class, tenantId, subject);
    }

    private CreateTenantResponse createTenantWithPlan(String name, String subject, Plan plan) {
        CreateTenantResponse response = tenantService.create(new CreateTenantRequest(
                name,
                plan.getCode(),
                new CreateTenantRequest.TenantAdminDto(subject, subject + "@acme.com", "Admin"),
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

    private String createServiceKey() {
        UUID tenantId = tenantIds.get(tenantIds.size() - 1);
        String rawKey = randomRawKey();
        ApiKey key = new ApiKey();
        key.setTenantId(tenantId);
        key.setName("Docs Service Key");
        key.setKeyPrefix(rawKey.substring(0, 12));
        key.setKeyHash(apiKeyHasher.sha256Hex(rawKey));
        key.setKeyType(ApiKeyType.SERVICE);
        key.setScopes(List.of("documents:write", "documents:read"));
        key.setCreatedByUserId(UUID.randomUUID());
        apiKeyRepository.saveAndFlush(key);
        serviceKeyId = key.getId();
        return rawKey;
    }

    private String randomRawKey() {
        String hexA = UUID.randomUUID().toString().replace("-", "");
        String hexB = UUID.randomUUID().toString().replace("-", "");
        return "mv_live_" + hexA + hexB.substring(0, 8);
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
