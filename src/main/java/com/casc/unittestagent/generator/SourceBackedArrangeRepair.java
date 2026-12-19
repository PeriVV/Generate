package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Range;
import com.github.javaparser.ast.*;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Deliberately partial proof of two fixture mistakes. Production source describes the input
 * representation/predicate, never authorizes an assertion change. Unknown cases return no proof.
 * A proof authorizes exact AST edit sites; it is not blanket permission to rewrite Arrange.
 */
public final class SourceBackedArrangeRepair {
    private SourceBackedArrangeRepair() { }

    public static final class Proof {
        private final String currentCodeHash;
        private final List<String> evidence;
        private final List<EnumEdit> enumEdits;
        private final List<ContainsEdit> containsEdits;
        private final Set<String> focusedTestNames;
        private Proof(String code, List<String> evidence, List<EnumEdit> enums, List<ContainsEdit> contains, Set<String> focused) {
            this.currentCodeHash = CodeFingerprint.sha256(value(code));
            this.focusedTestNames = Set.copyOf(focused);
            this.evidence = List.copyOf(evidence); this.enumEdits = List.copyOf(enums); this.containsEdits = List.copyOf(contains);
        }
        public boolean proven() { return !enumEdits.isEmpty() || !containsEdits.isEmpty(); }
        public String currentCodeHash() { return currentCodeHash; }
        public List<String> evidence() { return evidence; }
        public Set<String> sharedHelperNames() {
            return enumEdits.stream().map(EnumEdit::helper).filter(s -> !s.isBlank()).collect(Collectors.toUnmodifiableSet());
        }
    }
    private record EnumEdit(String helper, String test, int parameterIndex, String before, String after,
                            Range callRange, String callBefore) { }
    private record DirectEnumKey(Range callRange, int parameterIndex) { }
    private record DirectEnumSite(MethodCallExpr call, int parameterIndex, String after) { }
    private record ContainsEdit(String test, String getter, String needle, int expected,
                                List<String> itemReceivers, Set<String> editableReceivers) { }
    private record EnumContract(String type, String qualifiedType, int parameterIndex, String getter, String field) { }
    private record Predicate(String getter, String requestGetter, boolean trim) { }
    private static final DataKey<String> SOURCE_TEXT = new DataKey<>() { };

    /** Input representation facts only. These never authorize changing an expected result. */
    public static List<String> inputContracts(MethodModel method, List<String> productionSources) {
        if (method == null) return List.of();
        try {
            List<CompilationUnit> sources = new ArrayList<>();
            for (String source : productionSources == null ? List.<String>of() : productionSources) {
                try { var unit = parseUnit(source); unit.setData(SOURCE_TEXT, source); sources.add(unit); }
                catch (IllegalArgumentException unsupported) { }
            }
            MethodDeclaration target = target(sources, method);
            if (target == null || !value(method.getAnalyzedSourceHash()).isBlank()
                    && !method.getAnalyzedSourceHash().equals(CodeFingerprint.sha256(
                    target.findCompilationUnit().orElseThrow().getData(SOURCE_TEXT)))) return List.of();
            List<String> facts = new ArrayList<>();
            for (EnumContract contract : enumContracts(sources, target)) {
                for (CompilationUnit source : sources) for (EnumDeclaration enumeration : source.findAll(EnumDeclaration.class)) {
                    if (!enumeration.getFullyQualifiedName().orElse(enumeration.getNameAsString()).equals(contract.qualifiedType)) continue;
                    Set<Integer> positions = new HashSet<>();
                    for (ConstructorDeclaration constructor : enumeration.getConstructors()) for (AssignExpr assignment : constructor.findAll(AssignExpr.class)) {
                        if (!assignment.getTarget().toString().equals("this." + contract.field) || !assignment.getValue().isNameExpr()) continue;
                        for (int i = 0; i < constructor.getParameters().size(); i++)
                            if (constructor.getParameter(i).getNameAsString().equals(assignment.getValue().toString())) positions.add(i);
                    }
                    if (positions.size() != 1) continue;
                    int index = positions.iterator().next();
                    facts.add("INPUT_CODEC " + target.getParameter(contract.parameterIndex).getNameAsString()
                            + ": use the verified enum value getter " + contract.qualifiedType + ".CONSTANT."
                            + contract.getter + "(); do not use Enum.name() or guess wire strings. Input facts grant no Oracle correction.");
                    for (EnumConstantDeclaration entry : enumeration.getEntries()) {
                        if (entry.getArguments().size() <= index || !entry.getArgument(index).isStringLiteralExpr()) continue;
                        facts.add(contract.qualifiedType + "." + entry.getNameAsString() + "." + contract.getter
                                + "() = " + entry.getArgument(index));
                    }
                }
            }
            return List.copyOf(facts);
        } catch (RuntimeException unresolved) { return List.of(); }
    }

    public static Proof analyze(MethodModel method, ProjectSymbolSnapshot snapshot, List<String> productionSources,
                                String currentCode, List<RuntimeDiagnostic> diagnostics, Set<String> focusedTestNames) {
        Set<String> focused = names(focusedTestNames);
        Proof none = new Proof(currentCode, List.of(), List.of(), List.of(), focused);
        if (method == null || currentCode == null || diagnostics == null || diagnostics.isEmpty()) return none;
        if (focused.isEmpty() || diagnostics.stream().noneMatch(d -> assertion(d) && focused.contains(testName(d.getTestId())))) return none;
        try {
            List<CompilationUnit> sources = new ArrayList<>();
            for (String source : productionSources == null ? List.<String>of() : productionSources)
                if (source != null && !source.isBlank()) {
                    try {
                        CompilationUnit unit = parseUnit(source); unit.setData(SOURCE_TEXT, source); sources.add(unit);
                    } catch (IllegalArgumentException unsupportedSource) {
                        // An unrelated dependency may use newer syntax. It supplies no proof,
                        // but must not discard independently parsed target and enum sources.
                    }
                }
            MethodDeclaration target = target(sources, method);
            if (target == null) return none;
            String analyzedHash = method.getAnalyzedSourceHash();
            if (analyzedHash != null && !analyzedHash.isBlank() && !analyzedHash.equals(CodeFingerprint.sha256(
                    target.findCompilationUnit().orElseThrow().getData(SOURCE_TEXT)))) return none;
            CompilationUnit test = parseUnit(currentCode);
            List<EnumEdit> enumEdits = enumEdits(sources, test, target, method, diagnostics, focused);
            if (!enumEdits.isEmpty()) {
                List<String> facts = new ArrayList<>();
                facts.add("SOURCE_BACKED_ENUM_INPUT: production parser compares an enum value field, not Enum.name(); assertion values and SUT calls must remain unchanged.");
                for (EnumEdit edit : enumEdits) facts.add("Only allowed edit: " + (edit.helper.isBlank() ? edit.test : "helper " + edit.helper)
                        + " : " + edit.before + " -> " + edit.after + ". Preserve every other AST node and run all tests.");
                facts.add("Production source SHA-256: " + sourceHash(productionSources));
                return new Proof(currentCode, facts, enumEdits, List.of(), focused);
            }
            List<ContainsEdit> edits = containsEdits(test, target, method, snapshot, sources, diagnostics, focused);
            if (edits.isEmpty()) return none;
            List<String> facts = new ArrayList<>();
            for (ContainsEdit edit : edits) facts.add("SOURCE_BACKED_CONTAINS_FIXTURE: " + edit.test + " requests literal needle "
                    + new StringLiteralExpr(edit.needle) + " via " + edit.getter + "; original fixture has too many matching items for unchanged expected cardinality "
                    + edit.expected + ". Only string thenReturn values on " + edit.editableReceivers + " may change, preserving at least one hit and one non-hit, all list items, null items, request, SUT call and assertions.");
            facts.add("Production source SHA-256: " + sourceHash(productionSources));
            return new Proof(currentCode, facts, List.of(), edits, focused);
        } catch (RuntimeException unresolved) { return none; }
    }

    /** Applies no patch. Validates an independently produced candidate against exact proven edit sites. */
    public static void validate(Proof proof, String currentCode, String proposedCode, Set<String> focusedTestNames) {
        if (proof == null || !proof.proven() || !proof.currentCodeHash.equals(CodeFingerprint.sha256(value(currentCode))))
            throw unsafe("Fixture evidence does not match the current candidate.");
        try {
            CompilationUnit expected = parseUnit(currentCode);
            CompilationUnit proposed = parseUnit(proposedCode);
            Set<String> focused = names(focusedTestNames);
            applyEnumEdits(proof, expected, focused);
            for (ContainsEdit edit : proof.containsEdits) {
                if (!focused.contains(edit.test)) throw unsafe("An unselected test fixture cannot be edited.");
                MethodDeclaration left = uniqueMethod(expected, edit.test), right = uniqueMethod(proposed, edit.test);
                if (left == null || right == null) throw unsafe("A test was removed or renamed.");
                Map<String, MethodCallExpr> before = literalStubs(left, edit.getter), after = literalStubs(right, edit.getter);
                int hits = 0, nonHits = 0; boolean changed = false;
                for (String receiver : edit.itemReceivers) {
                    MethodCallExpr old = before.get(receiver), candidate = after.get(receiver);
                    if (old == null || candidate == null) throw unsafe("A fixture stub was removed.");
                    Expression oldValue = old.getArgument(0), newValue = candidate.getArgument(0);
                    if (newValue.isStringLiteralExpr()) {
                        String literal = newValue.asStringLiteralExpr().asString();
                        if (literal.isBlank()) throw unsafe("A predicate fixture may not be weakened to blank.");
                        if (literal.contains(edit.needle)) hits++; else nonHits++;
                    } else if (!newValue.isNullLiteralExpr()) throw unsafe("The fixture predicate must remain statically checkable.");
                    if (!canonicalNode(oldValue).equals(canonicalNode(newValue))) {
                        if (!edit.editableReceivers.contains(receiver) || !newValue.isStringLiteralExpr())
                            throw unsafe("An unproved fixture value changed.");
                        old.setArgument(0, newValue.clone()); changed = true;
                    }
                }
                if (!changed || hits != edit.expected || hits == 0 || nonHits == 0)
                    throw unsafe("The fixture must retain the unchanged cardinality, a matching item and a nonmatching item.");
            }
            // Full-tree equality protects indirect expected helpers/fields, annotations, real SUT
            // invocations, repository items and all execution guards, not only assertion text.
            if (!canonical(expected).equals(canonical(proposed)))
                throw unsafe("Source-backed Arrange repair changed an assertion, SUT call, helper, request or other unproved AST node.");
            if (canonical(StaticJavaParser.parse(currentCode)).equals(canonical(proposed)))
                throw unsafe("Source-backed Arrange repair made no change.");
        } catch (RepairCandidateRejectedException ex) { throw ex; }
        catch (RuntimeException ex) { throw unsafe("Cannot verify source-backed Arrange patch: " + ex.getClass().getSimpleName()); }
    }

    /** A constructed AST candidate or an explicit abstention; neither establishes runtime correctness. */
    public record ConstructionResult(String code, String abstentionReason) {
        public boolean constructed() { return !code.isBlank() && abstentionReason.isBlank(); }
    }

    /**
     * Realizes at most one candidate using the two existing partial relations. No model, source
     * discovery or execution is performed. The original focus and code must still match, and
     * every constructed candidate is checked by the same validator as external candidates.
     */
    public static ConstructionResult construct(Proof proof, String currentCode, Set<String> focusedTestNames) {
        if (proof == null || !proof.proven()) return new ConstructionResult("", "NO_APPLICABLE_PROOF");
        if (!proof.currentCodeHash.equals(CodeFingerprint.sha256(value(currentCode))))
            return new ConstructionResult("", "CURRENT_CODE_MISMATCH");
        Set<String> focused = names(focusedTestNames);
        if (focused.isEmpty() || !focused.equals(proof.focusedTestNames))
            return new ConstructionResult("", "FOCUS_MISMATCH");
        try {
            CompilationUnit candidate = parseUnit(currentCode);
            applyEnumEdits(proof, candidate, focused);
            for (ContainsEdit edit : proof.containsEdits) {
                if (!focused.contains(edit.test)) throw unsafe("An unselected test fixture cannot be edited.");
                MethodDeclaration body = uniqueMethod(candidate, edit.test);
                if (body == null) throw unsafe("The bound test method is missing or ambiguous.");
                Map<String, MethodCallExpr> stubs = literalStubs(body, edit.getter);
                int keep = edit.expected;
                // Stable repository order chooses a solution, not a semantic role for each item.
                String nonHit = edit.needle.equals("0") ? "1" : "0";
                for (String receiver : edit.itemReceivers) {
                    MethodCallExpr stub = stubs.get(receiver);
                    if (stub == null) throw unsafe("A fixture stub was removed.");
                    Expression old = stub.getArgument(0);
                    if (!old.isStringLiteralExpr() || !old.asStringLiteralExpr().asString().contains(edit.needle)) continue;
                    if (keep > 0) { keep--; continue; }
                    if (!edit.editableReceivers.contains(receiver)) throw unsafe("An unproved fixture value cannot change.");
                    stub.setArgument(0, new StringLiteralExpr(nonHit));
                }
                if (keep != 0) throw unsafe("The original fixture cannot supply the requested hit count.");
            }
            String proposed = candidate.toString();
            validate(proof, currentCode, proposed, focused);
            return new ConstructionResult(proposed, "");
        } catch (RepairCandidateRejectedException rejected) {
            return new ConstructionResult("", "CONSTRAINT_REJECTED: " + value(rejected.getMessage()));
        } catch (RuntimeException unsupported) {
            return new ConstructionResult("", "CONSTRUCTION_UNSUPPORTED: " + unsupported.getClass().getSimpleName());
        }
    }

    private static void applyEnumEdits(Proof proof, CompilationUnit expected, Set<String> focused) {
        // Resolve every direct site against the unmodified original tree. Proposed formatting
        // has no bearing on these identities, and one edit must not invalidate another site.
        Map<DirectEnumKey, DirectEnumSite> directSites = new LinkedHashMap<>();
        for (EnumEdit edit : proof.enumEdits) {
            if (!edit.helper.isBlank()) continue;
            if (!focused.contains(edit.test) || edit.callRange == null)
                throw unsafe("An unselected or unbound test input cannot be edited.");
            MethodDeclaration body = uniqueMethod(expected, edit.test);
            if (body == null) throw unsafe("The bound test method is missing or ambiguous.");
            List<MethodCallExpr> matches = body.findAll(MethodCallExpr.class).stream()
                    .filter(call -> call.getRange().map(edit.callRange::equals).orElse(false)).toList();
            if (matches.size() != 1) throw unsafe("The bound SUT call is missing or ambiguous.");
            MethodCallExpr call = matches.get(0);
            if (!canonicalNode(call).equals(edit.callBefore) || edit.parameterIndex < 0
                    || call.getArguments().size() <= edit.parameterIndex
                    || !canonicalNode(call.getArgument(edit.parameterIndex)).equals(edit.before))
                throw unsafe("The bound SUT call or input no longer matches source-backed evidence.");
            var key = new DirectEnumKey(edit.callRange, edit.parameterIndex);
            var site = new DirectEnumSite(call, edit.parameterIndex, edit.after);
            var previous = directSites.putIfAbsent(key, site);
            if (previous != null && !previous.after.equals(site.after))
                throw unsafe("Conflicting enum replacements target the same input site.");
        }
        for (EnumEdit edit : proof.enumEdits) {
            if (!edit.helper.isBlank()) {
                MethodDeclaration helper = uniqueMethod(expected, edit.helper);
                if (helper == null || helper.getBody().isEmpty()) throw unsafe("Missing proven helper.");
                ReturnStmt statement = helper.getBody().get().getStatement(0).asReturnStmt();
                if (!statement.getExpression().map(SourceBackedArrangeRepair::canonicalNode).orElse("").equals(edit.before))
                    throw unsafe("Helper no longer matches source-backed evidence.");
                statement.setExpression(StaticJavaParser.parseExpression(edit.after));
            }
        }
        for (DirectEnumSite site : directSites.values())
            site.call.setArgument(site.parameterIndex, StaticJavaParser.parseExpression(site.after));
    }

    private static List<EnumEdit> enumEdits(List<CompilationUnit> sources, CompilationUnit test, MethodDeclaration target,
                                          MethodModel method, List<RuntimeDiagnostic> diagnostics, Set<String> focused) {
        List<EnumContract> contracts = enumContracts(sources, target);
        List<EnumEdit> result = new ArrayList<>();
        for (EnumContract contract : contracts) {
            if (test.findAll(TypeDeclaration.class).stream().anyMatch(t -> t.getNameAsString().equals(contract.type))) continue;
            for (MethodDeclaration helper : test.findAll(MethodDeclaration.class)) {
                if (isTest(helper) || helper.getParameters().size() != 1 || !resolvesType(test, helper.getParameter(0).getType().asString(), contract.qualifiedType)
                        || !helper.getType().asString().equals("String") || helper.getBody().isEmpty()
                        || helper.getBody().get().getStatements().size() != 1 || !helper.getBody().get().getStatement(0).isReturnStmt()) continue;
                Expression expression = helper.getBody().get().getStatement(0).asReturnStmt().getExpression().orElse(null);
                if (!(expression instanceof MethodCallExpr call) || !call.getNameAsString().equals("name") || !call.getArguments().isEmpty()
                        || !call.getScope().map(Node::toString).orElse("").equals(helper.getParameter(0).getNameAsString())) continue;
                List<MethodCallExpr> usages = test.findAll(MethodCallExpr.class).stream().filter(c -> c.getNameAsString().equals(helper.getNameAsString())).toList();
                boolean focusedUse = false, safe = !usages.isEmpty();
                for (MethodCallExpr usage : usages) {
                    if (usage.getScope().isPresent() && !usage.getScope().get().isThisExpr()) { safe = false; break; }
                    Node parent = usage.getParentNode().orElse(null);
                    if (!(parent instanceof MethodCallExpr sut) || !sutCall(sut, test, method)
                            || sut.getArguments().size() <= contract.parameterIndex || sut.getArgument(contract.parameterIndex) != usage) { safe = false; break; }
                    String caller = usage.findAncestor(MethodDeclaration.class).map(MethodDeclaration::getNameAsString).orElse("");
                    focusedUse |= focused.contains(caller) && diagnostics.stream().anyMatch(d -> nullAssertion(d) && testName(d.getTestId()).equals(caller));
                }
                if (safe && focusedUse) result.add(new EnumEdit(helper.getNameAsString(), "", contract.parameterIndex,
                        canonicalNode(call), helper.getParameter(0).getNameAsString() + "." + contract.getter + "()", null, ""));
            }
            for (MethodDeclaration body : test.findAll(MethodDeclaration.class)) {
                if (!isTest(body) || !focused.contains(body.getNameAsString())
                        || diagnostics.stream().noneMatch(d -> nullAssertion(d) && testName(d.getTestId()).equals(body.getNameAsString()))) continue;
                for (MethodCallExpr sut : body.findAll(MethodCallExpr.class)) {
                    if (!sutCall(sut, test, method) || sut.getArguments().size() <= contract.parameterIndex) continue;
                    Expression argument = sut.getArgument(contract.parameterIndex);
                    if (!(argument instanceof MethodCallExpr call) || !call.getNameAsString().equals("name") || !call.getArguments().isEmpty()
                            || call.getScope().isEmpty() || !enumReceiver(call.getScope().get(), body, contract.type)) continue;
                    Range callRange = sut.getRange().orElse(null);
                    if (callRange == null) continue;
                    result.add(new EnumEdit("", body.getNameAsString(), contract.parameterIndex, canonicalNode(call),
                            call.getScope().get() + "." + contract.getter + "()", callRange, canonicalNode(sut)));
                }
            }
        }
        return result.stream().distinct().toList();
    }

    private static List<EnumContract> enumContracts(List<CompilationUnit> sources, MethodDeclaration target) {
        List<EnumContract> result = new ArrayList<>();
        for (MethodCallExpr call : target.findAll(MethodCallExpr.class)) {
            if (call.getScope().isEmpty() || call.getArguments().size() != 1 || !call.getArgument(0).isNameExpr()) continue;
            String argument = call.getArgument(0).asNameExpr().getNameAsString(); int index = -1;
            for (int i = 0; i < target.getParameters().size(); i++) if (target.getParameter(i).getNameAsString().equals(argument)) index = i;
            if (index < 0 || !simple(target.getParameter(index).getType().asString()).equals("String")) continue;
            for (CompilationUnit source : sources) for (EnumDeclaration enumeration : source.findAll(EnumDeclaration.class)) {
                String type = enumeration.getNameAsString();
                if (!simple(call.getScope().get().toString()).equals(type)) continue;
                for (MethodDeclaration parser : enumeration.getMethodsByName(call.getNameAsString())) {
                    if (!parser.isStatic() || parser.getParameters().size() != 1
                            || !simple(parser.getParameter(0).getType().asString()).equals("String")
                            || !simple(parser.getType().asString()).equals(type)) continue;
                    String input = parser.getParameter(0).getNameAsString();
                    for (ForEachStmt loop : parser.findAll(ForEachStmt.class)) {
                        if (!(loop.getIterable() instanceof MethodCallExpr values) || !values.getNameAsString().equals("values")
                                || loop.getVariable().getVariables().size() != 1) continue;
                        String element = loop.getVariable().getVariable(0).getNameAsString();
                        for (MethodCallExpr equals : loop.findAll(MethodCallExpr.class)) {
                            if (!equals.getNameAsString().equals("equals") || equals.getArguments().size() != 1 || equals.getScope().isEmpty()) continue;
                            Expression fieldExpr = equals.getScope().get(), inputExpr = equals.getArgument(0);
                            if (!(fieldExpr instanceof FieldAccessExpr field) || !field.getScope().toString().equals(element)
                                    || !inputExpr.toString().equals(input)) continue;
                            IfStmt guard = equals.findAncestor(IfStmt.class).orElse(null);
                            if (guard == null || !guard.getCondition().equals(equals)
                                    || guard.getThenStmt().findAll(ReturnStmt.class).stream().noneMatch(r -> r.getExpression().map(Node::toString).orElse("").equals(element))) continue;
                            String getter = getterForField(enumeration, source, field.getNameAsString());
                            if (getter != null) result.add(new EnumContract(type, enumeration.getFullyQualifiedName().orElse(type), index, getter, field.getNameAsString()));
                        }
                    }
                }
            }
        }
        return result.stream().distinct().toList();
    }

    private static String getterForField(EnumDeclaration type, CompilationUnit unit, String field) {
        VariableDeclarator declaration = type.getFields().stream().flatMap(f -> f.getVariables().stream())
                .filter(v -> v.getNameAsString().equals(field) && simple(v.getType().asString()).equals("String")).findFirst().orElse(null);
        if (declaration == null || !(declaration.getParentNode().orElse(null) instanceof FieldDeclaration owner) || !owner.isFinal()) return null;
        int argumentIndex = -1;
        for (ConstructorDeclaration constructor : type.getConstructors()) for (AssignExpr assignment : constructor.findAll(AssignExpr.class)) {
            if (!assignment.getTarget().toString().equals("this." + field) || !assignment.getValue().isNameExpr()) continue;
            for (int i = 0; i < constructor.getParameters().size(); i++)
                if (constructor.getParameter(i).getNameAsString().equals(assignment.getValue().asNameExpr().getNameAsString())) argumentIndex = i;
        }
        if (argumentIndex < 0) return null;
        boolean differs = false;
        for (EnumConstantDeclaration entry : type.getEntries()) {
            if (entry.getArguments().size() <= argumentIndex || !entry.getArgument(argumentIndex).isStringLiteralExpr()) return null;
            differs |= !entry.getArgument(argumentIndex).asStringLiteralExpr().asString().equals(entry.getNameAsString());
        }
        if (!differs) return null;
        String getter = "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        for (MethodDeclaration method : type.getMethodsByName(getter)) {
            if (!method.isPublic() || !method.getParameters().isEmpty() || !simple(method.getType().asString()).equals("String")
                    || method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1) continue;
            Statement statement = method.getBody().get().getStatement(0);
            if (statement.isReturnStmt() && statement.asReturnStmt().getExpression().map(Node::toString)
                    .filter(s -> s.equals(field) || s.equals("this." + field)).isPresent()) return getter;
        }
        boolean lombokImported = unit.getImports().stream().anyMatch(i -> !i.isStatic()
                && (i.getNameAsString().equals("lombok.Getter") || i.getNameAsString().equals("lombok.Data")));
        boolean lombokGetter = type.getAnnotations().stream().anyMatch(a -> a.getNameAsString().equals("lombok.Getter")
                || a.getNameAsString().equals("lombok.Data") || lombokImported && (a.getNameAsString().equals("Getter") || a.getNameAsString().equals("Data")));
        lombokGetter |= owner.getAnnotations().stream().anyMatch(a -> a.getNameAsString().equals("lombok.Getter")
                || lombokImported && a.getNameAsString().equals("Getter"));
        return lombokGetter && type.getMethodsByName(getter).isEmpty() ? getter : null;
    }

    private static List<ContainsEdit> containsEdits(CompilationUnit test, MethodDeclaration target, MethodModel method,
                                                   ProjectSymbolSnapshot snapshot, List<CompilationUnit> sources,
                                                   List<RuntimeDiagnostic> diagnostics, Set<String> focused) {
        List<Predicate> predicates = new ArrayList<>();
        for (MethodCallExpr call : target.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("contains") || call.getArguments().size() != 1 || call.getScope().isEmpty()
                    || !(call.getScope().get() instanceof MethodCallExpr getter) || !getter.getArguments().isEmpty()
                    || call.findAncestor(LambdaExpr.class).isEmpty()) continue;
            LambdaExpr lambda = call.findAncestor(LambdaExpr.class).orElseThrow();
            if (lambda.getParameters().size() != 1 || getter.getScope().isEmpty()
                    || !getter.getScope().get().toString().equals(lambda.getParameter(0).getNameAsString())) continue;
            Node enclosing = lambda.getParentNode().orElse(null);
            if (!(enclosing instanceof MethodCallExpr filter) || !filter.getNameAsString().equals("filter")) continue;
            Expression needle = call.getArgument(0);
            if (needle.isNameExpr()) {
                String name = needle.asNameExpr().getNameAsString();
                needle = target.findAll(VariableDeclarator.class).stream().filter(v -> v.getNameAsString().equals(name))
                        .map(v -> v.getInitializer().orElse(null)).filter(Objects::nonNull).findFirst().orElse(null);
            }
            boolean trim = false;
            if (needle instanceof MethodCallExpr transform && transform.getNameAsString().equals("trim")
                    && transform.getArguments().isEmpty() && transform.getScope().isPresent()) { needle = transform.getScope().get(); trim = true; }
            if (!(needle instanceof MethodCallExpr requestGetter) || requestGetter.getScope().isEmpty() || !requestGetter.getArguments().isEmpty()) continue;
            if (target.getParameters().stream().noneMatch(p -> p.getNameAsString().equals(requestGetter.getScope().get().toString()))) continue;
            predicates.add(new Predicate(getter.getNameAsString(), requestGetter.getNameAsString(), trim));
        }
        List<ContainsEdit> result = new ArrayList<>();
        for (MethodDeclaration body : test.findAll(MethodDeclaration.class)) {
            if (!isTest(body) || !focused.contains(body.getNameAsString())) continue;
            for (Predicate predicate : predicates) {
                List<MethodCallExpr> sutCalls = body.findAll(MethodCallExpr.class).stream().filter(c -> sutCall(c, test, method)).toList();
                if (sutCalls.size() != 1 || sutCalls.get(0).getArguments().size() != 1 || !sutCalls.get(0).getArgument(0).isNameExpr()) continue;
                String request = sutCalls.get(0).getArgument(0).asNameExpr().getNameAsString();
                String needle = requestLiteral(test, body, request, predicate.requestGetter);
                if (needle == null || needle.isBlank()) continue;
                if (predicate.trim) needle = needle.trim();
                Integer cardinality = expectedCardinality(body, sutCalls.get(0));
                if (cardinality == null || cardinality <= 0) continue;
                Map<String, MethodCallExpr> stubs = literalStubs(body, predicate.getter);
                List<String> items = repositoryItems(body, sutCalls.get(0));
                if (items.size() < 2 || new HashSet<>(items).size() != items.size()) continue;
                int hits = 0; Set<String> editable = new LinkedHashSet<>(); boolean known = true;
                for (String receiver : items) {
                    MethodCallExpr stub = stubs.get(receiver);
                    if (stub == null || !isStringGetter(test, body, receiver, predicate.getter, snapshot, sources)) { known = false; break; }
                    Expression fixture = stub.getArgument(0);
                    if (fixture.isStringLiteralExpr()) {
                        if (fixture.asStringLiteralExpr().asString().contains(needle)) { hits++; editable.add(receiver); }
                    } else if (!fixture.isNullLiteralExpr()) { known = false; break; }
                }
                int observedHits = hits;
                boolean observed = diagnostics.stream().anyMatch(d -> assertion(d) && testName(d.getTestId()).equals(body.getNameAsString())
                        && integer(d.getExpectedValue()) == cardinality && integer(d.getActualValue()) == observedHits);
                if (known && hits > cardinality && observed) result.add(new ContainsEdit(body.getNameAsString(), predicate.getter,
                        needle, cardinality, List.copyOf(items), Set.copyOf(editable)));
            }
        }
        return result;
    }

    private static String requestLiteral(CompilationUnit unit, MethodDeclaration test, String receiver, String getter) {
        MethodCallExpr direct = literalStubs(test, getter).get(receiver);
        if (direct != null && direct.getArgument(0).isStringLiteralExpr()) return direct.getArgument(0).asStringLiteralExpr().asString();
        VariableDeclarator request = test.findAll(VariableDeclarator.class).stream().filter(v -> v.getNameAsString().equals(receiver)).findFirst().orElse(null);
        if (request == null || request.getInitializer().isEmpty() || !(request.getInitializer().get() instanceof MethodCallExpr factory)) return null;
        MethodDeclaration helper = uniqueMethod(unit, factory.getNameAsString());
        if (helper == null || isTest(helper) || helper.getParameters().size() != factory.getArguments().size()) return null;
        List<ReturnStmt> returns = helper.findAll(ReturnStmt.class);
        if (returns.size() != 1 || returns.get(0).getExpression().isEmpty() || !returns.get(0).getExpression().get().isNameExpr()) return null;
        String object = returns.get(0).getExpression().get().asNameExpr().getNameAsString();
        MethodCallExpr binding = literalStubs(helper, getter).get(object);
        if (binding == null || !binding.getArgument(0).isNameExpr()) return null;
        String parameter = binding.getArgument(0).asNameExpr().getNameAsString();
        for (int i = 0; i < helper.getParameters().size(); i++) if (helper.getParameter(i).getNameAsString().equals(parameter)
                && factory.getArgument(i).isStringLiteralExpr()) return factory.getArgument(i).asStringLiteralExpr().asString();
        return null;
    }

    private static Map<String, MethodCallExpr> literalStubs(MethodDeclaration body, String getter) {
        Map<String, MethodCallExpr> result = new LinkedHashMap<>(); Set<String> duplicate = new HashSet<>();
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("thenReturn") || call.getArguments().size() != 1 || call.getScope().isEmpty()
                    || !(call.getScope().get() instanceof MethodCallExpr when) || !when.getNameAsString().equals("when") || when.getArguments().size() != 1
                    || !(when.getArgument(0) instanceof MethodCallExpr access) || !access.getNameAsString().equals(getter)
                    || !access.getArguments().isEmpty() || access.getScope().isEmpty() || !access.getScope().get().isNameExpr()) continue;
            String receiver = access.getScope().get().asNameExpr().getNameAsString();
            if (result.put(receiver, call) != null) duplicate.add(receiver);
        }
        duplicate.forEach(result::remove); return result;
    }

    private static List<String> repositoryItems(MethodDeclaration body, MethodCallExpr sut) {
        String list = null;
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("thenReturn") || call.getArguments().size() != 1 || !call.getArgument(0).isNameExpr()
                    || call.getScope().isEmpty() || !(call.getScope().get() instanceof MethodCallExpr when) || !when.getNameAsString().equals("when")
                    || when.getArguments().size() != 1 || !(when.getArgument(0) instanceof MethodCallExpr dependency) || dependency.getScope().isEmpty()
                    || !before(call, sut)) continue;
            String candidate = call.getArgument(0).asNameExpr().getNameAsString();
            if (list != null && !list.equals(candidate)) return List.of(); list = candidate;
        }
        if (list == null) return List.of();
        String name = list; List<String> result = new ArrayList<>();
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (!call.getScope().map(Node::toString).orElse("").equals(name)) continue;
            if (!call.getNameAsString().equals("add") || call.getArguments().size() != 1 || !call.getArgument(0).isNameExpr() || !before(call, sut)) return List.of();
            result.add(call.getArgument(0).asNameExpr().getNameAsString());
        }
        return result;
    }

    private static Integer expectedCardinality(MethodDeclaration body, MethodCallExpr sut) {
        VariableDeclarator result = sut.findAncestor(VariableDeclarator.class).orElse(null);
        if (result == null || result.getInitializer().orElse(null) != sut) return null;
        Integer count = null;
        for (MethodCallExpr assertion : body.findAll(MethodCallExpr.class)) {
            if (!assertion.getNameAsString().equals("assertEquals") || assertion.getArguments().size() != 2 || !assertion.getArgument(0).isIntegerLiteralExpr()) continue;
            Expression actual = assertion.getArgument(1);
            if (!(actual instanceof MethodCallExpr size) || !size.getNameAsString().equals("size") || !size.getArguments().isEmpty()
                    || size.getScope().isEmpty() || !(size.getScope().get() instanceof MethodCallExpr data) || !data.getArguments().isEmpty()
                    || !data.getScope().map(Node::toString).orElse("").equals(result.getNameAsString())) continue;
            int value = integer(assertion.getArgument(0).toString());
            if (count != null && count != value) return null; count = value;
        }
        return count;
    }

    private static boolean isStringGetter(CompilationUnit test, MethodDeclaration body, String receiver, String getter,
                                           ProjectSymbolSnapshot snapshot, List<CompilationUnit> sources) {
        String type = body.findAll(VariableDeclarator.class).stream().filter(v -> v.getNameAsString().equals(receiver))
                .map(v -> simple(v.getType().asString())).findFirst().orElse("");
        if (type.isBlank()) return false;
        if (snapshot != null && snapshot.getTypes().stream().filter(t -> simple(t.getQualifiedName()).equals(type))
                .flatMap(t -> t.getMethods().stream()).anyMatch(m -> m.isResolved() && m.getName().equals(getter)
                        && m.getParameterTypes().isEmpty() && simple(m.getReturnType()).equals("String"))) return true;
        return sources.stream().flatMap(u -> u.findAll(ClassOrInterfaceDeclaration.class).stream())
                .filter(c -> c.getNameAsString().equals(type)).anyMatch(c ->
                        c.getMethodsByName(getter).stream().anyMatch(m -> m.getParameters().isEmpty()
                                && simple(m.getType().asString()).equals("String"))
                                || lombokStringGetter(c, getter));
    }

    private static boolean lombokStringGetter(ClassOrInterfaceDeclaration owner, String getter) {
        if (!owner.getMethodsByName(getter).isEmpty()) return false;
        CompilationUnit unit = owner.findCompilationUnit().orElseThrow();
        for (FieldDeclaration field : owner.getFields()) for (VariableDeclarator variable : field.getVariables()) {
            String name = variable.getNameAsString();
            if (field.isStatic() || name.isEmpty() || !simple(variable.getType().asString()).equals("String")
                    || !("get" + Character.toUpperCase(name.charAt(0)) + name.substring(1)).equals(getter)) continue;
            var annotations = new ArrayList<AnnotationExpr>();
            annotations.addAll(owner.getAnnotations()); annotations.addAll(field.getAnnotations());
            if (annotations.stream().anyMatch(a -> a.getName().getIdentifier().equals("Getter")
                    && !a.isMarkerAnnotationExpr())) continue;
            for (AnnotationExpr annotation : annotations) {
                String kind = annotation.getName().getIdentifier();
                if (!Set.of("Data", "Getter").contains(kind)) continue;
                boolean bound = annotation.getNameAsString().equals("lombok." + kind)
                        || annotation.getNameAsString().equals(kind)
                        && unit.getImports().stream().anyMatch(i -> !i.isStatic()
                        && (i.getNameAsString().equals("lombok." + kind)
                        || i.isAsterisk() && i.getNameAsString().equals("lombok")))
                        && unit.findAll(AnnotationDeclaration.class).stream().noneMatch(a -> a.getNameAsString().equals(kind));
                // Non-default accessors and AccessLevel overrides require separate evidence.
                if (bound && annotation.isMarkerAnnotationExpr()
                        && annotations.stream().noneMatch(a -> a.getName().getIdentifier().equals("Accessors"))) return true;
            }
        }
        return false;
    }

    private static boolean enumReceiver(Expression receiver, MethodDeclaration body, String type) {
        if (receiver instanceof FieldAccessExpr entry) return simple(entry.getScope().toString()).equals(type);
        return receiver.isNameExpr() && body.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(receiver.toString())
                && simple(v.getType().asString()).equals(type));
    }
    private static boolean sutCall(MethodCallExpr call, CompilationUnit test, MethodModel method) {
        if (!call.getNameAsString().equals(method.getMethodName()) || call.getScope().isEmpty()) return false;
        String receiver = call.getScope().get().toString();
        if (simple(receiver).equals(method.getClassName())) return true;
        return test.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(receiver)
                && simple(v.getType().asString()).equals(method.getClassName()));
    }
    private static MethodDeclaration target(List<CompilationUnit> sources, MethodModel method) {
        List<MethodDeclaration> candidates = sources.stream().flatMap(s -> s.findAll(MethodDeclaration.class).stream())
                .filter(m -> m.getNameAsString().equals(method.getMethodName()) && m.findAncestor(ClassOrInterfaceDeclaration.class)
                        .map(c -> c.getNameAsString().equals(method.getClassName()) && (value(method.getPackageName()).isBlank()
                                || c.getFullyQualifiedName().orElse("").equals(method.getPackageName() + "." + method.getClassName()))).orElse(false)).toList();
        return candidates.size() == 1 ? candidates.get(0) : null;
    }
    private static MethodDeclaration uniqueMethod(CompilationUnit unit, String name) {
        List<MethodDeclaration> found = unit.findAll(MethodDeclaration.class).stream().filter(m -> m.getNameAsString().equals(name)).toList();
        return found.size() == 1 ? found.get(0) : null;
    }
    private static boolean assertion(RuntimeDiagnostic d) { return d != null && "ASSERTION_VALUE_MISMATCH".equals(d.getCategory()); }
    private static boolean nullAssertion(RuntimeDiagnostic d) { return assertion(d) && "null".equals(d.getActualValue()); }
    private static int integer(String value) { try { return Integer.parseInt(value.trim()); } catch (RuntimeException ignored) { return Integer.MIN_VALUE; } }
    private static String sourceHash(List<String> sources) { return CodeFingerprint.sha256(String.join("\n", sources == null ? List.of() : sources)); }
    private static Set<String> names(Set<String> ids) { return ids == null ? Set.of() : ids.stream().map(SourceBackedArrangeRepair::testName).collect(Collectors.toSet()); }
    private static String testName(String id) { String value = value(id); int h = value.lastIndexOf('#'); if (h >= 0) value = value.substring(h + 1); int p = value.indexOf('('); return p < 0 ? value : value.substring(0, p); }
    private static String simple(String name) { String s = value(name); int dot = s.lastIndexOf('.'); return dot < 0 ? s : s.substring(dot + 1); }
    private static boolean resolvesType(CompilationUnit test, String name, String qualified) {
        if (name.contains(".")) return name.equals(qualified);
        if (!name.equals(simple(qualified))) return false;
        List<ImportDeclaration> imports = test.getImports().stream().filter(i -> !i.isStatic() && !i.isAsterisk()
                && simple(i.getNameAsString()).equals(name)).toList();
        if (!imports.isEmpty()) return imports.size() == 1 && imports.get(0).getNameAsString().equals(qualified);
        return test.getPackageDeclaration().map(p -> p.getNameAsString() + "." + name).orElse(name).equals(qualified);
    }
    private static String value(String v) { return v == null ? "" : v; }
    private static CompilationUnit parseUnit(String source) {
        var parsed = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17)).parse(value(source));
        if (!parsed.isSuccessful() || parsed.getResult().isEmpty())
            throw new IllegalArgumentException("Source syntax cannot supply verified fixture evidence.");
        return parsed.getResult().get();
    }
    private static boolean isTest(MethodDeclaration method) { return method.getAnnotations().stream().anyMatch(a -> Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate").contains(a.getName().getIdentifier())); }
    private static boolean before(Node node, Node other) { return node.getBegin().isPresent() && other.getBegin().isPresent() && node.getBegin().get().isBefore(other.getBegin().get()); }
    private static String canonical(CompilationUnit unit) {
        CompilationUnit copy = unit.clone(); copy.getAllContainedComments().forEach(Node::remove);
        List<ImportDeclaration> imports = new ArrayList<>(copy.getImports()); imports.sort(Comparator.comparing(Node::toString)); copy.getImports().clear(); imports.forEach(copy::addImport);
        return copy.toString();
    }
    private static String canonicalNode(Node node) { Node copy = node.clone(); copy.getAllContainedComments().forEach(Node::remove); return copy.toString(); }
    private static RepairCandidateRejectedException unsafe(String message) { return new RepairCandidateRejectedException(RepairCandidateRejectedException.Stage.ORACLE_CONTRACT, message); }
}
