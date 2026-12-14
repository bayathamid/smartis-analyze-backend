package com.shahrtech.gitlabreport.fullstack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shahrtech.gitlabreport.client.GitlabClient;
import com.shahrtech.gitlabreport.model.*;
import com.shahrtech.gitlabreport.service.ArchitectureAnalyzerService;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.*;

/**
 * Full-stack map for the main frontend application.
 *
 * payment-app is the primary application. The hierarchy is deliberately based on
 * the conventions used by the frontend source tree:
 *
 *   Next.js route (/app/<feature>) -> feature (/features/<feature>)
 *      -> views (/screens, /modals) -> commands (buttons / UI controls)
 *      -> frontend API call -> backend endpoint -> existing backend trace.
 */
@Service
public class FullStackTraceService {
    private static final Map<String,String> FRONT_BRANCH = Map.of("sit","dev","uat","staging","prod","prod");
    private static final String MAIN_PROJECT = "payment-app";
    private final GitlabClient gitlab;
    private final ArchitectureAnalyzerService backend;
    private final ObjectMapper mapper;
    private final Map<String, FullStackTraceModels.Graph> cache = new ConcurrentHashMap<>();
    private final Path cacheDir;

    public FullStackTraceService(GitlabClient gitlab, ArchitectureAnalyzerService backend, ObjectMapper mapper, org.springframework.core.env.Environment env) {
        this.gitlab = gitlab; this.backend = backend; this.mapper = mapper;
        this.cacheDir = Paths.get(env.getProperty("architecture.cache-dir", ".architecture-cache")).toAbsolutePath().normalize().resolve("fullstack-v3");
        try { Files.createDirectories(cacheDir); } catch (Exception ignored) {}
    }

    public FullStackTraceModels.Graph analyze(String domain, boolean refresh) { return analyze(domain, MAIN_PROJECT, refresh); }

    public FullStackTraceModels.Graph analyze(String domain, String projectName, boolean refresh) {
        String d = normalize(domain);
        String project = normalizeProject(projectName);
        String key = d + "@" + project.toLowerCase(Locale.ROOT);
        if (!refresh) {
            FullStackTraceModels.Graph memory = cache.get(key);
            if (memory != null) return memory;
            try {
                Path f=cacheDir.resolve(d+"-"+safeFile(project)+".json");
                if(Files.exists(f)){ FullStackTraceModels.Graph disk=mapper.readValue(f.toFile(), FullStackTraceModels.Graph.class); cache.put(key,disk); return disk; }
            } catch(Exception ignored) {}
        }

        // Full-stack analysis is intentionally restricted to payment-app.
        if (!MAIN_PROJECT.equalsIgnoreCase(project)) {
            var g = new FullStackTraceModels.Graph(d, MAIN_PROJECT, FRONT_BRANCH.get(d), 0, 0, List.of(), List.of(),
                    List.of("Full-stack trace currently analyzes only frontend/payment-app."));
            cache.put(key,g); persist(d,project,g); return g;
        }

        GitlabProject frontend = findFrontendProject(MAIN_PROJECT);
        if (frontend == null) {
            var g = new FullStackTraceModels.Graph(d, MAIN_PROJECT, FRONT_BRANCH.get(d), 0, 0, List.of(), List.of(),
                    List.of("Frontend project 'payment-app' was not found in the frontend group."));
            cache.put(key,g); persist(d,project,g); return g;
        }
        String branch = FRONT_BRANCH.get(d);
        List<GitlabRepositoryTreeItem> tree = gitlab.getRepositoryTree(frontend.id(), branch);
        Map<String,String> files = new LinkedHashMap<>();
        for (GitlabRepositoryTreeItem item : tree) {
            String p = item.path();
            if (p == null || !isFrontendSource(p)) continue;
            try { files.put(p.replace('\\','/'), gitlab.getBlobFile(frontend.id(), item.id())); }
            catch (Exception ignored) { }
        }

        List<FullStackTraceModels.Node> nodes = new ArrayList<>();
        List<FullStackTraceModels.Edge> edges = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> nodeIds = new HashSet<>();

        List<Route> routes = discoverRoutes(files);
        List<Feature> features = discoverFeatures(files, routes);
        List<View> views = discoverViews(files, features);
        Map<String,Set<String>> viewScopes = buildViewScopes(files, views, features);
        List<Command> commands = discoverCommands(files, views, viewScopes);
        List<ApiCall> calls = discoverApiCalls(files);

        for (Route r : routes) addNode(nodes,nodeIds,new FullStackTraceModels.Node(r.id,"ROUTE",r.label,null,r.file,null,"Next.js App Router route"));
        for (Feature f : features) {
            addNode(nodes,nodeIds,new FullStackTraceModels.Node(f.id,"FEATURE",f.name,null,f.file,null,"Business feature mapped from route /app/"+f.name));
            if (f.routeId != null) addEdge(edges,f.routeId,f.id,"CONTAINS",f.name);
        }
        for (View v : views) {
            addNode(nodes,nodeIds,new FullStackTraceModels.Node(v.id,"VIEW",v.label,null,v.file,null,v.details));
            if (v.featureId != null) addEdge(edges,v.featureId,v.id,"CONTAINS",v.label);
        }
        for (Command c : commands) {
            addNode(nodes,nodeIds,new FullStackTraceModels.Node(c.id,"COMMAND",c.label,null,c.file,c.handler,"UI command / control"));
            if (c.viewId != null) addEdge(edges,c.viewId,c.id,"CONTAINS",c.label);
            else if (c.featureId != null) addEdge(edges,c.featureId,c.id,"CONTAINS",c.label);
        }

        for (ApiCall c : calls) {
            String aid="frontend-api:"+slug(c.name+":"+c.method+":"+c.path+":"+c.file+":"+c.line);
            addNode(nodes,nodeIds,new FullStackTraceModels.Node(aid,"FRONTEND_API",c.name+" · "+c.method+" "+c.path,null,c.file,c.name,"Frontend API request discovered statically"));
            Set<String> relatedViews = relatedViews(c.file, views, viewScopes);
            Set<String> relatedCommands = commands.stream().filter(x -> relatedViews.contains(x.viewId) || (x.viewId == null && Objects.equals(x.featureId, featureForFile(c.file,features)))).map(x->x.id).collect(java.util.stream.Collectors.toSet());
            for (String vid : relatedViews) addEdge(edges,vid,aid,"CALLS","view/API relationship");
            for (String cid : relatedCommands) addEdge(edges,cid,aid,"CALLS","command/API relationship");

            BackendMatch match=findBackendMatch(d,c);
            if(match!=null) {
                String bid="backend-endpoint:"+match.endpoint.id();
                addNode(nodes,nodeIds,new FullStackTraceModels.Node(bid,"BACKEND_ENDPOINT",match.endpoint.httpMethod()+" "+match.endpoint.path()+" · "+match.endpoint.method(),match.endpoint.projectId(),match.endpoint.file(),match.endpoint.method(),"Matched by HTTP method + normalized route"));
                addEdge(edges,aid,bid,"HTTP_CALL","connects to backend");
                try {
                    TraceDetail detail=backend.trace(d,match.endpoint.id(),false);
                    String prev=bid;
                    for(TraceEntry step:detail.steps()) {
                        if(step.kind().equals("ENDPOINT")) continue;
                        String sid="backend-trace:"+step.id();
                        addNode(nodes,nodeIds,new FullStackTraceModels.Node(sid,"BACKEND_"+step.kind(),step.label(),step.projectId(),step.file(),step.method(),step.details()));
                        addEdge(edges,prev,sid,"TRACE",step.kind()); prev=sid;
                    }
                } catch(Exception e) { warnings.add("Backend trace failed for "+c.method+" "+c.path+": "+e.getMessage()); }
            } else warnings.add("No backend endpoint matched "+c.method+" "+c.path+" from "+c.file);
        }
        if(routes.isEmpty()) warnings.add("No Next.js App Router routes were discovered under src/app.");
        if(features.isEmpty()) warnings.add("No feature folders matching /features/<feature> were discovered.");
        if(views.isEmpty()) warnings.add("No feature views/forms were discovered under /features/<feature>/screens or /modals.");
        if(calls.isEmpty()) warnings.add("No RTK Query/API calls were discovered.");

        var g=new FullStackTraceModels.Graph(d,MAIN_PROJECT,branch,nodes.size(),edges.size(),nodes,edges,warnings);
        cache.put(key,g); persist(d,project,g); return g;
    }

    private void persist(String domain,String project,FullStackTraceModels.Graph graph){try{Files.createDirectories(cacheDir);mapper.writeValue(cacheDir.resolve(domain+"-"+safeFile(project)+".json").toFile(),graph);}catch(Exception ignored){}}
    private String normalizeProject(String x){return MAIN_PROJECT;}
    private String safeFile(String x){return x.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]","-");}

    private GitlabProject findFrontendProject(String projectName) {
        Map<Long,GitlabProject> all=new LinkedHashMap<>();
        for(int page=1;;page++){List<GitlabProject> ps=gitlab.getProjects(page);if(ps.isEmpty())break;ps.forEach(p->all.putIfAbsent(p.id(),p));}
        return all.values().stream().filter(p->projectName.equalsIgnoreCase(p.name())&&isFrontend(p)).findFirst().orElse(null);
    }
    private boolean isFrontend(GitlabProject p){String n=p.namespace()==null?"":p.namespace().name();String np=p.namespace()==null?"":p.namespace().fullPath();String pp=p.pathWithNamespace()==null?"":p.pathWithNamespace();return pathHasFrontend(n)||pathHasFrontend(np)||pathHasFrontend(pp);}
    private boolean pathHasFrontend(String x){return x!=null&&x.toLowerCase(Locale.ROOT).replace('\\','/').matches("(^|/)frontend(/|$)");}
    private String normalize(String x){String d=x==null?"sit":x.toLowerCase(Locale.ROOT);if(!FRONT_BRANCH.containsKey(d))throw new IllegalArgumentException("domain must be sit, uat or prod");return d;}
    private boolean isFrontendSource(String p){String x=p.toLowerCase(Locale.ROOT);return (x.endsWith(".ts")||x.endsWith(".tsx")||x.endsWith(".js")||x.endsWith(".jsx"))&&!x.contains("node_modules/");}

    private record Route(String id,String label,String file,String route,String featureName){}
    private record Feature(String id,String name,String file,String routeId){}
    private record View(String id,String label,String file,String featureId,String details){}
    private record Command(String id,String label,String file,String handler,String featureId,String viewId){}
    private record ApiCall(String name,String method,String path,String file,int line){}
    private record BackendMatch(TraceSummary endpoint){}

    private List<Route> discoverRoutes(Map<String,String> files){
        List<Route> out=new ArrayList<>();
        for(String f:files.keySet()){
            String n=f.replace('\\','/');String low=n.toLowerCase(Locale.ROOT);
            int i=low.indexOf("src/app/");String app=i>=0?n.substring(i+8):(low.startsWith("app/")?n:null);if(app==null)continue;
            if(!app.matches("(?i).*?/page\\.(tsx|ts|jsx|js)$")&&!app.matches("(?i)page\\.(tsx|ts|jsx|js)$"))continue;
            String route=app.replaceFirst("(?i)^app/","").replaceFirst("(?i)/page\\.(tsx|ts|jsx|js)$","");if(route.isBlank())route="/";else route="/"+route;
            route=route.replaceAll("/\\([^/]+\\)","").replaceAll("\\[\\[\\.\\.\\.([^]]+)\\]\\]","[$1]").replaceAll("\\[([^]]+)\\]",":$1");
            String feature=route.equals("/")?"home":route.split("/")[1];
            out.add(new Route("route:"+route+":"+f,route,f,route,feature));
        }
        return out;
    }

    private List<Feature> discoverFeatures(Map<String,String> files,List<Route> routes){
        Map<String,Feature> out=new LinkedHashMap<>();
        for(Route r:routes){
            String feature=r.featureName;
            if("home".equals(feature))continue;
            String prefix=findFeaturePrefix(files.keySet(),feature);
            String file=prefix==null?null:prefix;
            String id="feature:"+feature.toLowerCase(Locale.ROOT);
            out.putIfAbsent(id,new Feature(id,feature,file,r.id));
        }
        // Also discover feature folders that do not yet have a page under /app.
        Pattern p=Pattern.compile("(?i)(?:^|/)features/([^/]+)/");
        for(String f:files.keySet()){
            Matcher m=p.matcher(f);if(!m.find())continue;String name=m.group(1);String id="feature:"+name.toLowerCase(Locale.ROOT);String routeId=routes.stream().filter(r->r.featureName.equalsIgnoreCase(name)).map(r->r.id).findFirst().orElse(null);out.putIfAbsent(id,new Feature(id,name,f,routeId));
        }
        return new ArrayList<>(out.values());
    }
    private String findFeaturePrefix(Set<String> files,String feature){String pref="features/"+feature+"/";return files.stream().filter(f->f.replace('\\','/').toLowerCase(Locale.ROOT).contains("/"+pref.toLowerCase(Locale.ROOT))||f.toLowerCase(Locale.ROOT).startsWith(pref.toLowerCase(Locale.ROOT))).findFirst().orElse(null);}

    private List<View> discoverViews(Map<String,String> files,List<Feature> features){
        List<View> out=new ArrayList<>();
        for(Feature f:features){
            String base=featureBase(f.name);
            for(String file:files.keySet()){
                String x=file.replace('\\','/');String low=x.toLowerCase(Locale.ROOT);String baseLow=base.toLowerCase(Locale.ROOT);int basePos=low.indexOf("/"+baseLow+"/");if(basePos<0&&low.startsWith(baseLow+"/"))basePos=0;if(basePos<0)continue;String scoped=x.substring(basePos+(basePos==0?0:1));
                String scopedLow=scoped.toLowerCase(Locale.ROOT);boolean screen=scopedLow.matches(".*screens(?:/.*)?\\.(tsx|ts|jsx|js)$");boolean modal=scopedLow.matches(".*modals(?:/.*)?\\.(tsx|ts|jsx|js)$");if(!screen&&!modal)continue;
                String rel=scoped.substring(base.length()+1);String label=rel.replaceFirst("(?i)\\.(tsx|ts|jsx|js)$","").replace("/", " › ");
                String id="view:"+f.name+":"+rel;
                out.add(new View(id,label,file,f.id,screen?"Feature screen":"Feature modal"));
            }
        }
        return out;
    }
    private String featureBase(String feature){return "features/"+feature;}

    private Map<String,Set<String>> buildViewScopes(Map<String,String> files,List<View> views,List<Feature> features){
        Map<String,Set<String>> result=new HashMap<>();
        for(View v:views){Set<String> scope=new LinkedHashSet<>();collectImports(v.file,files,scope,new HashSet<>(),0);result.put(v.id,scope);}
        return result;
    }
    private void collectImports(String file,Map<String,String> files,Set<String> out,Set<String> visiting,int depth){
        if(depth>8||!visiting.add(file))return;out.add(file);String text=files.get(file);if(text==null)return;Matcher m=Pattern.compile("(?m)^(?:import\\s+(?:[^;]*?\\s+from\\s+)?|export\\s+[^;]*?\\s+from\\s+)[\\\"'](.+?)[\\\"']\\s*;?").matcher(text);
        while(m.find()){String imp=m.group(1);if(!imp.startsWith("."))continue;String resolved=resolveImport(file,imp,files);if(resolved!=null)collectImports(resolved,files,out,visiting,depth+1);}
    }
    private String resolveImport(String from,String imp,Map<String,String> files){String base=from.substring(0,Math.max(0,from.lastIndexOf('/')));String p=normalizeRel(base+"/"+imp);for(String ext:new String[]{"",".tsx",".ts",".jsx",".js"}){String x=p+ext;if(files.containsKey(x))return x;}for(String ext:new String[]{"/index.tsx","/index.ts","/index.jsx","/index.js"}){String x=p+ext;if(files.containsKey(x))return x;}return null;}
    private String normalizeRel(String p){Deque<String> d=new ArrayDeque<>();for(String s:p.replace('\\','/').split("/")){if(s.isBlank()||s.equals("."))continue;if(s.equals("..")){if(!d.isEmpty())d.removeLast();}else d.addLast(s);}return String.join("/",d);}

    private List<Command> discoverCommands(Map<String,String> files,List<View> views,Map<String,Set<String>> scopes){
        List<Command> out=new ArrayList<>();
        Map<String,View> owner=new HashMap<>();for(View v:views)for(String f:scopes.getOrDefault(v.id,Set.of()))owner.putIfAbsent(f,v);
        for(Map.Entry<String,String> e:files.entrySet()){
            String f=e.getKey();String low=f.toLowerCase(Locale.ROOT);if(!low.endsWith(".tsx")&&!low.endsWith(".jsx"))continue;
            View v=owner.get(f);FeatureOwner fo=featureOwner(f,views);Matcher m=Pattern.compile("(?is)<(?:button|Button)\\b([^>]*)>(.*?)</(?:button|Button)>").matcher(e.getValue()==null?"":e.getValue());int i=0;
            while(m.find()){String label=strip(m.group(2));String attrs=m.group(1);if(label.isBlank())label=first(attrs,"(?:aria-label|title|name)\\s*=\\s*[\\\"']([^\\\"']+)");if(label==null||label.isBlank())label="UI command";String handler=attr(attrs,"onClick");String id="command:"+f+":"+(++i);out.add(new Command(id,label,f,handler,fo.featureId,v==null?null:v.id));}
        }
        return out;
    }
    private record FeatureOwner(String featureId){}
    private FeatureOwner featureOwner(String file,List<View> views){String x=file.toLowerCase(Locale.ROOT);Matcher m=Pattern.compile("(?:^|/)features/([^/]+)/").matcher(x);if(m.find())return new FeatureOwner("feature:"+m.group(1));return new FeatureOwner(null);}
    private Set<String> relatedViews(String file,List<View> views,Map<String,Set<String>> scopes){Set<String>s=new LinkedHashSet<>();for(View v:views)if(scopes.getOrDefault(v.id,Set.of()).contains(file))s.add(v.id);return s;}
    private String featureForFile(String file,List<Feature> features){String x=file.toLowerCase(Locale.ROOT);for(Feature f:features)if(x.matches(".*(?:^|/)features/"+Pattern.quote(f.name.toLowerCase(Locale.ROOT))+"/.*"))return f.id;return null;}

    private List<ApiCall> discoverApiCalls(Map<String,String> files){
        List<ApiCall> out=new ArrayList<>();
        for(Map.Entry<String,String> e:files.entrySet()){String text=e.getValue();if(text==null)continue;
            Matcher b=Pattern.compile("(?s)([A-Za-z_$][\\w$]*)\\s*:\\s*builder\\.(?:query|mutation)\\s*\\([^)]*?query\\s*:\\s*(?:\\([^)]*\\)|[A-Za-z_$][\\w$]*)\\s*=>\\s*(?:\\(\\s*)?\\{([^}]*)\\}").matcher(text);
            while(b.find()){String body=b.group(2);String path=first(body,"(?:url|path)\\s*:\\s*[`\\\"]([^`\\\"]+)");String method=first(body,"method\\s*:\\s*[`\\\"]([A-Za-z]+)");if(path!=null)out.add(new ApiCall(b.group(1),method==null?"GET":method.toUpperCase(),cleanPath(path),e.getKey(),line(text,b.start())));}
            Matcher q=Pattern.compile("(?s)([A-Za-z_$][\\w$]*)\\s*:\\s*builder\\.(?:query|mutation).*?query\\s*:\\s*(?:\\([^)]*\\)|[A-Za-z_$][\\w$]*)\\s*=>\\s*[`\\\"]([^`\\\"]+)[`\\\"]").matcher(text);while(q.find())out.add(new ApiCall(q.group(1),"GET",cleanPath(q.group(2)),e.getKey(),line(text,q.start())));
            Matcher fetch=Pattern.compile("(?s)fetch\\s*\\(\\s*[`\\\"]([^`\\\"]+)[`\\\"](?:\\s*,\\s*\\{([^}]*)\\})?").matcher(text);while(fetch.find()){String body=fetch.group(2);out.add(new ApiCall("fetch",body==null?"GET":Optional.ofNullable(first(body,"method\\s*:\\s*[`\\\"]([A-Za-z]+)" )).orElse("GET").toUpperCase(),cleanPath(fetch.group(1)),e.getKey(),line(text,fetch.start())));}
        }return dedupeCalls(out);
    }
    private BackendMatch findBackendMatch(String domain,ApiCall c){ArchitectureGraph g=backend.analyze(domain,false);return g.traces().stream().filter(e->e.httpMethod()!=null&&e.httpMethod().equalsIgnoreCase(c.method)).filter(e->routesMatch(c.path,e.path())).map(BackendMatch::new).findFirst().orElse(null);}
    private boolean routesMatch(String a,String b){String x=normalizePath(a),y=normalizePath(b);if(x.equals(y))return true;x=x.replaceAll("/v\\d+(?:\\.\\d+)?(?=/|$)","");y=y.replaceAll("/v\\d+(?:\\.\\d+)?(?=/|$)","");return x.equals(y)||x.endsWith(y)||y.endsWith(x);}
    private String normalizePath(String x){if(x==null)return "/";String p=x.replaceAll("\\$\\{[^}]+}","").replaceAll("//+","/");if(!p.startsWith("/"))p="/"+p;return p.replaceAll("/$","").toLowerCase(Locale.ROOT);}
    private String cleanPath(String x){return x.split("[?#]",2)[0];}
    private String first(String s,String r){Matcher m=Pattern.compile(r,Pattern.CASE_INSENSITIVE).matcher(s);return m.find()?m.group(1):null;}
    private String attr(String a,String key){return first(a,"(?:^|\\s)"+key+"\\s*=\\s*\\{\\s*([^}]+)");}
    private String strip(String x){return x==null?"":x.replaceAll("<[^>]+>"," ").replaceAll("\\{[^}]+}"," ").replaceAll("\\s+"," ").trim();}
    private int line(String s,int p){return (int)s.substring(0,Math.min(p,s.length())).chars().filter(c->c=='\n').count()+1;}
    private String slug(String x){return x==null?"unknown":x.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-");}
    private void addNode(List<FullStackTraceModels.Node> n,Set<String> ids,FullStackTraceModels.Node x){if(ids.add(x.id()))n.add(x);}
    private void addEdge(List<FullStackTraceModels.Edge> e,String s,String t,String type,String label){if(s==null||t==null)return;e.add(new FullStackTraceModels.Edge("edge:"+s+":"+t+":"+type,s,t,type,label));}
    private List<ApiCall> dedupeCalls(List<ApiCall> in){Map<String,ApiCall> m=new LinkedHashMap<>();for(ApiCall x:in)m.putIfAbsent(x.method+" "+x.path+" "+x.name,x);return new ArrayList<>(m.values());}
}
