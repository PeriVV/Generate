package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.JavaSourceParsing;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.validation.TestSubsetProjection;
import com.casc.unittestagent.writer.*;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.expr.NameExpr;
import java.util.*;

/** Deterministic assembly. Each method keeps its own JUnit lifecycle and extension scope. */
public final class ClassDeliveryService {
    public record Draft(BatchTarget target, GenerationResult result) {
        public Draft { result = BatchResultCopies.copy(Objects.requireNonNull(result)); }
    }
    public record Assembly(GeneratedTestFile file, GenerationResult context, List<BatchTarget> targets) { }

    /** Screening can remove only declarations introduced by this preview. Existing IDs stay protected. */
    public static Set<String> newMethodIds(TestFileWriter.PreparedWrite prepared) {
        Set<String> ids = methodIds(prepared.getContent());
        if (!prepared.getOriginalContent().isBlank()) ids.removeAll(methodIds(prepared.getOriginalContent()));
        return Set.copyOf(ids);
    }

    private static Set<String> methodIds(String code) {
        var unit = JavaSourceParsing.parse(code);
        Set<String> ids = new HashSet<>();
        unit.findAll(MethodDeclaration.class).forEach(method -> ids.add(TestSubsetProjection.id(unit, method)));
        return ids;
    }

    public Assembly assemble(List<Draft> drafts) {
        if (drafts.isEmpty()) throw new IllegalArgumentException("请选择已完成的方法。");
        BatchTarget first = drafts.get(0).target();
        String owner = owner(first); Set<String> ids = new HashSet<>();
        var initial = drafts.get(0).result().getGeneratedTestFile();
        if (initial == null) throw new IllegalArgumentException("缺少测试草稿。");
        var base = new CompilationUnit();
        if (!initial.getPackageName().isBlank()) base.setPackageDeclaration(initial.getPackageName());
        base.addClass(initial.getClassName()).setPublic(false);
        String code = base.toString();
        var merger = new TestClassMerger(); var options = new MergeOptions();
        Set<String> conflictingImports=FreshCandidateImportQualifier.conflicts(drafts);
        options.setReplaceExistingRegionForSameMethod(true);
        for (Draft draft : drafts) {
            if (!first.sourcePath().equals(draft.target().sourcePath()) || !first.sourceHash().equals(draft.target().sourceHash())
                    || !owner.equals(owner(draft.target())) || !ids.add(draft.target().id()))
                throw new IllegalArgumentException("交付必须来自同一业务类和源码版本，且方法不能重复。");
            var file = draft.result().getGeneratedTestFile();
            if (file == null || !initial.getClassName().equals(file.getClassName()) || !initial.getPackageName().equals(file.getPackageName()))
                throw new IllegalArgumentException("候选测试类身份不一致。");
            code = merger.merge(code, isolate(draft,conflictingImports), GenerationTarget.method(draft.target().methodSignature()), options);
        }
        var file = new GeneratedTestFile(); file.setClassName(initial.getClassName()); file.setFileName(initial.getFileName());
        file.setPackageName(initial.getPackageName()); file.setContent(code);
        var context = BatchResultCopies.copy(drafts.get(0).result()); context.setGeneratedTestFile(file);
        context.setGenerationScope(GenerationScope.CLASS); context.setClassMethodSignatures(drafts.stream().map(d->d.target().methodSignature()).toList());
        context.setScenarios(new ArrayList<>(drafts.stream().flatMap(d->d.result().getScenarios().stream()).map(TestScenario::copy).toList()));
        var scope=new IncrementalGenerationReport();scope.setEnabled(drafts.stream().anyMatch(d->d.result().getIncrementalReport().isEnabled()));
        scope.setRequested(drafts.stream().flatMap(d->d.result().getIncrementalReport().getRequested().stream()).distinct().toList());
        scope.setCompleted(drafts.stream().flatMap(d->d.result().getIncrementalReport().getCompleted().stream()).distinct().toList());
        scope.setDeferred(drafts.stream().flatMap(d->d.result().getIncrementalReport().getDeferred().stream()).distinct().toList());
        scope.setBlocked(drafts.stream().flatMap(d->d.result().getIncrementalReport().getBlocked().stream()).distinct().toList());context.setIncrementalReport(scope);
        context.setValidationResult(ValidationResult.status(ValidationStatus.NOT_RUN));
        context.setRuntimeValidationReport(ClassJUnitRepairReport.status(ClassJUnitStatus.NOT_RUN));
        context.setCoverageReport(CoverageReport.status(CoverageStatus.NOT_RUN));
        return new Assembly(file, context, drafts.stream().map(Draft::target).toList());
    }

    private static String owner(BatchTarget target) { return target.methodSignature().split("#", 2)[0]; }

    public static String groupName(BatchTarget target) {
        return "Method_" + CodeFingerprint.sha256(target.methodSignature()).substring(0, 16);
    }

    public record DeliveryGroups(Set<String> retained, Set<String> changed) {
        public DeliveryGroups {
            retained = Set.copyOf(retained);
            changed = Set.copyOf(changed);
        }

        /** Unselected flat method regions belong to the single-method writer and have no group to compare. */
        public Optional<String> receiptUpdate(String group, String selectedHash) {
            if (selectedHash != null) return Optional.of(retained.contains(group) ? selectedHash : "");
            return changed.contains(group) ? Optional.of("") : Optional.empty();
        }
    }

    /** Compare the frozen method groups with the file that passed the final write gate. */
    public static DeliveryGroups compareGroups(String baseline, String committed, String className) {
        CompilationUnit original, written;
        try {
            original = JavaSourceParsing.parse(baseline);
            written = baseline.equals(committed) ? original : JavaSourceParsing.parse(committed);
        } catch (com.github.javaparser.ParseProblemException unsupportedSyntax) {
            // javac may accept a newer project language level. Leave its draft receipts unconfirmed.
            return new DeliveryGroups(Set.of(), Set.of());
        }
        var originalClass = original.getClassByName(className);
        var finalClass = written.getClassByName(className);
        if (originalClass.isEmpty()) return new DeliveryGroups(Set.of(), Set.of());
        boolean sameImports = original.getImports().equals(written.getImports())
                && original.getPackageDeclaration().equals(written.getPackageDeclaration());
        var groups = new HashMap<String, ClassOrInterfaceDeclaration>();
        if (finalClass.isPresent()) for (var member : finalClass.get().getMembers()) {
            member.toClassOrInterfaceDeclaration().ifPresent(type -> groups.put(type.getNameAsString(), type));
        }
        var retained = new HashSet<String>();
        var changed = new HashSet<String>();
        for (var member : originalClass.get().getMembers()) {
            if (member instanceof ClassOrInterfaceDeclaration type) {
                String name = type.getNameAsString();
                if (!type.equals(groups.get(name))) changed.add(name);
                else if (sameImports) retained.add(name);
            }
        }
        return new DeliveryGroups(retained, changed);
    }

    private String isolate(Draft draft,Set<String> conflictingImports) {
        var unit = JavaSourceParsing.parse(draft.result().getGeneratedTestFile().getContent());
        FreshCandidateImportQualifier.qualify(unit,conflictingImports);
        unit.getAllContainedComments().stream().filter(c -> c.isLineComment() &&
                (c.getContent().strip().startsWith("region UnitMind generated tests for ") || c.getContent().strip().equals("endregion")))
                .toList().forEach(com.github.javaparser.ast.comments.Comment::remove);
        String original = draft.result().getGeneratedTestFile().getClassName();
        var type = unit.getClassByName(original).orElseThrow(() -> new IllegalArgumentException("候选缺少测试类 " + original));
        if (unit.getTypes().size() != 1) throw new IllegalArgumentException("候选存在额外顶层类型，请单独审阅后交付。");
        if (type.isAbstract() || type.isInterface()) throw new IllegalArgumentException("候选测试类不可实例化。");
        String nested = groupName(draft.target());
        // Explicit self references and constructors must follow the nested class identity.
        type.findAll(ClassOrInterfaceType.class).stream().filter(t -> t.getNameAsString().equals(original)).forEach(t -> t.setName(nested));
        type.findAll(NameExpr.class).stream().filter(n -> n.getNameAsString().equals(original)).forEach(n -> n.setName(nested));
        type.getConstructors().forEach(c -> c.setName(nested));
        type.setName(nested); type.setPublic(false); type.setPrivate(false); type.setProtected(false); type.setStatic(false);
        type.addAnnotation("org.junit.jupiter.api.Nested");
        var outer = new ClassOrInterfaceDeclaration().setName(original);
        unit.getTypes().clear(); outer.addMember(type); unit.addType(outer);
        return unit.toString();
    }
}
