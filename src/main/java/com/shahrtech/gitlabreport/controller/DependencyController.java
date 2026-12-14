package com.shahrtech.gitlabreport.controller;

import com.shahrtech.gitlabreport.model.ProjectDependencyGraph;
import com.shahrtech.gitlabreport.service.GitlabDependencyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.CrossOrigin;

@RestController
@CrossOrigin(origins="*")
@RequestMapping("/api/reports")
@Tag(name = "GitLab Dependencies")
public class DependencyController {
    private final GitlabDependencyService dependencyService;

    public DependencyController(GitlabDependencyService dependencyService) {
        this.dependencyService = dependencyService;
    }

    @GetMapping("/project-dependencies")
    @Operation(summary = "Discover domain-specific microservice dependencies using the Trace Feign/config rules")
    public ProjectDependencyGraph projectDependencies(
            @RequestParam(defaultValue = "sit") String domain,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return dependencyService.getDependencyGraph(domain, refresh);
    }
}
