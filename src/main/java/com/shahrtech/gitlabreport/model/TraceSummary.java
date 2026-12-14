package com.shahrtech.gitlabreport.model;

public record TraceSummary(String id, Long projectId, String service, String method, String httpMethod, String path, String file) {}
