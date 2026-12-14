package com.shahrtech.gitlabreport.model;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GitlabProject(
        Long id,
        String name,
        String path,
        @JsonProperty("path_with_namespace") String pathWithNamespace,
        @JsonProperty("web_url") String webUrl,
        @JsonProperty("default_branch") String defaultBranch,
        GitlabNamespace namespace
) {}
