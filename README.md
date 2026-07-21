# AI Document Summarizer

Spring Boot REST API that summarizes PDF or plain-text documents using **Spring AI** as the
integration layer to **Groq's hosted Llama 3** model, with a **Redis** caching layer in front
of the LLM call. Containerized with Docker, deployed to **AWS EC2**, automated end-to-end with
**GitHub Actions**, with Kubernetes manifests written to show the natural next step for
orchestrated, auto-scaling deployment.

This README is written to double as interview prep — every "why" is answered, not just the "what".

---

## 1. Project structure

```
ai-document-summarizer/
├── pom.xml                              # Maven build + dependency versions (Spring AI BOM, Resilience4j, PDFBox)
├── Dockerfile                           # Multi-stage build: Maven/JDK -> slim JRE runtime
├── docker-compose.yml                   # Local dev stack: app + redis
├── .dockerignore / .gitignore
├── src/main/java/com/avs/summarizer/
│   ├── SummarizerApplication.java       # @SpringBootApplication entry point, @EnableRetry
│   ├── controller/
│   │   └── SummarizerController.java    # HTTP layer only: /api/summarize/text, /api/summarize/pdf
│   ├── service/
│   │   ├── SummarizationService.java    # Prompt construction, chunking, Groq call + resilience
│   │   ├── SummaryCacheService.java     # Redis get/put, versioned cache-key strategy
│   │   └── PdfExtractionService.java    # PDFBox text extraction
│   ├── dto/
│   │   ├── SummarizeRequest.java        # Validated request body (record)
│   │   ├── SummaryResponse.java         # Response body (record)
│   │   └── ErrorResponse.java           # Uniform error shape
│   ├── exception/
│   │   ├── GlobalExceptionHandler.java  # @RestControllerAdvice — exception -> HTTP status mapping
│   │   ├── TransientAiException.java    # Retryable Groq failures
│   │   ├── SummarizationException.java  # Non-retryable / circuit-open failures -> 503
│   │   └── PdfExtractionException.java  # Bad/unreadable PDF content -> 422
│   └── util/
│       └── HashUtil.java                # SHA-256 cache-key hashing
├── src/main/resources/
│   ├── application.properties           # Main config: Groq wiring, Redis, Resilience4j, Actuator
│   └── application-docker.properties    # Overrides Redis host for the docker-compose network
├── src/test/java/...                    # MockMvc controller test + pure-unit cache-service test
├── k8s/
│   ├── deployment.yaml                  # 2 replicas, readiness/liveness probes, resource limits
│   ├── service.yaml                     # LoadBalancer Service
│   ├── configmap.yaml                   # Non-secret env (Redis host/port)
│   ├── secret-example.yaml              # Template only — never commit real secrets
│   └── hpa.yaml                         # HorizontalPodAutoscaler (CPU-based)
└── .github/workflows/
    └── ci-cd.yml                        # test -> build -> docker build/push -> deploy to EC2
```

**Why this package-by-layer structure (`controller/`, `service/`, `dto/`, `exception/`) rather
than package-by-feature:** the project is small enough (one real feature: summarization) that
feature-based packaging would just recreate the same folders with one file each. Layer-based
packaging keeps related concerns (all exception types together, all DTOs together) easy to
scan, which is the right trade-off at this size. A larger multi-feature service (like the
Smart Banking Platform) is where package-by-feature starts winning.

---

## 2. Why Spring AI (and why not call Groq's REST API directly)

Spring AI is Spring's abstraction layer for integrating LLM providers into a Spring Boot app —
it standardizes prompt construction, model invocation, and response parsing behind a common
API, the same way Spring Data abstracts away the specific database underneath a repository.
The core interaction point is `ChatClient` — a fluent builder:

```java
chatClient.prompt()
    .system(SYSTEM_PROMPT)
    .user(documentText)
    .call()
    .content();
```

No hand-rolled HTTP calls, no manual JSON serialization of the request payload, no manual
response parsing.

**The real reason to use it instead of a hand-rolled `RestTemplate`/`WebClient` call: Groq's API
is OpenAI-API-compatible.** That means Spring AI's existing `spring-ai-openai-spring-boot-starter`
works against Groq with nothing more than a different `base-url` and `api-key`:

```properties
spring.ai.openai.api-key=${GROQ_API_KEY}
spring.ai.openai.base-url=https://api.groq.com/openai/v1
spring.ai.openai.chat.options.model=llama3-70b-8192
```

That's a **provider-agnostic integration for free** — swapping Groq for OpenAI directly, or
Anthropic, or a locally-hosted model via Ollama, is a configuration change, not an application
code change.

---

## 3. Why Groq + Llama 3, and why 70B over 8B

Two separate decisions:

- **Groq** — their differentiator is inference *speed*: they run models on custom LPU
  (Language Processing Unit) hardware built specifically for low-latency token generation,
  rather than general-purpose GPUs. For a summarization API, response latency directly affects
  whether the tool feels usable.
- **Llama 3** — an open-weight model family. Using it through Groq's hosted inference means no
  lock-in to a single closed-source vendor's API/pricing.
- **70B over 8B** — the 70B model gives higher-quality, more coherent summaries at the cost of
  somewhat higher latency/cost-per-token; 8B is faster and cheaper but can miss nuance on more
  complex documents. Summarization quality is the whole point of the tool, so 70B was chosen —
  Groq's hardware keeps even the 70B model fast enough that the trade-off is worth it.

**`temperature=0.3`** (set in `application.properties`) is deliberately below the typical
0.7–1.0 default: summarization wants faithful, repeatable output, not creative variation. This
is the direct, concrete answer to "LLM output isn't deterministic — what would you do about it".

---

## 4. Request flow (both endpoints funnel into the same path)

```
Client
  │
  ▼
POST /api/summarize/text  (JSON body)        POST /api/summarize/pdf  (multipart file)
  │                                              │
  │                                              ▼
  │                                     PdfExtractionService
  │                                     (PDFBox extracts raw text;
  │                                      throws 422 if no text layer
  │                                      — e.g. a scanned image PDF)
  │                                              │
  └──────────────────┬───────────────────────────┘
                      ▼
         SummaryCacheService.buildKey(text)
         SHA-256 hash of text, prefixed "summary:v1:"
                      │
                      ▼
              Redis GET on that key
                      │
        ┌─────────────┴─────────────┐
        │ HIT                       │ MISS
        ▼                           ▼
  Return cached summary      SummarizationService.summarize(text)
  immediately.                     │
  ZERO calls to Groq.       length <= 12,000 chars?
  cached=true                      │
                          ┌────────┴────────┐
                          │ yes              │ no
                          ▼                  ▼
                 Single ChatClient    Map-reduce:
                 call (system +       split into ~8,000-char
                 user prompt)         chunks on paragraph
                          │           boundaries → summarize
                          │           each chunk → summarize
                          │           the concatenated chunk
                          │           summaries into one final
                          │           summary
                          └────────┬─────────┘
                                   ▼
                    Resilience4j: @CircuitBreaker(@Retry(call))
                    - Retry: up to 3 attempts, exponential backoff,
                      ONLY for TransientAiException (network errors,
                      5xx from Groq) — never retries a 4xx.
                    - CircuitBreaker: opens after >=50% failures in
                      a 10-call window; fails fast for 15s once open.
                    - fallback(): circuit-open or retries-exhausted
                      → throws SummarizationException → 503 to caller
                                   │
                                   ▼
                    SummaryCacheService.put(key, summary, TTL=24h)
                                   │
                                   ▼
                    Return SummaryResponse{summary, cached=false, model}
```

**Why cache at all:** two costs without it — latency (a Redis lookup is sub-millisecond vs. a
full round trip to Groq) and money (LLM calls are billed per token; the same document
summarized twice — a re-upload, a client-side timeout retry — is a wasted paid call every time
without caching). Same instinct as idempotency-key design on the banking platform: don't redo
expensive work you've already done for the same input.

**Cache key strategy:** `summary:v1:<sha256(text)>` — content-addressed, so it only hits for
byte-identical input. A single character difference misses the cache and triggers a fresh LLM
call, which is a deliberate choice: under-caching is safer than a false-positive hit serving
the wrong summary for a genuinely different document. The `v1` segment is a prompt/model
version — bump it after changing the system prompt or switching models, and every new request
naturally misses old entries instead of serving summaries from a prompt/model that's no longer
what's configured. Old entries just age out via TTL; no bulk-delete needed.

---

## 5. Resilience — what happens when Groq is slow or down

This is applied with the same instincts as a banking/payments integration: an LLM API is just
another third-party dependency that can time out, rate-limit, or go down.

- **Timeouts** (`application.properties`): `read-timeout=30s` on the underlying HTTP client so
  a slow Groq response doesn't hang a request thread indefinitely.
- **Retry** (`resilience4j.retry.instances.groqChat`): up to 3 attempts with exponential
  backoff, but *only* for exceptions classified as transient (`TransientAiException` — network
  errors, 5xx from Groq). A 4xx (bad request, bad API key) is never retried, since retrying a
  malformed request 3 times just delays an identical, inevitable failure.
- **Circuit breaker** (`resilience4j.circuitbreaker.instances.groqChat`): opens once ≥50% of
  the last 10 calls failed, then fails fast for 15 seconds instead of continuing to hammer a
  provider that's genuinely down — protects our own thread pool and gives Groq room to recover.
- **Annotation order matters**: `@CircuitBreaker` wraps `@Retry` in `SummarizationService`, so
  the breaker sees the *outcome after all retries*, counting it as one failure toward the
  threshold — not three.
- **Fallback**: when the circuit is open or retries are exhausted, `SummarizationException` is
  thrown, mapped by `GlobalExceptionHandler` to a `503` — "the dependency is unavailable right
  now", not a `500` implying our own code is broken.

---

## 6. Docker

Multi-stage build (`Dockerfile`):

1. **Build stage** — `maven:3.9-eclipse-temurin-21`, full JDK + Maven, compiles the jar.
   `pom.xml` is copied and dependencies resolved *before* `src/` is copied, so Docker's layer
   cache reuses the downloaded-dependencies layer across builds where only application code
   changed — the same caching lever GitHub Actions uses for the Maven repo.
2. **Runtime stage** — `eclipse-temurin:21-jre-alpine`, JRE-only, no compiler/Maven/source
   code. Only `target/*.jar` is copied in via `--from=build`. Runs as a non-root user.

**Secrets are never baked into the image.** `GROQ_API_KEY` is injected at container-run time —
`docker run -e GROQ_API_KEY=...` locally, or via a GitHub Actions **secret** in the CI/CD
deploy step. An API key present in an image layer is visible to anyone who can pull or
`docker history` the image.

**Why EC2 rather than a managed container service (ECS/Elastic Beanstalk):** honestly, EC2 was
the simplest path to a real, live cloud deployment for a side project — a single VM running the
container directly, without also learning a managed orchestrator's configuration model. It's
not the most production-grade choice for something that needs to scale — that's exactly why the
Kubernetes manifests exist, to show the natural next step, even though the *live* deployment is
the simpler EC2 setup. Don't oversell EC2 as a deliberate architectural choice.

`docker-compose.yml` is for **local development only** (app + Redis on one Docker network) —
it is not the production topology.

---

## 7. Kubernetes manifests — honest status

**These are written, not currently running on a live cluster.** The live deployment is the
Docker container on EC2. This is the single most likely place to get caught overclaiming in an
interview if asked imprecisely — say exactly this if asked.

What's in `k8s/`:

- **`deployment.yaml`** — 2 replicas, `RollingUpdate` strategy (`maxUnavailable: 0`), resource
  requests/limits, readiness + liveness probes against `/actuator/health`.
  - **Readiness** vs **liveness**: readiness says "can this pod take traffic right now" — a
    failure pulls the pod out of the Service's rotation without killing it. Liveness says "is
    this pod's process healthy enough to keep running" — a failure triggers a restart.
    Liveness is deliberately *not* tied purely to a downstream Groq outage in principle
    (restarting a healthy pod doesn't fix Groq being down and just causes restart churn);
    readiness is the more appropriate probe to reflect downstream health.
- **`service.yaml`** — `type: LoadBalancer`, selects pods by the `app: ai-summarizer` label.
- **`configmap.yaml`** — non-secret env (Redis host/port).
- **`secret-example.yaml`** — a *template*, not a real secret (never commit real values —
  base64 in a YAML file is encoding, not encryption).
- **`hpa.yaml`** — the actual auto-scaling piece `replicas: 2` alone doesn't provide: scales
  2→6 replicas based on CPU utilization crossing 70% of the requested value.

---

## 8. GitHub Actions CI/CD

**What GitHub Actions is:** GitHub's built-in automation runner. Every push matching the
trigger in `.github/workflows/ci-cd.yml` spins up a fresh, ephemeral VM ("runner"), checks out
the repo, and runs the steps in that file in order. The workflow file *is* the CI/CD config —
no separate Jenkins/CircleCI setup required.

**Pipeline stages, in order:**

```
checkout → set up JDK 21 → mvn test → mvn package → docker build
  → docker login → docker push → deploy to EC2 (ssh)
```

**Why this order:** the pipeline is sequential — if any step fails, every later step is
skipped. Putting `mvn test` first makes it *structurally impossible* for a failing test to
reach a built Docker image, let alone production — that's the actual mechanism behind "a broken
build can't reach production", not just a policy.

**PR vs push behavior:** the workflow triggers on both `pull_request` and `push` to `main`, but
the build/push/deploy steps are gated with `if: github.event_name == 'push'` — a PR (including
one from a fork) only ever runs test+build, and never gets access to the deploy secrets. This
matters: without that guard, a malicious PR could otherwise trigger a workflow run that tries to
use repo secrets.

**Why tag images with `github.sha` (not just `latest`):** `latest` loses traceability — if
something breaks in production you can't tell which commit is actually running, and rollback
means guessing which previous `latest` was good. The SHA tag gives every built image a unique,
traceable identity tied to the exact commit that produced it — rollback becomes "redeploy the
image tagged with commit X", precise and unambiguous. `latest` is still pushed as a convenience
pointer, but never used for anything that needs to be reproducible.

**Secrets used** (configured under repo Settings → Secrets and variables → Actions):

| Secret | Used for |
|---|---|
| `DOCKERHUB_USERNAME`, `DOCKERHUB_TOKEN` | Docker Hub login + image push |
| `GROQ_API_KEY` | Injected into the running container on EC2 |
| `EC2_HOST`, `EC2_USER` | SSH target for deployment |
| `EC2_SSH_PRIVATE_KEY` | SSH auth (loaded via `webfactory/ssh-agent`, never written to disk) |
| `REDIS_HOST` | Passed to the container if Redis isn't `localhost`/co-located |

**Honest self-critique — the gaps in this pipeline, worth stating proactively:**

- **No staging environment / approval gate** — every push to `main` deploys straight to what's
  effectively production.
- **Brief downtime on deploy** — the SSH step stops the old container before starting the new
  one; not a blue-green swap. Moving this deploy step onto the Kubernetes manifests, where
  `RollingUpdate` is handled natively, removes this gap.
- **No automated rollback** — rolling back today means manually re-running the deploy SSH
  command with an older SHA tag, not an automated action.

---

## 9. Known limitations / what's a deliberate v1 choice

Be precise about these rather than glossing over them — they're good, honest interview answers:

- **PDF handling** is text-extraction only (PDFBox) — no OCR. A scanned image-only PDF returns
  a `422`, not a summary.
- **Chunking is character-length-based**, not a true tokenizer — a pragmatic, dependency-free
  approximation appropriate for a v1; a production system handling many languages would size
  chunks against the provider's actual tokenizer.
- **Cache key requires byte-identical text** — no normalization for near-duplicate documents
  (whitespace differences, re-exported PDFs with different metadata). Chosen deliberately:
  under-caching is safer than a false-positive hit.
- **EC2 deploy is single-instance** — no blue-green, no staging, no automated rollback (see
  §8). The Kubernetes manifests in `k8s/` are the answer to "what would you do next", not a
  claim that it's already running that way.

---

## 10. Running locally

```bash
export GROQ_API_KEY=your-key-here
docker compose up --build
# API available at http://localhost:8080
curl -X POST http://localhost:8080/api/summarize/text \
  -H "Content-Type: application/json" \
  -d '{"text":"Paste a few paragraphs of text here."}'
```

Running tests: `mvn test` (no live Redis or Groq call required — controller tests use
`@WebMvcTest` with mocked collaborators; the cache-service test mocks `StringRedisTemplate`).
