package com.shahrtech.gitlabreport.model;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GitlabNamespace(
        Long id,
        String name,
        String path,
        @JsonProperty("full_path") String fullPath,
        String kind
) {}
