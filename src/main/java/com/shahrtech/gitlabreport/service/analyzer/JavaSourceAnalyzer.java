package com.shahrtech.gitlabreport.service.analyzer;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.IfStmt;
import com.shahrtech.gitlabreport.model.GitlabProject;
import com.shahrtech.gitlabreport.model.TraceSummary;
import com.shahrtech.gitlabreport.service.parser.JavaAstParserService;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AST-based Java source extractor for the static architecture analyzer.
 *
 * <p>This replaces the hand-written regular expressions previously embedded in
 * {@code ArchitectureAnalyzerService.parseJava(...)}. Using JavaParser's concrete syntax tree
 * removes the whole class of regex errors: string/comment false positives, generics with
 * commas, multi-line annotations and nested-brace method bodies.</p>
 *
 * <p>The extracted facts are intentionally identical in shape to the legacy regex parser
 * (same record fields consumed by the trace walker), so every REST endpoint and cached JSON
 * contract stays unchanged for the frontend:</p>
 * <ul>
 *   <li>Controller classes and their HTTP endpoints ({@link TraceSummary}).</li>
 *   <li>Methods with their call graph, variable types and if/else branch evidence.</li>
 *   <li>Feign client declarations (interface + per-method mapping hints).</li>
 *   <li>Kafka producers/consumers, Redis and database operation evidence.</li>
 * </ul>
 */
@Service
public class JavaSourceAnalyzer {

    private static final Set<String> CONTROLLER_ANNOTATIONS = Set.of("RestController", "Controller");

    private static final Map<String, String> MAPPING_VERBS = Map.of(
            "GetMapping", "GET",
            "PostMapping", "POST",
            "PutMapping", "PUT",
            "DeleteMapping", "DELETE",
            "PatchMapping", "PATCH");

    private static final Pattern REQUEST_METHOD_PATTERN = Pattern.compile("RequestMethod\\.(\\w+)");

    private static final Set<String> REDIS_RECEIVERS =
            Set.of("redistemplate", "stringredistemplate", "redisoperations", "redisson", "redisclient");

    private final JavaAstParserService parserService;

    public JavaSourceAnalyzer(JavaAstParserService parserService) {
        this.parserService = parserService;
    }

    // ------------------------------------------------------------------------------------
    // Extracted model (mirrors the legacy internal records of ArchitectureAnalyzerService)
    // ------------------------------------------------------------------------------------

    public record Mapping(String verb, String path) {}

    public record CallInfo(String receiver, String name, int position) {}

    public record BranchInfo(String condition, int thenStart, int thenEnd, int elseStart, int elseEnd) {}

    public record MethodInfo(String name, String file, int start, List<CallInfo> calls,
                             List<BranchInfo> branches, boolean http, String httpPath,
                             String httpMethod, String className, Map<String, String> variableTypes) {}

    public record ClassDecl(String name, int start, int end, String mappingPrefix,
                            Map<String, String> fieldTypes, boolean isInterface,
                            String superClass, List<String> interfaces) {}

    public record FeignCall(String clientName, String method, String target, String url,
                            String file, String pathHint, String httpMethod, String ownerMethod) {}

    public record KafkaEvent(boolean consume, String topic, String messageType, String file,
                             String ownerMethod, String serviceId, String details) {}

    public record Integration(String type, String label, String file, String ownerMethod, String details) {}

    /** All Java facts extracted from one repository file. */
    public static class FileFacts {
        public final List<ClassDecl> classes = new ArrayList<>();
        public final List<MethodInfo> methods = new ArrayList<>();
        public final List<FeignCall> feignCalls = new ArrayList<>();
        public final List<KafkaEvent> kafka = new ArrayList<>();
        public final List<Integration> integrations = new ArrayList<>();
        public final List<TraceSummary> endpoints = new ArrayList<>();
    }

    // ------------------------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------------------------

    /** Parses one Java file with JavaParser and extracts every architectural fact. */
    public FileFacts analyzeFile(String source, String file, GitlabProject project) {
        return analyze(source, parserService.parse(source), file, project);
    }

    /** Extracts facts from an already-parsed compilation unit. */
    public FileFacts analyze(String source, CompilationUnit cu, String file, GitlabProject project) {
        FileFacts facts = new FileFacts();
        String serviceId = serviceId(project);
        Long projectId = project == null ? null : project.id();

        List<TypeDeclaration<?>> allTypes = new ArrayList<>(cu.findAll(TypeDeclaration.class));
        allTypes.sort(Comparator.comparingInt(t -> t.getRange().map(r -> r.begin.line).orElse(0)));

        // ---- Classes / interfaces ------------------------------------------------------
        Map<String, ClassDecl> byTypeName = new LinkedHashMap<>();
        for (TypeDeclaration<?> td : allTypes) {
            if (!(td instanceof ClassOrInterfaceDeclaration)
                    && !(td instanceof EnumDeclaration)
                    && !(td instanceof RecordDeclaration)) continue;
            ClassDecl decl = toClassDecl(source, td);
            facts.classes.add(decl);
            byTypeName.putIfAbsent(decl.name(), decl);
        }

        // ---- Methods -------------------------------------------------------------------
        List<MethodDeclaration> methods = new ArrayList<>(cu.findAll(MethodDeclaration.class));
        methods.sort(Comparator.comparingInt(m -> m.getRange().map(r -> r.begin.line).orElse(0)));
        for (MethodDeclaration md : methods) {
            MethodInfo info = toMethodInfo(source, file, md, facts.classes);
            facts.methods.add(info);

            if (info.http()) {
                ClassDecl owner = byTypeName.get(info.className());
                if (owner != null && hasControllerAnnotation(owner, allTypes)) {
                    // Emit one endpoint per concrete mapping annotation on the method.
                    for (Mapping candidate : mappingsOf(md)) {
                        if (candidate.verb() == null || "REQUEST".equalsIgnoreCase(candidate.verb())) continue;
                        String prefix = owner.mappingPrefix() == null ? "" : owner.mappingPrefix();
                        String endpointPath = joinPaths(prefix, candidate.path());
                        facts.endpoints.add(new TraceSummary(
                                traceId(projectId, file, md.getNameAsString() + ":" + candidate.verb() + ":" + endpointPath),
                                projectId, serviceId, md.getNameAsString(), candidate.verb(), endpointPath, file));
                    }
                }
            }
        }

        // ---- Feign clients ---------------------------------------------------------------
        for (TypeDeclaration<?> td : allTypes) {
            AnnotationExpr fc = findAnnotation(td, "FeignClient").orElse(null);
            if (fc == null) continue;
            String target = annotationStringAttribute(fc, "name");
            if (target == null) target = annotationStringAttribute(fc, "value");
            if (target == null) target = annotationSingleStringValue(fc);
            String url = annotationStringAttribute(fc, "url");
            String clientName = simpleType(td.getNameAsString());
            String anchorMethod = methodAt(facts.methods, offsetOf(source, td));
            for (MethodDeclaration m : td.getMethods()) {
                if (m.isDefault() || m.getBody().isPresent()) continue;
                List<Mapping> ms = mappingsOf(m);
                Mapping mp = ms.isEmpty() ? null : ms.get(ms.size() - 1);
                facts.feignCalls.add(new FeignCall(clientName, m.getNameAsString(), target, url, file,
                        mp == null ? null : mp.path(), mp == null ? null : mp.verb(), anchorMethod));
            }
        }

        // ---- Kafka producers -------------------------------------------------------------
        for (MethodCallExpr mc : cu.findAll(MethodCallExpr.class)) {
            String name = mc.getNameAsString();
            Optional<Expression> scope = mc.getScope();
            if (scope.isEmpty()) continue;
            String recvText = normalizeReceiver(scope.get().toString());
            int pos = offsetOf(source, mc);

            // kafkaTemplate.send("topic", ...) — legacy matched receivers named
            // kafkaTemplate / KafkaTemplate / template with a literal first argument.
            if ((name.equals("send") || name.equals("sendDefault")) && !mc.getArguments().isEmpty()) {
                String recvLower = recvText.toLowerCase(Locale.ROOT);
                boolean looksLikeTemplate = recvLower.contains("kafkatemplate") || recvLower.equals("template");
                if (looksLikeTemplate) {
                    String topic = firstStringLiteral(mc.getArguments());
                    if (topic != null) {
                        facts.kafka.add(new KafkaEvent(false, topic, null, file,
                                methodAt(facts.methods, pos), serviceId, "KafkaTemplate producer"));
                        continue;
                    }
                }
            }

            // Shahrtech EventBus: messageProducer.sendMessage(message) where the receiver
            // resolves to MessageProducer and the argument is a plain variable or `new X()`.
            if (name.equals("sendMessage") && mc.getArguments().size() == 1) {
                Expression arg = mc.getArgument(0);
                if (!(arg instanceof NameExpr) && !(arg instanceof ObjectCreationExpr)) continue;
                String recvType = resolveExpressionType(recvText, facts.methods, byTypeName,
                        classNameAt(facts.classes, pos), pos);
                if (!"MessageProducer".equals(recvType)) continue;
                String messageType = null;
                if (arg instanceof ObjectCreationExpr oce) {
                    messageType = simpleType(oce.getType().asString());
                } else if (arg instanceof NameExpr ne) {
                    MethodInfo owner = enclosing(facts.methods, pos);
                    if (owner != null && owner.variableTypes() != null) {
                        messageType = owner.variableTypes().get(ne.getNameAsString());
                    }
                    if (messageType == null) {
                        messageType = declaredTypeBefore(cu, source, ne.getNameAsString(), pos);
                    }
                }
                if (messageType != null) {
                    facts.kafka.add(new KafkaEvent(false, null, simpleType(messageType), file,
                            methodAt(facts.methods, pos), serviceId,
                            "EventBus MessageProducer.sendMessage(message)"));
                }
            }
        }

        // ---- Kafka consumers --------------------------------------------------------------
        for (MethodDeclaration md : methods) {
            AnnotationExpr kl = findAnnotation(md, "KafkaListener").orElse(null);
            if (kl == null) continue;
            String topic = annotationStringAttribute(kl, "topics");
            if (topic == null) topic = annotationStringAttribute(kl, "topic");
            if (topic == null) topic = annotationStringAttribute(kl, "topicPattern");
            if (topic != null) {
                Matcher q = Pattern.compile("\"([^\"]+)\"").matcher(topic);
                if (q.find()) topic = q.group(1);
                facts.kafka.add(new KafkaEvent(true, topic, null, file, md.getNameAsString(),
                        serviceId, "Kafka consumer"));
            }
        }

        // ---- Redis & database integration evidence -----------------------------------------
        for (MethodCallExpr mc : cu.findAll(MethodCallExpr.class)) {
            Optional<Expression> scope = mc.getScope();
            if (scope.isEmpty()) continue;
            String recv = normalizeReceiver(scope.get().toString());
            String op = mc.getNameAsString();
            int pos = offsetOf(source, mc);
            String owner = methodAt(facts.methods, pos);
            if (REDIS_RECEIVERS.contains(recv.toLowerCase(Locale.ROOT))) {
                facts.integrations.add(new Integration(
                        "REDIS_" + op.toUpperCase(Locale.ROOT), op, file, owner, "Redis operation"));
            }
            boolean repoReceiver = recv.matches("[A-Za-z_]\\w*[Rr]epository");
            boolean jdbc = recv.equals("jdbcTemplate") || recv.equals("entityManager");
            if ((repoReceiver || jdbc) && isDbOperation(op)) {
                facts.integrations.add(new Integration(
                        "DATABASE_" + classifyDbOperation(op), op, file, owner, "Database operation"));
            }
        }

        return facts;
    }

    // ------------------------------------------------------------------------------------
    // Method extraction
    // ------------------------------------------------------------------------------------

    private MethodInfo toMethodInfo(String source, String file, MethodDeclaration md, List<ClassDecl> classes) {
        int startLine = md.getRange().get().begin.line - 1;
        int start = lineStart(source, startLine);
        int endLine = md.getRange().get().end.line;
        int end = braceEndFromLine(source, Math.min(endLine, countLines(source)));

        // Calls inside the body, ordered by position. The legacy parser recorded offsets
        // relative to the method body start; downstream logic only uses them for branch
        // attribution and ordering, so the same relative convention is kept here.
        int bodyOffset = md.getBody().map(b -> offsetOf(source, b)).orElse(start);
        List<CallInfo> calls = new ArrayList<>();
        for (MethodCallExpr mc : md.findAll(MethodCallExpr.class)) {
            int pos = Math.max(0, offsetOf(source, mc) - bodyOffset);
            String receiver = mc.getScope().map(e -> normalizeReceiver(e.toString())).orElse(null);
            calls.add(new CallInfo(receiver, mc.getNameAsString(), pos));
        }
        calls.sort(Comparator.comparingInt(CallInfo::position));

        List<BranchInfo> branches = new ArrayList<>();
        for (IfStmt is : md.findAll(IfStmt.class)) {
            int thenOpen = is.getThenStmt().getRange().map(r -> r.begin.line).orElse(is.getRange().get().begin.line);
            int thenClose = is.getThenStmt().getRange().map(r -> r.end.line).orElse(thenOpen);
            int thenStart = lineStart(source, thenOpen);
            int thenEnd = lineEnd(source, thenClose);
            int elseStart = -1, elseEnd = -1;
            if (is.getElseStmt().isPresent()) {
                Node elseNode = is.getElseStmt().get();
                elseStart = offsetOf(source, elseNode);
                elseEnd = Math.min(source.length(), elseStart + elseNode.toString().length());
            }
            branches.add(new BranchInfo(is.getCondition().toString().trim(), thenStart, thenEnd, elseStart, elseEnd));
        }

        List<Mapping> mappings = mappingsOf(md);
        Mapping mapping = mappings.isEmpty() ? null : mappings.get(mappings.size() - 1);
        boolean http = mapping != null;
        String verb = http ? mapping.verb() : null;
        boolean concreteHttp = http && verb != null && !"REQUEST".equalsIgnoreCase(verb);

        ClassDecl owner = classAt(classes, start);
        String className = owner == null ? "" : owner.name();
        String classPrefix = owner == null ? "" : owner.mappingPrefix();

        Map<String, String> variableTypes = new LinkedHashMap<>();
        if (owner != null) variableTypes.putAll(owner.fieldTypes());
        for (Parameter p : md.getParameters()) {
            variableTypes.put(p.getNameAsString(), simpleType(p.getType().asString()));
        }
        variableTypes.putAll(localVariableTypes(md));

        String path = http ? joinPaths(classPrefix, mapping.path()) : null;
        return new MethodInfo(md.getNameAsString(), file, start, calls, branches,
                concreteHttp, path, verb, className, variableTypes);
    }

    private Map<String, String> localVariableTypes(MethodDeclaration md) {
        Map<String, String> out = new LinkedHashMap<>();
        for (AssignExpr ae : md.findAll(AssignExpr.class)) {
            if (ae.getValue() instanceof ObjectCreationExpr oce && ae.getTarget() instanceof NameExpr ne) {
                out.putIfAbsent(ne.getNameAsString(), simpleType(oce.getType().asString()));
            }
        }
        for (VariableDeclarator vd : md.findAll(VariableDeclarator.class)) {
            out.putIfAbsent(vd.getNameAsString(), simpleType(vd.getType().asString()));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------
    // Class extraction
    // ------------------------------------------------------------------------------------

    private ClassDecl toClassDecl(String source, TypeDeclaration<?> td) {
        int startLine = td.getRange().get().begin.line - 1;
        int start = lineStart(source, startLine);
        int endLine = td.getRange().get().end.line;
        int end = braceEndFromLine(source, Math.min(endLine, countLines(source)));
        String prefix = classRequestMapping(td).orElse("");

        Map<String, String> fields = new LinkedHashMap<>();
        for (FieldDeclaration fd : td.getFields()) {
            for (VariableDeclarator v : fd.getVariables()) {
                fields.put(v.getNameAsString(), simpleType(v.getType().asString()));
            }
        }

        boolean isInterface = td instanceof ClassOrInterfaceDeclaration cid && cid.isInterface();
        String superClass = "";
        List<String> interfaces = new ArrayList<>();
        if (td instanceof ClassOrInterfaceDeclaration cid) {
            if (!cid.getExtendedTypes().isEmpty()) superClass = simpleType(cid.getExtendedTypes(0).asString());
            for (var impl : cid.getImplementedTypes()) interfaces.add(simpleType(impl.asString()));
        } else if (!td.getExtendedTypes().isEmpty()) {
            superClass = simpleType(td.getExtendedTypes(0).asString());
        }
        return new ClassDecl(simpleType(td.getNameAsString()), start, end, prefix, fields,
                isInterface, superClass, interfaces);
    }

    private Optional<String> classRequestMapping(TypeDeclaration<?> td) {
        Optional<AnnotationExpr> ann = findAnnotation(td, "RequestMapping");
        if (ann.isEmpty()) return Optional.empty();
        String path = annotationStringAttribute(ann.get(), "value");
        if (path == null) path = annotationSingleStringValue(ann.get());
        return Optional.ofNullable(path);
    }

    private boolean hasControllerAnnotation(ClassDecl decl, List<TypeDeclaration<?>> types) {
        for (TypeDeclaration<?> td : types) {
            if (!simpleType(td.getNameAsString()).equals(decl.name())) continue;
            for (String marker : CONTROLLER_ANNOTATIONS) {
                if (findAnnotation(td, marker).isPresent()) return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------------------------
    // Annotations & mappings
    // ------------------------------------------------------------------------------------

    private static Optional<AnnotationExpr> findAnnotation(Node node, String name) {
        if (!(node instanceof NodeWithAnnotations<?> nwa)) return Optional.empty();
        for (AnnotationExpr a : nwa.getAnnotations()) {
            if (simpleType(a.getNameAsString()).equals(name)) return Optional.of(a);
        }
        return Optional.empty();
    }

    /** Reads `key = "value"` (or the value/path shortcut) from an annotation. */
    private static String annotationStringAttribute(AnnotationExpr ann, String key) {
        if (ann instanceof SingleMemberAnnotationExpr sma
                && (key.equals("value") || key.equals("path"))) {
            return exprToString(sma.getValue());
        }
        if (ann instanceof NormalAnnotationExpr na) {
            for (var pair : na.getPairs()) {
                String pn = pair.getNameAsString();
                if (pn.equals(key) || (key.equals("value") && pn.equals("path"))) {
                    return exprToString(pair.getValue());
                }
            }
        }
        return null;
    }

    private static String annotationSingleStringValue(AnnotationExpr ann) {
        if (ann instanceof SingleMemberAnnotationExpr sma) return exprToString(sma.getValue());
        if (ann instanceof NormalAnnotationExpr na) {
            for (var pair : na.getPairs()) {
                if (pair.getNameAsString().equals("value")) return exprToString(pair.getValue());
            }
        }
        return null;
    }

    /** First string literal of an expression/array (legacy took the first quoted value). */
    private static String exprToString(Expression e) {
        if (e == null) return null;
        if (e instanceof StringLiteralExpr s) return s.getValue();
        if (e instanceof ArrayInitializerExpr arr && !arr.getValues().isEmpty()) {
            return exprToString(arr.getValues().get(0));
        }
        return e.toString();
    }

    private static String firstStringLiteral(List<Expression> args) {
        return args.isEmpty() ? null : exprToString(args.get(0));
    }

    private List<Mapping> mappingsOf(MethodDeclaration md) {
        List<Mapping> out = new ArrayList<>();
        for (AnnotationExpr a : md.getAnnotations()) {
            String name = simpleType(a.getNameAsString());
            String verb = MAPPING_VERBS.get(name);
            if (verb == null && !name.equals("RequestMapping")) continue;
            if (verb == null) verb = requestVerb(a.toString());
            if (verb == null) verb = "REQUEST";
            List<String> paths = mappingPaths(a);
            if (paths.isEmpty()) paths = List.of("/");
            for (String p : paths) out.add(new Mapping(verb, p));
        }
        return out;
    }

    /** All route strings declared by a mapping annotation (value/path attributes or literals). */
    private static List<String> mappingPaths(AnnotationExpr a) {
        List<String> out = new ArrayList<>();
        String explicit = annotationStringAttribute(a, "value");
        if (explicit == null) explicit = annotationStringAttribute(a, "path");
        if (explicit != null) {
            out.add(explicit);
            return out;
        }
        if (a instanceof NormalAnnotationExpr na) {
            for (var pair : na.getPairs()) {
                collectStrings(pair.getValue(), out);
                if (!out.isEmpty()) return out;
            }
        } else if (a instanceof SingleMemberAnnotationExpr sma) {
            collectStrings(sma.getValue(), out);
        }
        return out;
    }

    private static void collectStrings(Expression e, List<String> out) {
        if (e instanceof StringLiteralExpr s) out.add(s.getValue());
        else if (e instanceof ArrayInitializerExpr arr) {
            for (Expression v : arr.getValues()) collectStrings(v, out);
        }
    }

    private static String requestVerb(String args) {
        Matcher m = REQUEST_METHOD_PATTERN.matcher(args);
        return m.find() ? m.group(1) : "REQUEST";
    }

    private static String joinPaths(String prefix, String path) {
        String a = prefix == null ? "" : prefix.trim(), b = path == null ? "" : path.trim();
        if (a.isEmpty()) return b.isEmpty() ? "/" : b;
        if (b.isEmpty() || b.equals("/")) return a.startsWith("/") ? a : "/" + a;
        return (a.startsWith("/") ? a : "/" + a).replaceAll("/$", "") + "/" + (b.startsWith("/") ? b.substring(1) : b);
    }

    // ------------------------------------------------------------------------------------
    // Helpers shared with the legacy position model
    // ------------------------------------------------------------------------------------

    private static String normalizeReceiver(String receiver) {
        return receiver.replaceAll("\\s+", "");
    }

    private static String simpleType(String type) {
        if (type == null) return "";
        String t = type.replaceAll("<.*>", "").trim();
        int space = t.lastIndexOf(' ');
        if (space >= 0) t = t.substring(space + 1);
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1) : t;
    }

    private static int countLines(String source) {
        int n = 1;
        for (int i = 0; i < source.length(); i++) if (source.charAt(i) == '\n') n++;
        return n;
    }

    /** Offset of the first character of a 0-based line. */
    private static int lineStart(String source, int lineZeroBased) {
        if (lineZeroBased <= 0) return 0;
        int idx = 0, line = 0;
        while (idx < source.length() && line < lineZeroBased) {
            if (source.charAt(idx) == '\n') line++;
            idx++;
        }
        return idx;
    }

    /** Offset just past the end of a 1-based line. */
    private static int lineEnd(String source, int lineOneBased) {
        int idx = lineStart(source, lineOneBased - 1);
        while (idx < source.length() && source.charAt(idx) != '\n') idx++;
        return idx;
    }

    /** Offset of a node's first token in the original source. */
    private static int offsetOf(String source, Node node) {
        int line = node.getRange().map(r -> r.begin.line).orElse(1);
        int col = node.getRange().map(r -> r.begin.column).orElse(1);
        return Math.min(source.length(), lineStart(source, line - 1) + col - 1);
    }

    /** Brace-matching close offset starting at the first '{' on/after a 1-based line. */
    private static int braceEndFromLine(String source, int lineOneBased) {
        int open = source.indexOf('{', lineStart(source, Math.max(0, lineOneBased - 1)));
        if (open < 0) return source.length();
        return braceEnd(source, open);
    }

    private static int braceEnd(String s, int open) {
        int d = 0; boolean str = false; char q = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (str) { if (c == q && (i == 0 || s.charAt(i - 1) != '\\')) str = false; continue; }
            if (c == '"' || c == '\'') { str = true; q = c; }
            else if (c == '{') d++;
            else if (c == '}' && --d == 0) return i;
        }
        return s.length();
    }

    private static ClassDecl classAt(List<ClassDecl> classes, int position) {
        ClassDecl best = null;
        for (ClassDecl c : classes) {
            if (position >= c.start() && position <= c.end() && (best == null || c.start() > best.start())) best = c;
        }
        return best;
    }

    private static String classNameAt(List<ClassDecl> classes, int position) {
        ClassDecl c = classAt(classes, position);
        return c == null ? "" : c.name();
    }

    private static String methodAt(List<MethodInfo> methods, int position) {
        MethodInfo best = null;
        for (MethodInfo m : methods) if (m.start() <= position && (best == null || m.start() > best.start())) best = m;
        return best == null ? "<unknown>" : best.name();
    }

    private static MethodInfo enclosing(List<MethodInfo> methods, int position) {
        MethodInfo best = null;
        for (MethodInfo m : methods) if (m.start() <= position && (best == null || m.start() > best.start())) best = m;
        return best;
    }

    private static String resolveExpressionType(String receiverText, List<MethodInfo> methods,
                                                Map<String, ClassDecl> byTypeName, String className, int pos) {
        String base = receiverText.replaceFirst("^this\\.", "");
        if (base.isEmpty()) return null;
        MethodInfo m = enclosing(methods, pos);
        if (m != null && m.variableTypes() != null) {
            String t = m.variableTypes().get(base);
            if (t != null) return simpleType(t);
        }
        ClassDecl owner = byTypeName.get(className);
        if (owner != null) {
            String t = owner.fieldTypes().get(base);
            if (t != null) return simpleType(t);
        }
        return Character.isUpperCase(base.charAt(0)) ? simpleType(base) : null;
    }

    /** Last declared type of a local variable seen before the given offset (legacy prefix scan). */
    private static String declaredTypeBefore(CompilationUnit cu, String source, String variable, int pos) {
        String type = null;
        for (VariableDeclarator vd : cu.findAll(VariableDeclarator.class)) {
            if (!vd.getNameAsString().equals(variable)) continue;
            int o = offsetOf(source, vd);
            if (o <= pos) type = simpleType(vd.getType().asString());
        }
        return type;
    }

    private static boolean isDbOperation(String op) {
        String x = op.toLowerCase(Locale.ROOT);
        return x.startsWith("save") || x.startsWith("deleteby") || x.startsWith("findby")
                || x.equals("findall") || x.equals("findone") || x.equals("delete") || x.equals("update")
                || x.equals("query") || x.equals("queryforobject") || x.equals("persist") || x.equals("merge")
                || x.equals("remove") || x.equals("createquery") || x.equals("execute");
    }

    private static String classifyDbOperation(String op) {
        String x = op.toLowerCase(Locale.ROOT);
        if (x.startsWith("save") || x.startsWith("delete") || x.equals("update") || x.equals("persist")
                || x.equals("merge") || x.equals("remove") || x.equals("execute")) return "WRITE";
        return "READ";
    }

    private static String traceId(Long projectId, String file, String method) {
        String raw = file + ":" + method;
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        return "endpoint:" + projectId + ":" + encoded;
    }

    private static String serviceId(GitlabProject p) {
        return p == null ? "svc:unknown" : "svc:" + p.id();
    }
}
