# Microservice Architecture & Trace Explorer — Backend

Domain-aware Java static architecture analyzer for SIT/UAT/PROD, shared infrastructure discovery, endpoint tracing, Feign, EventBus Kafka, Redis, Oracle, MongoDB and MinIO.

### Project-scoped endpoint diagnostics

Use:
`GET /api/architecture/endpoints?domain=sit&projectId=45`

This reads only the selected project's `sit` branch and reports repository tree size, Java files found/loaded, controller candidates, detected methods, mapped endpoints, per-controller diagnostics, and warnings. The Trace UI calls this endpoint after a microservice is selected, so endpoint discovery is no longer dependent on the full architecture graph's `traces` list.

### GitLab raw source files

For this self-hosted GitLab instance, source files are loaded through the web raw endpoint:
`/<path_with_namespace>/-/raw/<branch>/<file-path>?ref_type=heads`

The backend therefore uses `GitlabProject.pathWithNamespace` when constructing raw-file URLs instead of the GitLab API repository-files raw endpoint.

## GitLab source retrieval on CE 16.11.5

For this installation, repository tree and branch APIs work, and the repository blobs API works, but the Repository Files path endpoint returned 404 for valid files. The backend therefore reads source code using the blob SHA returned by `GET /api/v4/projects/:id/repository/tree` and then calls `GET /api/v4/projects/:id/repository/blobs/:sha`.

The blob response is Base64-decoded as UTF-8 before Java source analysis. This is now used by endpoint discovery, architecture analysis, and dependency analysis.

This also means source retrieval no longer depends on the web raw URL or on `projectPathWithNamespace`.


## Git analysis cache

Architecture analysis is cached in memory per domain (SIT/UAT/PROD). The first request for a domain reads and parses GitLab repositories. Later graph, endpoint and trace requests use the cached parsed source and do not repeatedly read GitLab. Use `refresh=true` on `/api/architecture/graph` (the frontend **Refresh Git cache** button) to rebuild that domain cache from GitLab.


## Persistent analysis cache

Architecture and dependency analysis caches are persisted locally under `.architecture-cache/` by default. The backend loads these files at startup, so a restart does not trigger another GitLab scan. GitLab is read again only when the frontend **Refresh Git cache** action sends `refresh=true` for the selected domain. Cache files can be relocated with `architecture.cache-dir`.

The trace engine preserves call order and detects simple `if/else` branches statically. Trace results expose `CONDITION` and `BRANCH` nodes so alternative execution paths are visible in the trace graph. This remains static analysis: dynamic/reflection-driven control flow cannot be guaranteed.

## Recursive Java call resolution

The trace analyzer now resolves Java calls recursively beyond the controller class. When a field is declared as an interface (for example `FreeWayInquiryService wayInquiryService`) and a call such as `wayInquiryService.freeWayInquiryV2(...)` is encountered, the analyzer builds a repository-wide class/interface index, finds a concrete implementation such as `FreeWayInquiryServiceImpl implements FreeWayInquiryService`, enters the implementation method, and continues recursively through its calls.

The resolver also handles same-class calls, concrete injected fields, superclass/interface inheritance, and implementations located in another cached repository when statically resolvable. Each resolved method retains its source file, service/project and downstream calls in the trace tree. DB/Redis/Kafka/Feign evidence encountered inside any recursively resolved method remains part of the trace.

Static-analysis limitations still apply to reflection, generated code, runtime-only dependency injection decisions, and dynamically constructed dispatch where no source-level relationship can be established.

## GitLab repository source loading

Repository analysis resolves the requested domain branch (`SIT`, `UAT`, `PROD`) to its commit SHA before requesting `/repository/tree`. This avoids GitLab installations that return `404 Tree Not Found` when the branch name is supplied directly. Tree entries provide blob SHAs, and source files are downloaded from `/repository/blobs/{sha}` and Base64-decoded before Java analysis. Branch lookup also tolerates branch-name casing differences.

Architecture/dependency persistence was bumped to cache generation `v4` so repositories analyzed while the old tree-loading path was broken are not reused.

## Full-stack Trace v1
A separate `/api/fullstack-trace` analyzer/page was added. It focuses on `frontend/payment-app` and maps frontend branches `dev/staging/prod` to SIT/UAT/PROD respectively. It does not modify the existing deployment/dependency/trace jobs.


## AI Chat - Gemini

The Chat page uses Google's Gemini `generateContent` REST API.

Set the API key on the backend only:

```bash
export GEMINI_API_KEY="your-key"
```

Windows PowerShell:

```powershell
$env:GEMINI_API_KEY="your-key"
```

Default configuration:

- Provider: Gemini
- Base URL: `https://generativelanguage.googleapis.com`
- Model: `gemini-3.7-flash`
- Endpoint: `/v1beta/models/{model}:generateContent`
- Max output tokens: `3000`
- Max source snippets: `24`

The React frontend never receives the Gemini API key.
