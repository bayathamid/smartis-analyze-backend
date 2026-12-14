package com.shahrtech.gitlabreport.chat;

import java.util.List;

public final class ProjectChatModels {
    private ProjectChatModels() {}

    public record Message(String role, String content) {}

    public record ChatRequest(
            String message,
            String environment,
            List<Message> history
    ) {}

    public record Source(
            Long projectId,
            String projectName,
            String groupName,
            String branch,
            String filePath,
            Integer lineNumber,
            String snippet
    ) {}

    public record ChatResponse(
            String answer,
            String model,
            String environment,
            int repositoriesConsidered,
            int sourceHits,
            List<Source> sources
    ) {}
}
