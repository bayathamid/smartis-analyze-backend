package com.shahrtech.gitlabreport.chat;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.shahrtech.gitlabreport.chat.ProjectChatModels.*;

@RestController
@RequestMapping("/api/chat")
@CrossOrigin(origins="*")
public class ProjectChatController {
    private final ProjectChatService service;
    public ProjectChatController(ProjectChatService service) { this.service = service; }

    @PostMapping
    public ResponseEntity<ChatResponse> chat(@RequestBody ChatRequest request) {
        return ResponseEntity.ok(service.chat(request));
    }
}
