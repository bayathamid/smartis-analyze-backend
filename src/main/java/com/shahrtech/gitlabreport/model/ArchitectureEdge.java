package com.shahrtech.gitlabreport.model;

public record ArchitectureEdge(String id, String source, String target, String type, String label, String sourceFile, String sourceMethod, String details, int confidence) {}
