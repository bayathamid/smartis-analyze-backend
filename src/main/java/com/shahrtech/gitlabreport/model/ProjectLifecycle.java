package com.shahrtech.gitlabreport.model;

import java.time.OffsetDateTime;

public record ProjectLifecycle(
        Long projectId,
        String projectName,
        String groupName,
        String groupPath,
        String projectPath,
        String projectUrl,
        OffsetDateTime latestMergeAt,
        MergeStage branchToSit,
        MergeStage sitToUat,
        MergeStage uatToProd,
        MergeStage featureToDev,
        MergeStage devToStaging,
        MergeStage stagingToProd
) {}
