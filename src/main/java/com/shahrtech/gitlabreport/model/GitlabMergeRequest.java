package com.shahrtech.gitlabreport.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.OffsetDateTime;

public record GitlabMergeRequest(
        Long iid,
        String title,
        @JsonProperty("source_branch") String sourceBranch,
        @JsonProperty("target_branch") String targetBranch,
        String state,
        @JsonProperty("merged_at") OffsetDateTime mergedAt,
        @JsonProperty("web_url") String webUrl
) {}
