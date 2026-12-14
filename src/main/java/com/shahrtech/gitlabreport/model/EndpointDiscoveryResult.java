package com.shahrtech.gitlabreport.model;

import java.util.List;

public record EndpointDiscoveryResult(
        String domain,
        Long projectId,
        String projectName,
        String branch,
        int treeEntries,
        int javaFilesFound,
        int javaFilesLoaded,
        int controllerCandidates,
        int methodsDetected,
        int mappedMethodsDetected,
        int totalEndpoints,
        List<ControllerDiagnostic> controllers,
        List<TraceSummary> endpoints,
        List<String> warnings) {

    public record ControllerDiagnostic(
            String file,
            boolean restController,
            boolean controller,
            String classRequestMapping,
            int methodsDetected,
            int mappedMethodsDetected,
            List<String> endpoints,
            String status) {}
}
