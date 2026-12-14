package com.shahrtech.gitlabreport.fullstack;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/fullstack-trace")
@CrossOrigin(origins="*")
public class FullStackTraceController {
    private final FullStackTraceService service;
    public FullStackTraceController(FullStackTraceService service){this.service=service;}

    @GetMapping("/graph")
    public FullStackTraceModels.Graph graph(@RequestParam(defaultValue="sit") String domain,
                                             @RequestParam(defaultValue="payment-app") String project,
                                             @RequestParam(defaultValue="false") boolean refresh){
        return service.analyze(domain, project, refresh);
    }

    @PostMapping("/refresh")
    public FullStackTraceModels.Graph refresh(@RequestParam(defaultValue="sit") String domain,
                                             @RequestParam(defaultValue="payment-app") String project){
        return service.analyze(domain, project, true);
    }
}
