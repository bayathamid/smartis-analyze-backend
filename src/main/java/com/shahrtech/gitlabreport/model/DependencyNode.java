package com.shahrtech.gitlabreport.model;

public record DependencyNode(
        Long projectId,
        String projectName,
        String groupName,
        String projectPath,
        String projectUrl
) {}
