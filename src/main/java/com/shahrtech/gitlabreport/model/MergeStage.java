package com.shahrtech.gitlabreport.model;

import java.time.OffsetDateTime;

public record MergeStage(
        String name,
        String sourceBranch,
        String targetBranch,
        OffsetDateTime mergedAt
) {}
