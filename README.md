# TNM — Microservices System Design & Architecture

## 1. High-Level Architecture Overview

**TNM** is an Instagram-style social media platform engineered on a distributed microservices architecture. The client application (**React + TypeScript + Material UI**) communicates exclusively through a single **API Gateway (`Gateway-Service`)**, which handles authentication, rate limiting, and dynamic routing via **Eureka Service Discovery** and **Spring Cloud Config**.

To balance low read latency with write scalability, TNM uses a **Hybrid Feed Fan-Out** model backed by **PostgreSQL** (service-isolated relational persistence), **Redis** (in-memory feed timelines, engagement counters, and rate limits), and **Cloudinary** (off-server media storage and CDN delivery).

```text
                        ┌────────────────────────────────────┐
                        │   React + TypeScript + MUI Client  │
                        └─────────────────┬──────────────────┘
                                          │ HTTPS / REST
                                          ▼
┌───────────────────┐          ┌─────────────────────┐          ┌────────────────────┐
│  Config-Service   │◄────────►│   Gateway-Service   │◄────────►│  Eureka-Service    │
│ (Spring Config)   │          │ (Auth, Rate Limit)  │          │ (Service Registry) │
└───────────────────┘          └──────────┬──────────┘          └────────────────────┘
                                          │
          ┌───────────────────────────────┼───────────────────────────────┐
          ▼                               ▼                               ▼
┌───────────────────┐           ┌───────────────────┐           ┌───────────────────┐
│   Auth-Service    │           │   User-Service    │           │   Post-Service    │
│ & Registor-Service│           │ (Profiles/Graph)  │           │ (Media/Likes/Cmt) │
└─────────┬─────────┘           └─────────┬─────────┘           └─────────┬─────────┘
          │                               │                               │
          │                               │         ┌─────────────────────┤
          │                               │         ▼                     ▼
          │                               │ ┌───────────────────┐ ┌──────────────────┐
          │                               │ │   Feed-Service    │ │    Cloudinary    │
          │                               │ │ (Hybrid Timeline) │ │   (Media CDN)    │
          │                               │ └─────────┬─────────┘ └──────────────────┘
          ▼                               ▼           ▼
┌────────────────────────────────────────────────────────────────────────────────────┐
│                        Redis (Feed Cache, Counters, Rate Limits)                   │
├────────────────────────────────────────────────────────────────────────────────────┤
│                     PostgreSQL (Service-Isolated Schemas / Tables)                 │
└────────────────────────────────────────────────────────────────────────────────────┘
```

---

## 2. Microservices Inventory & Responsibilities

Each microservice is independently deployable, registers with **Eureka**, fetches environment profiles from **Config-Service**, and owns its own data store without cross-service database joins.

| Service | Default Port | Core Responsibility | Storage & Integrations |
| :--- | :--- | :--- | :--- |
| **Config-Service** | `8888` | Centralized configuration server (`Spring Cloud Config`) managing `dev`, `staging`, and `prod` properties. | Git / Local Config Repo |
| **Eureka-Service** | `8761` | Service registry and health heartbeat monitor for dynamic load-balanced routing (`lb://`). | In-memory Registry |
| **Gateway-Service** | `8080` | Single entry point, path routing, CORS, JWT signature verification, and Redis-backed rate limiting. | Redis (rate-limit buckets, blacklist) |
| **Auth-Service** | `8081` | Credential verification, password hashing (`BCrypt`), JWT access/refresh token lifecycle, and logout revocation. | `auth_db` (PostgreSQL), Redis |
| **Registor-Service** | `8082` | User registration orchestration, input validation, and coordinated provisioning across `Auth` and `User` services. | Coordinates `Auth` & `User` |
| **User-Service** | `8083` | User profiles, bios, avatar URLs, follow/unfollow graph, follower/following counts, and celebrity flags. | `user_db` (PostgreSQL), Redis |
| **Post-Service** | `8084` | Post creation/deletion, Cloudinary media metadata, likes, nested comments, and engagement counters. | `post_db` (PostgreSQL), Redis, Cloudinary |
| **Feed-Service** | `8085` | Home timeline assembly using hybrid push/pull fan-out, cursor pagination, and batch DTO hydration. | Redis (timelines), `Post` & `User` APIs |

---

## 3. Architectural Strategy: Hybrid Feed Fan-Out

Social media timelines encounter a classic read/write trade-off as user graphs grow:

1. **Fan-Out on Write (Push):** When a user creates a post, `Feed-Service` immediately pushes the `postId` into every follower's Redis sorted set (`feed:user:{followerId}`). Reads are $O(\log N)$ and ultra-fast, but high-follower accounts ("celebrities") cause massive write spikes.
2. **Fan-Out on Read (Pull):** When a user opens their feed, `Feed-Service` queries all followed users' recent posts on the fly. Writes are cheap, but reads become slow as follow counts grow.
3. **TNM Hybrid Strategy (Recommended):**
    * **Regular Accounts (`is_celebrity = false`):** Push `postId` asynchronously to followers' Redis feed caches on post creation.
    * **High-Follower Accounts (`is_celebrity = true`):** Skip write fan-out; fetch their recent posts at read time and merge them in-memory with the user's precomputed Redis timeline.

---

## 4. REST API Contracts

All client requests enter through `Gateway-Service` (`http://localhost:8080`). Protected endpoints require `Authorization: Bearer <access_token>`. After validation, the gateway injects `X-User-Id` and `X-Username` headers for downstream services.

### 4.1 Auth & Registration (`/api/register/**`, `/api/auth/**`)

| Method | Endpoint | Auth | Request Payload / Query | Success Response (`200` / `201` / `204`) |
| :--- | :--- | :--- | :--- | :--- |
| `POST` | `/api/register` | Public | `{ "username", "email", "password", "fullName" }` | `{ "userId", "username", "accessToken", "refreshToken" }` |
| `POST` | `/api/auth/login` | Public | `{ "identifier", "password" }` | `{ "accessToken", "refreshToken", "expiresIn" }` |
| `POST` | `/api/auth/refresh` | Public | `{ "refreshToken" }` | `{ "accessToken", "refreshToken", "expiresIn" }` |
| `POST` | `/api/auth/logout` | Bearer | `{ "refreshToken" }` | `204 No Content` |

### 4.2 Users & Social Graph (`/api/users/**`)

| Method | Endpoint | Auth | Request Payload / Query | Success Response (`200`) |
| :--- | :--- | :--- | :--- | :--- |
| `GET` | `/api/users/{userId}` | Bearer | Path: `userId` | `{ "id", "username", "fullName", "bio", "avatarUrl", "followersCount", "followingCount", "isFollowing" }` |
| `PATCH` | `/api/users/me` | Bearer | `{ "fullName"?, "bio"?, "avatarUrl"? }` | Updated `UserProfileDTO` |
| `GET` | `/api/users/search` | Bearer | Query: `q`, `cursor`?, `limit`? | `{ "items": [UserSummaryDTO], "nextCursor" }` |
| `POST` | `/api/users/{targetId}/follow` | Bearer | Path: `targetId` | `{ "following": true, "followersCount" }` |
| `DELETE` | `/api/users/{targetId}/follow` | Bearer | Path: `targetId` | `{ "following": false, "followersCount" }` |
| `GET` | `/api/users/{userId}/followers` | Bearer | Query: `cursor`?, `limit`? | `{ "items": [UserSummaryDTO], "nextCursor" }` |
| `GET` | `/api/users/{userId}/following` | Bearer | Query: `cursor`?, `limit`? | `{ "items": [UserSummaryDTO], "nextCursor" }` |

### 4.3 Posts, Media & Engagement (`/api/posts/**`)

| Method | Endpoint | Auth | Request Payload / Query | Success Response (`200` / `201` / `204`) |
| :--- | :--- | :--- | :--- | :--- |
| `POST` | `/api/posts` | Bearer | `{ "caption", "media": [{ "secureUrl", "publicId", "mediaType", "orderIndex" }] }` | `{ "id", "authorId", "caption", "media", "likeCount", "commentCount", "createdAt" }` |
| `GET` | `/api/posts/{postId}` | Bearer | Path: `postId` | Full `PostDTO` including viewer `isLiked` flag |
| `DELETE` | `/api/posts/{postId}` | Bearer | Path: `postId` (owner only) | `204 No Content` |
| `POST` | `/api/posts/{postId}/likes` | Bearer | Path: `postId` | `{ "liked": true, "likeCount" }` |
| `DELETE` | `/api/posts/{postId}/likes` | Bearer | Path: `postId` | `{ "liked": false, "likeCount" }` |
| `POST` | `/api/posts/{postId}/comments` | Bearer | `{ "content", "parentCommentId"? }` | `{ "id", "postId", "author", "content", "createdAt" }` |
| `GET` | `/api/posts/{postId}/comments` | Bearer | Query: `cursor`?, `limit`? | `{ "items": [CommentDTO], "nextCursor" }` |

### 4.4 Personalized Feed (`/api/feed/**`)

| Method | Endpoint | Auth | Request Payload / Query | Success Response (`200`) |
| :--- | :--- | :--- | :--- | :--- |
| `GET` | `/api/feed` | Bearer | Query: `cursor` (epoch ms), `limit` (default `20`, max `50`) | `{ "items": [FeedPostDTO], "nextCursor", "hasMore" }` |

---

## 5. Database Schema (PostgreSQL)

To preserve strict microservice boundaries, each domain uses an isolated database/schema (`auth_db`, `user_db`, `post_db`). Time-ordered **UUIDv7** identifiers are recommended for primary keys to prevent B-tree index fragmentation and enable clean cursor-based pagination.

```sql
-- ============================================================================
-- 1. AUTH-SERVICE (auth_db)
-- ============================================================================
CREATE TABLE auth_credentials (
    user_id        UUID PRIMARY KEY,
    username       VARCHAR(30)  NOT NULL UNIQUE,
    email          VARCHAR(255) NOT NULL UNIQUE,
    password_hash  VARCHAR(255) NOT NULL,
    status         VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE', -- ACTIVE | SUSPENDED
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- ============================================================================
-- 2. USER-SERVICE (user_db)
-- ============================================================================
CREATE TABLE user_profiles (
    user_id          UUID PRIMARY KEY,
    username         VARCHAR(30)  NOT NULL UNIQUE,
    full_name        VARCHAR(100) NOT NULL,
    bio              VARCHAR(300),
    avatar_url       TEXT,
    followers_count  INT          NOT NULL DEFAULT 0,
    following_count  INT          NOT NULL DEFAULT 0,
    is_celebrity     BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE user_follows (
    follower_id  UUID        NOT NULL,
    followee_id  UUID        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (follower_id, followee_id),
    CONSTRAINT chk_no_self_follow CHECK (follower_id <> followee_id)
);

CREATE INDEX idx_follows_followee ON user_follows (followee_id, created_at DESC);

-- ============================================================================
-- 3. POST-SERVICE (post_db)
-- ============================================================================
CREATE TABLE posts (
    id             UUID PRIMARY KEY,
    author_id      UUID        NOT NULL,
    caption        TEXT,
    like_count     INT         NOT NULL DEFAULT 0,
    comment_count  INT         NOT NULL DEFAULT 0,
    is_deleted     BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_posts_author_created
    ON posts (author_id, created_at DESC)
    WHERE is_deleted = FALSE;

CREATE TABLE post_media (
    id           UUID PRIMARY KEY,
    post_id      UUID         NOT NULL REFERENCES posts(id) ON DELETE CASCADE,
    secure_url   TEXT         NOT NULL,
    public_id    VARCHAR(255) NOT NULL,
    media_type   VARCHAR(20)  NOT NULL, -- IMAGE | VIDEO
    order_index  SMALLINT     NOT NULL DEFAULT 0
);

CREATE INDEX idx_post_media_post ON post_media (post_id, order_index);

CREATE TABLE post_likes (
    post_id     UUID        NOT NULL REFERENCES posts(id) ON DELETE CASCADE,
    user_id     UUID        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (post_id, user_id)
);

CREATE TABLE post_comments (
    id                 UUID PRIMARY KEY,
    post_id            UUID        NOT NULL REFERENCES posts(id) ON DELETE CASCADE,
    author_id          UUID        NOT NULL,
    parent_comment_id  UUID        NULL REFERENCES post_comments(id) ON DELETE CASCADE,
    content            TEXT        NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_comments_post_created ON post_comments (post_id, created_at DESC);
```

---

## 6. Redis Caching Keys & Data Structures

Redis serves as TNM's low-latency timeline store, counter cache, and edge protection layer.

| Key Pattern | Data Type | Score / Value Format | TTL | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `feed:user:{userId}` | `ZSET` | Score: `createdAtEpochMs`, Member: `{postId}` | `24h` (rolling) | Precomputed user home feed, capped at latest `500` items via `ZREMRANGEBYRANK`. |
| `post:meta:{postId}` | `HASH` | `authorId`, `caption`, `mediaJson`, `createdAt` | `1h` | Caches immutable/semi-static post content for fast timeline hydration. |
| `post:stats:{postId}` | `HASH` | `likes`, `comments` | `1h` | Atomic `HINCRBY` counters synchronized with PostgreSQL. |
| `user:profile:{userId}` | `STRING` (JSON) | Serialized `UserProfileDTO` | `30m` | Caches author headers and profile views to reduce `User-Service` load. |
| `user:celebrities:{userId}` | `SET` | `celebrityUserId` | `1h` | Tracks high-follower accounts followed by `userId` for read-time feed merging. |
| `auth:blacklist:{jti}` | `STRING` | `"1"` | Remaining JWT TTL | Revokes logged-out access tokens at `Gateway-Service`. |
| `ratelimit:{userId}:{route}` | `STRING` | Request count integer | `60s` | Sliding/fixed-window API rate limiter at `Gateway-Service`. |

---

## 7. Core Request Sequence Flows

### 7.1 Post Creation & Hybrid Fan-Out

```text
Client           Gateway          Post-Service       Cloudinary         Redis           Feed-Service
  │                 │                  │                 │                │                  │
  │──Upload Media───┼──────────────────┼────────────────►│                │                  │
  │◄─secure_url─────┼──────────────────┼─────────────────┤                │                  │
  │                 │                  │                 │                │                  │
  │──POST /posts───►│──Verify JWT─────►│                 │                │                  │
  │                 │                  │──Insert Post───►│ (PostgreSQL)   │                  │
  │                 │                  │──HSET post:meta─┼───────────────►│                  │
  │                 │                  │──Trigger Fan-Out┼────────────────┼─────────────────►│
  │◄──201 Created───◄──────────────────┤                 │                │                  │
  │                 │                  │                 │                │  If !celebrity:  │
  │                 │                  │                 │                │◄─ZADD feed:user──│
  │                 │                  │                 │                │  (all followers) │
```

1. **Direct Media Upload:** The React frontend uploads images/videos directly to **Cloudinary** using a signed upload preset and receives `secure_url` and `public_id`, keeping large binary payloads off Spring Boot heap memory.
2. **Post Persistence:** The client calls `POST /api/posts`. `Post-Service` saves the post and media metadata to PostgreSQL and populates `post:meta:{postId}` in Redis.
3. **Asynchronous Fan-Out:** `Post-Service` notifies `Feed-Service` (via async executor or message broker). If `author.is_celebrity` is `false`, `Feed-Service` pushes `postId` into each follower's `feed:user:{followerId}` sorted set and trims to the top `500` entries.

### 7.2 Home Feed Read (Hybrid Merge & Batch Hydration)

```text
Client           Gateway          Feed-Service           Redis          Post-Service     User-Service
  │                 │                  │                   │                 │                │
  │──GET /api/feed─►│──Verify JWT─────►│                   │                 │                │
  │                 │                  │──ZREVRANGEBYSCORE►│                 │                │
  │                 │                  │◄──Cached PostIDs──┤                 │                │
  │                 │                  │──SMEMBERS celebs─►│                 │                │
  │                 │                  │──Fetch celeb posts┼────────────────►│                │
  │                 │                  │  (Merge & Sort Top N by createdAt)  │                │
  │                 │                  │──MGET post:meta──►│                 │                │
  │                 │                  │──Batch missing────┼────────────────►│                │
  │                 │                  │──Batch authors────┼─────────────────┼───────────────►│
  │◄──200 FeedDTO───◄──────────────────┤                   │                 │                │
```

1. **Fetch Precomputed Timeline:** `Feed-Service` reads `ZREVRANGEBYSCORE feed:user:{userId} (cursor -inf LIMIT 0 20` from Redis.
2. **Merge Celebrity Posts:** `Feed-Service` retrieves `user:celebrities:{userId}`, fetches recent posts for those accounts, and merges them in memory with the cached `postId` list ordered by `createdAt` descending.
3. **Batch Hydration (Zero N+1 Queries):** `Feed-Service` hydrates post payloads (`post:meta:{postId}`), live engagement counts (`post:stats:{postId}`), author summaries (`user:profile:{authorId}`), and viewer `isLiked` flags in batch operations before returning `FeedPostDTO`.

---

## 8. Production Resilience & Operational Standards

* **Circuit Breakers & Timeouts:** Configure **Resilience4j** on `Gateway-Service` and `Feed-Service` (`timeoutDuration: 2s`, `failureRateThreshold: 50%`) with graceful fallbacks so slow downstream calls degrade cleanly instead of exhausting thread pools.
* **Idempotent Writes:** `POST /api/posts/{postId}/likes` and `POST /api/users/{targetId}/follow` rely on composite primary keys (`ON CONFLICT DO NOTHING`) so retried client requests never duplicate rows or inflate counters.
* **Distributed Tracing & Observability:** `Gateway-Service` generates an `X-Correlation-Id` header on every incoming request and propagates it through `WebClient` / `OpenFeign` interceptors into SLF4J MDC logs and Spring Boot Actuator (`/actuator/health`, `/actuator/metrics`).
* **Evolution to Event-Driven Broker:** As traffic scales beyond synchronous/async HTTP fan-out, introduce **Apache Kafka** or **RabbitMQ** between `Post-Service`, `User-Service`, and `Feed-Service` (`post.created`, `post.deleted`, `user.followed`) for durable, replayable event processing.