package com.shahrtech.gitlabreport.model;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GitlabGroup(
        Long id,
        String name,
        String path,
        @JsonProperty("full_path") String fullPath,
        @JsonProperty("web_url") String webUrl
) {}
