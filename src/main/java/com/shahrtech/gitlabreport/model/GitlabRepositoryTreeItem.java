package com.shahrtech.gitlabreport.model;

public record GitlabRepositoryTreeItem(
        String id,
        String name,
        String type,
        String path
) {}
