package com.shahrtech.gitlabreport.service;

import com.shahrtech.gitlabreport.client.GitlabClient;
import com.shahrtech.gitlabreport.model.*;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.nio.charset.StandardCharsets;

/**
 * Domain-aware static architecture/code tracer.
 *
 * The analyzer deliberately separates:
 *  1) source-code facts (controllers, methods, Feign calls, Kafka, Redis, DB operations),
 *  2) domain configuration facts (shared DB/Redis/Kafka/MinIO resources), and
 *  3) cross-repository relationships (Feign and Kafka consumers).
 *
 * It is still static analysis: reflection, generated code, runtime-composed URLs/topics and
 * conditional execution can only be represented as evidence/unknowns, never invented facts.
 */
@Service
public class ArchitectureAnalyzerService {
    private static final Logger log = LoggerFactory.getLogger(ArchitectureAnalyzerService.class);
    private static final int MAX_FILES = 10000;
    private static final int MAX_FILE_CHARS = 700_000;
    private static final int MAX_DEPTH = 40;

    private final GitlabClient gitlab;
    private final ExecutorService pool = Executors.newFixedThreadPool(12);
    private final Map<String, DomainCache> caches = new ConcurrentHashMap<>();
    // Serialize cache rebuilds. Without this guard, simultaneous requests for the same
    // domain can race and publish competing/incomplete snapshots.
    private final Map<String, Object> domainLocks = new ConcurrentHashMap<>();
    private final ThreadLocal<DomainCache> traceCache = new ThreadLocal<>();
    private final ObjectMapper objectMapper;
    private final Path cacheDirectory;
    private final Path traceCacheDirectory;

    public ArchitectureAnalyzerService(GitlabClient gitlab, ObjectMapper objectMapper,
                                        org.springframework.core.env.Environment environment) {
        this.gitlab = gitlab;
        this.objectMapper = objectMapper;
        String configured = environment.getProperty("architecture.cache-dir", ".architecture-cache");
        this.cacheDirectory = Paths.get(configured).toAbsolutePath().normalize();
        this.traceCacheDirectory = this.cacheDirectory.resolve("traces");
        loadPersistentCaches();
    }

    public ArchitectureGraph analyze(String domain, boolean refresh) {
        String d = normalizeDomain(domain);
        Object lock = domainLocks.computeIfAbsent(d, key -> new Object());
        synchronized (lock) {
            return analyzeLocked(d, refresh);
        }
    }

    private ArchitectureGraph analyzeLocked(String d, boolean refresh) {
        if (refresh) invalidatePersistedTraces(d);
        DomainCache cached = caches.get(d);
        if (!refresh && cached != null && isCompleteCache(cached)) {
            return cached.graph;
        }
        if (!refresh && cached != null) {
            log.warn("Architecture cache is incomplete; rebuilding from GitLab. domain={}, projects={}, repos={}",
                    d,
                    cached.projects == null ? 0 : cached.projects.size(),
                    cached.repos == null ? 0 : cached.repos.size());
        }

        List<GitlabProject> all = loadProjects();
        Map<Long, GitlabProject> projects = new LinkedHashMap<>();
        // Version 1 is deliberately backend-only. Other GitLab groups may have their own
        // configuration conventions and must not be interpreted using backend SIT/UAT/PROD
        // rules. Keep only backend services plus the backend configuration/event-bus repositories
        // needed internally to resolve backend traces and dependencies.
        all.stream().filter(p -> isBackendProject(p) || isConfigRepo(p) || isEventBus(p))
                .forEach(p -> projects.putIfAbsent(p.id(), p));

        Map<Long, RepoModel> repos = new ConcurrentHashMap<>();
        Map<String, String> eventBusTopics = new ConcurrentHashMap<>();
        List<Future<?>> jobs = new ArrayList<>();
        for (GitlabProject p : projects.values()) {
            jobs.add(pool.submit(() -> {
                try {
                    RepoModel model;
                    if (isConfigRepo(p)) {
                        model = readRepo(p, configRefFor(p, d), true);
                    } else if (isEventBus(p)) {
                        model = readRepo(p, "v4.3.8", false);
                        eventBusTopics.putAll(discoverEventBusTopics(model.text));
                    } else if (isBackendProject(p)) {
                        model = readRepo(p, codeRef(d), false);
                    } else {
                        return;
                    }
                    // Every selected repository gets an entry, even when its source cannot
                    // be downloaded. This distinguishes an empty/unavailable repository
                    // from a missing cache-map entry.
                    repos.put(p.id(), model == null ? new RepoModel() : model);
                } catch (Exception e) {
                    log.error("Unexpected repository analysis failure: domain={}, projectId={}, project={}, ref={}",
                            d, p.id(), p.name(), isConfigRepo(p) ? configRefFor(p, d) : (isEventBus(p) ? "v4.3.8" : codeRef(d)), e);
                    RepoModel failed = new RepoModel();
                    failed.sourceError = e.getClass().getSimpleName() + ": " + safeException(e);
                    failed.ref = isConfigRepo(p) ? configRefFor(p, d) : (isEventBus(p) ? "v4.3.8" : codeRef(d));
                    repos.put(p.id(), failed);
                }
            }));
        }
        waitAll(jobs);

        Set<Long> expectedProjectIds = new LinkedHashSet<>();
        for (GitlabProject p : projects.values()) {
            if (isBackendProject(p) || isConfigRepo(p) || isEventBus(p)) expectedProjectIds.add(p.id());
        }
        Set<Long> missingProjectIds = new LinkedHashSet<>(expectedProjectIds);
        missingProjectIds.removeAll(repos.keySet());
        if (!missingProjectIds.isEmpty()) {
            for (Long id : missingProjectIds) {
                GitlabProject missing = projects.get(id);
                log.error("Repository model missing after analysis: domain={}, projectId={}, projectName={}",
                        d, id, missing == null ? null : missing.name());
                repos.put(id, new RepoModel());
            }
        }

        Map<String, GitlabProject> serviceIndex = buildServiceIndex(projects.values());
        Map<String, ConfigResource> resources = new LinkedHashMap<>();
        discoverConfigResources(projects, repos, d, resources);

        List<ArchitectureNode> nodes = new ArrayList<>();
        List<ArchitectureEdge> edges = new ArrayList<>();
        Map<String, List<KafkaEvent>> consumers = new HashMap<>();
        Map<String, List<KafkaEvent>> kafkaByService = new HashMap<>();

        // Services, endpoints and local infrastructure evidence.
        for (GitlabProject p : projects.values()) {
            if (isConfigRepo(p) || isEventBus(p)) continue;
            // Always expose every backend GitLab project as a microservice node, even if
            // source loading failed for that repository. The Trace selector is a project
            // selector, so one unavailable/empty repository must not make the microservice
            // disappear from the UI. Endpoint discovery will report the source problem for
            // that project separately.
            String service = serviceId(p);
            String projectGroup = projectGroup(p);
            nodes.add(new ArchitectureNode(service, "MICROSERVICE", p.name(), p.id(), projectGroup, null, p.webUrl(), d));
            RepoModel r = repos.get(p.id());
            if (r == null) continue;
            for (TraceSummary ep : r.endpoints) {
                String eid = endpointNodeId(ep);
                String endpointLabel = ep.httpMethod()+" "+displayEndpointPath(ep.path(), ep.method());
                nodes.add(new ArchitectureNode(eid, "ENDPOINT", endpointLabel+" · "+ep.method(), ep.projectId(), ns(p), ep.file(), ep.path(), d));
                edges.add(edge(service, eid, "EXPOSES", endpointLabel, ep.file(), ep.method(), "HTTP endpoint / controller entry point", 100));
            }

            // Shared configured resources are connected later; code evidence is added now.
            for (Integration i : r.integrations) {
                if (i.type().startsWith("DATABASE") || i.type().startsWith("REDIS")) {
                    String owner = resourceForIntegration(p, r, i, resources);
                    if (owner != null) {
                        ConfigResource cr = resources.get(owner);
                        addResourceNode(nodes, cr, d);
                        edges.add(edge(service, cr.id, i.type(), i.label(), i.file(), i.ownerMethod(), i.details(), 96));
                    } else {
                        String id = i.type().startsWith("REDIS") ? "redis:unknown:"+service : "db:unknown:"+service;
                        ArchitectureNode n = new ArchitectureNode(id, i.type().startsWith("REDIS") ? "REDIS" : "DATABASE", i.type().startsWith("REDIS") ? "Redis · unresolved" : "Database · unresolved", p.id(), ns(p), i.file(), i.details(), d);
                        nodes.add(n);
                        edges.add(edge(service,id,i.type(),i.label(),i.file(),i.ownerMethod(),"No matching domain config resource was found",60));
                    }
                }
            }

            kafkaByService.put(service, r.kafka);
            for (KafkaEvent e : r.kafka) {
                if (e.consume() && e.topic()!=null) consumers.computeIfAbsent(normTopic(e.topic()), k -> new ArrayList<>()).add(e);
            }
        }

        // Configured infrastructure nodes are first-class and shared when their canonical endpoint is equal.
        // Every service gets an edge to the resource configured for that service, even when the
        // static code parser cannot yet identify the exact repository method. This makes the
        // configuration topology visible and lets the trace later attach stronger code evidence.
        for (ConfigResource cr : resources.values()) {
            addResourceNode(nodes, cr, d);
            GitlabProject owner = resolve(serviceIndex, cr.service);
            if (owner != null && !isConfigRepo(owner)) {
                String sid = serviceId(owner);
                edges.add(edge(sid, cr.id, "CONFIGURED_" + cr.type, cr.label, null, null,
                        "Discovered in " + domainConfigDescription(d) + " for " + cr.service, 92));
            }
        }

        // Feign: declaration is not dependency evidence; actual invocation is required.
        for (GitlabProject p : projects.values()) {
            if (isConfigRepo(p) || isEventBus(p)) continue;
            RepoModel r = repos.get(p.id()); if (r == null) continue;
            String source = serviceId(p);
            Map<String,String> fieldTypes = fieldTypes(r.text);
            for (FeignCall fc : r.feignCalls) {
                if (!isFeignActuallyUsed(r, fc, fieldTypes)) continue;
                GitlabProject target = resolve(serviceIndex, resolveTargetName(fc, r, resources));
                if (target == null) {
                    String externalTarget = safe(resolveTargetName(fc, r, resources), safe(fc.target(), "external-service"));
                    String eid = "external:" + norm(externalTarget);
                    nodes.add(new ArchitectureNode(eid, "EXTERNAL_SERVICE", externalTarget + " · external", null, "", fc.file(),
                            "Feign target was not found in the backend GitLab group", d));
                    edges.add(edge(source, eid, "FEIGN_EXTERNAL", fc.clientName()+"."+fc.method(), fc.file(), fc.ownerMethod(),
                            "Actual Java invocation; target is outside the backend project set", 100));
                    continue;
                }
                if (target.id().equals(p.id()) || isConfigRepo(target)) continue;
                String tid = serviceId(target);
                edges.add(edge(source, tid, "FEIGN", fc.clientName()+"."+fc.method(), fc.file(), fc.ownerMethod(),
                        "Actual Java invocation of Feign method; target="+resolveTargetName(fc, r, resources), 100));
            }
        }

        // Kafka producer -> topic -> every matching consumer.
        for (GitlabProject p : projects.values()) {
            if (isConfigRepo(p) || isEventBus(p)) continue;
            RepoModel r = repos.get(p.id()); if (r == null) continue;
            String source = serviceId(p);
            for (KafkaEvent producer : r.kafka) {
                if (producer.consume()) continue;
                String resolvedTopic = producer.topic();
                if (resolvedTopic == null && producer.messageType() != null) resolvedTopic = eventBusTopics.get(normType(producer.messageType()));
                String topicLabel = resolvedTopic == null ? "UNKNOWN · " + safe(producer.messageType(), "message") : resolvedTopic;
                String topicId = kafkaTopicId(resources, topicLabel, d);
                ArchitectureNode topicNode = new ArchitectureNode(topicId,"KAFKA_TOPIC",topicLabel,null,"",producer.file(),producer.details(),d);
                nodes.add(topicNode);
                edges.add(edge(source, topicId, "KAFKA_PRODUCE", topicLabel, producer.file(), producer.ownerMethod(), producer.details(), resolvedTopic == null ? 65 : 100));
                if (resolvedTopic == null) continue;
                for (KafkaEvent consumer : consumers.getOrDefault(normTopic(resolvedTopic), List.of())) {
                    String target = consumer.serviceId();
                    edges.add(edge(topicId,target,"KAFKA_CONSUME",resolvedTopic,consumer.file(),consumer.ownerMethod(),"Topic matched to @KafkaListener",100));
                }
            }
        }

        List<TraceSummary> traces = new ArrayList<>();
        for (RepoModel r : repos.values()) traces.addAll(r.endpoints);
        traces.removeIf(t -> t.projectId()==null || isExcluded(projects.get(t.projectId())));
        traces.sort(Comparator.comparing(TraceSummary::service).thenComparing(TraceSummary::path, Comparator.nullsLast(String::compareTo)));

        nodes = dedupeNodes(nodes);
        edges = dedupeEdges(edges);
        int projectCount=(int)projects.values().stream().filter(p -> !isExcluded(p)).count();
        ArchitectureGraph graph = new ArchitectureGraph(OffsetDateTime.now(), d, projectCount, nodes.size(), edges.size(), nodes, edges, traces);
        DomainCache fresh = new DomainCache(d, graph, repos, projects, resources, consumers, eventBusTopics);
        caches.put(d, fresh);
        persistCache(fresh);
        return graph;
    }

    /**
     * Lightweight, project-scoped endpoint discovery used by the Trace form.
     * This deliberately does not run the full architecture analysis. It lets us
     * prove whether the selected branch contains controller classes and mappings.
     */
    public EndpointDiscoveryResult discoverEndpoints(String domain, Long projectId) {
        String d = normalizeDomain(domain);
        // Endpoint discovery is backed by the same domain cache as the graph.
        // If the cache is empty, build it once from GitLab. Subsequent endpoint
        // selections are served entirely from memory until the user refreshes.
        DomainCache cached = caches.get(d);
        if (cached == null || !isCompleteCache(cached)) {
            analyze(d, false);
            cached = caches.get(d);
        }
        if (cached == null) {
            return new EndpointDiscoveryResult(d, projectId, null, codeRef(d), 0, 0, 0, 0, 0, 0, 0,
                    List.of(), List.of(), List.of("Architecture cache could not be created."));
        }
        GitlabProject project = cached.projects.get(projectId);
        if (project != null && !isBackendProject(project)) {
            return new EndpointDiscoveryResult(d, projectId, project.name(), codeRef(d), 0, 0, 0, 0, 0, 0, 0,
                    List.of(), List.of(), List.of("Only backend group projects are supported in this version."));
        }
        if (project == null) {
            return new EndpointDiscoveryResult(d, projectId, null, codeRef(d), 0, 0, 0, 0, 0, 0, 0,
                    List.of(), List.of(), List.of("Project was not found in the cached GitLab project set."));
        }
        RepoModel repo = cached.repos == null ? null : cached.repos.get(projectId);
        if (repo == null) {
            // A legacy or damaged persisted cache may contain the project catalog but
            // omit its RepoModel. Force one clean rebuild before returning an error.
            log.warn("Repository model missing from domain cache; forcing rebuild. domain={}, projectId={}, project={}",
                    d, projectId, project.name());
            analyze(d, true);
            cached = caches.get(d);
            repo = cached == null || cached.repos == null ? null : cached.repos.get(projectId);
        }
        if (repo == null) {
            return new EndpointDiscoveryResult(d, projectId, project.name(), codeRef(d), 0, 0, 0, 0, 0, 0, 0,
                    List.of(), List.of(), List.of("Project source is still unavailable after rebuilding the domain cache. Check backend logs for repository-task failures."));
        }

        // Recover derived endpoint metadata from persisted source files when an older/stale
        // cache contains the files but its endpoint index is empty. This stays entirely
        // local and avoids forcing a GitLab refresh just to populate the endpoint selector.
        // Rebuild derived metadata from the cached source on every endpoint lookup.
        // This is local (no GitLab calls) and guarantees that endpoint-selector fixes
        // are applied even when a persisted repository model was produced by an older
        // parser or contains only a partial endpoint index. The source cache itself is
        // still reused until Refresh cache is requested.
        if (repo.files != null && !repo.files.isEmpty()) {
            RepoModel rebuilt = rebuildRepoModelFromCachedSources(project, repo);
            if (!rebuilt.endpoints.isEmpty() || !rebuilt.files.isEmpty()) {
                cached.repos.put(projectId, rebuilt);
                repo = rebuilt;
                persistCache(cached);
            }
        }

        final RepoModel selectedRepo = repo;
        List<TraceSummary> endpoints = selectedRepo.endpoints.stream()
                .filter(t -> t.httpMethod() != null && !"REQUEST".equalsIgnoreCase(t.httpMethod()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        endpoints.sort(Comparator.comparing(TraceSummary::path, Comparator.nullsLast(String::compareTo))
                .thenComparing(TraceSummary::httpMethod, Comparator.nullsLast(String::compareTo)));

        int methods = selectedRepo.methods.size();
        int mapped = endpoints.size();
        int controllers = 0;
        List<EndpointDiscoveryResult.ControllerDiagnostic> diagnostics = new ArrayList<>();
        for (Map.Entry<String,String> file : selectedRepo.files.entrySet()) {
            String source = file.getValue();
            if (source == null) continue;
            boolean restController = Pattern.compile("@RestController\\b").matcher(source).find();
            boolean controller = Pattern.compile("@Controller\\b").matcher(source).find();
            if (!restController && !controller) continue;
            controllers++;
            String path = file.getKey();
            List<TraceSummary> fileEndpoints = endpoints.stream().filter(e -> path.equals(e.file())).toList();
            List<String> labels = fileEndpoints.stream()
                    .map(t -> safe(t.httpMethod(), "REQUEST") + " " + safe(t.path(), t.method()))
                    .toList();
            int fileMethods = (int) selectedRepo.methods.stream().filter(m -> path.equals(m.file())).count();
            String classMapping = classMappingBefore(source, 0);
            diagnostics.add(new EndpointDiscoveryResult.ControllerDiagnostic(
                    path, restController, controller, classMapping, fileMethods, fileEndpoints.size(), labels,
                    fileEndpoints.isEmpty() ? "Controller found, but no mapped endpoint was recognized" : fileEndpoints.size() + " endpoint(s) recognized"));
        }
        List<String> warnings = new ArrayList<>();
        if (selectedRepo.files.isEmpty()) {
            warnings.add("No source files are available in the domain cache.");
            if (selectedRepo.sourceError != null && !selectedRepo.sourceError.isBlank()) {
                warnings.add("Repository loading failed for ref " + safe(selectedRepo.ref, codeRef(d)) + ": " + selectedRepo.sourceError);
            }
        }
        if (diagnostics.isEmpty()) warnings.add("No @RestController or @Controller classes were found in the cached source.");
        return new EndpointDiscoveryResult(d, project.id(), project.name(), codeRef(d), selectedRepo.files.size(),
                (int) selectedRepo.files.keySet().stream().filter(x -> x.endsWith(".java")).count(),
                (int) selectedRepo.files.keySet().stream().filter(x -> x.endsWith(".java")).count(),
                controllers, methods, mapped, endpoints.size(), diagnostics, endpoints, warnings);
    }

    private RepoModel rebuildRepoModelFromCachedSources(GitlabProject project, RepoModel existing) {
        RepoModel rebuilt = new RepoModel();
        if (existing == null || existing.files == null) return rebuilt;
        rebuilt.files.putAll(existing.files);
        rebuilt.text = existing.text == null ? String.join("\n", rebuilt.files.values()) : existing.text;
        for (Map.Entry<String,String> e : rebuilt.files.entrySet()) {
            if (e.getKey() != null && e.getKey().endsWith(".java") && e.getValue() != null) {
                parseJava(rebuilt, e.getKey(), e.getValue(), project);
            }
        }
        return rebuilt;
    }

    private String safeException(Exception e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    public TraceDetail trace(String domain, String traceId, boolean refresh) {
        String d = normalizeDomain(domain);
        if (!refresh) {
            TraceDetail persisted = loadPersistedTrace(d, traceId);
            if (persisted != null) return persisted;
        }
        analyze(d, refresh);
        DomainCache cache = caches.get(d);
        if (cache == null) return new TraceDetail(traceId,null,List.of());
        traceCache.set(cache);
        try {
            TraceSummary root = cache.graph.traces().stream().filter(t -> t.id().equals(traceId)).findFirst().orElse(null);
            if (root == null) {
                for (RepoModel repo : cache.repos.values()) {
                    if (repo.endpoints == null) continue;
                    root = repo.endpoints.stream().filter(t -> traceId.equals(t.id())).findFirst().orElse(null);
                    if (root != null) break;
                }
            }
            if (root == null) return new TraceDetail(traceId,null,List.of());
            List<TraceEntry> out = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            walkEndpoint(root, out, visited, 0);
            TraceDetail result = new TraceDetail(traceId, root, out);
            persistTrace(d, result);
            return result;
        } finally {
            traceCache.remove();
        }
    }

    private void walkEndpoint(TraceSummary ep, List<TraceEntry> out, Set<String> visited, int depth) {
        if (depth > MAX_DEPTH) return;
        RepoModel repo = traceCache.get().repos.get(ep.projectId()); if (repo==null) return;
        MethodInfo m = repo.methods.stream().filter(x -> x.name().equals(ep.method()) && x.file().equals(ep.file())).findFirst().orElse(null);
        if (m==null) return;
        String service = serviceId(traceCache.get().projects.get(ep.projectId()));
        // The HTTP endpoint and its controller entry method are one execution node.
        // walkMethod() will emit the endpoint node directly for an HTTP method, avoiding
        // the old duplicate ENDPOINT -> METHOD pair.
        walkMethod(service, repo, m, out, visited, depth);
    }

    private void walkMethod(String service, RepoModel repo, MethodInfo method, List<TraceEntry> out, Set<String> visited, int depth) {
        if (depth > MAX_DEPTH) return;
        boolean endpointEntry = method.http() && method.httpMethod() != null && !"REQUEST".equalsIgnoreCase(method.httpMethod());
        String mid = endpointEntry
                ? "trace:endpoint:"+traceId(serviceProjectId(service), method.file(), method.name())
                : "method:"+service+":"+method.file()+":"+method.name()+":"+method.start();
        if (!visited.add(mid)) return;
        Long pid = serviceProjectId(service);
        List<String> next = new ArrayList<>();
        String label = endpointEntry
                ? method.httpMethod()+" "+displayEndpointPath(resolveConfigPlaceholders(method.httpPath(), traceCache.get()), method.name())+" · "+method.className()+"."+method.name()
                : method.name();
        String kind = endpointEntry ? "ENDPOINT" : "METHOD";
        String details = endpointEntry ? "HTTP controller entry point" : "Java method";
        TraceEntry me = new TraceEntry(mid,pid,service,kind,label,method.file(),method.name(),details,next);
        add(out,me);

        // Explicit integration evidence owned by this method.
        for (Integration i : repo.integrations) {
            if (!sameOwner(i.file(),i.ownerMethod(),method)) continue;
            String rid = resolveIntegrationTraceId(service, repo, i);
            if (rid!=null) {
                next.add(rid);
                if (rid != null) { /* integration remains directly sequenced from the method */ }
                add(out,new TraceEntry(rid,pid,service,i.type(),i.label(),i.file(),method.name(),i.details(),List.of()));
            }
        }

        Map<String,String> fieldTypes = fieldTypes(repo.text);
        Map<String,FeignCall> feign = new HashMap<>();
        for (FeignCall fc:repo.feignCalls) feign.put(fc.clientName()+"."+fc.method(),fc);

        String activeBranch = null;
        Map<String,String> branchNodeIds = new LinkedHashMap<>();
        for (CallInfo call:method.calls()) {
            BranchInfo branch = branchFor(method.branches(), call.position());
            String branchKey = branch == null ? null : branchKey(branch, call.position());
            if (!Objects.equals(activeBranch, branchKey)) {
                activeBranch = branchKey;
                if (branch != null) {
                    String condId = "condition:"+service+":"+method.start()+":"+Math.max(0, branch.thenStart());
                    String branchId = branchNodeIds.computeIfAbsent(branchKey, k -> "branch:"+service+":"+method.start()+":"+Math.max(0, branch.thenStart())+":"+(k.endsWith(":ELSE")?"else":"then"));
                    if (!out.stream().anyMatch(x -> x.id().equals(condId))) {
                        List<String> branchTargets = new ArrayList<>();
                        branchTargets.add(branchId);
                        if (branch.elseStart() >= 0) {
                            String elseId = "branch:"+service+":"+method.start()+":"+Math.max(0, branch.thenStart())+":else";
                            branchNodeIds.putIfAbsent(branch.condition()+":ELSE", elseId);
                            branchTargets.add(elseId);
                        }
                        add(out,new TraceEntry(condId,pid,service,"CONDITION","if ("+branch.condition()+")",method.file(),method.name(),"Conditional branch detected statically",branchTargets));
                        next.add(condId);
                        if (branch.elseStart() >= 0) {
                            String elseId = branchNodeIds.get(branch.condition()+":ELSE");
                            if (!out.stream().anyMatch(x -> x.id().equals(elseId))) {
                                add(out,new TraceEntry(elseId,pid,service,"BRANCH","ELSE branch",method.file(),method.name(),branch.condition(),List.of()));
                            }
                        }
                    }
                    if (!out.stream().anyMatch(x -> x.id().equals(branchId))) {
                        String branchLabel = branchKey.endsWith(":ELSE") ? "ELSE branch" : "THEN branch";
                        add(out,new TraceEntry(branchId,pid,service,"BRANCH",branchLabel,method.file(),method.name(),branch.condition(),List.of()));
                    }
                }
            }
            String receiver=call.receiver();
            String normalizedReceiver = receiver == null ? null : receiver.replaceFirst("^this\\.", "");
            String type = receiver == null ? method.className() : resolveVariableType(method, normalizedReceiver, fieldTypes);
            if (receiver!=null) {
                FeignCall fc=type==null?null:feign.get(simpleType(type)+"."+call.name());
                if (fc!=null && isFeignActuallyUsed(repo,fc,fieldTypes)) {
                    String resolvedTarget = resolveTargetName(fc,repo,traceCache.get().resources);
                    GitlabProject tp=resolve(traceCache.get().serviceIndex(),resolvedTarget);
                    if(tp!=null && !tp.id().equals(pid)) {
                        String fid="feign:"+service+":"+tp.id()+":"+fc.method()+":"+Math.max(0,call.position());
                        TraceSummary target=findEndpoint(tp.id(),fc.pathHint(),fc.httpMethod(),fc.method());
                        String targetEntryId=target==null?null:traceEntryIdForEndpoint(target);
                        if (branchKey != null) addNextToBranch(out, branchNodeIds.get(branchKey), fid);
                        else next.add(fid);
                        List<String> feignNext = targetEntryId==null ? new ArrayList<>() : new ArrayList<>(List.of(targetEntryId));
                        add(out,new TraceEntry(fid,tp.id(),serviceId(tp),"FEIGN",fc.clientName()+"."+fc.method(),fc.file(),fc.ownerMethod(),
                                "Actual call; target="+resolvedTarget+(target==null?" · target API was not matched":" · continuing into "+target.method()),feignNext));
                        if(target!=null) walkEndpoint(target,out,visited,depth+1);
                        continue;
                    }
                    if (tp == null) {
                        String externalTarget = safe(resolvedTarget, safe(fc.target(), "external-service"));
                        String eid = "feign-external:"+service+":"+norm(externalTarget)+":"+fc.method();
                        if (branchKey != null) addNextToBranch(out, branchNodeIds.get(branchKey), eid); else next.add(eid);
                        add(out,new TraceEntry(eid,null,"external","FEIGN_EXTERNAL",fc.clientName()+"."+fc.method(),fc.file(),fc.ownerMethod(),
                                "Actual call; target="+externalTarget+" is outside the backend GitLab group",List.of()));
                        continue;
                    }
                }
            }

            final String targetType = type == null ? null : simpleType(type);
            final String staticReceiverType = (receiver != null && !receiver.isBlank() && Character.isUpperCase(receiver.charAt(0))) ? simpleType(receiver) : null;

            ResolvedMethod resolved = resolveMethodCall(repo, method, call, targetType, staticReceiverType);
            if (resolved != null) {
                MethodInfo target = resolved.method();
                RepoModel targetRepo = resolved.repo();
                String targetService = resolved.service();
                String tid="method:"+targetService+":"+target.file()+":"+target.name()+":"+target.start();
                if (branchKey != null) addNextToBranch(out, branchNodeIds.get(branchKey), tid);
                else next.add(tid);
                walkMethod(targetService,targetRepo,target,out,visited,depth+1);
            }
        }

        // Kafka actions branch into every consumer and continue tracing the consumer method.
        for(KafkaEvent e:repo.kafka) {
            if(!sameOwner(e.file(),e.ownerMethod(),method)) continue;
            if(!e.consume()) {
                String resolvedTopic=e.topic();
                if(resolvedTopic==null && e.messageType()!=null) resolvedTopic=traceCache.get().eventBusTopics.get(normType(e.messageType()));
                String topicLabel=resolvedTopic==null?"UNKNOWN · "+safe(e.messageType(),"message"):resolvedTopic;
                String topicId=kafkaTopicId(traceCache.get().resources,topicLabel,traceCache.get().domain);
                String prodId="trace:kafka-produce:"+service+":"+e.topic()+":"+method.start();
                next.add(prodId);
                add(out,new TraceEntry(prodId,pid,service,"KAFKA_PRODUCE",topicLabel,e.file(),method.name(),e.details()+ (e.messageType()==null?"":" · messageType="+e.messageType()),List.of()));
                if(resolvedTopic==null) continue;
                for(KafkaEvent c:traceCache.get().consumers.getOrDefault(normTopic(resolvedTopic),List.of())) {
                    String cid="trace:kafka-consume:"+c.serviceId()+":"+c.file()+":"+c.ownerMethod();
                    next.add(cid);
                    add(out,new TraceEntry(cid,serviceProjectId(c.serviceId()),c.serviceId(),"KAFKA_CONSUME",c.topic(),c.file(),c.ownerMethod(),"Consumes produced topic",List.of()));
                    GitlabProject cp=traceCache.get().projects.get(serviceProjectId(c.serviceId()));
                    if(cp!=null) {
                        RepoModel cr=traceCache.get().repos.get(cp.id());
                        MethodInfo cm=cr==null?null:cr.methods.stream().filter(x->x.name().equals(c.ownerMethod())&&x.file().equals(c.file())).findFirst().orElse(null);
                        if(cm!=null) walkMethod(c.serviceId(),cr,cm,out,visited,depth+1);
                    }
                }
            }
        }
    }

    /**
     * Resolves a Java call beyond the declaring class. In particular, when the
     * receiver type is an interface, find a concrete class implementing that
     * interface and enter the implementation method. The search is repository-
     * wide because an interface/implementation pair can be split across source
     * sets and because a domain trace can cross service repositories.
     */
    private ResolvedMethod resolveMethodCall(RepoModel callerRepo, MethodInfo caller, CallInfo call,
                                             String targetType, String staticReceiverType) {
        DomainCache cache = traceCache.get();
        if (cache == null) return null;

        String requestedType = targetType != null && !targetType.isBlank() ? simpleType(targetType) : staticReceiverType;

        // Unqualified call: first resolve inside the caller class.
        if (call.receiver() == null || call.receiver().isBlank()) {
            MethodInfo direct = callerRepo.methods.stream()
                    .filter(x -> x.className().equals(caller.className()))
                    .filter(x -> x.name().equals(call.name()))
                    .filter(x -> !sameMethod(x, caller))
                    .min(Comparator.comparingInt(x -> Math.abs(x.start() - call.position())))
                    .orElse(null);
            if (direct != null) {
                String service = serviceIdForRepo(cache, callerRepo);
                return new ResolvedMethod(direct, callerRepo, service);
            }
        }

        if (requestedType == null || requestedType.isBlank()) return null;

        // 1. Prefer a concrete class with this exact name in the caller repo.
        ResolvedMethod exact = findConcreteMethod(cache, callerRepo, requestedType, call.name(), caller);
        if (exact != null) return exact;

        // 2. The receiver may be an interface/superclass. Find an implementation
        //    anywhere in the cached repositories.
        for (Map.Entry<Long,RepoModel> entry : cache.repos.entrySet()) {
            RepoModel candidateRepo = entry.getValue();
            for (ClassDecl c : allClasses(candidateRepo)) {
                if (!implementsOrExtends(candidateRepo, c, requestedType, new HashSet<>())) continue;
                MethodInfo impl = candidateRepo.methods.stream()
                        .filter(x -> x.className().equals(c.name()))
                        .filter(x -> x.name().equals(call.name()))
                        .filter(x -> !sameMethod(x, caller))
                        .min(Comparator.comparingInt(x -> Math.abs(x.start() - call.position())))
                        .orElse(null);
                if (impl != null) {
                    String service = serviceIdForRepo(cache, candidateRepo);
                    return new ResolvedMethod(impl, candidateRepo, service);
                }
            }
        }

        // 3. Finally, if the declared type itself is an interface and its method
        //    exists in the same repository, locate its implementation explicitly.
        for (Map.Entry<Long,RepoModel> entry : cache.repos.entrySet()) {
            RepoModel candidateRepo = entry.getValue();
            for (ClassDecl iface : allClasses(candidateRepo)) {
                if (!iface.isInterface() || !simpleType(iface.name()).equals(requestedType)) continue;
                for (ClassDecl c : allClasses(candidateRepo)) {
                    if (!implementsOrExtends(candidateRepo, c, requestedType, new HashSet<>())) continue;
                    MethodInfo impl = candidateRepo.methods.stream()
                            .filter(x -> x.className().equals(c.name()))
                            .filter(x -> x.name().equals(call.name()))
                            .filter(x -> !sameMethod(x, caller))
                            .findFirst().orElse(null);
                    if (impl != null) return new ResolvedMethod(impl,candidateRepo,serviceIdForRepo(cache,candidateRepo));
                }
            }
        }
        return null;
    }

    private ResolvedMethod findConcreteMethod(DomainCache cache, RepoModel repo, String type, String methodName, MethodInfo caller) {
        MethodInfo m = repo.methods.stream()
                .filter(x -> simpleType(x.className()).equals(type))
                .filter(x -> x.name().equals(methodName))
                .filter(x -> !sameMethod(x, caller))
                .min(Comparator.comparingInt(x -> Math.abs(x.start() - caller.start())))
                .orElse(null);
        return m == null ? null : new ResolvedMethod(m, repo, serviceIdForRepo(cache, repo));
    }

    private boolean implementsOrExtends(RepoModel repo, ClassDecl candidate, String requestedType, Set<String> seen) {
        String requested = simpleType(requestedType);
        if (!seen.add(candidate.name())) return false;
        if (candidate.interfaces().stream().map(this::simpleType).anyMatch(requested::equals)) return true;
        if (simpleType(candidate.superClass()).equals(requested)) return true;
        for (String parent : candidate.interfaces()) {
            ClassDecl pc = findClass(repo, simpleType(parent));
            if (pc != null && implementsOrExtends(repo, pc, requested, seen)) return true;
        }
        ClassDecl sc = findClass(repo, simpleType(candidate.superClass()));
        return sc != null && implementsOrExtends(repo, sc, requested, seen);
    }

    private ClassDecl findClass(RepoModel repo, String name) {
        if (name == null || name.isBlank()) return null;
        return allClasses(repo).stream().filter(c -> simpleType(c.name()).equals(simpleType(name))).findFirst().orElse(null);
    }

    private List<ClassDecl> allClasses(RepoModel repo) {
        if (repo == null) return List.of();
        if (repo.classes != null && !repo.classes.isEmpty()) return repo.classes;
        if (repo.files == null) return List.of();
        List<ClassDecl> out = new ArrayList<>();
        for (Map.Entry<String,String> e : repo.files.entrySet()) {
            if (!e.getKey().endsWith(".java")) continue;
            out.addAll(parseClasses(e.getValue()));
        }
        return out;
    }

    private boolean sameMethod(MethodInfo a, MethodInfo b) {
        return a != null && b != null && Objects.equals(a.file(),b.file()) && a.start()==b.start() && Objects.equals(a.name(),b.name());
    }

    private String serviceIdForRepo(DomainCache cache, RepoModel repo) {
        for (Map.Entry<Long,RepoModel> e : cache.repos.entrySet()) {
            if (e.getValue() == repo) {
                GitlabProject p = cache.projects.get(e.getKey());
                return serviceId(p);
            }
        }
        return "svc:unknown";
    }

    private record ResolvedMethod(MethodInfo method, RepoModel repo, String service) {}

    private BranchInfo branchFor(List<BranchInfo> branches, int position) {
        for (BranchInfo b : branches) {
            if (position >= b.thenStart() && position <= b.thenEnd()) return b;
            if (b.elseStart() >= 0 && position >= b.elseStart() && position <= b.elseEnd()) return b;
        }
        return null;
    }
    private String branchKey(BranchInfo b, int position) {
        return (b.elseStart() >= 0 && position >= b.elseStart() && position <= b.elseEnd())
                ? b.condition()+":ELSE" : b.condition()+":THEN";
    }
    private void addNextToBranch(List<TraceEntry> out, String branchId, String targetId) {
        if (branchId == null) return;
        for (int i=0;i<out.size();i++) {
            TraceEntry x=out.get(i);
            if (!x.id().equals(branchId) || x.next().contains(targetId)) continue;
            List<String> next=new ArrayList<>(x.next()); next.add(targetId);
            out.set(i,new TraceEntry(x.id(),x.projectId(),x.service(),x.kind(),x.label(),x.file(),x.method(),x.details(),next));
            return;
        }
    }

    private String resolveIntegrationTraceId(String service, RepoModel repo, Integration i) {
        if(i.type().startsWith("DATABASE")) {
            String key=resourceForIntegration(serviceProject(service),repo,i,traceCache.get().resources);
            return key==null?"db:unknown:"+service:traceCache.get().resources.get(key).id;
        }
        if(i.type().startsWith("REDIS")) {
            String key=resourceForIntegration(serviceProject(service),repo,i,traceCache.get().resources);
            return key==null?"redis:unknown:"+service:traceCache.get().resources.get(key).id;
        }
        return null;
    }

    private GitlabProject serviceProject(String service) { Long id=serviceProjectId(service); return id==null?null:traceCache.get().projects.get(id); }

    private TraceSummary findEndpoint(Long pid,String path,String httpMethod,String feignMethod) {
        RepoModel r=traceCache.get().repos.get(pid); if(r==null)return null;
        List<TraceSummary> endpoints = r.endpoints == null ? List.of() : r.endpoints;
        if(endpoints.isEmpty()) return null;

        String resolvedWantedPath = resolveConfigPlaceholders(path, traceCache.get());
        String wantedPath = resolvedWantedPath;
        if (wantedPath != null) wantedPath = wantedPath.replaceAll("\\$\\{[^}]+}", "");
        List<TraceSummary> candidates=endpoints.stream()
                .filter(t -> httpMethod==null || httpMethod.isBlank() || httpMethod.equalsIgnoreCase(t.httpMethod()))
                .toList();
        if(candidates.isEmpty()) candidates=endpoints;

        if(wantedPath!=null && !wantedPath.isBlank()) {
            String wanted=normalizeRoute(wantedPath);
            for(TraceSummary t:candidates) {
                String actualPath=resolveConfigPlaceholders(t.path(), traceCache.get());
                String actual=normalizeRoute(actualPath);
                if(actual.equals(wanted)) return t;
            }
            // Feign @RequestMapping commonly supplies a method-relative path while
            // the target controller carries a configured class-level prefix. Match
            // either complete route or a suffix/prefix relationship.
            for(TraceSummary t:candidates) {
                String actual=normalizeRoute(resolveConfigPlaceholders(t.path(), traceCache.get()));
                if(actual.endsWith(wanted) || wanted.endsWith(actual)) return t;
            }
        }

        if(feignMethod!=null && !feignMethod.isBlank()) {
            for(TraceSummary t:candidates) if(feignMethod.equals(t.method())) return t;
        }
        // If the Feign mapping has no useful path, an exact HTTP-method match is
        // still unsafe. Prefer a target method with the same name only.
        return null;
    }

    private String traceEntryIdForEndpoint(TraceSummary endpoint) {
        return endpoint == null ? null : endpoint.id();
    }

    private String normalizeRoute(String path){
        if(path==null)return "/";
        String x=path.replaceAll("\\$\\{[^}]+}","").replaceAll("//+","/").trim();
        if(!x.startsWith("/"))x="/"+x;
        return x.length()>1&&x.endsWith("/")?x.substring(0,x.length()-1):x;
    }

    private void discoverConfigResources(Map<Long,GitlabProject> projects, Map<Long,RepoModel> repos, String domain, Map<String,ConfigResource> out) {
        for(GitlabProject p:projects.values()) {
            if(!isConfigRepo(p)) continue;
            RepoModel r=repos.get(p.id()); if(r==null)continue;
            String configService=null;
            for(Map.Entry<String,String> f:r.files.entrySet()) {
                String path=f.getKey(); String text=f.getValue();
                if(!isYaml(path)&&!path.endsWith(".properties"))continue;
                String service=serviceFromConfigFile(path,text);
                discoverYamlResources(service,text,out,domain);
            }
        }
        // Also read service-local config files when they are present in the code repositories.
        for(GitlabProject p:projects.values()) {
            if(isConfigRepo(p) || isEventBus(p))continue;
            RepoModel r=repos.get(p.id()); if(r==null)continue;
            discoverYamlResources(p.name(),r.text,out,domain);
        }
    }

    private void discoverYamlResources(String service,String text,Map<String,ConfigResource> out,String domain) {
        if(text==null||text.isBlank())return;
        String svc=service==null?"":norm(service);
        // Spring datasource / Oracle / generic JDBC.
        for(String url:findValues(text,"(?:spring\\.datasource\\.url|datasource\\.url|url)\\s*:\\s*(jdbc:[^\\s#]+)")) {
            if(url.startsWith("jdbc:")) addResource(out,"DATABASE","oracle",url,service,"Oracle database",domain);
        }
        for(String uri:findValues(text,"(?:spring\\.data\\.mongodb\\.uri|mongodb\\.uri|mongo\\.uri)\\s*:\\s*([^\\s#]+)")) {
            if(uri.startsWith("mongodb://")||uri.startsWith("mongodb+srv://")) addResource(out,"DATABASE","mongo",uri,service,"MongoDB",domain);
        }
        // Common Mongo host/port form.
        Matcher mh=Pattern.compile("(?m)^\\s*(?:host|uri)\\s*:\\s*(mongodb://[^\\s#]+)").matcher(text);
        while(mh.find()) addResource(out,"DATABASE","mongo",mh.group(1),service,"MongoDB",domain);

        String redisHost=firstValue(text,"(?:spring\\.data\\.redis\\.host|redis\\.host|host)\\s*[:=]\\s*([^\\s#]+)");
        String redisPort=firstValue(text,"(?:spring\\.data\\.redis\\.port|redis\\.port|port)\\s*[:=]\\s*(\\d+)");
        if(redisHost!=null && redisHost.matches("[A-Za-z0-9_.:-]+") && looksLikeRedisContext(text)) addResource(out,"REDIS","redis",redisHost+":"+(redisPort==null?"6379":redisPort),service,"Redis",domain);

        String kafka=firstValue(text,"(?:spring\\.kafka\\.bootstrap-servers|kafka\\.bootstrap-servers|bootstrap-servers)\\s*[:=]\\s*([^\\s#]+)");
        if(kafka!=null) for(String broker:kafka.split(",")) addResource(out,"KAFKA_BROKER","kafka",broker.trim(),service,"Kafka broker",domain);

        String minio=firstValue(text,"(?:endpoint-url|endpoint)\\s*:\\s*(https?://[^\\s#]+)");
        if(minio!=null && looksLikeMinioContext(text)) {
            String bucket=firstValue(text,"bucket-name\\s*:\\s*([^\\s#]+)");
            addResource(out,"MINIO","minio",minio+"|"+(bucket==null?"":bucket),service,"MinIO"+(bucket==null?"":" bucket="+bucket),domain);
        }
    }

    private boolean looksLikeRedisContext(String text){String t=text.toLowerCase(Locale.ROOT);return t.contains("redis")||t.contains("spring.data.redis")||t.contains("redisson");}
    private boolean looksLikeMinioContext(String text){String t=text.toLowerCase(Locale.ROOT);return t.contains("minio")||t.contains("access-key")||t.contains("secret-key")||t.contains("bucket-name");}

    private void addResource(Map<String,ConfigResource> out,String type,String subtype,String canonical,String service,String details,String domain){
        String key=type+":"+subtype+":"+canonicalKey(canonical);
        ConfigResource existing=out.get(key);
        if(existing==null) out.put(key,new ConfigResource(key,type,resourceLabel(type,subtype,canonical),canonical,service,details,domain));
    }

    private void addResourceNode(List<ArchitectureNode> nodes,ConfigResource cr,String domain){
        String type=switch(cr.type){case "DATABASE"->"DATABASE";case "REDIS"->"REDIS";case "KAFKA_BROKER"->"KAFKA_BROKER";case "MINIO"->"MINIO";default->cr.type;};
        nodes.add(new ArchitectureNode(cr.id,type,cr.label,null,"",null,cr.details+" · "+cr.canonical,domain));
    }

    private String resourceForIntegration(GitlabProject p,RepoModel repo,Integration i,Map<String,ConfigResource> resources){
        if(p==null)return null;
        String service=norm(p.name());
        if(i.type().startsWith("REDIS")) {
            return resources.values().stream().filter(r->r.type.equals("REDIS") && (norm(r.service).equals(service)||norm(r.service).contains(service)||service.contains(norm(r.service)))).map(r->r.id).findFirst().orElse(null);
        }
        if(i.type().startsWith("DATABASE")) {
            return resources.values().stream().filter(r->r.type.equals("DATABASE") && (norm(r.service).equals(service)||norm(r.service).contains(service)||service.contains(norm(r.service)))).map(r->r.id).findFirst().orElse(null);
        }
        return null;
    }

    private String resolveTargetName(FeignCall fc,RepoModel repo,Map<String,ConfigResource> resources){
        // Backend routing rule: a placeholder such as
        // ${com.shahrtech.payment.service.app.qabzino-bill-service.url}
        // identifies the GitLab project qabzino-bill-service. Prefer this over
        // @FeignClient(name=...), which may be an uppercase logical name.
        String target = fc.target();
        String url = fc.url();
        for (String raw : List.of(url, target)) {
            if (raw == null || raw.isBlank()) continue;
            Matcher ph=Pattern.compile("\\$\\{([^}:]+)(?::([^}]+))?}").matcher(raw);
            while(ph.find()) {
                String configuredService = serviceNameFromConfigKey(ph.group(1));
                if(configuredService != null && !configuredService.isBlank()) return configuredService.trim();
            }
            String resolved = resolveConfigPlaceholders(raw, traceCache.get());
            if (resolved != null && !resolved.equals(raw) && !resolved.contains("${")) {
                String project = projectNameFromResolvedFeignUrl(resolved);
                if(project != null) return project;
                return resolved.trim();
            }
        }
        return target == null || target.isBlank() ? null : target.trim();
    }

    private String projectNameFromResolvedFeignUrl(String value) {
        if(value==null || value.isBlank()) return null;
        try {
            URI uri=URI.create(value.trim());
            String path=uri.getPath();
            if(path!=null) {
                for(String part:path.split("/")) {
                    if(part!=null && part.matches("[A-Za-z0-9][A-Za-z0-9._-]*-service")) return part;
                }
            }
            String host=uri.getHost();
            if(host!=null) {
                String h=host.split("\\.")[0];
                if(h.matches("[A-Za-z0-9][A-Za-z0-9._-]*-service")) return h;
            }
        } catch(Exception ignored) {}
        return null;
    }

    /**
     * Resolve Spring-style placeholders from the domain's config repository.
     * This is deliberately based on the actual config-repo files loaded for the
     * selected domain, not on the caller project's application.yml.
     */
    private String resolveConfigPlaceholders(String value, DomainCache cache) {
        if (value == null || value.isBlank() || cache == null) return value;
        String current = value;
        for (int pass = 0; pass < 8; pass++) {
            Matcher m = Pattern.compile("\\$\\{([^}:]+)(?::([^}]+))?}").matcher(current);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                String key = m.group(1);
                String fallback = m.group(2);
                String resolved = findConfigProperty(cache, key);
                if ((resolved == null || resolved.isBlank()) && fallback != null) resolved = fallback;
                if (resolved != null && !resolved.equals(m.group(0))) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(resolved));
                    changed = true;
                } else {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                }
            }
            m.appendTail(sb);
            String next = sb.toString();
            if (!changed || next.equals(current)) return next;
            current = next;
        }
        return current;
    }

    private String findConfigProperty(DomainCache cache, String key) {
        if (key == null || key.isBlank()) return null;
        for (Map.Entry<Long,RepoModel> entry : cache.repos.entrySet()) {
            GitlabProject project = cache.projects.get(entry.getKey());
            if (project == null || !isConfigRepo(project)) continue;
            RepoModel repo = entry.getValue();
            if (repo == null || repo.files == null) continue;
            for (Map.Entry<String,String> file : repo.files.entrySet()) {
                String path = file.getKey();
                String text = file.getValue();
                if (text == null || text.isBlank()) continue;
                if (path != null && path.endsWith(".properties")) {
                    String v = propertyValue(text, key);
                    if (v != null) return stripYamlQuotes(resolveConfigPlaceholders(v, cache));
                } else if (isYaml(path)) {
                    Map<String,String> flat = flattenYamlProperties(text);
                    String v = flat.get(key);
                    if (v != null) return stripYamlQuotes(v);
                }
            }
        }
        return null;
    }

    private Map<String,String> flattenYamlProperties(String text) {
        Map<String,String> out = new LinkedHashMap<>();
        if (text == null) return out;
        List<String> keys = new ArrayList<>();
        List<Integer> indents = new ArrayList<>();
        for (String raw : text.replace("\r", "").split("\n")) {
            if (raw.isBlank() || raw.trim().startsWith("#") || raw.trim().startsWith("-")) continue;
            int indent = 0;
            while (indent < raw.length() && raw.charAt(indent) == ' ') indent++;
            String line = raw.trim();
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String key = line.substring(0, colon).trim();
            String val = line.substring(colon + 1).trim();
            if (key.isBlank()) continue;
            while (!indents.isEmpty() && indent <= indents.get(indents.size()-1)) {
                indents.remove(indents.size()-1);
                keys.remove(keys.size()-1);
            }
            String full = String.join(".", keys.isEmpty() ? List.of(key) : concat(keys, key));
            if (!val.isBlank() && !val.equals("|")) out.put(full, stripYamlQuotes(val));
            if (val.isBlank() || val.equals("|")) {
                keys.add(key);
                indents.add(indent);
            }
        }
        return out;
    }

    private List<String> concat(List<String> keys, String key) {
        List<String> result = new ArrayList<>(keys);
        result.add(key);
        return result;
    }

    private String stripYamlQuotes(String value) {
        if (value == null) return null;
        String v = value.trim();
        if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
            return v.substring(1, v.length()-1);
        }
        return v;
    }

    private String serviceNameFromConfigKey(String key){
        if(key==null)return null;
        String[] parts=key.split("\\.");
        for(int i=0;i<parts.length-1;i++) {
            if("app".equalsIgnoreCase(parts[i]) && i+1<parts.length) return parts[i+1];
        }
        return null;
    }

    private boolean isFeignActuallyUsed(RepoModel repo,FeignCall fc,Map<String,String> fieldTypes){
        for(MethodInfo m:repo.methods) for(CallInfo c:m.calls()) if(c.receiver()!=null && fc.clientName().equals(fieldTypes.get(c.receiver())) && fc.method().equals(c.name())) return true;
        return false;
    }

    private RepoModel readRepo(GitlabProject p,String ref,boolean configOnly){
        List<GitlabRepositoryTreeItem> tree;
        RepoModel r = new RepoModel();
        r.ref = ref;
        try {
            tree = gitlab.getRepositoryTree(p.id(), ref);
            if (tree == null) tree = List.of();
            r.treeEntries = tree.size();
            log.info("Repository tree loaded: projectId={}, project={}, ref={}, entries={}",
                    p.id(), p.name(), ref, tree.size());
        } catch (Exception e) {
            r.sourceError = e.getClass().getSimpleName() + ": " + safeException(e);
            log.error("Unable to load repository tree: projectId={}, project={}, ref={}, message={}",
                    p.id(), p.name(), ref, e.getMessage(), e);
            return r;
        }
        List<GitlabRepositoryTreeItem> fileItems=tree.stream()
                .filter(x->"blob".equals(x.type())&&x.id()!=null&&x.path()!=null)
                .filter(x->configOnly?isConfigFile(x.path()):(x.path().endsWith(".java")||isConfigFile(x.path())))
                .sorted(Comparator.comparingInt((GitlabRepositoryTreeItem x) -> isLikelyControllerSource(x.path()) ? 0 : 1)
                        .thenComparing(GitlabRepositoryTreeItem::path))
                .limit(MAX_FILES).toList();
        Map<String,String> files=new LinkedHashMap<>();
        for(GitlabRepositoryTreeItem item:fileItems){
            try{String source=gitlab.getBlobFile(p.id(),item.id());
                if(source!=null&&source.length()<=MAX_FILE_CHARS)files.put(item.path(),source);
            } catch (Exception e) {
                log.warn("Unable to download GitLab blob: projectId={}, project={}, ref={}, path={}, sha={}, message={}",
                        p.id(), p.name(), ref, item.path(), item.id(), e.getMessage());
            }
        }
        r.files=files;
        r.text=String.join("\n",files.values());
        log.info("Repository source loaded: projectId={}, project={}, ref={}, treeEntries={}, candidateFiles={}, loadedFiles={}, javaFiles={}",
                p.id(), p.name(), ref, r.treeEntries, fileItems.size(), files.size(),
                files.keySet().stream().filter(path -> path.endsWith(".java")).count());
        if (!configOnly) {

            for (var e : files.entrySet()) {

                if (!e.getKey().endsWith(".java")) {
                    continue;
                }

                try {

                    parseJava(r, e.getKey(), e.getValue(), p);

                } catch (Exception ex) {

                    log.error(
                            "JAVA PARSING FAILED: project={}, projectId={}, file={}, size={}, error={}",
                            p.name(),
                            p.id(),
                            e.getKey(),
                            e.getValue() == null ? 0 : e.getValue().length(),
                            ex.getMessage(),
                            ex
                    );

                }
            }
        }
        return r;
    }

    private void parseJava(RepoModel r,String file,String s,GitlabProject p){
        List<ClassDecl> classes = parseClasses(s);
        r.classes.addAll(classes);
        List<MethodInfo> methods=new ArrayList<>();
        Matcher mm=Pattern.compile("(?m)^(?:\\s*@[^\\n]+\\n\\s*)*(?:public|private|protected|static|final|synchronized|default|\\s)+[\\w<>?,.\\[\\]]+\\s+(\\w+)\\s*\\([^;{}]*\\)\\s*(?:throws [^{]+)?\\{").matcher(s);
        while(mm.find()){
            String name=mm.group(1);int end=braceEnd(s,mm.end()-1);String body=s.substring(mm.end(),Math.min(end,s.length()));
            List<CallInfo> calls=new ArrayList<>();
            Matcher qc=Pattern.compile("\\b([A-Za-z_]\\w*)\\s*\\.\\s*([A-Za-z_]\\w*)\\s*\\(").matcher(body);while(qc.find())calls.add(new CallInfo(qc.group(1),qc.group(2),qc.start()));
            Matcher dc=Pattern.compile("(?<![.\\w])([A-Za-z_]\\w*)\\s*\\(").matcher(body);while(dc.find())calls.add(new CallInfo(null,dc.group(1),dc.start()));
            calls.sort(Comparator.comparingInt(CallInfo::position));
            List<BranchInfo> branches=parseBranches(body);
            String before=s.substring(Math.max(0,mm.start()-1200),mm.start());
            Mapping mapping=resolveMapping(before);
            boolean http=mapping!=null;
            ClassDecl owner = classAt(classes, mm.start());
            String className = owner == null ? "" : owner.name();
            String classPrefix = owner == null ? "" : owner.mappingPrefix();
            Map<String,String> variableTypes = new LinkedHashMap<>();
            if (owner != null) variableTypes.putAll(owner.fieldTypes());
            variableTypes.putAll(parameterTypes(s.substring(mm.start(), Math.min(mm.end(), s.length()))));
            variableTypes.putAll(localVariableTypes(body));
            String path=http?joinPaths(classPrefix,mapping.path):null, verb=http?mapping.verb:null;
            boolean concreteHttp = http && verb != null && !"REQUEST".equalsIgnoreCase(verb);
            boolean controllerClass = owner != null && isControllerClass(s, owner);
            MethodInfo mi=new MethodInfo(name,file,mm.start(),calls,branches,concreteHttp,path,verb,className,variableTypes);methods.add(mi);
            if(concreteHttp && controllerClass) {
                for (Mapping candidate : resolveMappings(before)) {
                    if (candidate.verb() == null || "REQUEST".equalsIgnoreCase(candidate.verb())) continue;
                    String endpointPath = joinPaths(classPrefix, candidate.path());
                    r.endpoints.add(new TraceSummary(
                            traceId(p.id(), file, name+":"+candidate.verb()+":"+endpointPath),
                            p.id(), serviceId(p), name, candidate.verb(), endpointPath, file));
                }
            }
        }
        r.methods.addAll(methods);

        Matcher fc=Pattern.compile("@FeignClient\\s*\\(([^)]*)\\)",Pattern.DOTALL).matcher(s);
        while(fc.find()){
            String a=fc.group(1);String target=val(a,"name");if(target==null)target=val(a,"value");if(target==null){Matcher sh=Pattern.compile("^\\s*\\\"([^\\\"]+)\\\"").matcher(a);if(sh.find())target=sh.group(1);}
            String url=val(a,"url");
            Matcher im=Pattern.compile("(?:interface|class)\\s+(\\w+)").matcher(s.substring(fc.end(),Math.min(s.length(),fc.end()+700)));String client=im.find()?im.group(1):"FeignClient";
            int nb=s.indexOf('{',fc.end());if(nb<=fc.end())continue;int close=braceEnd(s,nb);String block=s.substring(nb,Math.min(close,s.length()));
            Matcher fm=Pattern.compile("(?:[\\w<>?,.\\[\\]]+\\s+)+(\\w+)\\s*\\(([^)]*)\\)\\s*;").matcher(block);
            while(fm.find()){
                String mn=fm.group(1);String pb=block.substring(Math.max(0,fm.start()-900),fm.start());Mapping mp=resolveMapping(pb);
                r.feignCalls.add(new FeignCall(client,mn,target,url,file,mp==null?null:mp.path,mp==null?null:mp.verb,methodAt(methods,fc.start())));
            }
        }
        // Standard KafkaTemplate producers with explicit topic.
        Matcher kp=Pattern.compile("(?:kafkaTemplate|KafkaTemplate|template)\\s*\\.\\s*(?:send|sendDefault)\\s*\\(\\s*\"([^\"]+)\"").matcher(s);while(kp.find())r.kafka.add(new KafkaEvent(false,kp.group(1),null,file,methodAt(methods,kp.start()),serviceId(p),"KafkaTemplate producer"));
        // Shahrtech EventBus: MessageProducer.sendMessage(message). The topic is selected by the message type inside event-bus v4.3.8.
        Matcher mp=Pattern.compile("\\b([A-Za-z_]\\w*)\\s*\\.\\s*sendMessage\\s*\\(\\s*([A-Za-z_]\\w*)\\s*\\)").matcher(s);while(mp.find()){
            String receiver=mp.group(1), variable=mp.group(2); String receiverType=fieldTypes(s).get(receiver);
            if(receiverType!=null && receiverType.equals("MessageProducer")){
                String messageType=resolveVariableType(s,variable,mp.start());
                r.kafka.add(new KafkaEvent(false,null,messageType,file,methodAt(methods,mp.start()),serviceId(p),"EventBus MessageProducer.sendMessage(message)"));
            }
        }
        Matcher kl=Pattern.compile("@KafkaListener\\s*\\(([^)]*)\\)",Pattern.DOTALL).matcher(s);while(kl.find()){String topic=val(kl.group(1),"topics");if(topic==null)topic=val(kl.group(1),"topic");if(topic==null)topic=val(kl.group(1),"topicPattern");if(topic!=null){Matcher q=Pattern.compile("\\\"([^\\\"]+)\\\"").matcher(topic);if(q.find())topic=q.group(1);r.kafka.add(new KafkaEvent(true,topic,null,file,methodAfterAnnotation(methods,s,kl.end()),serviceId(p),"Kafka consumer"));}}
        Matcher rr=Pattern.compile("(?:redisTemplate|stringRedisTemplate|redisOperations|redisson|redisClient)\\s*\\.\\s*([A-Za-z_]\\w*)\\s*\\(").matcher(s);while(rr.find())r.integrations.add(new Integration("REDIS_"+rr.group(1).toUpperCase(Locale.ROOT),rr.group(1),file,methodAt(methods,rr.start()),"Redis operation"));
        Matcher db=Pattern.compile("(?:\\b(\\w*[Rr]epository)\\s*\\.|jdbcTemplate\\s*\\.|entityManager\\s*\\.)\\s*(save|saveAll|findBy\\w+|findAll|findOne|delete|deleteBy\\w+|update|query|queryForObject|persist|merge|remove|createQuery|execute)\\s*\\(").matcher(s);while(db.find())r.integrations.add(new Integration("DATABASE_"+classifyDbOperation(db.group(2)),db.group(2),file,methodAt(methods,db.start()),"Database operation"));
    }

    private String resolveVariableType(String source,String variable,int beforePos){
        String prefix=source.substring(0,Math.min(beforePos,source.length()));
        Matcher param=Pattern.compile("(?:final\\s+)?([A-Za-z_]\\w*(?:<[^>]+>)?)\\s+"+Pattern.quote(variable)+"\\s*(?:[,)=;])").matcher(prefix);
        String type=null; while(param.find()) type=param.group(1);
        Matcher decl=Pattern.compile("\\b([A-Za-z_]\\w*(?:<[^>]+>)?)\\s+"+Pattern.quote(variable)+"\\s*=\\s*new\\s+([A-Za-z_]\\w*)").matcher(prefix);
        while(decl.find()) type=decl.group(2);
        return type==null?null:type.replaceAll("<.*>","");
    }

    private Map<String,String> discoverEventBusTopics(String text){
        Map<String,String> out=new HashMap<>(); if(text==null)return out;
        // Common registry/map forms: SomeMessage.class -> "some.topic".
        Matcher map=Pattern.compile("([A-Za-z_]\\w*)\\.class\\s*[,=:]\\s*\"([^\"]+)\"").matcher(text); while(map.find()) out.put(normType(map.group(1)),map.group(2));
        // if (message instanceof SomeMessage) ... "some.topic"
        Matcher iff=Pattern.compile("instanceof\\s+([A-Za-z_]\\w*)[\\s\\S]{0,500}?\"([A-Za-z0-9_.:-]+)\"").matcher(text); while(iff.find()) out.putIfAbsent(normType(iff.group(1)),iff.group(2));
        // switch(message.getClass().getSimpleName()) { case "SomeMessage": return "topic"; }
        Matcher sw=Pattern.compile("case\\s+\"([A-Za-z_]\\w*)\"[\\s\\S]{0,500}?\"([A-Za-z0-9_.:-]+)\"").matcher(text); while(sw.find()) out.putIfAbsent(normType(sw.group(1)),sw.group(2));
        // Annotation on message classes.
        Matcher ann=Pattern.compile("@(?!KafkaListener)(?:Topic|KafkaTopic)\\s*\\(\\s*\"([^\"]+)\"\\s*\\)[\\s\\S]{0,300}?(?:class|record)\\s+([A-Za-z_]\\w*)").matcher(text); while(ann.find()) out.putIfAbsent(normType(ann.group(2)),ann.group(1));
        return out;
    }

    private String normType(String s){return s==null?"":s.replaceAll(".*\\.","").replaceAll("[^A-Za-z0-9]","").toLowerCase(Locale.ROOT);}

    private String classifyDbOperation(String op){String x=op.toLowerCase(Locale.ROOT);if(x.startsWith("save")||x.startsWith("delete")||x.equals("update")||x.equals("persist")||x.equals("merge")||x.equals("remove")||x.equals("execute"))return "WRITE";return "READ";}

    private List<BranchInfo> parseBranches(String body) {
        List<BranchInfo> out = new ArrayList<>();
        Matcher m = Pattern.compile("\\bif\\s*\\(([^)]*)\\)\\s*\\{").matcher(body);
        while (m.find()) {
            int open = body.indexOf('{', m.start());
            if (open < 0) continue;
            int close = braceEnd(body, open);
            int elseStart = -1, elseEnd = -1;
            Matcher em = Pattern.compile("\\G\\s*else\\s*\\{").matcher(body);
            em.region(close + 1, body.length());
            if (em.find()) {
                int eo = body.indexOf('{', em.start());
                elseStart = eo + 1;
                elseEnd = braceEnd(body, eo);
            } else {
                Matcher es = Pattern.compile("\\G\\s*else\\s+if\\s*\\(").matcher(body);
                es.region(close + 1, body.length());
                if (es.find()) { elseStart = es.start(); elseEnd = es.end(); }
            }
            out.add(new BranchInfo(m.group(1).trim(), open + 1, close, elseStart, elseEnd));
        }
        return out;
    }

    private boolean isLikelyControllerSource(String path){
        if(path==null) return false;
        String x=path.toLowerCase(Locale.ROOT);
        return x.endsWith("controller.java") || x.contains("/controller/") || x.contains("\\controller\\");
    }

    private boolean isControllerClass(String source, ClassDecl owner){
        if(source==null || owner==null) return false;
        int from=Math.max(0,owner.start()-1200);
        String before=source.substring(from,owner.start());
        return Pattern.compile("@(RestController|Controller)\\b").matcher(before).find();
    }

    private Mapping resolveMapping(String before){
        List<Mapping> all=resolveMappings(before);
        return all.isEmpty()?null:all.get(all.size()-1);
    }

    private List<Mapping> resolveMappings(String before){
        List<Mapping> out=new ArrayList<>();
        Matcher m=Pattern.compile("@(GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping)\\s*(?:\\(([^)]*)\\))?",Pattern.DOTALL).matcher(before);
        while(m.find()){
            String ann=m.group(1),args=m.group(2)==null?"":m.group(2);
            String verb=switch(ann){case"GetMapping"->"GET";case"PostMapping"->"POST";case"PutMapping"->"PUT";case"DeleteMapping"->"DELETE";case"PatchMapping"->"PATCH";default->requestVerb(args);};
            if(verb==null)verb="REQUEST";
            List<String> paths=quotedValues(args);
            if(paths.isEmpty()) paths=List.of("/");
            for(String path:paths) out.add(new Mapping(verb,path));
        }
        return out;
    }

    private List<String> quotedValues(String s){
        List<String> out=new ArrayList<>();
        if(s==null)return out;
        Matcher m=Pattern.compile("\"([^\"]*)\"").matcher(s);
        while(m.find())out.add(m.group(1));
        return out;
    }

    private String requestVerb(String args){Matcher m=Pattern.compile("RequestMethod\\.(\\w+)").matcher(args);return m.find()?m.group(1):"REQUEST";}
    private String firstQuoted(String s){Matcher m=Pattern.compile("\"([^\"]*)\"").matcher(s);return m.find()?m.group(1):null;}

    private String classMappingBefore(String source,int classStart){
        int from=Math.max(0,classStart-1000);
        String before=source.substring(from,classStart);
        Matcher m=Pattern.compile("@RequestMapping\\s*(?:\\(([^)]*)\\))?",Pattern.DOTALL).matcher(before);
        String path=null;
        while(m.find()){String x=firstQuoted(m.group(1)==null?"":m.group(1));if(x!=null)path=x;}
        return path==null?"":path;
    }
    private String joinPaths(String prefix,String path){
        String a=prefix==null?"":prefix.trim(), b=path==null?"":path.trim();
        if(a.isEmpty())return b.isEmpty()?"/":b;
        if(b.isEmpty()||b.equals("/"))return a.startsWith("/")?a:"/"+a;
        return (a.startsWith("/")?a:"/"+a).replaceAll("/$","")+"/"+(b.startsWith("/")?b.substring(1):b);
    }

    private Map<String,String> fieldTypes(String text){Map<String,String> r=new HashMap<>();Matcher m=Pattern.compile("(?:private|protected|public|final|static|\\s)+(?:final\\s+)?([A-Za-z_]\\w*(?:<[^>]+>)?)\\s+([A-Za-z_]\\w*)\\s*;").matcher(text);while(m.find())r.put(m.group(2),m.group(1).replaceAll("<.*>",""));return r;}

    private String simpleType(String type){
        if(type==null)return null;
        String t=type.replaceAll("<.*>","").trim();
        int dot=t.lastIndexOf('.');
        return dot>=0?t.substring(dot+1):t;
    }

    private String resolveVariableType(MethodInfo method,String variable,Map<String,String> repoFields){
        if(variable==null)return null;
        String v=variable.replaceFirst("^this\\.","");
        String local=method.variableTypes()==null?null:method.variableTypes().get(v);
        if(local!=null)return simpleType(local);
        String field=repoFields.get(v);
        return simpleType(field);
    }

    private Map<String,String> parameterTypes(String signature){
        Map<String,String> out=new LinkedHashMap<>();
        if(signature==null)return out;
        int open=signature.indexOf('('), close=signature.lastIndexOf(')');
        if(open<0 || close<=open)return out;
        String params=signature.substring(open+1,close);
        for(String raw:params.split(",")){
            String x=raw.trim();
            if(x.isEmpty())continue;
            x=x.replaceAll("@\\w+(?:\\([^)]*\\))?\\s*","");
            x=x.replace("final ","").trim();
            Matcher m=Pattern.compile("(.+?)\\s+([A-Za-z_]\\w*)$").matcher(x);
            if(m.find()) out.put(m.group(2),simpleType(m.group(1)));
        }
        return out;
    }

    private Map<String,String> localVariableTypes(String body){
        Map<String,String> out=new LinkedHashMap<>();
        if(body==null)return out;
        Matcher ctor=Pattern.compile("\\b([A-Za-z_]\\w*(?:<[^>]+>)?)\\s+([A-Za-z_]\\w*)\\s*=\\s*new\\s+([A-Za-z_]\\w*)").matcher(body);
        while(ctor.find()) out.put(ctor.group(2), simpleType(ctor.group(3)));
        Matcher decl=Pattern.compile("\\b([A-Za-z_]\\w*(?:<[^>]+>)?)\\s+([A-Za-z_]\\w*)\\s*(?=[=;,)]|$)").matcher(body);
        while(decl.find()){
            String type=decl.group(1), name=decl.group(2);
            if(!Set.of("if","for","while","switch","return","new","throw","catch","else","try","finally","case").contains(type)) out.putIfAbsent(name,simpleType(type));
        }
        return out;
    }

    private List<ClassDecl> parseClasses(String source){
        List<ClassDecl> out=new ArrayList<>();
        Matcher m=Pattern.compile("(?m)(?:public\\s+|protected\\s+|private\\s+|static\\s+|final\\s+|abstract\\s+|sealed\\s+|non-sealed\\s+)*(class|interface|record|enum)\\s+([A-Za-z_]\\w*)(?:\\s+extends\\s+([A-Za-z_][\\w.]*))?(?:\\s+implements\\s+([^\\{]+))?").matcher(source);
        while(m.find()){
            String kind=m.group(1), name=m.group(2), superClass=m.group(3);
            List<String> interfaces=new ArrayList<>();
            if(m.group(4)!=null) for(String x:m.group(4).split(",")) interfaces.add(simpleTypeStatic(x.trim()));
            int open=source.indexOf('{',m.end());
            if(open<0)continue;
            int end=braceEnd(source,open);
            String prefix=classMappingBefore(source,m.start());
            String segment=source.substring(open+1,Math.min(end,source.length()));
            Map<String,String> fields=new LinkedHashMap<>();
            Matcher fm=Pattern.compile("(?:private|protected|public|static|final|volatile|transient|\\s)+(?:final\\s+)?([A-Za-z_]\\w*(?:<[^>]+>)?)\\s+([A-Za-z_]\\w*)\\s*(?:=|;)").matcher(segment);
            while(fm.find()) fields.put(fm.group(2),simpleType(fm.group(1)));
            out.add(new ClassDecl(name,m.start(),end,prefix,fields,"interface".equals(kind),simpleTypeStatic(superClass),interfaces));
        }
        return out;
    }

    private static String simpleTypeStatic(String s){
        if(s==null)return "";
        String x=s.trim().replaceAll("<.*>","");
        int space=x.lastIndexOf(' '); if(space>=0)x=x.substring(space+1);
        int dot=x.lastIndexOf('.'); return dot>=0?x.substring(dot+1):x;
    }

    private ClassDecl classAt(List<ClassDecl> classes,int position){
        ClassDecl best=null;
        for(ClassDecl c:classes) if(position>=c.start() && position<=c.end() && (best==null || c.start()>best.start())) best=c;
        return best;
    }

    private boolean sameOwner(String file,String owner,MethodInfo method){return Objects.equals(file,method.file()) && Objects.equals(owner,method.name());}

    private String methodAfterAnnotation(List<MethodInfo> ms,String s,int pos){MethodInfo best=null;for(MethodInfo m:ms)if(m.start()>=pos&&(best==null||m.start()<best.start()))best=m;return best==null?methodAt(ms,pos):best.name();}
    private String methodAt(List<MethodInfo> ms,int pos){MethodInfo best=null;for(MethodInfo m:ms)if(m.start()<=pos&&(best==null||m.start()>best.start()))best=m;return best==null?"<unknown>":best.name();}
    private int braceEnd(String s,int open){int d=0;boolean str=false;char q=0;for(int i=open;i<s.length();i++){char c=s.charAt(i);if(str){if(c==q&&(i==0||s.charAt(i-1)!='\\'))str=false;continue;}if(c=='\"'||c=='\''){str=true;q=c;}else if(c=='{')d++;else if(c=='}'&&--d==0)return i;}return s.length();}
    private String val(String a,String key){
        if(a==null || key==null) return null;
        Matcher m=Pattern.compile("(?:^|,)\\s*"+Pattern.quote(key)+"\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')",Pattern.DOTALL).matcher(a);
        if(m.find()) return m.group(1)!=null?m.group(1):m.group(2);
        return null;
    }

    private String propertyValue(String text,String key){Matcher m=Pattern.compile("(?m)^\\s*"+Pattern.quote(key)+"\\s*[:=]\\s*([^#\\n]+)").matcher(text);return m.find()?m.group(1).trim().replaceAll("^[\\\"]|[\\\"]$",""):null;}
    private List<String> findValues(String text,String regex){List<String> out=new ArrayList<>();Matcher m=Pattern.compile("(?m)"+regex,Pattern.CASE_INSENSITIVE).matcher(text);while(m.find())out.add(m.group(1).trim().replaceAll("^[\\\"]|[\\\"]$",""));return out;}
    private String firstValue(String text,String regex){List<String>x=findValues(text,regex);return x.isEmpty()?null:x.get(0);}

    private String serviceFromConfigFile(String path,String text){String base=path.replace('\\','/');base=base.substring(base.lastIndexOf('/')+1);base=base.replaceFirst("\\.(ya?ml|properties)$","");return base;}

    private String domainConfigDescription(String d){return switch(d){case "sit"->"config-repo-dev/SIT";case "uat"->"config-repo-prod/UAT";default->"config-repo-prod/PROD";};}
    private String codeRef(String d){return d.toUpperCase(Locale.ROOT);}
    private String configRefFor(GitlabProject p,String d){String n=norm(p.name());if(n.equals("configrepodev"))return "SIT";if(n.equals("configrepoprod"))return d.equals("uat")?"UAT":"PROD";return d.toUpperCase(Locale.ROOT);}

    private List<GitlabProject> loadProjects(){
        Map<Long,GitlabProject> m=new LinkedHashMap<>();

        // Primary discovery: enumerate groups and include subgroups.
        for(int page=1;;page++){
            List<GitlabGroup> gs=gitlab.getGroups(page);
            if(gs.isEmpty()) break;
            for(GitlabGroup g:gs){
                for(int pp=1;;pp++){
                    List<GitlabProject> ps=gitlab.getGroupProjects(g.id(),pp);
                    if(ps.isEmpty()) break;
                    ps.forEach(p->m.putIfAbsent(p.id(),p));
                }
            }
        }

        // Secondary discovery: GitLab's global project endpoint is important for
        // installations where subgroup visibility on /groups/:id/projects is
        // incomplete. We union both sources and later enforce the backend boundary.
        for(int page=1;;page++){
            List<GitlabProject> ps;
            try { ps=gitlab.getProjects(page); }
            catch(Exception e) {
                log.warn("Global GitLab project discovery failed on page {}: {}",page,e.getMessage());
                break;
            }
            if(ps.isEmpty()) break;
            ps.forEach(p->m.putIfAbsent(p.id(),p));
        }
        return new ArrayList<>(m.values());
    }
    private Map<String,GitlabProject> buildServiceIndex(Collection<GitlabProject> ps){Map<String,GitlabProject> m=new HashMap<>();for(GitlabProject p:ps){if(!isBackendProject(p))continue;m.putIfAbsent(norm(p.name()),p);m.putIfAbsent(norm(p.path()),p);m.putIfAbsent(norm(serviceId(p)),p);}return m;}
    private GitlabProject resolve(Map<String,GitlabProject> idx,String x){
        if(x==null || x.isBlank()) return null;
        String n=norm(x);
        GitlabProject p=idx.get(n);
        if(p!=null) return p;
        if(n.endsWith("service")) {
            p=idx.get(n.substring(0,n.length()-7));
            if(p!=null) return p;
        }
        for(GitlabProject candidate:idx.values()) {
            if(!isBackendProject(candidate)) continue;
            if(norm(candidate.name()).equals(n) || norm(candidate.path()).equals(n)) return candidate;
        }
        return null;
    }
    private Map<String,GitlabProject> serviceIndex(){return traceCache.get().serviceIndex();}
    private Long serviceProjectId(String service){if(service==null)return null;String n=service.replace("svc:","");try{return Long.valueOf(n);}catch(Exception ignored){}return null;}

    private String serviceId(GitlabProject p){return p==null?"svc:unknown":"svc:"+p.id();}
    private String ns(GitlabProject p){return p==null||p.namespace()==null?"":p.namespace().name();}
    private String projectGroup(GitlabProject p){
        if(p==null) return "";
        String name=p.namespace()==null?"":p.namespace().name();
        String path=p.namespace()==null?"":p.namespace().fullPath();
        String hay=(name+"/"+path).toLowerCase(Locale.ROOT);
        if(hay.matches(".*(^|/)backend-cms(-|/|$).*")) return "Backend-CMS";
        if(hay.matches(".*(^|/)frontend(-|/|$).*")) return "frontend";
        if(hay.matches(".*(^|/)pipelines(-|/|$).*")) return "pipelines";
        if(hay.matches(".*(^|/)backend(-|/|$).*")) return "backend";
        if("backend".equalsIgnoreCase(name) || "backend".equalsIgnoreCase(path)) return "backend";
        if("frontend".equalsIgnoreCase(name) || "frontend".equalsIgnoreCase(path)) return "frontend";
        if("pipelines".equalsIgnoreCase(name) || "pipelines".equalsIgnoreCase(path)) return "pipelines";
        if("backend-cms".equalsIgnoreCase(name) || "backend-cms".equalsIgnoreCase(path)) return "Backend-CMS";
        return ns(p);
    }

    private boolean isBackendProject(GitlabProject p){
        if(p==null || isConfigRepo(p) || isEventBus(p)) return false;
        String name=p.namespace()==null?"":p.namespace().name();
        String namespacePath=p.namespace()==null?"":p.namespace().fullPath();
        String projectPath=p.pathWithNamespace()==null?"":p.pathWithNamespace();
        return isBackendPath(name) || isBackendPath(namespacePath) || isBackendPath(projectPath);
    }

    private boolean isBackendPath(String value){
        if(value==null) return false;
        String x=value.trim().toLowerCase(Locale.ROOT).replace('\\','/');
        return "backend".equals(x) || x.matches("(^|/)backend(/|$)");
    }

    private boolean isConfigRepo(GitlabProject p){String n=norm(p.name());return n.equals("configrepodev")||n.equals("configrepoprod")||norm(p.path()).equals("configrepodev")||norm(p.path()).equals("configrepoprod");}
    private boolean isEventBus(GitlabProject p){return norm(p.name()).equals("eventbus")||norm(p.path()).equals("eventbus");}
    private boolean isExcluded(GitlabProject p){return p==null||isConfigRepo(p)||isEventBus(p);}
    private String normalizeDomain(String d){String x=d==null?"sit":d.toLowerCase(Locale.ROOT);if(!Set.of("sit","uat","prod").contains(x))throw new IllegalArgumentException("domain must be sit, uat or prod");return x;}
    private boolean isYaml(String p){return p.endsWith(".yml")||p.endsWith(".yaml");}
    private boolean isConfigFile(String p){return isYaml(p)||p.endsWith(".properties");}
    private String norm(String s){return s==null?"":s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]","");}
    private String normTopic(String s){return s==null?"":s.trim().replace("${","${").toLowerCase(Locale.ROOT);}
    private String canonicalKey(String s){return s==null?"":s.trim().replaceAll("\\s+","").toLowerCase(Locale.ROOT);}
    private String resourceLabel(String type,String subtype,String canonical){return switch(type){case"DATABASE"->subtype.toUpperCase(Locale.ROOT)+" · "+canonical;case"REDIS"->"Redis · "+canonical;case"KAFKA_BROKER"->"Kafka · "+canonical;case"MINIO"->"MinIO · "+canonical;default->type+" · "+canonical;};}
    private String safe(String a,String b){return a==null||a.isBlank()?b:a;}
    private String displayEndpointPath(String path,String fallback){
        if(path==null||path.isBlank()) return fallback==null?"/":fallback;
        String x=path.trim();
        // Keep the configured base visible in the Trace header, but do not repeat it
        // in every endpoint node. Handles ${property.name} style Spring placeholders.
        x=x.replaceAll("^\\$\\{[^}]+}[/]?", "/");
        x=x.replaceAll("//+", "/");
        return x.isBlank()?"/":x;
    }
    private String stripPlaceholders(String s){return s==null?null:s.replaceAll("\\{[^}]+}","{}").replaceAll("\\$\\{[^}]+}","{}");}
    private String traceId(Long projectId,String file,String method){
        String raw=file+":"+method;
        String encoded=Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "endpoint:"+projectId+":"+encoded;
    }
    private String endpointNodeId(TraceSummary t){return "endpoint:"+t.projectId()+":"+t.file()+":"+t.method();}
    private String kafkaTopicId(Map<String,ConfigResource> resources,String topic,String domain){return "kafka-topic:"+canonicalKey(topic);}
    private ArchitectureEdge edge(String s,String t,String type,String label,String file,String method,String details,int confidence){return new ArchitectureEdge(s+"|"+t+"|"+type+"|"+label,s,t,type,label,file,method,details,confidence);}
    private List<ArchitectureNode> dedupeNodes(List<ArchitectureNode> x){Map<String,ArchitectureNode>m=new LinkedHashMap<>();for(ArchitectureNode n:x)m.putIfAbsent(n.id(),n);return new ArrayList<>(m.values());}
    private List<ArchitectureEdge> dedupeEdges(List<ArchitectureEdge>x){Map<String,ArchitectureEdge>m=new LinkedHashMap<>();for(ArchitectureEdge e:x)m.putIfAbsent(e.id(),e);return new ArrayList<>(m.values());}
    private void add(List<TraceEntry> out,TraceEntry e){for(TraceEntry x:out)if(x.id().equals(e.id()))return;out.add(e);}
    private void waitAll(List<Future<?>> jobs) {
        for (Future<?> future : jobs) {
            try {
                future.get();
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                log.error("Repository analysis task failed", cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Repository analysis was interrupted", e);
            } catch (CancellationException e) {
                log.error("Repository analysis task was cancelled", e);
            }
        }
    }

    private boolean isCompleteCache(DomainCache cache) {
        if (cache == null || cache.graph == null || cache.projects == null || cache.repos == null) return false;
        for (GitlabProject project : cache.projects.values()) {
            if (project == null || project.id() == null) continue;
            if ((isBackendProject(project) || isConfigRepo(project) || isEventBus(project))
                    && cache.repos.get(project.id()) == null) {
                log.warn("Persisted architecture cache is missing RepoModel: domain={}, projectId={}, project={}",
                        cache.domain, project.id(), project.name());
                return false;
            }
        }
        return true;
    }

    private void invalidatePersistedTraces(String domain){
        try {
            if(!Files.isDirectory(traceCacheDirectory)) return;
            try(DirectoryStream<Path> ds=Files.newDirectoryStream(traceCacheDirectory,"v11-"+domain+"-*.json")){
                for(Path f:ds) try{Files.deleteIfExists(f);}catch(Exception ignored){}
            }
        } catch(Exception ignored) {}
    }

    private TraceDetail loadPersistedTrace(String domain,String traceId){
        try {
            Path file=traceCacheDirectory.resolve(traceFileName(domain,traceId));
            if(Files.exists(file)) return objectMapper.readValue(file.toFile(),TraceDetail.class);
        } catch(Exception ignored) {}
        return null;
    }

    private synchronized void persistTrace(String domain,TraceDetail trace){
        try {
            Files.createDirectories(traceCacheDirectory);
            Path target=traceCacheDirectory.resolve(traceFileName(domain,trace.traceId()));
            Path tmp=target.resolveSibling(target.getFileName()+".tmp");
            objectMapper.writeValue(tmp.toFile(),trace);
            try{Files.move(tmp,target,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
            catch(AtomicMoveNotSupportedException e){Files.move(tmp,target,StandardCopyOption.REPLACE_EXISTING);}
        } catch(Exception ignored) {}
    }

    private String traceFileName(String domain,String traceId){
        String safe=Base64.getUrlEncoder().withoutPadding().encodeToString(traceId.getBytes(StandardCharsets.UTF_8));
        return "v11-"+domain+"-"+safe+".json";
    }

    private void loadPersistentCaches() {
        try {
            if (!Files.isDirectory(cacheDirectory)) return;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(cacheDirectory, "architecture-v11-*.json")) {
                for (Path file : ds) {
                    try {
                        DomainCache cache = objectMapper.readValue(file.toFile(), DomainCache.class);
                        if (cache != null && cache.domain() != null) {
                            if (isCompleteCache(cache)) {
                                caches.put(cache.domain(), cache);
                                log.info("Loaded architecture cache: domain={}, projects={}, repos={}",
                                        cache.domain(), cache.projects() == null ? 0 : cache.projects().size(),
                                        cache.repos() == null ? 0 : cache.repos().size());
                            } else {
                                log.warn("Ignoring incomplete persisted architecture cache: file={}", file);
                            }
                        }
                    } catch (Exception e) {
                        log.warn("Unable to read persisted architecture cache: file={}, reason={}", file, e.getMessage());
                    }
                }
            }
        } catch (Exception ignored) { }
    }

    private synchronized void persistCache(DomainCache cache) {
        try {
            Files.createDirectories(cacheDirectory);
            Path target = cacheDirectory.resolve("architecture-v11-"+cache.domain()+".json");
            Path tmp = cacheDirectory.resolve("architecture-v11-"+cache.domain()+".json.tmp");
            objectMapper.writeValue(tmp.toFile(), cache);
            try { Files.move(tmp,target,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp,target,StandardCopyOption.REPLACE_EXISTING); }
        } catch (Exception e) {
            // Cache failure must never make architecture analysis fail.
        }
    }

    private record Mapping(String verb,String path){}
    private record ConfigResource(String id,String type,String label,String canonical,String service,String details,String domain){}
    private record MethodInfo(String name,String file,int start,List<CallInfo> calls,List<BranchInfo> branches,boolean http,String httpPath,String httpMethod,String className,Map<String,String> variableTypes){}
    private record CallInfo(String receiver,String name,int position){}
    private record ClassDecl(String name,int start,int end,String mappingPrefix,Map<String,String> fieldTypes,boolean isInterface,String superClass,List<String> interfaces){}
    private record BranchInfo(String condition,int thenStart,int thenEnd,int elseStart,int elseEnd){}

    private record FeignCall(String clientName,String method,String target,String url,String file,String pathHint,String httpMethod,String ownerMethod){}
    private record KafkaEvent(boolean consume,String topic,String messageType,String file,String ownerMethod,String serviceId,String details){}
    private record Integration(String type,String label,String file,String ownerMethod,String details){}
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    private static class RepoModel {
        Map<String,String> files=new LinkedHashMap<>();
        String text="";
        String ref;
        String sourceError;
        int treeEntries;
        List<ClassDecl> classes=new ArrayList<>();
        List<MethodInfo> methods=new ArrayList<>();
        List<FeignCall> feignCalls=new ArrayList<>();
        List<KafkaEvent> kafka=new ArrayList<>();
        List<Integration> integrations=new ArrayList<>();
        List<TraceSummary>endpoints=new ArrayList<>();
    }
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    private record DomainCache(String domain,ArchitectureGraph graph,Map<Long,RepoModel> repos,Map<Long,GitlabProject> projects,Map<String,ConfigResource> resources,Map<String,List<KafkaEvent>> consumers,Map<String,String> eventBusTopics){Map<String,GitlabProject> serviceIndex(){Map<String,GitlabProject>m=new HashMap<>();for(GitlabProject p:projects.values()){if(isConfigStatic(p))continue;m.putIfAbsent(normStatic(p.name()),p);m.putIfAbsent(normStatic(p.path()),p);}return m;}private static boolean isConfigStatic(GitlabProject p){String n=normStatic(p.name());return n.equals("configrepodev")||n.equals("configrepoprod");}private static String normStatic(String s){return s==null?"":s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]","");}}
}
