package com.shahrtech.gitlabreport.fullstack;

import java.util.List;

public final class FullStackTraceModels {
    private FullStackTraceModels() {}

    public record Node(String id, String type, String label, Long projectId, String file, String method, String details) {}
    public record Edge(String id, String source, String target, String type, String label) {}
    public record Graph(String domain, String frontendProject, String frontendBranch, int nodeCount, int edgeCount, List<Node> nodes, List<Edge> edges, List<String> warnings) {}
}
