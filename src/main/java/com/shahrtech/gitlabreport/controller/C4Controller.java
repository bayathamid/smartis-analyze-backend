package com.shahrtech.gitlabreport.controller;

import com.shahrtech.gitlabreport.model.ArchitectureGraph;
import com.shahrtech.gitlabreport.service.ArchitectureAnalyzerService;
import com.shahrtech.gitlabreport.service.C4DiagramService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/c4")
@CrossOrigin(origins="*")
public class C4Controller {
    private final C4DiagramService c4;
    private final ArchitectureAnalyzerService analyzer;

    public C4Controller(C4DiagramService c4, ArchitectureAnalyzerService analyzer) {
        this.c4 = c4;
        this.analyzer = analyzer;
    }

    @GetMapping("/views")
    public List<Map<String,String>> views(@RequestParam(defaultValue="sit") String domain) {
        ArchitectureGraph graph = analyzer.analyze(domain, false);
        return c4.views(graph);
    }

    @GetMapping(value="/diagram", produces="image/svg+xml")
    public ResponseEntity<byte[]> diagram(
            @RequestParam(defaultValue="sit") String domain,
            @RequestParam(defaultValue="container") String view,
            @RequestParam(required=false) String serviceId,
            @RequestParam(defaultValue="false") boolean refresh,
            @RequestParam(defaultValue="true") boolean dark) {
        byte[] svg = c4.render(domain, view, serviceId, refresh, dark);
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("image/svg+xml"))
                .cacheControl(CacheControl.maxAge(5, TimeUnit.MINUTES).cachePublic())
                .body(svg);
    }
}
