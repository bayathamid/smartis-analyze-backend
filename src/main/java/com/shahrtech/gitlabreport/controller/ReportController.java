package com.shahrtech.gitlabreport.controller;

import com.shahrtech.gitlabreport.model.ProjectLifecycle;
import com.shahrtech.gitlabreport.service.GitlabMergeReportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.CrossOrigin;

import java.util.List;

@RestController
@CrossOrigin(origins="*")
@RequestMapping("/api/reports")
@Tag(name = "GitLab Reports")
public class ReportController {
    private final GitlabMergeReportService reportService;

    public ReportController(GitlabMergeReportService reportService) {
        this.reportService = reportService;
    }

    @GetMapping("/project-lifecycles")
    @Operation(summary = "Get the latest merge lifecycle for every accessible GitLab project")
    public List<ProjectLifecycle> projectLifecycles() {
        return reportService.getProjectLifecycles();
    }
}
