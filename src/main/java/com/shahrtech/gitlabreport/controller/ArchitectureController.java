package com.shahrtech.gitlabreport.controller;
import com.shahrtech.gitlabreport.model.*;
import com.shahrtech.gitlabreport.service.ArchitectureAnalyzerService;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/architecture")
@CrossOrigin(origins="*")
public class ArchitectureController {
    private final ArchitectureAnalyzerService service;
    public ArchitectureController(ArchitectureAnalyzerService service){this.service=service;}
    @GetMapping("/graph")
    public ArchitectureGraph graph(@RequestParam(defaultValue="sit") String domain,@RequestParam(defaultValue="false") boolean refresh){return service.analyze(domain,refresh);}
    @GetMapping("/endpoints")
    public EndpointDiscoveryResult endpoints(@RequestParam String domain, @RequestParam Long projectId) {
        return service.discoverEndpoints(domain, projectId);
    }

    @GetMapping("/traces/{traceId}")
    public TraceDetail trace(@PathVariable String traceId,@RequestParam(defaultValue="sit") String domain,@RequestParam(defaultValue="false") boolean refresh){return service.trace(domain,traceId,refresh);}
}
