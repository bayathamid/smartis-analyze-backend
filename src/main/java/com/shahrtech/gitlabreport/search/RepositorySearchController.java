package com.shahrtech.gitlabreport.search;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

import static com.shahrtech.gitlabreport.search.RepositorySearchModels.*;

@RestController
@CrossOrigin(origins="*")
@RequestMapping("/api/search")
public class RepositorySearchController {
    private final RepositorySearchService service;
    public RepositorySearchController(RepositorySearchService service) { this.service = service; }

    @GetMapping("/catalog")
    public ProjectCatalog catalog(@RequestParam(required=false) List<String> groups, @RequestParam String environment) { return service.catalog(groups, environment); }

    @PostMapping("/repositories/start")
    public Map<String,String> start(@RequestBody SearchRequest request) { return Map.of("jobId", service.startSearch(request)); }

    @GetMapping("/repositories/progress/{jobId}")
    public SearchProgress progress(@PathVariable String jobId) { return service.progress(jobId); }

    @PostMapping("/repositories")
    public SearchResponse search(@RequestBody SearchRequest request) { return service.search(request); }
}
