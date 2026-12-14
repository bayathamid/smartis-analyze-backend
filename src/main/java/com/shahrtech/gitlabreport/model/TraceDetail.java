package com.shahrtech.gitlabreport.model;

import java.util.List;

public record TraceDetail(String traceId, TraceSummary root, List<TraceEntry> steps) {}
