# MultiVault

[![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot 4.1](https://img.shields.io/badge/Spring_Boot-4.1.0-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

Multi-tenant document management system with physical data isolation, federated multi-issuer JWT authentication, scoped API keys, plan-based quotas, and S3-compatible object storage.

---

## Overview

MultiVault is a SaaS-ready document management backend that provides **complete data isolation** between tenants using PostgreSQL schema-per-tenant architecture. Each tenant operates within its own database schema, authenticates through its own OIDC Identity Provider, and stores documents in isolated object storage paths.

The system is built with a strong emphasis on security (WORM audit logs, hashed scoped API keys, multi-issuer JWT validation, anti-SSRF `jwks_uri` policy, onboarding abuse controls), scalability (Redis caching, rate limiting, idempotency, asynchronous schema provisioning, streaming uploads), and clean architecture (event-driven auditing, MapStruct DTO mapping, well-defined transactional boundaries).

MultiVault has no end-user accounts of its own: the tenant's root of trust is a scoped bootstrap API key, and human identity is federated from the tenant's own OIDC Identity Provider ([ADR-0018](docs/06-Decisiones/ADR-0018.md)).

## Architecture

```
                          ┌──────────────────────┐
                          │      HTTP Client     │
                          └──────────┬───────────┘
                                     │
                     ┌───────────────▼────────────────┐
                     │  IP RateLimit + Idempotency    │
                     └───────────────┬────────────────┘
                                     │
                          ┌──────────▼───────────┐
                          │    REST API (MVC)    │
                          │  /api/v1/tenants     │
                          │  /api/v1/plans       │
                          │  /api/v1/documents   │
                          │  /api/v1/api-keys    │
                          └──────────┬───────────┘
                                     │
          ┌──────────────────────────┼──────────────────────────┐
          │                          │                          │
┌─────────▼─────────┐   ┌───────────▼──────────┐   ┌───────────▼──────────┐
│  ApiKeyAuthFilter │   │ JwtAuthFilter        │   │ TenantCtxFilter      │
│  (X-API-Key /     │   │ (STANDARD key + JWT, │   │ (search_path)        │
│   Bearer mv_live_)│   │  multi-issuer JWKS)  │   │ + TenantRateLimit    │
└─────────┬─────────┘   └───────────┬──────────┘   └───────────┬──────────┘
          │                         │                          │
          └─────────────────────────┼──────────────────────────┘
                                    │
                          ┌─────────▼────────────┐
                          │    Service Layer     │
                          │ TenantService        │
                          │ DocumentService      │
                          │ ApiKeyService        │
                          │ AuditEventPublisher  │
                          └─────────┬────────────┘
                                    │
          ┌─────────────────────────┼──────────────────────────┐
          │                         │                          │
┌─────────▼────────────┐ ┌──────────▼────────────┐ ┌──────────▼──────────┐
│   PostgreSQL 16      │ │     Redis 7           │ │   Backblaze B2      │
│ ┌──────────────────┐ │ │  - apiKeys / jwks     │ │   (S3-compatible)   │
│ │  public schema   │ │ │  - rate limit buckets │ │  - Document content │
│ │  (shared)        │ │ │  - idempotency keys   │ │                     │
│ ├──────────────────┤ │ │  - provisioning stream│ │                     │
│ │ tenant schema    │ │ │    + DLQ              │ │                     │
│ │ (per-tenant)     │ │ └──────────┬────────────┘ └─────────────────────┘
│ └──────────────────┘ │            │
└──────────────────────┘   ┌────────▼────────────┐
                           │ Provisioning Worker │
                           │ + Reconciler        │
                           └─────────────────────┘
```

## Key Features

- **Schema-per-tenant isolation** — each tenant gets its own PostgreSQL schema with independent Flyway migrations
- **Federated multi-issuer JWT authentication** — per-tenant OIDC Identity Providers with JWKS caching, key-rotation retry (`kid` eviction + refetch), strict `kid` resolution, and an anti-SSRF `jwks_uri` policy enforced at provisioning and on every fetch (ADR-0014, ADR-0015)
- **Federated-pure identity model** — no end-user accounts or passwords managed by MultiVault; the tenant's root of trust is a scoped bootstrap credential and the person is the client's IdP concern (ADR-0018)
- **Dual API key system** — SERVICE keys (machine-to-machine) and STANDARD keys (require a JWT from the same tenant). The onboarding bootstrap key is a permanent SERVICE key scoped to `api_keys:read`, `api_keys:manage`, and `tenant:settings:write` — no wildcard, no direct document access (ADR-0019). Derived credentials are issued, listed, and revoked via `/api/v1/api-keys` with per-key expiration, unique active `api_keys:manage` protection, and Redis cache eviction on revocation
- **Scope-based authorization** — DB-enforced no-wildcard scopes, per-endpoint `@PreAuthorize` checks, and per-key scope catalogs (ADR-0011, ADR-0019)
- **Actor attribution by IdP subject** — SERVICE-originated writes identify the actor via the tenant IdP `sub` claim (`ownerSubject`), resolved within the caller's tenant namespace via `tenant_member` upsert; unproven identities never cross tenants and declared `email` is not blindly overwritten (ADR-0017)
- **Cross-tenant protection** — tenant-settings and API key endpoints derive the tenant from the authenticated principal instead of a URL path, closing IDOR vectors (ADR-0012)
- **Onboarding abuse controls** — Bucket4j rate limiting on Redis (3/hour per IP, 200/hour global circuit breaker, 300/min default; fail-CLOSED with local in-memory fallback), optional `Idempotency-Key`, and asynchronous schema provisioning via Redis Streams with retries, dead-letter queue, and reconciliation (ADR-0016)
- **Document versioning** — immutable version history with server-side SHA-256 checksums
- **WORM audit trail** — write-once-read-many audit log with event-driven persistence (AFTER_COMMIT)
- **S3-compatible storage** — Backblaze B2 integration with streaming uploads and constant memory usage
- **Tenant lifecycle management** — cancel, suspend, and reinstate with cascading effects on subscriptions, keys, and members
- **Redis caching** — API key hashes (5 min TTL) and JWKS keys (10 min TTL) with Jackson 3 serialization
- **Plans catalog** — public `GET /api/v1/plans` exposes active plans. FREE, PRO, BUSINESS, ENTERPRISE tiers; `max_storage_bytes`, `max_users` and `max_requests_per_minute` are enforced per tenant (`409` on storage/user quota, `429` on rate limit; ADR-0013, ADR-0020)
- **Soft deletes** — documents and folders use logical deletion with `deleted_at` timestamps
- **Trusted client IP resolution** — `X-Forwarded-For` is honored only from configured trusted proxy CIDRs, shared by audit logging and rate limiting

## Tech Stack

| Layer | Technology |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.1.0 |
| ORM | Spring Data JPA / Hibernate |
| Database | PostgreSQL 16 |
| Cache / Queue | Redis 7 (Spring Cache + Lettuce, Redis Streams) |
| Rate Limiting | Bucket4j (Redis + in-memory fallback), Micrometer |
| Object Storage | Backblaze B2 (S3-compatible) |
| Migrations | Flyway (public schema + programmatic per-tenant) |
| Authentication | Spring Security, JJWT 0.13.0, hashed API keys |
| DTO Mapping | MapStruct 1.6.3 |
| Utilities | Lombok |
| Build | Maven 3.9+ (Maven Wrapper included) |
| Testing | JUnit 5, Mockito, AssertJ, Testcontainers |
| AWS SDK | AWS SDK for S3 v2.31.25 |

## Project Structure

```
src/main/java/dev/achiri/multivault/
├── MultivaultApplication.java
│
├── apikey/                          # API key management
│   ├── model/                       # ApiKey entity, ApiKeyType enum
│   ├── repository/                  # ApiKeyRepository
│   ├── controller/                  # ApiKeyController (/api/v1/api-keys)
│   ├── dto/                         # CreateApiKeyRequest, ApiKeyResponse, ...
│   ├── mapper/                      # ApiKeyMapper (MapStruct)
│   └── service/                     # ApiKeyService, ApiKeyHasher, ApiKeyScopeValidator, ApiKeyUsageRecorder
│
├── audit/                           # WORM audit trail
│   ├── model/                       # AuditLog entity, ActorType enum
│   ├── repository/                  # AuditLogRepository
│   └── event/                       # AuditEvent, publisher, listener, context, resolver
│
├── common/                          # Cross-cutting concerns
│   ├── exception/                   # GlobalExceptionHandler + custom exceptions
│   ├── response/                    # ErrorResponse DTO
│   └── util/                        # SlugUtils
│
├── document/                        # Document management (per-tenant scope)
│   ├── model/                       # Document, DocumentVersion, DocumentStatus
│   ├── repository/                  # DocumentRepository, DocumentVersionRepository
│   ├── controller/                  # DocumentController
│   ├── service/                     # DocumentService, UploadPolicy, DocumentHashUtil
│   ├── dto/                         # Request/Response records
│   ├── mapper/                      # DocumentMapper (MapStruct)
│   └── config/                      # UploadConfig, UploadProperties
│
├── plan/                            # Subscription plans
│   ├── model/                       # Plan entity, PlanCode enum
│   ├── repository/                  # PlanRepository
│   ├── controller/                  # PlanController (GET /api/v1/plans)
│   └── dto/                         # PlanResponse
│
├── subscription/                    # Tenant subscriptions
│   ├── model/                       # Subscription entity, SubscriptionStatus enum
│   ├── repository/                  # SubscriptionRepository
│   └── mapper/                      # SubscriptionMapper
│
├── tenant/                          # Tenant management
│   ├── model/                       # Tenant, TenantIdentityProvider, TenantMember, TenantUsage
│   ├── repository/                  # TenantRepository, TenantMemberRepository, etc.
│   ├── controller/                  # TenantController
│   ├── service/                     # TenantService, TenantLifecycleService, TenantMemberService
│   ├── usage/                       # StorageQuotaService
│   ├── provisioning/                # Onboarding, async jobs, worker, reconciler, failure handling
│   ├── dto/                         # Request/Response records
│   └── mapper/                      # TenantMapper, TenantMemberMapper, etc.
│
└── infrastructure/                  # Framework configuration
    ├── async/                       # AsyncConfig, ProvisioningWorker, ProvisioningProperties, Redis job queue
    ├── cache/                       # RedisCacheConfig
    ├── idempotency/                 # Idempotency filter, Redis store, body fingerprinting, config
    ├── ratelimit/                   # Bucket4j rules/config, Redis + local limiters, fail-mode, filters
    ├── web/                         # WebMvcConfig, AuditContextArgumentResolver, ClientIpResolver, trusted proxies
    ├── persistence/                 # JPA base entities, auditing, multi-tenant routing
    │   ├── base/                    # BaseEntity, DateAudit, SoftDeletable
    │   ├── auditing/                # AuditorAwareImpl
    │   ├── config/                  # JpaConfig, TenantSchemaFilterProvider
    │   └── tenant/                  # TenantContext, TenantContextFilter, schema provisioner
    │       ├── context/             # ThreadLocal holder + filter
    │       └── hibernate/           # Multi-tenant connection provider + identifier resolver
    ├── security/                    # Authentication infrastructure
    │   ├── config/                  # SecurityConfig, SecurityFilterRegistrationConfig, JwtProperties
    │   ├── apikey/                  # ApiKeyAuthenticationFilter, ApiKeyAuthenticator, ApiKeyCacheEvictor
    │   ├── jwt/                     # JwtAuthenticationFilter, MultiIssuerJwtDecoder, JwksProvider, JwksUriPolicy
    │   ├── codec/                   # JJWT <-> Jackson 3 serializers
    │   └── handler/                 # RestAuthenticationEntryPoint
    └── storage/                     # Object storage abstraction
        ├── DocumentStorageService   # Interface
        └── backblaze/               # BackblazeB2 implementation (S3Client, S3Presigner)
```

## Prerequisites

- **Java 21** or later
- **Docker** (required for Testcontainers during tests, and for PostgreSQL/Redis in development)
- **Maven 3.9+** (or use the included Maven Wrapper `./mvnw`)

## Getting Started

1. **Clone the repository**

   ```bash
   git clone https://github.com/achiridev/multivault.git
   cd multivault
   ```

2. **Start infrastructure** (PostgreSQL + Redis)

   ```bash
   docker run -d --name multivault-pg -e POSTGRES_DB=multivault -e POSTGRES_PASSWORD=postgres -p 5432:5432 postgres:16-alpine
   docker run -d --name multivault-redis -p 6379:6379 redis:7-alpine
   ```

3. **Configure environment variables** (or use `application-local.yml`)

   ```bash
   export DB_URL=jdbc:postgresql://localhost:5432/multivault
   export DB_USERNAME=postgres
   export DB_PASSWORD=postgres
   export JWT_SECRET=your-256-bit-secret-key-here
   export RATE_LIMIT_KEY_SALT=your-random-rate-limit-salt
   ```

4. **Run the application**

   ```bash
   ./mvnw spring-boot:run
   ```

   The API starts on `http://localhost:8080`.

5. **Run tests**

   ```bash
   ./mvnw test
   ```

   Tests use Testcontainers to spin up real PostgreSQL 16 and Redis 7 instances. Docker must be running.

## Configuration

### Environment Variables

| Variable | Default | Description |
|---|---|---|
| `DB_URL` | — | PostgreSQL JDBC URL (required) |
| `DB_USERNAME` | — | Database username (required) |
| `DB_PASSWORD` | — | Database password (required) |
| `REDIS_HOST` | `localhost` | Redis host |
| `REDIS_PORT` | `6379` | Redis port |
| `PORT` | `8080` | HTTP server port |
| `JWT_SECRET` | — | HMAC secret configured for the JWT service (required at startup) |
| `JWT_EXPIRATION` | `3600000` | JWT expiration in milliseconds |
| `B2_ENABLED` | `false` | Enable Backblaze B2 storage |
| `B2_ENDPOINT` | — | B2 S3-compatible endpoint URL |
| `B2_REGION` | — | B2 region |
| `B2_ACCESS_KEY` | — | B2 application key ID |
| `B2_SECRET_KEY` | — | B2 application key |
| `B2_BUCKET` | — | B2 bucket name |
| `UPLOAD_MAX_FILE_SIZE` | `100MB` | Servlet multipart per-file limit |
| `UPLOAD_MAX_REQUEST_SIZE` | `105MB` | Servlet multipart request limit |
| `UPLOAD_MAX_SIZE_BYTES` | `104857600` | Max upload size enforced by `UploadPolicy` |
| `UPLOAD_ALLOWED_MIME_TYPES` | PDF, TXT, CSV, images, JSON, ZIP, Office formats | Comma-separated allowlist (empty = allow all) |
| `RATE_LIMIT_KEY_SALT` | — | **Required** in production. HMAC salt for rate limit keys (see ADR-0016) |
| `RATELIMIT_ENABLED` | `true` | Enable rate limiting |
| `RATELIMIT_FAIL_MODE` | `CLOSED` | `CLOSED` degrades to a per-instance in-memory limit; `OPEN` disables limiting while Redis is down |
| `RATELIMIT_KEY_PREFIX` | `mv:rl:` | Prefix for rate limit Redis keys |
| `RL_TRUSTED_PROXIES` | — | Comma-separated CIDRs allowed to set `X-Forwarded-For` (empty = trust nothing) |
| `IDEMPOTENCY_ENABLED` | `true` | Enable `Idempotency-Key` on tenant onboarding |
| `IDEMPOTENCY_KEY_PREFIX` | `mv:idem:` | Prefix for idempotency Redis keys |
| `IDEMPOTENCY_IN_PROGRESS_TTL` | `PT10M` | Claim TTL while an idempotent request is running |
| `IDEMPOTENCY_COMPLETED_TTL` | `PT24H` | Retention of a completed idempotent response |
| `IDEMPOTENCY_MAX_BODY_BYTES` | `16384` | Max request body fingerprintable for idempotency |
| `PROVISIONING_ASYNC_ENABLED` | `true` | Provision tenant schemas asynchronously via Redis Streams (ADR-0016) |
| `PROVISIONING_STREAM_KEY` | `mv:provisioning:jobs` | Redis Stream key for provisioning jobs |
| `PROVISIONING_DLQ_KEY` | `mv:provisioning:jobs:dlq` | Redis Stream key for dead-lettered jobs |
| `PROVISIONING_CONSUMER_GROUP` | `mv-provisioners` | Redis Streams consumer group |
| `PROVISIONING_CONSUMER_NAME` | `worker` | Consumer name within the group |
| `PROVISIONING_MAX_ATTEMPTS` | `3` | Provisioning attempts before the tenant is suspended |
| `PROVISIONING_VISIBILITY_TIMEOUT` | `PT2M` | Pending-message timeout before another worker claims the job |
| `PROVISIONING_RECONCILE_INTERVAL` | `PT2M` | Interval for re-enqueueing stale `PENDING_PROVISIONING` tenants |
| `PROVISIONING_STALE_AFTER` | `PT10M` | Time a tenant may stay `PENDING_PROVISIONING` before the reconciler re-enqueues it |
| `PROVISIONING_MAX_STREAM_LENGTH` | `10000` | Approximate `MAXLEN` of the provisioning stream |
| `JWKS_ALLOW_HTTP` | `false` | Allow plain `http://` JWKS URIs (development/on-prem escape hatch) |
| `JWKS_ALLOW_PRIVATE_HOSTS` | `false` | Allow private/loopback JWKS hosts (on-prem IdPs; ADR-0018) |
| `JWKS_ALLOWED_PORTS` | `443` | Allowed JWKS ports (`*` allows any) |
| `JWKS_ALLOWED_HOSTS` | — | Comma-separated JWKS host allowlist (empty = no allowlist) |
| `JWKS_VERIFY_REACHABILITY` | `true` | Probe JWKS reachability and RSA key presence during provisioning |
| `JWKS_PROBE_TIMEOUT_MILLIS` | `5000` | JWKS probe timeout |
| `JWKS_MAX_BODY_BYTES` | `262144` | Maximum JWKS response size |

> **`RATE_LIMIT_KEY_SALT` must be set in production.** The application fails to start without it
> when rate limiting is enabled. It is also the HMAC salt that keeps raw IPs out of Redis.
> Never hardcode it (see `AGENTS.md`).

### Profiles

| Profile | Description |
|---|---|
| `local` | Development with local PostgreSQL, Redis, and B2 credentials |
| `test` | Integration tests with Testcontainers (B2 disabled) |

## API Endpoints

All endpoints are prefixed with `/api/v1`. Only `POST /tenants` and `GET /plans` are public; all others require authentication.

### Tenant Management

| Method | Endpoint | Description | Auth / Scope |
|---|---|---|---|
| `POST` | `/tenants` | Create tenant (async onboarding, `202 Accepted`) | Public |
| `PUT` | `/tenants/identity-provider` | Update OIDC/JWT config (validates `jwksUri`) | SERVICE + `tenant:settings:write` |
| `PUT` | `/tenants/status` | Cancel, suspend, or reinstate | SERVICE + `tenant:settings:write` |

`POST /tenants` requires an existing active `planCode` (`FREE`, `PRO`, `BUSINESS`, `ENTERPRISE`). It returns `202 Accepted` with the tenant in `PENDING_PROVISIONING`; the schema is created and activated asynchronously by a Redis Streams worker. Authenticated calls to a tenant that is not `ACTIVE` receive `409 Conflict` with `Retry-After: 2` (polling signal). Invalid `identityProvider.jwksUri` (non-HTTPS, private/loopback/cloud-metadata IP, non-allowed port, unreachable, or without a usable RSA key) returns `400` before any writes (ADR-0015).

### Plans

| Method | Endpoint | Description | Auth |
|---|---|---|---|
| `GET` | `/plans` | List active plans with pricing, storage, user, and rate limits | Public |

### Documents (per-tenant scope)

| Method | Endpoint | Description | Auth / Scope |
|---|---|---|---|
| `POST` | `/documents` | Upload document with first version | `documents:write` |
| `POST` | `/documents/{documentId}/versions` | Upload new immutable version | `documents:write` |
| `GET` | `/documents/{documentId}` | Get document with current version | `documents:read` |

Document upload responses:

| Status | Meaning |
|---|---|
| `201` | Created (document/version) |
| `400` | Empty/missing file, invalid body, invalid actor, or missing `ownerSubject` with SERVICE key |
| `404` | Document not found or soft-deleted (versions endpoint) |
| `409` | Tenant not `ACTIVE`, plan storage quota exceeded (`max_storage_bytes`), or plan active-user limit reached (`max_users`) |
| `413` | File exceeds `UPLOAD_MAX_SIZE_BYTES` (per-file limit) |
| `415` | MIME type not in `UPLOAD_ALLOWED_MIME_TYPES` allowlist |

With a SERVICE key, `ownerSubject` (the tenant IdP `sub` claim) is required and optional `ownerEmail` is applied only when creating the member; the member is resolved/upserted inside the caller's tenant namespace (ADR-0017). With JWT, the actor is the authenticated `tenant_member`.

### API Keys (per-tenant scope)

| Method | Endpoint | Description | Scope |
|---|---|---|---|
| `POST` | `/api-keys` | Issue a new key (raw key returned once) | `api_keys:manage` |
| `GET` | `/api-keys` | List tenant keys (`includeRevoked=false` by default) | `api_keys:read` |
| `DELETE` | `/api-keys/{id}` | Revoke a key (idempotent, `204`) | `api_keys:manage` |

- `POST /api-keys` accepts `name`, `keyType` (`SERVICE` or `STANDARD`), `scopes` (non-empty subset of the scope catalog; wildcard `*` is rejected with `400`), and optional `expiresAt`.
- Only one active key with `api_keys:manage` may exist per tenant (`409` on issue or revoke to prevent lockout).
- Key creation/revocation is rate limited to 20/hour per API key and tenant.
- `404` is returned for unknown or cross-tenant key IDs; revocation evicts the Redis cache immediately and emits `API_KEY_REVOKED` audit events.

### Authentication

API keys are passed via `Authorization: Bearer mv_live_...` or `X-API-Key`.

- **SERVICE keys** authenticate alone (machine-to-machine) and authorize via their scopes.
- **STANDARD keys** require a valid JWT from the same tenant. A JWT never authenticates alone (ADR-0011); the key travels in `X-API-Key` and the JWT in `Authorization: Bearer`.
- The onboarding bootstrap key is a permanent SERVICE key with scopes `api_keys:read`, `api_keys:manage`, `tenant:settings:write` — no wildcard and no document permissions (ADR-0019). Emit derived document keys through `POST /api-keys`.
- JWT validation resolves the tenant's `tenant_identity_provider` by `iss`, validates `alg`, fetches JWKS (`kid` must match; single-key fallback only when no `kid`), retries once after evicting cached JWKS on unknown-key/signature failure, and enforces `aud` + expiry with clock skew.
- Tenant-settings and API-key endpoints derive the tenant from the authenticated principal (no `tenantId` in the URL), closing cross-tenant IDOR vectors (ADR-0012).

Scope catalog:

| Scope | Grants |
|---|---|
| `documents:read` | `GET /documents/{id}` |
| `documents:write` | Create documents and upload versions |
| `tenant:settings:write` | Update identity provider and tenant status (SERVICE credentials only) |
| `api_keys:read` | List API keys |
| `api_keys:manage` | Issue and revoke API keys |

### Rate Limiting (ADR-0016)

All `/api/**` traffic is subject to rate limiting. Rules are configured under `multivault.ratelimit.rules`; defaults:

| Rule | Pattern | Scope | Limit |
|---|---|---|---|
| `onboarding` | `POST /api/v1/tenants` | IP | 3 / hour |
| `onboarding-global` | `POST /api/v1/tenants` | Global | 200 / hour |
| `api-keys-manage` | `POST /api/v1/api-keys`, `DELETE /api/v1/api-keys/*` | API key + tenant | 20 / hour |
| `api-default` | `/api/**` | IP | 300 / minute |
| `plan-requests` | authenticated tenant requests | Tenant | `plan.max_requests_per_minute` per minute (ADR-0020) |

The global rule is an application-wide circuit breaker: rotating IPs cannot create more than 200 tenants per hour. Key material is HMAC-SHA256-hashed with `RATE_LIMIT_KEY_SALT` before hitting Redis; buckets expire automatically.

`POST /api/v1/tenants` intentionally overlaps all three rules: a passing request consumes one token from `onboarding`, one from `onboarding-global` and one from `api-default`. Evaluation follows declaration order and is fail-fast, so a rejection stops the request without consuming later rules, while tokens from earlier rules remain consumed. Tuning `api-default` therefore also affects onboarding.

Every response subject to rate limiting carries IETF headers:

```
RateLimit-Limit: 3
RateLimit-Remaining: 2
RateLimit-Reset: 1200
```

`RateLimit-Reset` is relative (delta-seconds until the full quota is restored), not an epoch timestamp. With multiple matching rules, the headers describe the most restrictive one (lowest `remaining / limit`, tie broken by higher `reset`). Only when the limit is exceeded does the request return `429` with an `ErrorResponse` JSON body, the same `RateLimit-*` headers and `Retry-After`:

```
Retry-After: 1200
```

`Retry-After` is the time until the next token is available, while `RateLimit-Reset` is the time until the bucket is fully restored.

If Redis is unavailable, `fail-mode: CLOSED` falls back to a per-instance in-memory bucket so traffic is never left unlimited. `fail-mode: OPEN` lets traffic through while Redis is down. `RATELIMIT_ENABLED=false` is a kill switch that disables all rate-limit filters.

### Idempotency-Key (ADR-0016)

Optional `Idempotency-Key` header on `POST /api/v1/tenants` (UUID, max 64 chars). Redis stores a fingerprint of method + path + SHA-256(body).

| Situation | Response |
|---|---|
| New key | Request is processed; a `2xx` response is stored for 24 hours |
| Same key + same body | Stored response replayed with `Idempotency-Replayed: true` |
| Same key + different body | `422` |
| Same key still in progress | `409` with `Retry-After: 2` |
| Invalid key or body over 16 KiB | `400` / `413` |

Only `2xx` responses are stored; errors release the key. `schema_name` uniqueness remains the database-level guarantee against duplicates. `IDEMPOTENCY_ENABLED=false` disables the filter entirely.

### Create Tenant Example

```bash
curl -X POST http://localhost:8080/api/v1/tenants \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: 2b0c4a0e-6d1a-4f6f-9d5e-4f8b8c9d0e11" \
  -d '{
    "name": "Acme Inc",
    "planCode": "FREE",
    "admin": {
      "subject": "user_123",
      "email": "admin@acme.com",
      "displayName": "Jane Doe"
    },
    "identityProvider": {
      "issuer": "https://idp.acme.com",
      "jwksUri": "https://idp.acme.com/.well-known/jwks.json",
      "audience": "https://api.acme.com",
      "allowedAlgorithms": ["RS256"]
    }
  }'
```

The `202 Accepted` response includes the tenant (`PENDING_PROVISIONING`), subscription, admin, identity provider, and the initial SERVICE bootstrap key. The raw key is shown only once and has scopes `api_keys:read`, `api_keys:manage`, and `tenant:settings:write` (not `*`). Poll any authenticated endpoint until the tenant leaves `PENDING_PROVISIONING` (a `409` with `Retry-After: 2` means the schema is still being provisioned).

## Multi-Tenancy

MultiVault uses **schema-per-tenant** isolation: each tenant gets its own PostgreSQL schema with independent tables, triggers, and Flyway migration history.

```
PostgreSQL
├── public (shared)
│   ├── plan
│   ├── tenant
│   ├── subscription
│   ├── tenant_identity_provider
│   ├── api_key
│   ├── tenant_member
│   ├── tenant_usage
│   └── audit_log
│
├── mv_acme_inc (tenant A)
│   ├── folder
│   ├── document
│   ├── document_version
│   └── document_permission
│
└── mv_globex (tenant B)
    ├── folder
    ├── document
    ├── document_version
    └── document_permission
```

**How routing works:** On each request, `TenantContextFilter` extracts the tenant from the authenticated principal, resolves the schema name, and sets `SET search_path TO "<schema>"` on the JDBC connection. Queries automatically route to the correct tenant's data.

**Schema provisioning:** When a tenant is created (`POST /tenants`), the request persists the tenant as `PENDING_PROVISIONING` and enqueues a job in the Redis Stream `mv:provisioning:jobs`. A consumer-group worker creates the schema, runs Flyway migrations from `db/tenant/`, and activates the tenant in a multi-stage process with rollback on failure. Failed jobs are retried up to `PROVISIONING_MAX_ATTEMPTS`; exhausted jobs move to the dead-letter stream and the tenant is `SUSPENDED`. A reconciler periodically re-enqueues tenants stuck in `PENDING_PROVISIONING` beyond `PROVISIONING_STALE_AFTER`, so PostgreSQL (`tenant.status`) remains the source of truth even if Redis is flushed.

## Testing

The project includes **59 test classes** covering unit and integration tests:

- **Unit tests** — Pure logic with Mockito (entities, mappers, hashers, validators, policies, rate-limit rules, idempotency fingerprinting)
- **Integration tests** — Full HTTP-layer testing with `MockMvc` against real PostgreSQL 16 and Redis 7 via Testcontainers

### Test Coverage Areas

| Domain | Tests |
|---|---|
| Tenant provisioning & lifecycle | Schema creation, activation, cancel/suspend/reinstate, isolation, failure retries and reconciler |
| Onboarding abuse controls | Per-IP and global rate limiting, fail-closed fallback, idempotency replay/conflict/in-progress, disabled-switch behavior |
| Document flow | Upload, versioning, validation, checksums, storage keys, quotas, rollback, actor attribution |
| Authentication & authorization | Multi-issuer JWT (kid rotation, audience, algorithms), API key validation, scoped bootstrap and API key management/revocation, filter order and single registration |
| JWKS & SSRF protection | `jwks_uri` policy ranges/ports/schemes, provisioning rejection without writes, reachability probe, runtime refetch rejection |
| Audit | Event publishing, AFTER_COMMIT persistence, actor resolution, WORM model |
| Client IP | Trusted proxy resolver and CIDR handling |
| Infrastructure | Redis connectivity, idempotency store, Redis rate limiter, B2 storage service |

### Running Tests

```bash
./mvnw test
```

Requires Docker running (Testcontainers spins up PostgreSQL and Redis containers). If Docker cannot create bridge networks in the current environment (e.g., sandbox without `CAP_NET_ADMIN`), the test base class automatically falls back to host networking on ports `55432` and `56379`.

## Documentation

Full project documentation is available in the [`docs/`](docs/INDEX.md) directory:

- [Architecture & Stack](docs/01-Arquitectura/Arquitectura.md)
- [Multi-Tenancy Strategy](docs/01-Arquitectura/MultiTenant.md)
- [Authentication Model](docs/01-Arquitectura/Autenticacion.md)
- [Storage Strategy](docs/01-Arquitectura/Storage.md)
- [Redis & Caching](docs/01-Arquitectura/Redis.md)
- [Security Considerations](docs/01-Arquitectura/Seguridad.md)
- [API Reference](docs/02-Backend/API.md)
- [Database Schema](docs/02-Backend/BaseDatos.md)
- [Architecture Decision Records](docs/06-Decisiones/) — 19 ADRs documenting key technical and product decisions (including onboarding abuse controls ADR-0016, actor attribution ADR-0017, identity model ADR-0018, and scoped API key management ADR-0019)

## License

This project is licensed under the Apache License 2.0 — see the [LICENSE](LICENSE) file for details.
