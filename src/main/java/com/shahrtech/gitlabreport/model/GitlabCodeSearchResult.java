package com.shahrtech.gitlabreport.model;

import com.fasterxml.jackson.annotation.JsonProperty;

public record GitlabCodeSearchResult(
        String basename,
        String path,
        String data,
        String ref,
        @JsonProperty("startline") Integer startLine
) {}
