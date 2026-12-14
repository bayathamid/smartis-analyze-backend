package com.shahrtech.gitlabreport.client;

import com.shahrtech.gitlabreport.config.GitlabProperties;
import com.shahrtech.gitlabreport.model.GitlabGroup;
import com.shahrtech.gitlabreport.model.GitlabMergeRequest;
import com.shahrtech.gitlabreport.model.GitlabProject;
import com.shahrtech.gitlabreport.model.GitlabRepositoryTreeItem;
import com.shahrtech.gitlabreport.model.GitlabCodeSearchResult;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;

@Component
public class GitlabClient {
    private static final ParameterizedTypeReference<List<GitlabGroup>> GROUP_LIST = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<GitlabProject>> PROJECT_LIST = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<GitlabMergeRequest>> MR_LIST = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<GitlabRepositoryTreeItem>> TREE_LIST = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<GitlabCodeSearchResult>> SEARCH_LIST = new ParameterizedTypeReference<>() {};

    private final RestTemplate restTemplate;
    private final GitlabProperties properties;

    public GitlabClient(RestTemplate restTemplate, GitlabProperties properties) {
        this.restTemplate = restTemplate;
        this.properties = properties;
    }

    public List<GitlabGroup> getGroups(int page) {
        String url = UriComponentsBuilder
                .fromHttpUrl(base() + "/api/v4/groups")
                .queryParam("all_available", properties.isAllGroups())
                .queryParam("order_by", "name")
                .queryParam("sort", "asc")
                .queryParam("per_page", properties.getPerPage())
                .queryParam("page", page)
                .build().toUriString();
        return exchange(url, GROUP_LIST);
    }

    /**
     * Lists all projects visible to the GitLab token. This is used as a second
     * discovery path because group/project APIs can omit projects when the
     * token has unusual subgroup visibility. Callers still apply their own
     * group boundary (currently backend-only).
     */
    public List<GitlabProject> getProjects(int page) {
        String url = UriComponentsBuilder
                .fromHttpUrl(base() + "/api/v4/projects")
                .queryParam("simple", false)
                .queryParam("membership", false)
                .queryParam("order_by", "id")
                .queryParam("sort", "asc")
                .queryParam("per_page", properties.getPerPage())
                .queryParam("page", page)
                .build().toUriString();
        return exchange(url, PROJECT_LIST);
    }

    public List<GitlabProject> getGroupProjects(Long groupId, int page) {
        String url = UriComponentsBuilder
                .fromHttpUrl(base() + "/api/v4/groups/" + groupId + "/projects")
                .queryParam("include_subgroups", true)
                .queryParam("with_shared", false)
                .queryParam("simple", false)
                .queryParam("per_page", properties.getPerPage())
                .queryParam("page", page)
                .build().toUriString();
        return exchange(url, PROJECT_LIST);
    }

    public List<GitlabMergeRequest> getMergedRequests(Long projectId, String sourceBranch, String targetBranch, int page) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromHttpUrl(base() + "/api/v4/projects/" + projectId + "/merge_requests")
                .queryParam("state", "merged")
                .queryParam("order_by", "updated_at")
                .queryParam("sort", "desc")
                .queryParam("per_page", properties.getPerPage())
                .queryParam("page", page);

        if (targetBranch != null && !targetBranch.isBlank()) {
            builder.queryParam("target_branch", targetBranch);
        }
        if (sourceBranch != null && !sourceBranch.isBlank()) {
            builder.queryParam("source_branch", sourceBranch);
        }

        return exchange(builder.build().toUriString(), MR_LIST);
    }


    /**
     * Lists the complete repository tree for a branch/ref.
     *
     * Some GitLab installations return the rather misleading `404 Tree Not Found`
     * when /repository/tree is called with a branch name directly. To make branch
     * resolution deterministic, resolve the branch first and then ask GitLab for
     * the tree using the immutable commit SHA. The tree entries contain the blob
     * SHA in `id`, which is then used by getBlobFile().
     */
    public List<GitlabRepositoryTreeItem> getRepositoryTree(Long projectId, String ref) {
        if (projectId == null) throw new IllegalArgumentException("projectId must not be null");
        if (ref == null || ref.isBlank()) throw new IllegalArgumentException("ref must not be blank");

        String resolvedRef = resolveBranchCommit(projectId, ref);
        try {
            return getRepositoryTreeByRef(projectId, resolvedRef);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            // A few GitLab versions accept the branch name but reject the commit
            // SHA for repository/tree. Fall back to the original ref.
            return getRepositoryTreeByRef(projectId, ref);
        }
    }

    public String getBranchCommit(Long projectId, String branch) {
        return resolveBranchCommit(projectId, branch);
    }

    private String resolveBranchCommit(Long projectId, String branch) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("PRIVATE-TOKEN", properties.getToken());
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        HttpEntity<Void> request = new HttpEntity<>(headers);

        String encodedBranch = UriUtils.encodePathSegment(branch, StandardCharsets.UTF_8);
        String url = base() + "/api/v4/projects/" + projectId + "/repository/branches/" + encodedBranch;
        try {
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    url, HttpMethod.GET, request,
                    new ParameterizedTypeReference<Map<String, Object>>() {});
            String commit = extractCommitId(response.getBody());
            if (commit != null) return commit;
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound ignored) {
            // Fall through and look for a case-insensitive branch match.
        }

        // Domain names are SIT/UAT/PROD. If a repository uses a different branch
        // casing (for example `sit`), resolve the actual branch name before asking
        // repository/tree for the commit SHA.
        for (int page = 1; ; page++) {
            String branchesUrl = UriComponentsBuilder
                    .fromHttpUrl(base() + "/api/v4/projects/" + projectId + "/repository/branches")
                    .queryParam("per_page", properties.getPerPage())
                    .queryParam("page", page)
                    .build().encode().toUriString();
            ResponseEntity<List<Map<String, Object>>> response = restTemplate.exchange(
                    branchesUrl, HttpMethod.GET, request,
                    new ParameterizedTypeReference<List<Map<String, Object>>>() {});
            List<Map<String, Object>> branches = response.getBody() == null ? List.of() : response.getBody();
            for (Map<String, Object> b : branches) {
                Object name = b.get("name");
                if (name != null && branch.equalsIgnoreCase(String.valueOf(name))) {
                    String commit = extractCommitId(b);
                    if (commit != null) return commit;
                }
            }
            if (branches.isEmpty() || branches.size() < properties.getPerPage()) break;
        }

        throw new IllegalStateException("GitLab branch/ref '" + branch + "' was not found in project " + projectId);
    }

    private String extractCommitId(Map<String, Object> body) {
        if (body == null) return null;
        Object commit = body.get("commit");
        if (!(commit instanceof Map<?, ?> commitMap)) return null;
        Object id = commitMap.get("id");
        return id == null || String.valueOf(id).isBlank() ? null : String.valueOf(id);
    }

    private List<GitlabRepositoryTreeItem> getRepositoryTreeByRef(Long projectId, String ref) {
        List<GitlabRepositoryTreeItem> result = new java.util.ArrayList<>();
        for (int page = 1; ; page++) {
            String url = UriComponentsBuilder
                    .fromHttpUrl(base() + "/api/v4/projects/" + projectId + "/repository/tree")
                    .queryParam("recursive", true)
                    .queryParam("per_page", properties.getPerPage())
                    .queryParam("page", page)
                    .queryParam("ref", ref)
                    .build()
                    .encode()
                    .toUriString();
            List<GitlabRepositoryTreeItem> items = exchange(url, TREE_LIST);
            result.addAll(items);
            if (items.isEmpty() || items.size() < properties.getPerPage()) break;
        }
        return result;
    }

    public List<GitlabCodeSearchResult> searchCode(Long projectId, String query, String ref) {
        String url = UriComponentsBuilder
                .fromHttpUrl(base() + "/api/v4/projects/" + projectId + "/search")
                .queryParam("scope", "blobs")
                .queryParam("search", query)
                .queryParam("ref", ref)
                .queryParam("per_page", properties.getPerPage())
                .queryParam("page", 1)
                .build().toUriString();
        return exchange(url, SEARCH_LIST);
    }

    /**
     * Reads a repository blob by the SHA returned by the repository tree API.
     *
     * On this GitLab CE 16.11.5 instance the Repository Files endpoint returns
     * 404 for otherwise valid paths, while Repository Blobs works reliably.
     * Tree entries already contain the blob SHA in their `id` field, so use
     * that SHA to fetch source code.
     */
    public String getBlobFile(Long projectId, String blobSha) {
        if (projectId == null) {
            throw new IllegalArgumentException("projectId must not be null");
        }
        if (blobSha == null || blobSha.isBlank()) {
            throw new IllegalArgumentException("blobSha must not be blank");
        }

        String encodedSha = UriUtils.encodePathSegment(blobSha, StandardCharsets.UTF_8);
        String url = base() + "/api/v4/projects/" + projectId + "/repository/blobs/" + encodedSha;
        HttpHeaders headers = new HttpHeaders();
        headers.set("PRIVATE-TOKEN", properties.getToken());
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));

        ResponseEntity<java.util.Map<String, Object>> response = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<>(headers),
                new ParameterizedTypeReference<java.util.Map<String, Object>>() {});

        java.util.Map<String, Object> body = response.getBody();
        if (body == null) return null;

        Object encoding = body.get("encoding");
        Object content = body.get("content");
        if (content == null) return null;

        String text = String.valueOf(content);
        if ("base64".equalsIgnoreCase(String.valueOf(encoding))) {
            byte[] decoded = java.util.Base64.getMimeDecoder().decode(text);
            return new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
        }
        return text;
    }

    /**
     * Kept for source compatibility with older callers. File-path based
     * retrieval is intentionally disabled because this GitLab instance does
     * not serve the Repository Files API correctly.
     */
    @Deprecated
    public String getRawFile(Long projectId, String projectPathWithNamespace, String filePath, String ref) {
        throw new IllegalArgumentException(
                "Use getBlobFile(projectId, treeItem.id()) instead of path-based file retrieval");
    }

    @Deprecated
    public String getRawFile(Long projectId, String filePath, String ref) {
        throw new IllegalArgumentException("Use getBlobFile(projectId, treeItem.id())");
    }

    private <T> List<T> exchange(String url, ParameterizedTypeReference<List<T>> type) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("PRIVATE-TOKEN", properties.getToken());
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        ResponseEntity<List<T>> response = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), type);
        return response.getBody() == null ? List.of() : response.getBody();
    }

    private String base() {
        return properties.getBaseUrl().replaceAll("/+$", "");
    }
}
