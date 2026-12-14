package com.shahrtech.gitlabreport.model;

import java.time.OffsetDateTime;
import java.util.List;

public record ProjectDependencyGraph(
        OffsetDateTime generatedAt,
        int projectCount,
        int dependencyCount,
        List<DependencyNode> nodes,
        List<DependencyEdge> edges
) {}
