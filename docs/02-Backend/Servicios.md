# Servicios

## Propósito

Documentar la capa de servicios de la aplicación, sus responsabilidades y dependencias.

## Estado actual

`TenantService.create` (orquestador, no transaccional) coordina el aprovisionamiento de organización en tres etapas (ADR-0004): `TenantProvisioningService.initialize` (TX 1: `tenant` PENDING_PROVISIONING + `subscription` ACTIVE + `tenant_usage` + `tenant_member` + `identity_provider` obligatorio, ADR-0006), `TenantSchemaProvisioner.provision` (CREATE SCHEMA + Flyway por tenant, fuera de transacción) y `TenantProvisioningService.activate` (TX 2: tenant ACTIVE + `current_plan_id`, API key inicial del admin vía `ApiKeyService.createInitial`, auditoría `TENANT_CREATED`). `TenantService.updateIdentityProvider` actualiza la config OIDC vía `PUT /api/v1/tenants/identity-provider` (auditoría `TENANT_IDENTITY_PROVIDER_UPDATED`); el `tenantId` lo provee `CurrentTenant.serviceTenantId()` desde el principal SERVICE (ADR-0012). El mapeo DTO ↔ Entidad lo generan mappers MapStruct (`tenant/mapper/`, `subscription/mapper/`, `document/mapper/`) según ADR-0002. `ApiKeyService.createInitial` genera la key raw (`mv_live_` + 40 hex), la persiste como SERVICE con scope `*` (llave maestra, ADR-0012), guarda solo su hash SHA-256 y la devuelve una única vez.

`TenantLifecycleService` gestiona el ciclo de vida del tenant vía `PUT /api/v1/tenants/status` (ADR-0009; solo credencial SERVICE, ADR-0012): `updateStatus` valida la transición, aplica los efectos colaterales (cancelar/suscripción, revocar keys, desactivar miembros) y registra auditoría (`TENANT_CANCELLED`, `TENANT_SUSPENDED`, `TENANT_REINSTATED`). Cancelación es permanente; suspensión es reversible (reinstate solo desde `SUSPENDED`).

`DocumentService` (`document/service/`, `@Transactional`) implementa el flujo de documentos metadata-only (ADR-0009 / decisión de storage): `create` inserta `document` (status ACTIVE; el trigger DB crea la fila OWNER) + versión v1 y repunta `current_version_id`; `addVersion` calcula `version_number = max + 1` (la UNIQUE `(document_id, version_number)` cubre la concurrencia), crea la versión inmutable y repunta el current; `get` devuelve el documento con su versión actual. El `storageKey` lo genera la app como `{schema}/{documentId}/{versionNumber}/{checksum}`; el actor (`owner_user_id`/`created_by`) lo resuelve `DocumentController` desde el principal (JWT → `memberId`; key SERVICE → claim `sub` del IdP, obligatorio, resuelto por `TenantMemberService.upsert`, ADR-0017).

`StorageQuotaService` (`tenant/usage/`) enforce la cuota de almacenamiento del plan (ADR-0013, ADR-0020): `assertCapacity(tenantId, sizeBytes)` valida la capacidad antes de subir un archivo (exceso → `AlmacenamientoPlanExcedidoException`, HTTP 409) y `addStorageBytes(tenantId, bytes)` incrementa `tenant_usage.storage_bytes_used` con un `UPDATE` condicional contra `plan.max_storage_bytes` dentro de la misma transacción que persiste la versión; si el `UPDATE` no afecta filas lanza la misma excepción, cerrando la carrera entre subidas concurrentes. El plan proviene de `Tenant.current_plan_id` → `plan.max_storage_bytes`.

`UserQuotaService` (`tenant/usage/`) hace el pre-check de `max_users` (`tenant_usage.user_count` vs `plan.max_users`) antes del alta de un `tenant_member`; la garantía atómica la da el trigger `trg_tenant_member_usage` (migración V4), que además mantiene `user_count`. El exceso se traduce a `LimiteUsuariosPlanExcedidoException` (HTTP 409 en `GlobalExceptionHandler` y en `JwtAuthenticationFilter`). `TenantPlanLimitService` (`plan/service/`) resuelve `max_requests_per_minute` con caché Redis `tenantPlanLimits` (TTL 5 min) para la regla dinámica `plan-requests` de `TenantRateLimitFilter` (ADR-0020).

## Información encontrada

El diseño de los servicios se infiere de las entidades y la funcionalidad esperada.

### Posibles servicios

| Servicio | Responsabilidades |
|---|---|
| `TenantService` ✅ | CRUD tenants, orquesta aprovisionamiento — `create` implementado (no transaccional) |
| `TenantProvisioningService` ✅ | TX de onboarding (`tenant/provisioning/`): `initialize`, `markProvisioningFailed`, `activate` |
| `TenantLifecycleService` ✅ | Ciclo de vida (`tenant/service/`): `updateStatus` con cancel/suspend/reinstate, validación de transiciones |
| `TenantSchemaProvisioner` ✅ | CREATE SCHEMA + Flyway por tenant (`infrastructure/persistence/tenant`) |
| `ApiKeyService` ✅ | Creación de API keys (generación raw + hash SHA-256); revocación/validación pendientes |
| `SubscriptionService` | Gestión de suscripciones, cambio de plan, facturación |
| `PlanService` | CRUD de planes (solo SUPER_ADMIN) |
| `TenantIdentityProviderService` | CRUD de config OIDC por tenant — la actualización ya vive en `TenantService.updateIdentityProvider` |
| `PlatformUserService` | CRUD de staff, login, cambio de contraseña |
| `TenantMemberService` ✅ | Upsert de miembros desde JWT, activación/desactivación |
| `FolderService` | CRUD carpetas, mover, path materializado |
| `DocumentService` ✅ | CRUD documentos — `create`/`addVersion`/`get` implementados (metadata-only) |
| `DocumentVersionService` | Subida de versiones, descarga, verificación checksum — el alta de versiones vive en `DocumentService.addVersion` |
| `DocumentPermissionService` | CRUD permisos, verificación de acceso — el OWNER inicial lo crea el trigger DB |
| `AuditLogService` | Registro de eventos de auditoría |
| `TenantUsageService` | Actualización de contadores de cuota |
| `StorageService` | Interacción con S3/MinIO para subida/descarga |

### Posibles reglas de negocio

- Solo puede haber una suscripción ACTIVE por tenant
- Solo un OWNER por documento
- El OWNER no puede ser degradado ni removido
- No se permite crear carpetas con el mismo nombre en la misma raíz/parent
- El path materializado se actualiza al mover carpetas
- Al crear un documento, se inserta automáticamente el permiso OWNER (via trigger DB)
- `max_users` limita los miembros activos por tenant (`tenant_member`); no aplica a `platform_user` ni a `api_key`. Enforcement en `UserQuotaService` + trigger `trg_tenant_member_usage` que mantiene `tenant_usage.user_count`, HTTP 409 al exceder (ADR-0020)
- `max_storage_bytes` limita el almacenamiento total del tenant: enforcement vía `StorageQuotaService` (ADR-0013/0020), HTTP 409 al exceder, contador `tenant_usage.storage_bytes_used` con `UPDATE` condicional en la misma TX
- `max_requests_per_minute` limita las requests por minuto de cada tenant autenticado: regla dinámica `plan-requests` en `TenantRateLimitFilter` con caché Redis `tenantPlanLimits`, HTTP 429 al exceder (ADR-0020)
- Los audit_log son insert-only

## Pendientes

- [x] Implementar `TenantService.create` (organización + aprovisionamiento de schema + API key inicial)
- [x] Implementar `TenantLifecycleService` (cancel/suspend/reinstate con validación de transiciones)
- [x] Implementar enforcement de `max_users` (trigger `tenant_usage.user_count` + pre-check en app, ADR-0020)
- [x] Implementar enforcement de `max_storage_bytes` (ADR-0013, `UPDATE` condicional ADR-0020)
- [x] Implementar enforcement de `max_requests_per_minute` (regla `plan-requests` por tenant, ADR-0020)
- [ ] Implementar resto de servicios del schema público
- [x] Implementar `DocumentService` del schema de tenant (`create`/`addVersion`/`get`); pendientes folder y permissions
- [ ] Implementar servicio de almacenamiento S3/MinIO (pendiente de ADR de storage)
- [ ] Implementar validación de reglas de negocio
- [ ] Implementar manejo de excepciones y mensajes de error
- [x] Definir transaccionalidad (@Transactional): etapas de onboarding (ADR-0004)

## Preguntas abiertas

- ¿Los servicios expondrán interfaces o serán clases directas?
- ¿Cómo se propagan las excepciones entre capas?
- ¿Cómo se reintenta un tenant con aprovisionamiento fallido (retry manual o automático)?
