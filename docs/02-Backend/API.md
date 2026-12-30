# API

## Propósito

Documentar los endpoints REST expuestos por el backend.

## Estado actual

Implementado: `POST /api/v1/tenants` (creación de organización), `PUT /api/v1/tenants/identity-provider` (solo SERVICE, ADR-0012), y el flujo de documentos (crear, subir versión, obtener). El resto de endpoints se infieren del modelo de datos. El proyecto incluye `spring-boot-starter-webmvc`, confirmando API REST sobre Servlet.

### POST `/api/v1/tenants` — Crear organización (implementado)

Crea el tenant y registra sus datos: `tenant` (`PENDING_PROVISIONING`), `subscription` (ACTIVE), `tenant_usage`, `tenant_member` (admin), `tenant_identity_provider` (obligatorio) y la API key inicial del admin (raw mostrada una sola vez). El schema PostgreSQL migrado vía Flyway (`db/tenant`) y el paso a `ACTIVE` los hace un worker asíncrono (ADR-0016), no el request. `schema_name` se deriva de `name` (`mv_` + slug).

Requiere `planCode` existente y activo (`FREE|PRO|BUSINESS|ENTERPRISE`; `404` si no). `202 Accepted` en éxito; `409` si `schema_name` duplicado; `400` si `name` no genera slug válido; `429` si se excede el rate limit por IP o el corte global; `400`/`422`/`409` según el `Idempotency-Key` (ver abajo). Si el aprovisionamiento del schema agota sus reintentos, el tenant queda `SUSPENDED` y el job va a un stream de dead letter.

Como el tenant existe pero su schema todavía no, cualquier llamada autenticada a un tenant en `PENDING_PROVISIONING` responde **`409` con `Retry-After: 2`**. Ese `409` es la señal de polling: el cliente reintenta su llamada hasta que el worker termine.

`identityProvider.jwksUri` se valida **antes de cualquier escritura** (ADR-0015): debe ser `https`, sin credenciales embebidas ni fragmento, longitud ≤ 500, puerto en `allowed-ports` (default `443`), apuntar a una IP pública (se rechazan loopback, site-local, link-local, multicast, CGNAT, ULA, IPv4-mapped y los sufijos `.localhost`/`.local`/`.internal`) y devolver un JWKS con al menos una clave RSA utilizable. Un rechazo devuelve `400` y **no** deja tenant, schema ni fila de `tenant_identity_provider`: el motivo del fallo es la URL, no la provisión. Los fallos de alcance y de contenido comparten un único mensaje (`jwks_uri rechazada: no alcanzable o sin un JWKS válido`) para no exponer un oráculo de estados a un llamante anónimo (este endpoint es público).

El probe se mantiene **sincrónico** a propósito (ADR-0016): conserva el contrato de error de ADR-0015 y el coste dominante era Flyway, no el GET.

Request:
```json
{
  "name": "Acme Inc",
  "planCode": "PRO",
  "admin": { "subject": "sub_123", "email": "admin@acme.com", "displayName": "Jane Doe" },
  "identityProvider": {
    "issuer": "https://idp.acme.com",
    "jwksUri": "https://idp.acme.com/.well-known/jwks.json",
    "audience": "https://api.acme.com",
    "allowedAlgorithms": ["RS256"],
    "clockSkewSeconds": 90
  }
}
```

`admin.displayName` opcional; `identityProvider` **obligatorio** (`audience` obligatorio); `allowedAlgorithms` (default `RS256`) y `clockSkewSeconds` (default `60`) opcionales con override.

Response `202 Accepted`:
```json
{
  "tenant": { "id": "...", "name": "Acme Inc", "schemaName": "mv_acme_inc", "status": "PENDING_PROVISIONING" },
  "subscription": { "id": "...", "planId": "...", "planCode": "PRO", "status": "ACTIVE" },
  "admin": { "memberId": "...", "subject": "sub_123", "email": "admin@acme.com", "displayName": "Jane Doe" },
  "identityProvider": { "issuer": "...", "jwksUri": "...", "audience": "...", "allowedAlgorithms": ["RS256"], "clockSkewSeconds": 90 },
  "apiKey": { "id": "...", "name": "Tenant Admin Key", "keyPrefix": "mv_live_a1b2", "keyType": "SERVICE", "key": "mv_live_..." }
}
```

`apiKey.key` es la key raw y se devuelve **una única vez**; solo el hash (`key_hash`) se almacena en BD. La key autentica desde el primer momento, aunque el schema aún no exista.

### Rate limiting (ADR-0016)

Todo `/api/**` está sujeto a rate limiting. Los límites son configurables en `multivault.ratelimit.rules`; los valores por defecto:

| Regla | Patrón | Alcance | Límite |
|---|---|---|---|
| `onboarding` | `POST /api/v1/tenants` | IP | 3 / hora |
| `onboarding-global` | `POST /api/v1/tenants` | global | 200 / hora |
| `api-default` | `/api/**` | IP | 300 / min |

El corte global es un circuit breaker de la aplicación: por más que se roten IPs, no se crean más de 200 tenants por hora.

`POST /api/v1/tenants` **se solapa intencionalmente** con las tres reglas: cada request que pasa consume un token de `onboarding` (IP), uno de `onboarding-global` (global) y uno de `api-default` (IP). Cambiar `api-default` por tanto también afecta al endpoint de onboarding. El orden de evaluación es el de declaración y es fail-fast: un rechazo de `onboarding` no consume los tokens de las reglas posteriores; un rechazo de `onboarding-global` no consume `api-default`; un rechazo de `api-default` ocurre después de haber consumido `onboarding` y `onboarding-global`.

Toda respuesta a una ruta sujeta a rate limiting incluye los headers IETF:

```
RateLimit-Limit: 3
RateLimit-Remaining: 2
RateLimit-Reset: 1200
```

`RateLimit-Reset` es **relativo** (delta-seconds hasta que el cupo se restaura), no un timestamp epoch. Cuando una request atraviesa varias reglas, los headers describen la regla más restrictiva evaluada (menor proporción `remaining / limit`; empate: mayor `reset`). Los dos filtros (`IpRateLimitFilter` y `TenantRateLimitFilter`) escriben headers, por lo que en requests autenticados prevalecen los del último filtro que evaluó reglas.

Solo al superar el límite se responde `429` con `ErrorResponse` JSON, los mismos `RateLimit-*` y además:

```
Retry-After: 1200
```

`Retry-After` es el tiempo hasta poder reintentar (el siguiente token), mientras que `RateLimit-Reset` es el tiempo hasta recuperar el cupo completo.

Si Redis no está disponible, el límite degrada a un bucket en memoria **por instancia**
(`fail-mode: CLOSED`): el servicio nunca queda sin límite. Con `fail-mode: OPEN` el tráfico
se deixa pasar sin limitación y el corte global deja de ser un límite de coste.

`multivault.ratelimit.enabled=false` es un kill switch real: ambos filtros de rate limit
(`IpRateLimitFilter` y `TenantRateLimitFilter`) se registran en la `SecurityFilterChain`
pero no aplican ningún límite. El arranque registra un
`WARN`; con `enabled=true` registra un `INFO` con `failMode` y el número de reglas, para que un
operador pueda confirmar en los logs si el rate limiting está activo en esa instancia.

### Idempotency-Key (ADR-0016)

Header opcional `Idempotency-Key: <uuid>` en `POST /api/v1/tenants`. La clave se guarda en
Redis junto a un fingerprint `SHA-256(método + ruta + SHA-256(body))`.

| Situación | Respuesta |
|---|---|
| Clave nueva | Se procesa; la respuesta `2xx` se guarda 24 h |
| Reenvío con la misma clave y el mismo cuerpo | La respuesta guardada + header `Idempotency-Replayed: true` |
| Reenvío con la misma clave y otro cuerpo | `422` |
| Petición con la misma clave todavía en curso | `409` con `Retry-After: 2` |
| Clave que no es un UUID, o > 64 chars | `400` |
| Cuerpo > `multivault.idempotency.max-body-bytes` (16 KiB) | `413` |

Solo se guardan respuestas `2xx`; un `4xx`/`5xx` libera la clave para que el cliente pueda
reintentar tras corregir. La garantía de no duplicar un tenant es la restricción `UNIQUE`
de `schema_name`: si la clave expira mientras el aprovisionamiento corre, el segundo request
choca con ella.

`multivault.idempotency.enabled=false` desactiva el filtro por completo: el header se ignora,
no se valida y cada request se procesa como si fuera nueva. El arranque registra un `WARN`
cuando está apagado y un `INFO` cuando está activo.

### GET `/api/v1/plans` — Listar planes disponibles (implementado)

Endpoint público (sin autenticación). Devuelve los planes activos con sus características.

Response `200 OK`:
```json
[
  {
    "id": "...",
    "code": "FREE",
    "name": "Free",
    "priceCents": 0,
    "maxStorageBytes": 1073741824,
    "maxUsers": 3,
    "maxRequestsPerMinute": 60
  }
]
```

## Autenticación

Todos los endpoints excepto `POST /api/v1/tenants` requieren autenticación.

- **M2M (SERVICE):** la API key viaja en `Authorization: Bearer mv_live_...` (o `X-API-Key`).
- **Miembro humano (STANDARD + JWT):** el JWT viaja en `Authorization: Bearer` y la key STANDARD en `X-API-Key`. El JWT **nunca autentica solo** (ADR-0011): sin key STANDARD del mismo tenant → `401`. Un futuro JWT de platform_user usará su propio mecanismo.

`ApiKeyAuthenticationFilter` distingue la key del JWT por el prefijo `mv_live_`. Key inválida/revocada/expirada o falta de credenciales → `401` con `ErrorResponse` JSON. La autorización por endpoint la define cada controller con `@PreAuthorize` sobre el scope de la key (`SCOPE_<scope>`, ver Autenticacion.md); scope insuficiente → `403`.

Un tenant que no está `ACTIVE` (`PENDING_PROVISIONING`, `SUSPENDED` o `CANCELLED`) responde **`409` con `Retry-After: 2`** antes de llegar al controlador. La comprobación es gratuita: `TenantSchemaResolver` ya leía la fila del tenant en cada request autenticado.

La IP que se registra en `audit_log` y la que se usa como clave de rate limiting se resuelven con `TrustedProxyClientIpResolver`: `X-Forwarded-For` solo se honra si el peer inmediato está en `multivault.client-ip.trusted-proxies`, y se toma la entrada no confiable más a la derecha.

Scopes requeridos por los endpoints implementados:

| Endpoint | Scope |
|---|---|
| `POST /api/v1/documents`, `POST /api/v1/documents/{id}/versions` | `documents:write` |
| `GET /api/v1/documents/{id}` | `documents:read` |
| `PUT /api/v1/tenants/identity-provider`, `PUT /api/v1/tenants/status` | `tenant:settings:write` (solo credencial SERVICE, ADR-0012) |
| `POST /api/v1/api-keys` | `api_keys:manage` |
| `GET /api/v1/api-keys` | `api_keys:read` |
| `DELETE /api/v1/api-keys/{id}` | `api_keys:manage` |

### PUT `/api/v1/tenants/identity-provider` — Actualizar identity provider (implementado)

Solo acepta credenciales SERVICE (llave maestra del tenant). El tenant operado es el del principal autenticado, no hay `tenantId` en la ruta (ADR-0012). Actualiza (upsert) la configuración OIDC/JWT del tenant. `404` si el tenant no existe; `400` con body inválido; `400` si `jwksUri` no supera la validación de ADR-0015 (en cuyo caso la configuración anterior queda intacta); `403` si la credencial no es SERVICE (p. ej. STANDARD+JWT o JWT puro); `200` con el DTO actualizado. Registra auditoría `TENANT_IDENTITY_PROVIDER_UPDATED`.

Request:
```json
{
  "issuer": "https://idp.acme.com/v2",
  "jwksUri": "https://idp.acme.com/v2/.well-known/jwks.json",
  "audience": "https://api.acme.com",
  "allowedAlgorithms": ["RS256"],
  "clockSkewSeconds": 120
}
```

`allowedAlgorithms` y `clockSkewSeconds` opcionales con defaults (`RS256` / `60`).

### PUT `/api/v1/tenants/status` — Actualizar estado del tenant (implementado)

Solo acepta credenciales SERVICE; el tenant operado es el del principal autenticado (ADR-0012). Cambia el estado de un tenant. Valida transiciones permitidas (ADR-0009). `404` si el tenant no existe; `400` con body inválido; `403` si la credencial no es SERVICE; `409` si la transición no es válida; `200` con el DTO de estado actualizado.

**Transiciones válidas:**

| Desde | Hacia |
|---|---|
| `PENDING_PROVISIONING` | `CANCELLED`, `SUSPENDED` |
| `ACTIVE` | `CANCELLED`, `SUSPENDED` |
| `SUSPENDED` | `ACTIVE` (reinstate), `CANCELLED` |
| `CANCELLED` | *(ninguna — terminal)* |

**Efectos por operación:**

| Operación | Suscripción | API Keys | Miembros |
|---|---|---|---|
| `CANCEL` | `CANCELLED` + `cancelled_at` | Revocadas | Desactivados |
| `SUSPEND` | `PAST_DUE` | Revocadas | Desactivados |
| `REINSTATE` | `ACTIVE` | No reactivadas (crear nuevas) | No reactivados |

Request:
```json
{
  "status": "CANCELLED",
  "reason": "business_closed"
}
```

`reason` opcional. Para `REINSTATE` se ignora.

Response `200 OK`:
```json
{
  "id": "...",
  "name": "Acme Inc",
  "previousStatus": "ACTIVE",
  "currentStatus": "CANCELLED",
  "suspendedAt": null,
  "suspendedReason": null
}
```

Auditoría: `TENANT_CANCELLED`, `TENANT_SUSPENDED`, `TENANT_REINSTATED`.

### Documentos (scope del tenant) — implementado

Los endpoints de documentos operan sobre el schema del tenant resuelto desde el principal autenticado (JWT o API key SERVICE). Los endpoints aceptan `multipart/form-data` con el archivo binario. Checksum SHA-256 y sizeBytes se calculan server-side desde los bytes reales del archivo (el cliente no los envía). El contenido binario se sube a Backblaze B2 (compatible S3) via `DocumentStorageService`: el checksum se calcula en streaming y el upload ocurre fuera de la transacción de BD (ADR-0010).

Validación de upload (`UploadPolicy`, config `multivault.upload.*`): archivo vacío o ausente → `400`; tamaño > `multivault.upload.max-size-bytes` (default 100 MB) → `413`; MIME fuera de `multivault.upload.allowed-mime-types` (lista separada por comas vía env `UPLOAD_ALLOWED_MIME_TYPES`; vacía = permitir todo) → `415`. Request multipart malformado o part `file` faltante → `400`. Superar la cuota de almacenamiento del plan (`tenant_usage.storage_bytes_used + size_bytes > plan.max_storage_bytes`) → `409` (ADR-0013). Fallos de almacenamiento → `500`.

El actor (`owner_user_id` del documento y `created_by` de cada versión) se resuelve en `AuditContextResolver`, en el boundary de la API: con JWT → `memberId` del principal (el `JwtAuthenticationFilter` ya materializó el miembro con `upsert` antes de que el controller resuelva argumentos, así que siempre existe); con API key `SERVICE` → el form param `ownerSubject` **obligatorio** (400 si falta), que es el claim `sub` del IdP del tenant y se resuelve con `TenantMemberService.upsert`, creando el `tenant_member` si aún no existe (ADR-0017). Un `ownerSubject` se resuelve siempre dentro del namespace del tenant del caller, así que nunca puede apuntar a un miembro de otro tenant. `ownerEmail` es opcional y solo se aplica al crear el miembro. Si el miembro resuelto está `is_active = false` → `400` (`MiembroInvalidoException`). Al crear el documento, el trigger DB `trg_document_owner_permission` crea automáticamente la fila OWNER en `document_permission`. Las escrituras registran auditoría en `public.audit_log` (patrón ADR-0003): `DOCUMENT_CREATED` (recurso `document`) y `DOCUMENT_VERSION_UPLOADED` (recurso `document_version`), con `actor_type`/`api_key_id` según el principal, IP y User-Agent del request, y metadata con nombre y `version_number`. Las lecturas no se auditan.

#### POST `/api/v1/documents` — Crear documento (implementado)

Crea el documento (`status = ACTIVE`) + su versión v1 + repunta `current_version_id`. Sube el archivo a B2. `201 Created`; `400` con archivo vacío, part `file` faltante, `name` > 500 chars, `ownerSubject`/`ownerEmail` de más de 255 chars, falta de `ownerSubject` con key SERVICE, o miembro inactivo; `409` si supera la cuota de almacenamiento del plan; `413` si excede `multivault.upload.max-size-bytes`; `415` si el MIME no está en la allowlist.

Request (`multipart/form-data`):
| Part | Tipo | Requerido | Descripción |
|---|---|---|---|
| `file` | MultipartFile | Sí | Archivo binario |
| `name` | String | No | Nombre del documento (default: nombre original del archivo) |
| `mimeType` | String | No | MIME type (default: content-type del archivo) |
| `folderId` | UUID | No | ID de la carpeta padre |
| `ownerSubject` | String | Con SERVICE key | Claim `sub` del IdP del tenant que identifica al owner |
| `ownerEmail` | String | No | Email del owner; solo se aplica al crear el miembro |

Response `201 Created`:
```json
{
  "id": "...",
  "name": "Contract.pdf",
  "status": "ACTIVE",
  "currentVersion": {
    "id": "...",
    "versionNumber": 1,
    "name": "Contract.pdf",
    "storageKey": "mv_acme/aaa.../1/<checksum>",
    "mimeType": "application/pdf",
    "sizeBytes": 2048,
    "checksum": "<sha256 server-side>",
    "createdBy": "...",
    "createdAt": "2026-08-12T17:49:16.120537Z"
  }
}
```

#### POST `/api/v1/documents/{documentId}/versions` — Subir nueva versión (implementado)

Crea una versión inmutable con `version_number = max + 1` y repunta `current_version_id`. Sube el archivo a B2. `404` si el documento no existe o está borrado (soft delete). `201 Created` con el DTO de la versión. `400` con archivo vacío o `name` > 500 chars; `409` si supera la cuota de almacenamiento del plan; `413` si excede el tamaño máximo; `415` si el MIME no está en la allowlist. `ownerSubject`/`ownerEmail` con las mismas reglas y errores que en `POST /api/v1/documents` (ver la sección de resolución del actor).

Request (`multipart/form-data`):
| Part | Tipo | Requerido | Descripción |
|---|---|---|---|
| `file` | MultipartFile | Sí | Archivo binario |
| `name` | String | No | Nombre de la versión (default: nombre original del archivo) |
| `mimeType` | String | No | MIME type (default: content-type del archivo) |
| `ownerSubject` | String | Con SERVICE key | Claim `sub` del IdP del tenant que identifica al actor |
| `ownerEmail` | String | No | Email del actor; solo se aplica al crear el miembro |

#### GET `/api/v1/documents/{documentId}` — Obtener documento (implementado)

Devuelve el documento con su versión actual. `404` si no existe o pertenece a otro tenant (el aislamiento lo da el routing por schema del request). `200` con la misma estructura de `POST /api/v1/documents`.

### Endpoints de gestión de API keys (implementado)

El tenant del caller se extrae de `CurrentTenant.tenantId()` (patrón ADR-0012); no hay `tenantId` en el path (IDOR cerrado por construcción). Acepta tanto la key raíz SERVICE con `api_keys:*` como un humano con `STANDARD` + JWT que tenga el scope equivalente.

#### POST `/api/v1/api-keys` — Emitir nueva API key

Scope `api_keys:manage`. Crea y devuelve una API key nueva; la key raw se devuelve **una única vez** en el campo `key`.

Request:
```json
{ "name": "Docs Writer", "keyType": "STANDARD", "scopes": ["documents:write"], "expiresAt": "2027-01-01T00:00:00Z" }
```
`expiresAt` opcional (null = sin expiración). `scopes` debe ser subconjunto de `Scopes.all()`; `*` rechazado con `400`. Solo puede haber una key activa con `api_keys:manage` por tenant (409 con mensaje de lockout si ya existe).

Response `201 Created`:
```json
{ "id": "...", "name": "Docs Writer", "keyPrefix": "mv_live_a1b2", "keyType": "STANDARD", "scopes": ["documents:write"], "createdAt": "...", "expiresAt": "2027-01-01T00:00:00Z", "revokedAt": null, "key": "mv_live_..." }
```

`400` si scopes vacíos, contienen `*` o no están en el catálogo; `400` si `expiresAt` está en el pasado; `409` si ya existe una key activa con `api_keys:manage`.

#### GET `/api/v1/api-keys` — Listar API keys del tenant

Scope `api_keys:read`. Parámetro opcional `includeRevoked=false`. Devuelve todas las keys del tenant del caller. El campo `keyHash` nunca aparece en la respuesta.

Response `200 OK`:
```json
[{ "id": "...", "name": "Docs Writer", "keyPrefix": "mv_live_a1b2", "keyType": "STANDARD", "scopes": ["documents:write"], "createdAt": "...", "lastUsedAt": "...", "expiresAt": "2027-01-01T00:00:00Z", "revokedAt": null }]
```

#### DELETE `/api/v1/api-keys/{id}` — Revocar API key

Scope `api_keys:manage`. Idempotente: si la key ya está revocada devuelve `204` sin error. `404` tanto si la key no existe como si pertenece a otro tenant (no se confirma existencia ajena). `409` si es la única key activa con `api_keys:manage` (protección anti-lockout). Al revocar, invalida la entrada de caché y publica el evento `API_KEY_REVOKED` en auditoría.

Rate limit: 20 emisiones y revocaciones por hora (`api-keys-manage`), scope `API_KEY + TENANT`.

## Información encontrada

Existen controladores REST (`TenantController` en `/api/v1/tenants`) sobre Servlet (`spring-boot-starter-webmvc`).

### Posibles endpoints inferidos del schema

#### Tenant Management
| Método | Path | Descripción |
|---|---|---|
| POST | `/api/v1/tenants` | ✅ Crear nuevo tenant (`202` + aprovisionamiento asíncrono, ADR-0016) |
| PUT | `/api/v1/tenants/identity-provider` | ✅ Actualizar identity provider (solo SERVICE, ADR-0012) |
| PUT | `/api/v1/tenants/status` | ✅ Actualizar estado (cancel/suspend/reinstate; solo SERVICE, ADR-0012) |
| GET | `/api/v1/tenants/{id}` | Obtener tenant |
| GET | `/api/v1/tenants` | Listar tenants |
| PATCH | `/api/v1/tenants/{id}` | Actualizar tenant |
| DELETE | `/api/v1/tenants/{id}` | Eliminar tenant |

#### Planes
| Método | Path | Descripción |
|---|---|---|
| GET | `/api/v1/plans` | ✅ Listar planes activos disponibles y sus características |

#### Autenticación / API keys
| Método | Path | Descripción |
|---|---|---|
| POST | `/api/v1/auth/login` | Login de platform_user |
| POST | `/api/v1/api-keys` | ✅ Emitir API key (scope `api_keys:manage`) |
| GET | `/api/v1/api-keys` | ✅ Listar API keys del tenant (scope `api_keys:read`) |
| DELETE | `/api/v1/api-keys/{id}` | ✅ Revocar API key (scope `api_keys:manage`) |


#### Documentos (scope del tenant)
| Método | Path | Descripción |
|---|---|---|
| POST | `/api/v1/documents` | ✅ Crear documento |
| GET | `/api/v1/documents/{id}` | ✅ Obtener documento |
| GET | `/api/v1/documents` | Listar documentos |
| PATCH | `/api/v1/documents/{id}` | Actualizar documento |
| DELETE | `/api/v1/documents/{id}` | Eliminar documento (soft delete) |
| POST | `/api/v1/documents/{id}/versions` | ✅ Subir nueva versión |
| GET | `/api/v1/documents/{id}/versions` | Listar versiones |
| GET | `/api/v1/documents/{id}/versions/{versionId}` | Descargar versión (pendiente de endpoint de descarga) |

#### Carpetas (scope del tenant)
| Método | Path | Descripción |
|---|---|---|
| POST | `/api/v1/folders` | Crear carpeta |
| GET | `/api/v1/folders/{id}` | Obtener carpeta |
| GET | `/api/v1/folders` | Listar carpetas |
| PATCH | `/api/v1/folders/{id}` | Mover/renombrar carpeta |
| DELETE | `/api/v1/folders/{id}` | Eliminar carpeta (soft delete) |

#### Permisos (scope del tenant)
| Método | Path | Descripción |
|---|---|---|
| POST | `/api/v1/documents/{id}/permissions` | Conceder permiso |
| GET | `/api/v1/documents/{id}/permissions` | Listar permisos |
| PATCH | `/api/v1/documents/{id}/permissions/{userId}` | Cambiar nivel de permiso |
| DELETE | `/api/v1/documents/{id}/permissions/{userId}` | Revocar permiso |

## Pendientes

- [ ] Definir convención de versionado de API (`/api/v1/...`)
- [ ] Implementar el resto de controladores REST
- [ ] Definir formato de respuesta estándar (envoltura, códigos de error) — POST /tenants ya usa estructura anidada por recurso
- [ ] Documentar con OpenAPI/Swagger
- [x] Implementar validación de parámetros y cuerpos de request (`@Valid` en DTOs; uploads con `UploadPolicy`: 400/413/415)

## Preguntas abiertas

- ¿Se usará Spring REST Docs o SpringDoc OpenAPI para generar documentación?
- ¿Formato de respuesta: envoltura estándar (`{ data, error, meta }`) o respuestas planas?
- ¿Paginación: page/limit, cursor-based o ambas?
