package com.shahrtech.gitlabreport.model;
import java.time.OffsetDateTime;
import java.util.List;
public record ArchitectureGraph(OffsetDateTime generatedAt, String domain, int projectCount, int nodeCount, int edgeCount, List<ArchitectureNode> nodes, List<ArchitectureEdge> edges, List<TraceSummary> traces) {}
