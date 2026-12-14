package com.shahrtech.gitlabreport.search;

import java.util.List;

public final class RepositorySearchModels {
    private RepositorySearchModels() {}

    public record SearchRequest(
            String query,
            String environment,
            List<String> groups,
            List<Long> projectIds,
            boolean caseSensitive,
            boolean wholeWord,
            String mode,
            Integer maxResults,
            Integer fuzzyThreshold
    ) {}

    public record ProjectOption(Long id, String name, String path, String groupName, String branch) {}
    public record GroupProjects(String name, Long id, List<ProjectOption> projects) {}
    public record ProjectCatalog(List<GroupProjects> groups) {}

    public record SearchResult(
            Long projectId, String projectName, String groupName, String projectUrl, String branch,
            String filePath, int lineNumber, String line, int column, int score
    ) {}

    public record SearchResponse(
            String query, String environment, List<String> groups, List<Long> projectIds, boolean caseSensitive,
            boolean wholeWord, String mode, int projectsScanned, int filesScanned, int matches,
            List<SearchResult> results
    ) {}

    public record SearchProgress(
            String jobId, String status, String message,
            int groupsTotal, int groupsDone,
            int projectsTotal, int projectsDone,
            int filesTotal, int filesDone, int filesScanned,
            int matches, String currentGroup, String currentProject, String currentFile,
            SearchResponse result, String error
    ) {}
}
