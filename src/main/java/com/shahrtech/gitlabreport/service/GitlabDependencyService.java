package com.shahrtech.gitlabreport.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shahrtech.gitlabreport.model.ArchitectureEdge;
import com.shahrtech.gitlabreport.model.ArchitectureGraph;
import com.shahrtech.gitlabreport.model.ArchitectureNode;
import com.shahrtech.gitlabreport.model.DependencyEdge;
import com.shahrtech.gitlabreport.model.DependencyNode;
import com.shahrtech.gitlabreport.model.ProjectDependencyGraph;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Project dependency view derived from the same domain-aware architecture/trace
 * analyzer. This is intentional: dependency resolution must obey exactly the
 * same Feign/config-repository rules as Trace.
 */
@Service
public class GitlabDependencyService {
    private final ArchitectureAnalyzerService architectureAnalyzer;
    private final ObjectMapper objectMapper;
    private final Path cacheDirectory;

    public GitlabDependencyService(ArchitectureAnalyzerService architectureAnalyzer,
                                   ObjectMapper objectMapper,
                                   org.springframework.core.env.Environment environment) {
        this.architectureAnalyzer = architectureAnalyzer;
        this.objectMapper = objectMapper;
        String dir = environment.getProperty("architecture.cache-dir", ".architecture-cache");
        this.cacheDirectory = Paths.get(dir).toAbsolutePath().normalize().resolve("dependencies");
    }

    public ProjectDependencyGraph getDependencyGraph(String domain, boolean refresh) {
        String d = normalizeDomain(domain);
        Path cacheFile = cacheDirectory.resolve("dependency-graph-" + d + "-v6.json");
        if (!refresh) {
            ProjectDependencyGraph cached = loadCache(cacheFile);
            if (cached != null) return cached;
        }

        // ArchitectureAnalyzerService is the source of truth for:
        // - backend project filtering
        // - SIT/UAT/PROD branches
        // - config-repo-dev/config-repo-prod selection
        // - ${com...app.<service>...} resolution
        // - actual Feign invocation detection
        // - external-service classification
        ArchitectureGraph architecture = architectureAnalyzer.analyze(d, refresh);

        Map<String, ArchitectureNode> services = architecture.nodes().stream()
                .filter(n -> "MICROSERVICE".equals(n.type()))
                .filter(n -> n.projectId() != null)
                .collect(Collectors.toMap(ArchitectureNode::id, n -> n, (a, b) -> a, LinkedHashMap::new));

        List<DependencyNode> nodes = services.values().stream()
                .filter(n -> isBackendGroup(n.groupName()))
                .map(n -> new DependencyNode(
                        n.projectId(), n.label(), n.groupName() == null ? "" : n.groupName(),
                        "", ""))
                .sorted(Comparator.comparing(DependencyNode::projectName, String.CASE_INSENSITIVE_ORDER))
                .toList();

        Set<Long> backendIds = nodes.stream().map(DependencyNode::projectId).collect(Collectors.toSet());
        List<DependencyEdge> edges = new ArrayList<>();
        for (ArchitectureEdge edge : architecture.edges()) {
            if (!"FEIGN".equals(edge.type())) continue;
            ArchitectureNode source = services.get(edge.source());
            ArchitectureNode target = services.get(edge.target());
            if (source == null || target == null || source.projectId() == null || target.projectId() == null) continue;
            if (!backendIds.contains(source.projectId()) || !backendIds.contains(target.projectId())) continue;
            edges.add(new DependencyEdge(
                    source.projectId(), target.projectId(), source.label(), target.label(),
                    "FEIGN", edge.label(), extractConfigReference(edge.details()),
                    edge.sourceFile(), null, edge.confidence()));
        }

        edges = edges.stream().distinct()
                .sorted(Comparator.comparing(DependencyEdge::sourceService, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(DependencyEdge::targetService, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(DependencyEdge::clientName, Comparator.nullsFirst(String::compareToIgnoreCase)))
                .toList();

        ProjectDependencyGraph result = new ProjectDependencyGraph(
                OffsetDateTime.now(), nodes.size(), edges.size(), nodes, edges);
        persistCache(cacheFile, result);
        return result;
    }

    public ProjectDependencyGraph getDependencyGraph(boolean refresh) {
        return getDependencyGraph("sit", refresh);
    }

    private boolean isBackendGroup(String group) {
        return group != null && "backend".equalsIgnoreCase(group.trim());
    }

    private String extractConfigReference(String details) {
        if (details == null) return null;
        int i = details.indexOf("target=");
        if (i < 0) return null;
        String target = details.substring(i + 7).trim();
        return target.startsWith("com.") ? target : null;
    }

    private String normalizeDomain(String domain) {
        if (domain == null) return "sit";
        return switch (domain.trim().toLowerCase(Locale.ROOT)) {
            case "uat" -> "uat";
            case "prod", "production" -> "prod";
            default -> "sit";
        };
    }

    private ProjectDependencyGraph loadCache(Path file) {
        try {
            if (Files.exists(file)) return objectMapper.readValue(file.toFile(), ProjectDependencyGraph.class);
        } catch (Exception ignored) { }
        return null;
    }

    private synchronized void persistCache(Path file, ProjectDependencyGraph graph) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            objectMapper.writeValue(tmp.toFile(), graph);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) { }
    }
}
