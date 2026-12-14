package com.shahrtech.gitlabreport.model;

public record DependencyEdge(
        Long sourceProjectId,
        Long targetProjectId,
        String sourceService,
        String targetService,
        String type,
        String clientName,
        String configReference,
        String sourceFile,
        String targetUrl,
        int confidence
) {}
