package com.shahrtech.gitlabreport.search;

import com.shahrtech.gitlabreport.client.GitlabClient;
import com.shahrtech.gitlabreport.model.GitlabGroup;
import com.shahrtech.gitlabreport.model.GitlabProject;
import com.shahrtech.gitlabreport.model.GitlabRepositoryTreeItem;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shahrtech.gitlabreport.search.RepositorySearchModels.*;

@Service
public class RepositorySearchService {
    private static final long CACHE_TTL_MS = 30 * 60 * 1000L;
    private static final int WORKERS = 4;
    // Bump when the indexed-file rules change so stale in-memory indexes cannot survive the change.
    private static final String CACHE_VERSION = "v5";

    private final GitlabClient gitlab;
    private final ExecutorService executor = Executors.newFixedThreadPool(WORKERS);
    private final ConcurrentHashMap<String, CachedRepository> repositoryCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();

    public RepositorySearchService(GitlabClient gitlab) { this.gitlab = gitlab; }

    public ProjectCatalog catalog(List<String> requestedGroups, String environment) {
        String env = normalizeEnvironment(environment);
        Set<String> wanted = normalizeGroups(requestedGroups);
        List<GroupProjects> result = new ArrayList<>();
        for (GitlabGroup group : discoverGroups(wanted)) {
            List<GitlabProject> projects = new ArrayList<>();
            for (int page = 1; ; page++) {
                List<GitlabProject> pageProjects = gitlab.getGroupProjects(group.id(), page);
                if (pageProjects.isEmpty()) break;
                projects.addAll(pageProjects);
                if (pageProjects.size() < 100) break;
            }
            projects.sort(Comparator.comparing(GitlabProject::name, String.CASE_INSENSITIVE_ORDER));
            List<ProjectOption> options = projects.stream()
                    .filter(p -> p.id() != null)
                    .map(p -> new ProjectOption(p.id(), p.name(), p.path(), group.name(), branchFor(group.name(), env)))
                    .toList();
            result.add(new GroupProjects(group.name(), group.id(), options));
        }
        return new ProjectCatalog(result);
    }

    public String startSearch(SearchRequest request) {
        validate(request);
        String id = UUID.randomUUID().toString();
        Job job = new Job(id, request);
        jobs.put(id, job);
        executor.submit(() -> runJob(job));
        return id;
    }

    public SearchProgress progress(String id) {
        Job job = jobs.get(id);
        if (job == null) throw new NoSuchElementException("Search job not found: " + id);
        return job.snapshot();
    }

    public SearchResponse search(SearchRequest request) {
        validate(request);
        Job job = new Job("sync", request);
        runJob(job);
        return job.response;
    }

    private void runJob(Job job) {
        try {
            String query = job.request.query().trim();
            String environment = normalizeEnvironment(job.request.environment());
            boolean caseSensitive = job.request.caseSensitive();
            boolean wholeWord = job.request.wholeWord();
            String mode = normalizeMode(job.request.mode());
            int maxResults = job.request.maxResults() == null ? 500 : Math.max(1, Math.min(5000, job.request.maxResults()));
            int threshold = job.request.fuzzyThreshold() == null ? 75 : Math.max(1, Math.min(100, job.request.fuzzyThreshold()));
            Set<String> wantedGroups = normalizeGroups(job.request.groups());
            Set<Long> wantedProjects = job.request.projectIds() == null ? Set.of() : new HashSet<>(job.request.projectIds());
            List<GitlabGroup> groups = discoverGroups(wantedGroups);
            Map<Long, ProjectRef> selected = discoverSelectedProjects(groups, wantedProjects, environment);

            job.groupsTotal = groups.size();
            job.projectsTotal = selected.size();
            job.status = "RUNNING";
            job.message = "Preparing repository index...";

            List<ProjectRef> refs = new ArrayList<>(selected.values());
            job.initGroupCounts(refs);
            List<Future<List<SearchResult>>> futures = new ArrayList<>();
            for (ProjectRef ref : refs) futures.add(executor.submit(() -> scanProject(job, ref, query, caseSensitive, wholeWord, mode, threshold, maxResults)));

            List<SearchResult> allResults = new ArrayList<>();
            for (Future<List<SearchResult>> f : futures) {
                List<SearchResult> part = f.get();
                synchronized (allResults) { allResults.addAll(part); }
            }
            allResults.sort(Comparator.comparingInt(SearchResult::score).reversed()
                    .thenComparing(SearchResult::projectName, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(SearchResult::filePath, String.CASE_INSENSITIVE_ORDER)
                    .thenComparingInt(SearchResult::lineNumber));
            if (allResults.size() > maxResults) allResults = new ArrayList<>(allResults.subList(0, maxResults));

            job.response = new SearchResponse(query, environment, new ArrayList<>(wantedGroups), new ArrayList<>(wantedProjects),
                    caseSensitive, wholeWord, mode, job.projectsScanned.get(), job.filesScanned.get(),
                    allResults.size(), allResults);
            job.status = "DONE";
            job.message = "Search completed";
        } catch (Exception e) {
            job.status = "ERROR";
            job.error = e.getCause() == null ? e.getMessage() : e.getCause().getMessage();
            job.message = "Search failed";
        }
    }

    private List<SearchResult> scanProject(Job job, ProjectRef ref, String query, boolean caseSensitive,
                                           boolean wholeWord, String mode, int threshold, int maxResults) {
        job.currentGroup = ref.group.name();
        job.currentProject = ref.project.name();
        job.currentFile = "Loading branch " + ref.branch + "...";
        try {
            CachedRepository cached = getOrBuildCache(job, ref);
            job.filesTotal.addAndGet(cached.files.size());
            job.projectsScanned.incrementAndGet();
            job.projectsDone.incrementAndGet();
            job.currentFile = "Searching indexed files...";

            List<SearchResult> results = new ArrayList<>();
            for (SourceFile file : cached.files) {
                job.currentGroup = ref.group.name();
                job.currentProject = ref.project.name();
                job.currentFile = file.path;
                job.filesScanned.incrementAndGet();
                job.filesDone.incrementAndGet();
                findMatches(file.content, query, caseSensitive, wholeWord, mode, threshold, ref.project,
                        ref.group.name(), ref.branch, file.path, results, maxResults);
                job.matches.set(Math.min(maxResults, job.matches.get() + results.size() - job.lastResultCountForProject.getOrDefault(ref.project.id(), 0)));
                job.lastResultCountForProject.put(ref.project.id(), results.size());
                if (results.size() >= maxResults) break;
            }
            job.groupProjectCompleted(ref.group.name());
            return results;
        } catch (RuntimeException ex) {
            job.currentFile = "Branch " + ref.branch + " unavailable — skipped";
            job.projectsDone.incrementAndGet();
            job.groupProjectCompleted(ref.group.name());
            return List.of();
        }
    }

    private CachedRepository getOrBuildCache(Job job, ProjectRef ref) {
        // Cache by commit SHA, not only by branch name. This prevents a stale
        // source index from hiding newly-added/changed text on an unchanged branch.
        String commit = gitlab.getBranchCommit(ref.project.id(), ref.branch);
        String key = CACHE_VERSION + "@" + ref.project.id() + "@" + ref.branch + "@" + commit;
        CachedRepository cached = repositoryCache.get(key);
        if (cached != null && !cached.expired()) {
            job.message = "Using cached source index";
            return cached;
        }
        job.message = "Building source index from GitLab";

        List<GitlabRepositoryTreeItem> tree = gitlab.getRepositoryTree(ref.project.id(), ref.branch);
        List<GitlabRepositoryTreeItem> sourceItems = tree.stream()
                .filter(x -> "blob".equalsIgnoreCase(x.type())
                        && x.id() != null
                        && x.path() != null
                        && !isExcludedPath(x.path())
                        && !looksBinary(x.path()))
                .toList();
        List<SourceFile> files = Collections.synchronizedList(new ArrayList<>());
        for (GitlabRepositoryTreeItem item : sourceItems) {
            job.currentFile = item.path();
            try {
                String content = gitlab.getBlobFile(ref.project.id(), item.id());
                if (content != null && !content.isEmpty()) files.add(new SourceFile(item.path(), content));
            } catch (RuntimeException ignored) { }
        }
        CachedRepository created = new CachedRepository(ref.branch, files, Instant.now().toEpochMilli());
        repositoryCache.put(key, created);
        return created;
    }

    private Map<Long, ProjectRef> discoverSelectedProjects(List<GitlabGroup> groups, Set<Long> wantedProjects, String environment) {
        Map<Long, ProjectRef> result = new LinkedHashMap<>();
        for (GitlabGroup group : groups) {
            for (int page = 1; ; page++) {
                List<GitlabProject> projects = gitlab.getGroupProjects(group.id(), page);
                if (projects.isEmpty()) break;
                for (GitlabProject p : projects) {
                    if (p.id() != null && (wantedProjects.isEmpty() || wantedProjects.contains(p.id())) && p.defaultBranch() != null && !p.defaultBranch().isBlank())
                        result.putIfAbsent(p.id(), new ProjectRef(group, p, branchFor(group.name(), environment)));
                }
                if (projects.size() < 100) break;
            }
        }
        return result;
    }

    private List<GitlabGroup> discoverGroups(Set<String> requested) {
        List<GitlabGroup> result = new ArrayList<>();
        for (int page = 1; ; page++) {
            List<GitlabGroup> pageGroups = gitlab.getGroups(page);
            if (pageGroups.isEmpty()) break;
            for (GitlabGroup group : pageGroups) {
                if (group.name() != null && (requested.isEmpty() || requested.contains(group.name().toLowerCase(Locale.ROOT)))) result.add(group);
            }
            if (pageGroups.size() < 100) break;
        }
        return result;
    }

    private void findMatches(String content, String query, boolean caseSensitive, boolean wholeWord,
                             String mode, int threshold, GitlabProject project, String group, String branch,
                             String filePath, List<SearchResult> results, int maxResults) {
        String[] lines = content.split("\\R", -1);
        for (int i = 0; i < lines.length && results.size() < maxResults; i++) {
            String line = lines[i];
            if (mode.equals("exact")) {
                int index = findExactIndex(line, query, caseSensitive, wholeWord);
                if (index >= 0) {
                    results.add(new SearchResult(project.id(), project.name(), group, project.webUrl(), branch, filePath, i + 1, line.trim(), index + 1, 100));
                }
            } else {
                int score = fuzzyScore(line, query, caseSensitive, wholeWord);
                if (score >= threshold) results.add(new SearchResult(project.id(), project.name(), group, project.webUrl(), branch, filePath, i + 1, line.trim(), 1, score));
            }
        }
    }


    /**
     * Exact text matching. Search normalization deliberately treats different
     * dash characters and invisible Unicode formatting characters consistently,
     * so identifiers/config keys such as portal-provider are searchable exactly
     * as they appear to a user.
     */
    private int findExactIndex(String line, String query, boolean caseSensitive, boolean wholeWord) {
        if (line == null || query == null || query.isEmpty()) return -1;

        String original = normalizeSearchText(line, caseSensitive);
        String needle = normalizeSearchText(query, caseSensitive);
        if (needle.isEmpty()) return -1;

        int from = 0;
        while (from <= original.length() - needle.length()) {
            int index = original.indexOf(needle, from);
            if (index < 0) return -1;
            if (!wholeWord || isWholeWordMatch(original, index, index + needle.length())) return index;
            from = index + Math.max(1, needle.length());
        }
        return -1;
    }

    private String normalizeSearchText(String value, boolean caseSensitive) {
        String s = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
                .replace('\u2010', '-')
                .replace('\u2011', '-')
                .replace('\u2012', '-')
                .replace('\u2013', '-')
                .replace('\u2014', '-')
                .replace('\u2212', '-')
                .replace("\u200B", "")
                .replace("\u200C", "")
                .replace("\u200D", "")
                .replace("\uFEFF", "");
        return caseSensitive ? s : s.toLowerCase(Locale.ROOT);
    }

    private boolean isWholeWordMatch(String line, int start, int end) {
        boolean leftOk = start == 0 || !isWordChar(line.charAt(start - 1));
        boolean rightOk = end >= line.length() || !isWordChar(line.charAt(end));
        return leftOk && rightOk;
    }

    private boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private int fuzzyScore(String line, String query, boolean caseSensitive, boolean wholeWord) {
        if (line.isBlank()) return 0;
        String source = caseSensitive ? line : line.toLowerCase(Locale.ROOT);
        String needle = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
        if (wholeWord) {
            int best = 0;
            for (String word : source.split("[^\\p{L}\\p{N}_]+", -1)) best = Math.max(best, similarity(word, needle));
            return best;
        }
        int best = similarity(source, needle);
        int window = Math.min(source.length(), Math.max(needle.length() + 12, needle.length() * 2));
        for (int start = 0; start < source.length(); start += Math.max(1, needle.length() / 2)) {
            best = Math.max(best, similarity(source.substring(start, Math.min(source.length(), start + window)), needle));
            if (best == 100) break;
        }
        return best;
    }

    private int similarity(String a, String b) {
        if (a.equals(b) || a.contains(b)) return 100;
        if (a.isEmpty() || b.isEmpty()) return 0;
        int max = Math.max(a.length(), b.length()), distance = levenshtein(a, b);
        return (int) Math.round(100.0 * (max - distance) / max);
    }

    private int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1], curr = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            curr[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev; prev = curr; curr = t;
        }
        return prev[b.length()];
    }

    private boolean isExcludedPath(String path) {
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        String[] parts = normalized.split("/");
        for (int i = 0; i + 1 < parts.length; i++) {
            if ("resources".equals(parts[i]) && "db".equals(parts[i + 1])) return true;
        }
        return false;
    }

    private boolean looksBinary(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        String[] ext = {".png",".jpg",".jpeg",".gif",".webp",".ico",".pdf",".zip",".jar",".war",".class",".exe",".dll",".so",".woff",".woff2",".ttf",".eot",".mp3",".mp4",".avi",".mov",".7z",".gz",".tar"};
        for (String e : ext) if (p.endsWith(e)) return true;
        return false;
    }

    private void validate(SearchRequest r) {
        if (r == null || r.query() == null || r.query().isBlank()) throw new IllegalArgumentException("query must not be blank");
        normalizeEnvironment(r.environment());
    }

    private String normalizeEnvironment(String environment) {
        if (environment == null || environment.isBlank()) throw new IllegalArgumentException("environment must be one of sit, uat, prod");
        String e = environment.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("sit", "uat", "prod").contains(e)) throw new IllegalArgumentException("environment must be one of sit, uat, prod");
        return e;
    }

    private String branchFor(String groupName, String environment) {
        String env = normalizeEnvironment(environment);
        if ("frontend".equalsIgnoreCase(groupName)) {
            return switch (env) { case "sit" -> "dev"; case "uat" -> "staging"; default -> "prod"; };
        }
        // backend and Backend-CMS use the same lifecycle branches.
        return env;
    }
    private String normalizeMode(String mode) { return "fuzzy".equalsIgnoreCase(mode) ? "fuzzy" : "exact"; }
    private Set<String> normalizeGroups(List<String> groups) {
        if (groups == null) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (String g : groups) if (g != null && !g.isBlank()) out.add(g.trim().toLowerCase(Locale.ROOT));
        return out;
    }

    private record SourceFile(String path, String content) {}
    private record CachedRepository(String branch, List<SourceFile> files, long createdAt) { boolean expired() { return System.currentTimeMillis() - createdAt > CACHE_TTL_MS; } }
    private record ProjectRef(GitlabGroup group, GitlabProject project, String branch) {}

    private final class Job {
        final String id; final SearchRequest request;
        volatile String status = "QUEUED", message = "Queued";
        volatile String currentGroup = "", currentProject = "", currentFile = "";
        volatile String error; volatile SearchResponse response;
        volatile int groupsTotal, groupsDone, projectsTotal;
        final AtomicInteger filesTotal = new AtomicInteger();
        final AtomicInteger projectsDone = new AtomicInteger(), filesDone = new AtomicInteger(), filesScanned = new AtomicInteger(), matches = new AtomicInteger(), projectsScanned = new AtomicInteger();
        final ConcurrentHashMap<Long,Integer> lastResultCountForProject = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, AtomicInteger> groupRemaining = new ConcurrentHashMap<>();
        final Set<String> completedGroups = ConcurrentHashMap.newKeySet();
        Job(String id, SearchRequest request) { this.id=id; this.request=request; }
        void initGroupCounts(Collection<ProjectRef> refs) {
            for (ProjectRef ref : refs) groupRemaining.computeIfAbsent(ref.group.name(), k -> new AtomicInteger()).incrementAndGet();
        }
        void groupProjectCompleted(String group) {
            AtomicInteger remaining = groupRemaining.get(group);
            if (remaining != null && remaining.decrementAndGet() == 0 && completedGroups.add(group)) groupsDone = completedGroups.size();
        }
        SearchProgress snapshot() { return new SearchProgress(id,status,message,groupsTotal,groupsDone,projectsTotal,projectsDone.get(),filesTotal.get(),filesDone.get(),filesScanned.get(),matches.get(),currentGroup,currentProject,currentFile,response,error); }
    }
}
