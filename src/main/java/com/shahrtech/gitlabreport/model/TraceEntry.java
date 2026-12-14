package com.shahrtech.gitlabreport.model;

import java.util.List;

public record TraceEntry(String id, Long projectId, String service, String kind, String label, String file, String method, String details, List<String> next) {}
