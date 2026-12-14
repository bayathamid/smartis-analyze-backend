package com.shahrtech.gitlabreport.service;

import com.shahrtech.gitlabreport.client.GitlabClient;
import com.shahrtech.gitlabreport.config.GitlabProperties;
import com.shahrtech.gitlabreport.model.*;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.*;

@Service
public class GitlabMergeReportService {
    private final GitlabClient gitlabClient;
    private final GitlabProperties properties;

    public GitlabMergeReportService(GitlabClient gitlabClient, GitlabProperties properties) {
        this.gitlabClient = gitlabClient;
        this.properties = properties;
    }

    public List<ProjectLifecycle> getProjectLifecycles() {
        Map<Long, GitlabProject> projects = new LinkedHashMap<>();
        for (GitlabGroup group : getAllGroups()) {
            if (!isDeploymentGroup(group)) continue;
            for (GitlabProject project : getAllGroupProjects(group.id())) {
                projects.putIfAbsent(project.id(), project);
            }
        }


        List<ProjectLifecycle> result = new ArrayList<>();
        for (GitlabProject project : projects.values()) {
            boolean frontend = isFrontendProject(project);
            MergeStage branchToSit = null, sitToUat = null, uatToProd = null;
            MergeStage featureToDev = null, devToStaging = null, stagingToProd = null;
            if (frontend) {
                featureToDev = safeLatestStage(project.id(), "FEATURE_TO_DEV", null, "dev");
                devToStaging = safeLatestStage(project.id(), "DEV_TO_STAGING", "dev", "staging");
                stagingToProd = safeLatestStage(project.id(), "STAGING_TO_PROD", "staging", "prod");
            } else {
                branchToSit = safeLatestStage(project.id(), "BRANCH_TO_SIT", null, properties.getLifecycle().getSitTargetBranch());
                sitToUat = safeLatestStage(project.id(), "SIT_TO_UAT", properties.getLifecycle().getSitToUatSourceBranch(), properties.getLifecycle().getSitToUatTargetBranch());
                uatToProd = safeLatestStage(project.id(), "UAT_TO_PROD", properties.getLifecycle().getUatToProdSourceBranch(), properties.getLifecycle().getUatToProdTargetBranch());
            }
            OffsetDateTime latest = max(
                    branchToSit == null ? null : branchToSit.mergedAt(),
                    sitToUat == null ? null : sitToUat.mergedAt(),
                    uatToProd == null ? null : uatToProd.mergedAt(),
                    featureToDev == null ? null : featureToDev.mergedAt(),
                    devToStaging == null ? null : devToStaging.mergedAt(),
                    stagingToProd == null ? null : stagingToProd.mergedAt()
            );
            GitlabNamespace ns = project.namespace();
            String groupName = ns == null || ns.name() == null ? "" : ns.name();
            result.add(new ProjectLifecycle(project.id(), project.name(), groupName,
                    ns == null ? "" : ns.fullPath(), project.pathWithNamespace(), project.webUrl(), latest,
                    branchToSit, sitToUat, uatToProd, featureToDev, devToStaging, stagingToProd));
        }
        result.sort(Comparator.comparing(ProjectLifecycle::latestMergeAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return result;
    }

    private boolean isDeploymentGroup(GitlabGroup group) {
        return isNamedGroup(group, "backend")
                || isNamedGroup(group, "backend-cms")
                || isNamedGroup(group, "frontend");
    }

    private boolean isFrontendProject(GitlabProject project) {
        if (project == null) return false;
        GitlabNamespace ns = project.namespace();
        return isFrontendPath(ns == null ? "" : ns.name()) || isFrontendPath(ns == null ? "" : ns.fullPath())
                || isFrontendPath(project.pathWithNamespace());
    }

    private boolean isFrontendPath(String value) {
        if (value == null) return false;
        String x = value.trim().toLowerCase(Locale.ROOT).replace('\\', '/');
        return "frontend".equals(x) || x.matches("(^|/)frontend(/|$)");
    }

    private boolean isNamedGroup(GitlabGroup group, String name) {
        if (group == null) return false;
        return isNamedPath(group.name(), name) || isNamedPath(group.fullPath(), name);
    }

    private boolean isNamedPath(String value, String name) {
        if (value == null) return false;
        String x = value.trim().toLowerCase(Locale.ROOT).replace('\\', '/');
        return name.equalsIgnoreCase(x) || x.matches("(^|/)" + java.util.regex.Pattern.quote(name.toLowerCase(Locale.ROOT)) + "(/|$)");
    }

    private MergeStage safeLatestStage(Long projectId, String name, String sourceBranch, String targetBranch) {
        try {
            MergeStage stage = latestStage(projectId, name, sourceBranch, targetBranch);
            if (stage != null) return stage;
            // Some GitLab versions/proxies ignore one or more MR filters.
            // Retry without the source filter and match branches locally.
            return latestStageFallback(projectId, name, sourceBranch, targetBranch);
        } catch (Exception first) {
            // Keep one bad project from blanking the whole deployment report.
            try {
                return latestStageFallback(projectId, name, sourceBranch, targetBranch);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private MergeStage latestStage(Long projectId, String name, String sourceBranch, String targetBranch) {
        GitlabMergeRequest latest = null;
        for (int page = 1; ; page++) {
            List<GitlabMergeRequest> requests = gitlabClient.getMergedRequests(projectId, sourceBranch, targetBranch, page);
            for (GitlabMergeRequest request : requests) {
                if (!matchesBranch(request.targetBranch(), targetBranch)) continue;
                if (sourceBranch != null && !sourceBranch.isBlank() && !matchesBranch(request.sourceBranch(), sourceBranch)) continue;
                if (request.mergedAt() != null && (latest == null || request.mergedAt().isAfter(latest.mergedAt()))) {
                    latest = request;
                }
            }
            if (requests.isEmpty()) break;
        }
        return latest == null ? null : new MergeStage(name, latest.sourceBranch(), latest.targetBranch(), latest.mergedAt());
    }

    /**
     * Fallback for GitLab installations/proxy versions where filtered MR
     * queries are incomplete. Fetch merged MRs for the target branch only and
     * perform the source-branch match locally, case-insensitively.
     */
    private MergeStage latestStageFallback(Long projectId, String name, String sourceBranch, String targetBranch) {
        GitlabMergeRequest latest = null;
        for (int page = 1; ; page++) {
            List<GitlabMergeRequest> requests = gitlabClient.getMergedRequests(projectId, null, targetBranch, page);
            for (GitlabMergeRequest request : requests) {
                if (!matchesBranch(request.targetBranch(), targetBranch)) continue;
                if (sourceBranch != null && !sourceBranch.isBlank() && !matchesBranch(request.sourceBranch(), sourceBranch)) continue;
                if (request.mergedAt() != null && (latest == null || request.mergedAt().isAfter(latest.mergedAt()))) {
                    latest = request;
                }
            }
            if (requests.isEmpty()) break;
        }
        return latest == null ? null : new MergeStage(name, latest.sourceBranch(), latest.targetBranch(), latest.mergedAt());
    }

    private boolean matchesBranch(String actual, String expected) {
        return expected == null || expected.isBlank() || (actual != null && actual.trim().equalsIgnoreCase(expected.trim()));
    }

    private List<GitlabGroup> getAllGroups() {
        List<GitlabGroup> result = new ArrayList<>();
        for (int page = 1; ; page++) {
            List<GitlabGroup> items = gitlabClient.getGroups(page);
            result.addAll(items);
            if (items.isEmpty()) break;
        }
        return result;
    }

    private List<GitlabProject> getAllGroupProjects(Long groupId) {
        List<GitlabProject> result = new ArrayList<>();
        for (int page = 1; ; page++) {
            List<GitlabProject> items = gitlabClient.getGroupProjects(groupId, page);
            result.addAll(items);
            if (items.isEmpty()) break;
        }
        return result;
    }

    private OffsetDateTime max(OffsetDateTime... values) {
        return Arrays.stream(values).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
    }
}
