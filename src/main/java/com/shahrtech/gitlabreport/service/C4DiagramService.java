package com.shahrtech.gitlabreport.service;

import com.shahrtech.gitlabreport.model.ArchitectureEdge;
import com.shahrtech.gitlabreport.model.ArchitectureGraph;
import com.shahrtech.gitlabreport.model.ArchitectureNode;
import de.materna.structurizr.renderer.Renderer;
import de.materna.structurizr.renderer.WorkspaceRenderer;
import de.materna.structurizr.renderer.plantuml.PlantumlLayoutEngine;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Converts the existing static-analysis ArchitectureGraph into a Structurizr
 * workspace and renders a selected C4 view to SVG. No Structurizr server is
 * required; the community renderer uses the same browser-based renderer as
 * Structurizr's UI under the hood.
 */

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class C4DiagramService {

    private static final Logger log =
            LoggerFactory.getLogger(C4DiagramService.class);

    private final ArchitectureAnalyzerService analyzer;
    private final Map<String, byte[]> svgCache = new ConcurrentHashMap<>();
    private final WorkspaceRenderer renderer = new WorkspaceRenderer();

    public C4DiagramService(ArchitectureAnalyzerService analyzer) {
        this.analyzer = analyzer;
    }

    public byte[] render(String domain, String view, String serviceId, boolean refresh, boolean dark) {
        ArchitectureGraph graph = analyzer.analyze(domain, refresh);
        String normalizedView = normalizeView(view);
        String selectedService = normalizeService(serviceId, graph);
        String cacheKey = graph.generatedAt() + "|" + graph.domain() + "|" + normalizedView + "|" + selectedService + "|" + dark;
        byte[] cached = svgCache.get(cacheKey);
        if (cached != null) return cached;

        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("trace-explorer-c4-");
            Path dsl = workDir.resolve("workspace.dsl");
            Path output = workDir.resolve("output");
            Files.createDirectories(output);
            Files.writeString(dsl, buildDsl(graph, normalizedView, selectedService, dark), StandardCharsets.UTF_8);

            String selectedViewKey = viewKey(normalizedView, selectedService);
            Map<String, Path> rendered;
            try {
                // Use the embedded C4-PlantUML + Smetana renderer by default. This avoids
                // any Playwright/Chromium download and therefore works in restricted
                // networks and CI environments.
                rendered = renderer.render(dsl, null, output, selectedViewKey,
                        Renderer.PLANTUML_C4, PlantumlLayoutEngine.SMETANA, null);
            } catch (Exception embeddedError) {
                // Native Structurizr rendering remains a last-resort option. It may require
                // Playwright/Chromium to be installed or downloaded on the host.
                log.warn("Embedded C4 renderer failed for domain={}, view={}; trying native Structurizr renderer: {}",
                        graph.domain(), normalizedView, safeMessage(embeddedError));
                try {
                    rendered = renderer.render(dsl, null, output, selectedViewKey,
                            Renderer.STRUCTURIZR, null, null);
                } catch (Exception nativeError) {
                    throw new IllegalStateException("Embedded and native C4 renderers failed. Embedded: "
                            + safeMessage(embeddedError) + "; native: " + safeMessage(nativeError), nativeError);
                }
            }
            Path svg = rendered.values().stream().findFirst().orElseThrow(() ->
                    new IllegalStateException("C4 renderer did not produce an SVG diagram."));
            byte[] bytes = Files.readAllBytes(svg);
            svgCache.put(cacheKey, bytes);
            // Keep the in-memory cache bounded. Architecture cache is the source of truth.
            if (svgCache.size() > 80) svgCache.keySet().stream().limit(20).toList().forEach(svgCache::remove);
            return bytes;
        } catch (Exception e) {
            throw new IllegalStateException("Could not render C4 diagram: " + safeMessage(e), e);
        } finally {
            deleteTree(workDir);
        }
    }

    public List<Map<String, String>> views(ArchitectureGraph graph) {
        return List.of(
                Map.of("key", "landscape", "name", "System Landscape", "description", "Microservices and infrastructure discovered by the analyzer"),
                Map.of("key", "container", "name", "Container", "description", "Smartis services and infrastructure containers"),
                Map.of("key", "component", "name", "Component", "description", "Endpoints/components inside a selected microservice"),
                Map.of("key", "deployment", "name", "Deployment", "description", "Domain deployment view for the discovered containers")
        );
    }

    private String normalizeView(String view) {
        if (view == null) return "container";
        String v = view.trim().toLowerCase(Locale.ROOT);
        return Set.of("landscape", "container", "component", "deployment").contains(v) ? v : "container";
    }

    private String normalizeService(String requested, ArchitectureGraph graph) {
        if (requested != null && !requested.isBlank() && graph.nodes().stream().anyMatch(n -> n.id().equals(requested) && "MICROSERVICE".equals(n.type()))) return requested;
        return graph.nodes().stream().filter(n -> "MICROSERVICE".equals(n.type())).map(ArchitectureNode::id).findFirst().orElse(null);
    }

    private String viewKey(String view, String serviceId) {
        return switch (view) {
            case "landscape" -> "C4_Landscape";
            case "component" -> "C4_Component_" + safeId(serviceId == null ? "service" : serviceId);
            case "deployment" -> "C4_Deployment";
            default -> "C4_Container";
        };
    }

    private String buildDsl(ArchitectureGraph graph, String view, String selectedService, boolean dark) {
        StringBuilder dsl = new StringBuilder();
        dsl.append("workspace \"Smartis Architecture - ").append(quote(graph.domain().toUpperCase(Locale.ROOT))).append("\" {\n");
        dsl.append("  model {\n");

        List<ArchitectureNode> services = graph.nodes().stream()
                .filter(n -> "MICROSERVICE".equals(n.type()))
                .sorted(Comparator.comparing(ArchitectureNode::label, String.CASE_INSENSITIVE_ORDER)).toList();
        List<ArchitectureNode> infra = graph.nodes().stream()
                .filter(this::isInfrastructure)
                .sorted(Comparator.comparing(ArchitectureNode::label, String.CASE_INSENSITIVE_ORDER)).toList();
        Map<String, ArchitectureNode> byId = new LinkedHashMap<>();
        graph.nodes().forEach(n -> byId.put(n.id(), n));
        Map<String, String> modelNames = buildUniqueModelNames(services, infra);

        for (ArchitectureNode n : services) {
            dsl.append("    ").append(systemId(n.id())).append(" = softwareSystem \"")
                    .append(quote(modelNames.get(n.id()))).append("\" \"").append(quote(description(n))).append("\"\n");
        }
        for (ArchitectureNode n : infra) {
            dsl.append("    ").append(externalId(n.id())).append(" = softwareSystem \"")
                    .append(quote(modelNames.get(n.id()))).append("\" \"Infrastructure resource\" \"Infrastructure\"\n");
        }
        appendLandscapeRelationships(dsl, graph, byId);

        ArchitectureNode selected = selectedService == null ? null : byId.get(selectedService);
        dsl.append(buildContainerBlock(services, infra, graph, selected, modelNames));
        appendContainerRelationships(dsl, graph, byId);
        if (selected != null) appendComponentRelationships(dsl, graph, byId, selected);

        String envName = graph.domain().toUpperCase(Locale.ROOT);
        dsl.append("    env = deploymentEnvironment \"").append(envName).append("\" {\n");
        dsl.append("      deploymentNode \"Smartis Runtime\" {\n");
        for (ArchitectureNode n : services) dsl.append("        containerInstance ").append(containerId(n.id())).append("\n");
        for (ArchitectureNode n : infra) dsl.append("        containerInstance ").append(containerId(n.id())).append("\n");
        dsl.append("      }\n    }\n");

        dsl.append("  }\n  views {\n");
        dsl.append("    systemLandscape \"C4_Landscape\" \"System Landscape\" {\n");
        for (ArchitectureNode n : services) dsl.append("      include ").append(systemId(n.id())).append("\n");
        for (ArchitectureNode n : infra) dsl.append("      include ").append(externalId(n.id())).append("\n");
        dsl.append("      autolayout lr\n    }\n");
        dsl.append("    container smartis \"C4_Container\" \"Container View\" {\n");
        for (ArchitectureNode n : services) dsl.append("      include ").append(containerId(n.id())).append("\n");
        for (ArchitectureNode n : infra) dsl.append("      include ").append(containerId(n.id())).append("\n");
        dsl.append("      autolayout lr\n    }\n");
        if (selected != null) {
            dsl.append("    component ").append(containerId(selected.id())).append(" \"")
                    .append(viewKey("component", selected.id())).append("\" \"Component View - ")
                    .append(quote(selected.label())).append("\" {\n");
            graph.nodes().stream()
                    .filter(n -> "ENDPOINT".equals(n.type()) && Objects.equals(n.projectId(), selected.projectId()))
                    .sorted(Comparator.comparing(ArchitectureNode::label, String.CASE_INSENSITIVE_ORDER))
                    .forEach(n -> dsl.append("      include ").append(componentId(selected.id(), n.id())).append("\n"));
            dsl.append("      autolayout lr\n    }\n");
        }
        dsl.append("    deployment * env \"C4_Deployment\" \"Deployment - ")
                .append(envName).append("\" {\n      include *\n      autolayout lr\n    }\n");
        dsl.append("    styles {\n");
        if (dark) {
            appendElementStyle(dsl, "Software System", "#28446f", "#ffffff");
            appendElementStyle(dsl, "Container", "#315d8a", "#ffffff");
            appendElementStyle(dsl, "Component", "#4f3f78", "#ffffff");
            appendElementStyle(dsl, "Infrastructure", "#4d5563", "#ffffff");
        } else {
            appendElementStyle(dsl, "Software System", "#2f5f9e", "#ffffff");
            appendElementStyle(dsl, "Container", "#3973a9", "#ffffff");
            appendElementStyle(dsl, "Component", "#6b4f9b", "#ffffff");
            appendElementStyle(dsl, "Infrastructure", "#68717c", "#ffffff");
        }
        dsl.append("    }\n  }\n}\n");
        return dsl.toString();
    }

    /**
     * Structurizr DSL 5.x does not allow multiple style properties on the same
     * line. Keep each property on its own line so both the embedded and native
     * renderers can parse the generated workspace.
     */
    private void appendElementStyle(StringBuilder dsl, String tag, String background, String color) {
        dsl.append("      element \"").append(tag).append("\" {\n");
        dsl.append("        background ").append(background).append("\n");
        dsl.append("        color ").append(color).append("\n");
        dsl.append("      }\n");
    }

    private String buildContainerBlock(List<ArchitectureNode> services, List<ArchitectureNode> infra,
                                       ArchitectureGraph graph, ArchitectureNode selected,
                                       Map<String, String> modelNames) {
        StringBuilder out = new StringBuilder();
        out.append("    smartis = softwareSystem \"Smartis\" \"Discovered microservice architecture\" {\n");
        for (ArchitectureNode n : services) {
            boolean isSelected = selected != null && Objects.equals(selected.id(), n.id());
            List<ArchitectureNode> endpoints = isSelected ? graph.nodes().stream()
                    .filter(x -> "ENDPOINT".equals(x.type()) && Objects.equals(x.projectId(), selected.projectId()))
                    .sorted(Comparator.comparing(ArchitectureNode::label, String.CASE_INSENSITIVE_ORDER)).toList() : List.of();
            if (endpoints.isEmpty()) {
                out.append("      ").append(containerId(n.id())).append(" = container \"")
                        .append(quote(modelNames.get(n.id()))).append("\" \"").append(quote(description(n))).append("\"\n");
            } else {
                out.append("      ").append(containerId(n.id())).append(" = container \"")
                        .append(quote(modelNames.get(n.id()))).append("\" \"").append(quote(description(n))).append("\" {\n");
                for (ArchitectureNode ep : endpoints) {
                    out.append("        ").append(componentId(n.id(), ep.id())).append(" = component \"")
                            .append(quote(ep.label())).append("\" \"")
                            .append(quote(ep.file() == null ? "HTTP endpoint" : ep.file())).append("\"\n");
                }
                out.append("      }\n");
            }
        }
        for (ArchitectureNode n : infra) {
            out.append("      ").append(containerId(n.id())).append(" = container \"")
                    .append(quote(modelNames.get(n.id()))).append("\" \"Infrastructure resource\"\n");
        }
        out.append("    }\n");
        return out.toString();
    }

    private void appendLandscapeRelationships(StringBuilder dsl, ArchitectureGraph graph, Map<String, ArchitectureNode> byId) {
        Set<String> seen = new HashSet<>();
        for (ArchitectureEdge e : graph.edges()) {
            ArchitectureNode source = byId.get(e.source()), target = byId.get(e.target());
            if (source == null || target == null) continue;
            String s = landscapeElement(source), t = landscapeElement(target);
            if (s == null || t == null || s.equals(t)) continue;
            String label = shortLabel(e.label(), e.type());
            if (seen.add(s + "|" + t + "|" + label)) {
                dsl.append("    ").append(s).append(" -> ").append(t).append(" \"").append(quote(label)).append("\"\n");
            }
        }
    }

    private void appendContainerRelationships(StringBuilder dsl, ArchitectureGraph graph, Map<String, ArchitectureNode> byId) {
        Set<String> seen = new HashSet<>();
        for (ArchitectureEdge e : graph.edges()) {
            ArchitectureNode source = byId.get(e.source()), target = byId.get(e.target());
            if (source == null || target == null) continue;
            String s = containerElement(source), t = containerElement(target);
            if (s == null || t == null || s.equals(t)) continue;
            String label = shortLabel(e.label(), e.type());
            if (seen.add(s + "|" + t + "|" + label)) {
                dsl.append("    ").append(s).append(" -> ").append(t).append(" \"").append(quote(label)).append("\"\n");
            }
        }
    }

    private void appendComponentRelationships(StringBuilder dsl, ArchitectureGraph graph,
                                              Map<String, ArchitectureNode> byId, ArchitectureNode selected) {
        Set<String> seen = new HashSet<>();
        for (ArchitectureEdge e : graph.edges()) {
            ArchitectureNode source = byId.get(e.source()), target = byId.get(e.target());
            if (source == null || target == null) continue;
            String s = componentElement(source, selected), t = componentElement(target, selected);
            if (s == null || t == null || s.equals(t)) continue;
            String label = shortLabel(e.label(), e.type());
            if (seen.add(s + "|" + t + "|" + label)) {
                dsl.append("    ").append(s).append(" -> ").append(t).append(" \"").append(quote(label)).append("\"\n");
            }
        }
    }

    private String landscapeElement(ArchitectureNode n) {
        if ("MICROSERVICE".equals(n.type())) return systemId(n.id());
        if (isInfrastructure(n)) return externalId(n.id());
        return null;
    }

    private String containerElement(ArchitectureNode n) {
        if ("MICROSERVICE".equals(n.type()) || isInfrastructure(n)) return containerId(n.id());
        return null;
    }

    private String componentElement(ArchitectureNode n, ArchitectureNode selected) {
        if ("ENDPOINT".equals(n.type()) && Objects.equals(n.projectId(), selected.projectId())) return componentId(selected.id(), n.id());
        if ("MICROSERVICE".equals(n.type()) && Objects.equals(n.id(), selected.id())) return containerId(n.id());
        return null;
    }

    /**
     * Structurizr requires top-level software-system/person names to be unique.
     * Architecture analysis can legitimately discover several unresolved resources
     * with the same display label (for example, "Database · unresolved").
     * Keep the normal label when it is unique and add a deterministic suffix when
     * it collides, so generated DSL remains valid and stable between refreshes.
     */
    private Map<String, String> buildUniqueModelNames(List<ArchitectureNode> services,
                                                       List<ArchitectureNode> infra) {
        Map<String, String> result = new LinkedHashMap<>();
        Set<String> used = new HashSet<>();
        used.add("Smartis");

        List<ArchitectureNode> all = new ArrayList<>(services.size() + infra.size());
        all.addAll(services);
        all.addAll(infra);

        for (ArchitectureNode node : all) {
            String base = node.label() == null || node.label().isBlank()
                    ? node.type()
                    : node.label().trim();
            String candidate = base;
            if (used.contains(candidate)) {
                candidate = base + " · " + stableNameSuffix(node.id());
                int counter = 2;
                while (used.contains(candidate)) {
                    candidate = base + " · " + stableNameSuffix(node.id()) + "-" + counter++;
                }
            }
            used.add(candidate);
            result.put(node.id(), candidate);
        }
        return result;
    }

    private String stableNameSuffix(String id) {
        if (id == null || id.isBlank()) return "unknown";
        String cleaned = id.replaceAll("[^A-Za-z0-9]+", "_");
        if (cleaned.length() > 24) cleaned = cleaned.substring(cleaned.length() - 24);
        return cleaned;
    }

    private boolean isInfrastructure(ArchitectureNode n) {
        return Set.of("DATABASE", "REDIS", "MINIO", "KAFKA_BROKER", "KAFKA_TOPIC").contains(n.type());
    }

    private String description(ArchitectureNode n) {
        if (n.details() != null && !n.details().isBlank()) return n.details();
        return n.type().replace('_', ' ').toLowerCase(Locale.ROOT);
    }

    private String shortLabel(String label, String type) {
        String value = label == null || label.isBlank() ? type : label;
        return value.replace('"', '\'').replace('\n', ' ').trim();
    }

    private String systemId(String id) { return safeId("sys_" + id); }
    private String externalId(String id) { return safeId("ext_" + id); }
    private String containerId(String id) { return safeId("c_" + id); }
    private String componentId(String serviceId, String nodeId) {
        return safeId("cmp_" + serviceId + "_" + nodeId);
    }

    /**
     * Structurizr identifiers must be unique. The architecture node IDs can be
     * very long (endpoint IDs contain the complete source path and method name),
     * so truncating them to a fixed length can turn two different endpoints into
     * the same identifier. Keep a readable prefix and append a deterministic hash
     * whenever truncation is necessary.
     */
    private String safeId(String value) {
        String x = value == null ? "element" : value.replaceAll("[^A-Za-z0-9_]", "_");
        if (x.isBlank()) x = "element";
        if (!Character.isLetter(x.charAt(0)) && x.charAt(0) != '_') x = "_" + x;
        if (x.length() <= 120) return x;

        String hash = Integer.toUnsignedString(x.hashCode(), 36);
        int prefixLength = Math.max(1, 120 - hash.length() - 1);
        return x.substring(0, prefixLength) + "_" + hash;
    }
    private String quote(String value) { return (value == null ? "" : value).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " "); }
    private String safeMessage(Exception e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }

    private void deleteTree(Path root) {
        if (root == null) return;
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
        } catch (IOException ignored) {}
    }
}
