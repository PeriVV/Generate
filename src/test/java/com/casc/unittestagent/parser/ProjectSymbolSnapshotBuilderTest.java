package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.ProjectSymbolSnapshot;
import com.casc.unittestagent.model.TypeSymbol;
import com.intellij.openapi.application.ReadAction;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.Set;
import java.util.List;
import java.util.stream.Collectors;

public class ProjectSymbolSnapshotBuilderTest extends LightJavaCodeInsightFixtureTestCase {
    public void testInitialParameterCastCollectsReceiverAndInheritedGetterSignatures() {
        var file = myFixture.configureByText("Validator.java", """
                package sample;
                class Validator {
                    void <caret>validate(Object input) {
                        Record record = (Record) input;
                        String label = record.getLabel();
                        if (record.isNew() && record.getKind() == null) return;
                    }
                }
                class Base { public boolean isNew() { return true; } }
                class Named extends Base { public final String getLabel() { return "value"; } }
                class Record extends Named {
                    public Kind getKind() { return null; }
                    public void setKind(Kind kind) {}
                }
                class Kind {}
                """);
        var method = new JavaSourceAnalyzer().analyze(file.getText(), "validate");
        var snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), method));
        var receiver = typeEndingWith(snapshot, ".Record");
        assertTrue(receiver.getMethods().stream().anyMatch(m -> "sample.Named#getLabel()".equals(m.getId())
                && m.isFinalMethod() && "java.lang.String".equals(m.getReturnType())));
        assertTrue(receiver.getMethods().stream().anyMatch(m -> "sample.Base#isNew()".equals(m.getId())
                && !m.isFinalMethod() && "boolean".equals(m.getReturnType())));
        assertTrue(receiver.getMethods().stream().anyMatch(m -> "sample.Record#getKind()".equals(m.getId())
                && "sample.Kind".equals(m.getReturnType())));
        assertTrue(receiver.getMethods().stream().anyMatch(m -> "setKind".equals(m.getName())));
        assertNotNull(typeEndingWith(snapshot, ".Named"));
        assertNotNull(typeEndingWith(snapshot, ".Base"));
        assertNotNull(typeEndingWith(snapshot, ".Kind"));
    }

    public void testCastOfAFieldDoesNotSupplyAParameterFixture() {
        var file = myFixture.configureByText("Validator.java", """
                package sample;
                class Validator {
                    Object stored;
                    void <caret>validate(Object input) { Entry entry = (Entry) stored; }
                }
                class Entry { public String getLabel() { return ""; } }
                """);
        var method = new JavaSourceAnalyzer().analyze(file.getText(), "validate");
        var snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), method));
        assertTrue(snapshot.isUsable());
        assertFalse(snapshot.getTypes().stream().anyMatch(t -> "sample.Entry".equals(t.getQualifiedName())));
    }

    public void testPaginationMinimumsFollowResolvedArgumentBindings() {
        myFixture.addClass("""
                package org.springframework.data.domain;
                public class PageRequest {
                    public static PageRequest of(int page, int size) { return new PageRequest(); }
                }
                """);
        String source = """
                package sample;
                import org.springframework.data.domain.PageRequest;
                class Listing {
                    PageRequest <caret>list(int index, int limit) { return page(limit, index); }
                    private PageRequest page(int size, int number) { return PageRequest.of(number, size); }
                    PageRequest optional(boolean paginate, int index, int limit) {
                        return paginate ? PageRequest.of(index, limit) : null;
                    }
                }
                """;
        var file = myFixture.configureByText("Listing.java", source);
        var builder = new ProjectSymbolSnapshotBuilder();
        var model = new JavaSourceAnalyzer().analyze(file.getText(), "list");
        ReadAction.compute(() -> builder.build(getProject(), file, myFixture.getEditor(), model));
        new com.casc.unittestagent.generator.TestDataGenerator().enrich(model);
        var inputs = model.getParameters();
        assertEquals(List.of("0"), inputs.get(0).getNormalValues());
        assertEquals(List.of("0"), inputs.get(0).getBoundaryValues());
        assertEquals(List.of("-1"), inputs.get(0).getInvalidValues());
        assertEquals(List.of("1"), inputs.get(1).getBoundaryValues());
        assertEquals(List.of("0"), inputs.get(1).getInvalidValues());
        var scenarios = new com.casc.unittestagent.generator.TestScenarioPlanner().plan(model);
        assertTrue(scenarios.stream().anyMatch(s -> "BOUNDARY".equals(s.getType()) && "0".equals(s.getInputValues().get("index"))));
        assertTrue(scenarios.stream().anyMatch(s -> "EXCEPTION".equals(s.getType()) && s.getTargetConditions().contains("index == -1")));
        assertTrue(model.getExecutionPaths().interactionFacts().stream().anyMatch(fact -> fact.contains("PageImpl")));
        var owner = ((com.intellij.psi.PsiJavaFile) file).getClasses()[0];
        var optional = owner.findMethodsByName("optional", false)[0];
        assertTrue(ReadAction.compute(() -> SourceExecutionPathAnalyzer.analyze(optional)).parameterMinimums().isEmpty());
    }

    public void testConstantNullCannotReachPathsAfterTheDelegatedEarlyReturn() {
        String source = """
                package sample;
                class AlertCounts {
                    public long count(String id) { return count(id, null); }
                    public long count(String id, String[] roles) {
                        if (!needsFilter(roles)) return 1;
                        return groups(roles);
                    }
                    private boolean needsFilter(String[] values) { return values != null && values.length > 0; }
                    private long groups(String[] roles) {
                        return roles.length == 2 ? 5 : 8;
                    }
                }
                """;
        var owner = myFixture.configureByText("AlertCounts.java", source);
        var overloads = ((com.intellij.psi.PsiJavaFile) owner).getClasses()[0].findMethodsByName("count", false);
        var wrapper = java.util.Arrays.stream(overloads).filter(method -> method.getParameterList().getParametersCount() == 1).findFirst().orElseThrow();
        var filtered = java.util.Arrays.stream(overloads).filter(method -> method.getParameterList().getParametersCount() == 2).findFirst().orElseThrow();
        int groupedLine = source.split("return roles.length", 2)[0].split("\n", -1).length;
        ReadAction.run(() -> {
            assertTrue(SourceExecutionPathAnalyzer.analyze(wrapper).paths().stream().noneMatch(path -> path.location().contains("groups(")));
            assertTrue(SourceExecutionPathAnalyzer.coverageRoutes(wrapper, Set.of(groupedLine)).isEmpty());
            var route = SourceExecutionPathAnalyzer.coverageRoutes(filtered, Set.of(groupedLine)).get(groupedLine);
            assertNotNull(route);
            assertTrue(route.location().contains("groups(roles)"));
            assertEquals(2, route.branchAlternatives().size());
            assertTrue(route.conditions().stream().anyMatch(condition -> condition.contains("needsFilter(roles)")));
        });
    }

    public void testClassGapOnSharedLineDoesNotMistakeOneMethodForAnother() {
        String source = """
                package sample;
                class Subject {
                    int first(boolean value) { return value ? 1 : 2; } int second(boolean value) { return value ? 3 : 4; }
                }
                """;
        var file = (com.intellij.psi.PsiJavaFile) myFixture.configureByText("Subject.java", source);
        var model = new JavaSourceAnalyzer().analyze(source, "first");
        var gap = new com.casc.unittestagent.model.CoverageGap();
        gap.setKind(com.casc.unittestagent.model.CoverageGap.Kind.BRANCH);
        gap.setLineNumber(3);
        ReadAction.run(() -> ClassCoverageGapRouter.assign(file, model, List.of(gap)));
        assertNull(gap.getEntryPoint());
    }

    public void testExecutionPathsFollowResolvedCallsAndExcludeDeferredOrCaughtExceptions() {
        String source = """
                package sample;
                class ReportService {
                    private Store store;
                    int <caret>run(String key, boolean refresh, Boolean visible) {
                        if (refresh) update(key);
                        try { ignored(); } catch (IllegalStateException e) { }
                        Runnable later = () -> store.read("deferred");
                        return visible == null || visible ? display(key) : 0;
                    }
                    private void update(String key) { store.write(require(key)); }
                    private int require(String key) {
                        int value = store.read(key);
                        if (value < 0) throw new IllegalArgumentException();
                        return value;
                    }
                    private int require(int key) { throw new UnsupportedOperationException(); }
                    private int display(String key) { return store.read(key); }
                    private void ignored() { throw new IllegalStateException(); }
                }
                interface Store { int read(String key); void write(int value); }
                """;
        var file = myFixture.configureByText("ReportService.java", source);
        var model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "run");
        ReadAction.compute(() -> new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));
        var paths = model.getExecutionPaths();
        var exceptions = paths.paths().stream()
                .filter(path -> path.kind() == com.casc.unittestagent.model.SourceExecutionPaths.Kind.EXCEPTION).toList();
        assertEquals(exceptions.toString(), 1, exceptions.size());
        assertTrue(exceptions.get(0).location().contains("update(key) → require(key)"));
        assertTrue(exceptions.get(0).conditions().stream().anyMatch(condition -> condition.contains("refresh")));
        assertTrue(exceptions.get(0).effect().contains("IllegalArgumentException"));
        assertEquals(3L, paths.paths().stream()
                .filter(path -> path.kind() == com.casc.unittestagent.model.SourceExecutionPaths.Kind.BRANCH).count());
        String interactions = paths.interactionFacts().toString();
        assertTrue(interactions.contains("display(key)") && interactions.contains("store.write(require(key))"));
        assertFalse(interactions.contains("deferred"));
        var scenarios = new com.casc.unittestagent.generator.TestScenarioPlanner().plan(model,
                com.casc.unittestagent.model.TestStrategySelection.defaults());
        assertTrue(scenarios.stream().anyMatch(scenario -> scenario.isRequiresModelPlanning()
                && "EXCEPTION".equals(scenario.getType()) && scenario.getDescription().contains("IllegalArgumentException")));
    }

    public void testPropertyEvidenceDoesNotTreatAnotherObjectsFieldAsOwnDtoStorage() {
        String source = """
                package sample;
                class Subject { String <caret>run(Request value) { return value.getName(); } }
                class Request {
                    Other other = new Other();
                    String own;
                    public String getName() { return other.name; }
                    public void setName(String name) { other.name = name; }
                    public String getOwn() { return own; }
                    public void setOwn(String value) { own = value; }
                }
                class Other { String name; }
                """;
        var file = myFixture.configureByText("Subject.java", source);
        var method = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "run");
        var snapshot = ReadAction.compute(() -> new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), method));
        var request = typeEndingWith(snapshot, "Request");
        assertTrue(request.getMethods().stream().filter(m -> m.getName().equals("getName")).allMatch(m -> m.getPropertyReadField().isBlank()));
        assertTrue(request.getMethods().stream().filter(m -> m.getName().equals("setName")).allMatch(m -> m.getPropertyWriteField().isBlank()));
        assertTrue(request.getMethods().stream().anyMatch(m -> m.getName().equals("getOwn") && m.getPropertyReadField().equals("sample.Request#own")));
    }
    public void testReportsWhichOverloadWasActuallySelected() {
        String source = """
                package sample;
                class Subject { int <caret>run(int value) { return Reply.success(value); } }
                class Reply {
                    static int success(int data) { return data; }
                    static int success(long message) { return 0; }
                }
                """;
        var file = myFixture.configureByText("Subject.java", source);
        var method = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "run");
        var snapshot = ReadAction.compute(() -> new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), method));
        assertTrue(snapshot.getResolvedCalls().toString(), snapshot.getResolvedCalls().stream().anyMatch(s -> s.contains("Reply.success(value) -> sample.Reply#success(int)")));
    }
    public void testInterfaceContractIncludesInheritedGenericAbstractMembers() {
        myFixture.addClass("package framework; public interface Base<T> { T find(String id); void accept(T value); }");
        myFixture.addClass("package framework; public interface Child extends Base<String> { int size(); }");
        String source = "package sample; class Subject { int <caret>run(framework.Child child) { return child.size(); } }";
        var file = myFixture.configureByText("Subject.java", source);
        var model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "run");
        var snapshot = ReadAction.compute(() -> new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));
        var child = typeEndingWith(snapshot, "Child"); assertTrue(child.isApiComplete());
        assertTrue(child.getMethods().stream().anyMatch(m -> m.getName().equals("find") && m.isAbstractMethod() && m.getReturnType().equals("java.lang.String")));
        assertTrue(child.getMethods().stream().anyMatch(m -> m.getName().equals("accept") && m.getParameterTypes().equals(List.of("java.lang.String"))));
    }
    public void testConcreteFixtureSubtypesSkipAnonymousAndLocalClasses() {
        String source = """
                package sample;
                class AnimalService {
                    int <caret>score(Animal animal) { return animal.score(); }
                    Animal anonymous() { return new Animal() { int score() { return 2; } }; }
                    Animal local() {
                        class LocalWolf extends Animal { int score() { return 3; } }
                        return new LocalWolf();
                    }
                    static class Cat extends Animal { int score() { return 4; } }
                }
                abstract class Animal { abstract int score(); }
                class Dog extends Animal { int score() { return 1; } }
                """;
        PsiFile file = myFixture.configureByText("AnimalService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "score", 3);
        var snapshot = ReadAction.compute(() -> new ProjectSymbolSnapshotBuilder()
                .build(getProject(), file, myFixture.getEditor(), model));
        assertEquals(Set.of("sample.Dog", "sample.AnimalService.Cat"),
                Set.copyOf(typeEndingWith(snapshot, "Animal").getConcreteSubtypes()));
    }
    public void testStaticInitializerIncludesPublicHolderSetupApis() {
        String source="""
                package sample;
                class Subject {
                    static final Object DEPENDENCY=Holder.getBean();
                    public static int <caret>score(int value) { return value; }
                }
                class Holder {
                    public static Object getBean() { return null; }
                    public void setContext(Object context) {}
                }
                """;
        var file=myFixture.configureByText("Subject.java",source);
        var model=new JavaSourceAnalyzer().analyze(source.replace("<caret>",""),"score");
        var snapshot=ReadAction.compute(()->new ProjectSymbolSnapshotBuilder().build(getProject(),file,myFixture.getEditor(),model));
        var holder=typeEndingWith(snapshot,"Holder");
        var names=holder.getMethods().stream().map(method->method.getName()).collect(Collectors.toSet());
        assertTrue(names.toString(),names.containsAll(Set.of("getBean","setContext")));
        assertFalse(names.contains("score"));
    }
    public void testIncludesUncalledSetupAndObservationApisOfTargetClass() {
        String source = """
                package sample;
                class Registry<T> {
                    private T value;
                    public void <caret>update(T input) { value = input; }
                    public T latest() { return value; }
                    public void clear() { value = null; }
                    void packageQuery() {}
                    private void hidden() {}
                }
                """;
        PsiFile file=myFixture.configureByText("Registry.java",source);
        MethodModel model=new JavaSourceAnalyzer().analyze(source.replace("<caret>",""),"update");
        var snapshot=ReadAction.compute(()->new ProjectSymbolSnapshotBuilder().build(getProject(),file,myFixture.getEditor(),model));
        var methods=typeEndingWith(snapshot,"Registry").getMethods();
        Set<String> names=methods.stream().map(method->method.getName()).collect(Collectors.toSet());
        assertTrue(names.toString(),names.containsAll(Set.of("update","latest","clear","packageQuery")));
        assertFalse(names.contains("hidden"));assertFalse(names.contains("getClass"));
        assertTrue(methods.stream().filter(method->method.getName().equals("latest")).allMatch(method->method.getSourceCode().contains("return value")));
    }
    public void testCollectsResolvedOverloadsAndVarArgs() {
        String source = """
                package sample;
                class OrderService {
                    private final Repository repository = new Repository();
                    String <caret>load(Long id) { return repository.join(repository.find(id)); }
                }
                class Repository {
                    String find(Long id) { return ""; }
                    String find(String id) { return ""; }
                    String join(String... values) { return ""; }
                }
                """;
        PsiFile file = myFixture.configureByText("OrderService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "load");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        assertTrue(snapshot.isUsable());
        TypeSymbol repository = snapshot.getTypes().stream()
                .filter(type -> type.getQualifiedName().endsWith("Repository"))
                .findFirst()
                .orElseThrow();
        Set<String> ids = repository.getMethods().stream().map(method -> method.getId()).collect(Collectors.toSet());
        assertTrue(ids.toString(), ids.stream().anyMatch(id -> id.contains("#find(java.lang.Long)")));
        assertTrue(ids.toString(), ids.stream().anyMatch(id -> id.contains("#find(java.lang.String)")));
        assertTrue(repository.getMethods().stream()
                .anyMatch(method -> method.getName().equals("join") && method.isVarArgs()));
    }

    public void testCollectsConstructorsGenericReturnsInheritedStaticAndChainMethods() {
        String source = """
                package sample;
                class OrderService extends BaseService {
                    String <caret>load(String input) {
                        Node node = new Node(input);
                        String echoed = node.echo(input);
                        return Factory.create(echoed).child().value() + inherited(1);
                    }
                }
                class BaseService {
                    protected String inherited(Number value) { return value.toString(); }
                }
                class Factory {
                    static Node create(String value) { return new Node(value); }
                }
                class Node {
                    Node() {}
                    Node(String value) {}
                    <T> T echo(T value) { return value; }
                    Child child() { return new Child(); }
                }
                class Child {
                    String value() { return "ok"; }
                }
                """;
        PsiFile file = myFixture.configureByText("OrderService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "load");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol node = typeEndingWith(snapshot, "Node");
        assertTrue(node.getConstructors().stream()
                .anyMatch(constructor -> constructor.getParameterTypes().equals(List.of("java.lang.String"))));
        assertTrue(node.getMethods().stream()
                        .map(method -> method.getName() + ":" + method.getReturnType())
                        .collect(Collectors.toList()).toString(),
                node.getMethods().stream()
                .anyMatch(method -> method.getName().equals("echo")
                        && "java.lang.String".equals(method.getReturnType())));
        assertTrue(node.getMethods().stream()
                .anyMatch(method -> method.getName().equals("child")
                        && "package-private".equals(method.getVisibility())
                        && method.getReturnType().endsWith("Child")));

        TypeSymbol factory = typeEndingWith(snapshot, "Factory");
        assertTrue(factory.getMethods().stream()
                .anyMatch(method -> method.getName().equals("create") && method.isStaticMethod()));
        TypeSymbol base = typeEndingWith(snapshot, "BaseService");
        assertTrue(base.getMethods().stream()
                .anyMatch(method -> method.getName().equals("inherited")
                        && "protected".equals(method.getVisibility())));
        TypeSymbol child = typeEndingWith(snapshot, "Child");
        assertTrue(child.getMethods().stream().anyMatch(method -> method.getName().equals("value")));
    }

    public void testClassModeLocatesRequestedOverloadInsteadOfCaretOverload() {
        String source = """
                package sample;
                class OverloadedService {
                    int load(int value) { return value; }
                    String <caret>load(String value) { return value; }
                }
                """;
        PsiFile file = myFixture.configureByText("OverloadedService.java", source);
        String plain = source.replace("<caret>", "");
        MethodModel intOverload = new JavaSourceAnalyzer().analyze(plain, "load", 3);

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), intOverload));

        assertTrue(snapshot.isUsable());
        assertEquals("int", snapshot.getTargetMethod().getReturnType());
        assertEquals(List.of("int"), snapshot.getTargetMethod().getParameterTypes());
        assertEquals("sample.OverloadedService#load(int)", snapshot.getTargetMethod().getId());
    }

    public void testLocatesNestedConcreteMethodBySourceRangeWhenOuterHasSameSignature() {
        String source = """
                package sample;
                abstract class QuietAppendable {
                    abstract QuietAppendable append(char value);
                    <caret>
                    static final class StringBuilderAppendable extends QuietAppendable {
                        @Override
                        StringBuilderAppendable append(char value) {
                            return this;
                        }
                    }
                }
                """;
        PsiFile file = myFixture.configureByText("QuietAppendable.java", source);
        String plain = source.replace("<caret>", "");
        MethodModel nested = new JavaSourceAnalyzer().analyze(plain, "append", 7);

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), nested));

        assertTrue(snapshot.getUnresolvedSymbols().toString(), snapshot.isUsable());
        assertEquals("sample.QuietAppendable.StringBuilderAppendable", snapshot.getTargetType());
        assertEquals("sample.QuietAppendable.StringBuilderAppendable",
                snapshot.getTargetMethod().getOwnerQualifiedName());
        assertEquals("sample.QuietAppendable.StringBuilderAppendable#append(char)",
                snapshot.getTargetMethod().getId());
    }

    public void testCollectsFixtureMethodsAndProjectSourceBodies() {
        String source = """
                package sample;
                class VisitService {
                    String <caret>ownerName(Pet pet) { return pet.getName(); }
                }
                class Pet {
                    private String name;
                    Pet() {}
                    void setName(String name) { this.name = name; }
                    String getName() { return name; }
                }
                """;
        PsiFile file = myFixture.configureByText("VisitService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "ownerName");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol pet = typeEndingWith(snapshot, "Pet");
        assertTrue(pet.getMethods().stream().anyMatch(method -> method.getName().equals("setName")
                && method.isFixtureMethod()
                && method.getSourceCode().contains("this.name = name")));
        assertTrue(snapshot.getTargetMethod().getSourceCode().contains("return pet.getName()"));
    }

    public void testCollectsRecordCanonicalConstructorAndConcreteFixtureSubtypes() {
        String source = """
                package sample;
                class CommandService {
                    int <caret>quantity(Item item, Animal animal, Command command) {
                        return item.quantity() + animal.score();
                    }
                }
                record Item(String sku, int quantity, int unitPrice) {}
                abstract class Animal { abstract int score(); }
                final class Dog extends Animal { Dog() {} int score() { return 1; } }
                sealed interface Command permits Create, Delete {}
                record Create(String name) implements Command {}
                record Delete(long id) implements Command {}
                """;
        PsiFile file = myFixture.configureByText("CommandService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "quantity");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol item = typeEndingWith(snapshot, "Item");
        assertEquals("record", item.getKind());
        assertTrue(item.getConstructors().stream().anyMatch(constructor -> constructor.getParameterTypes().equals(
                List.of("java.lang.String", "int", "int"))));
        TypeSymbol animal = typeEndingWith(snapshot, "Animal");
        assertTrue(animal.isAbstractType());
        assertTrue(animal.getConcreteSubtypes().toString(),
                animal.getConcreteSubtypes().stream().anyMatch(name -> name.endsWith("Dog")));
        TypeSymbol command = typeEndingWith(snapshot, "Command");
        assertTrue(command.isSealedType());
        assertEquals(2, command.getPermittedSubtypes().size());
        assertEquals(2, command.getConcreteSubtypes().size());
    }

    public void testCollectsConstructorSignaturesForUnreferencedClassFields() {
        String source = """
                package sample;
                class AuditService {
                    private final Store store;
                    private final Meter meter;
                    String <caret>describe(int value) { return "v" + value; }
                    String flush() { return store.dump() + meter.tick(); }
                }
                class Store { Store(String name) {} String dump() { return ""; } }
                class Meter { Meter() {} Meter(String id, int size) {} String tick() { return ""; } }
                """;
        PsiFile file = myFixture.configureByText("AuditService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "describe");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol store = typeEndingWith(snapshot, "Store");
        assertEquals(1, store.getConstructors().size());
        assertEquals(List.of("java.lang.String"), store.getConstructors().get(0).getParameterTypes());
        // 兜底构造器只提供签名，不携带源码，控制上下文增量。
        assertTrue(store.getConstructors().get(0).getSourceCode().isEmpty());
        // 只补构造器：不收集方法，模型仍需从可达性通道获取方法签名。
        assertTrue(store.getMethods().isEmpty());
        TypeSymbol meter = typeEndingWith(snapshot, "Meter");
        assertEquals(2, meter.getConstructors().size());
    }

    public void testFieldConstructorFallbackSkipsSubtypeExpansionForInterfaces() {
        String source = """
                package sample;
                class NotifyService {
                    private final Gateway gateway;
                    String <caret>render(String body) { return body; }
                }
                interface Gateway { String send(String body); }
                class HttpGateway implements Gateway { HttpGateway() {} public String send(String body) { return body; } }
                """;
        PsiFile file = myFixture.configureByText("NotifyService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "render");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol gateway = typeEndingWith(snapshot, "Gateway");
        assertEquals("interface", gateway.getKind());
        // @Mock 字段由 Mockito 直接 mock 接口；兜底不做 ClassInheritorsSearch 子类型展开。
        assertTrue(gateway.getConcreteSubtypes().isEmpty());
        assertTrue(gateway.getMethods().isEmpty());
        assertTrue(snapshot.getTypes().stream()
                .noneMatch(type -> type.getQualifiedName().endsWith("HttpGateway")));
    }

    public void testFieldConstructorFallbackCappedAtTwelveExtraTypes() {
        StringBuilder source = new StringBuilder("package sample;\nclass WideService {\n");
        for (int index = 0; index < 20; index++) {
            source.append("    private final Dep").append(index).append(" dep").append(index).append(";\n");
        }
        source.append("    int <caret>run(int value) { return value; }\n}\n");
        for (int index = 0; index < 20; index++) {
            source.append("class Dep").append(index).append(" { Dep").append(index).append("() {} }\n");
        }
        String text = source.toString();
        PsiFile file = myFixture.configureByText("WideService.java", text);
        MethodModel model = new JavaSourceAnalyzer().analyze(text.replace("<caret>", ""), "run");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        long depCount = snapshot.getTypes().stream()
                .filter(type -> type.getQualifiedName().startsWith("sample.Dep")).count();
        assertEquals(12, depCount);
        assertTrue(snapshot.getTypes().size() <= 40 + 12);
    }

    public void testSynthesizesLombokRequiredArgsConstructor() {
        String source = """
                package sample;
                import lombok.RequiredArgsConstructor;
                @RequiredArgsConstructor
                class PaymentService {
                    private final Ledger ledger;
                    private final String tenant;
                    private int cached;
                    private final String region = "cn";
                    int <caret>charge(int amount) { return amount; }
                }
                class Ledger { Ledger() {} }
                """;
        PsiFile file = myFixture.configureByText("PaymentService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "charge");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol payment = typeEndingWith(snapshot, "PaymentService");
        // 未初始化 final 依序进入；非 final 与已初始化 final 被排除。
        assertEquals(1, payment.getConstructors().size());
        assertEquals(List.of("sample.Ledger", "java.lang.String"),
                payment.getConstructors().get(0).getParameterTypes());
    }

    public void testDoesNotInventPublicConstructorForSameNamedAnnotationOrPrivateFactory() {
        String source = """
                package sample;
                @interface RequiredArgsConstructor {}
                @RequiredArgsConstructor
                class Subject { private final String value = "fixed"; int <caret>run() { return 1; } }
                """;
        var file = myFixture.configureByText("Subject.java", source);
        var model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "run");
        var snapshot = ReadAction.compute(() -> new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));
        assertTrue(typeEndingWith(snapshot, "Subject").getConstructors().isEmpty());
    }

    public void testSynthesizesLombokConstructorsForFieldTypes() {
        String source = """
                package sample;
                import lombok.AllArgsConstructor;
                import lombok.NoArgsConstructor;
                class RowService {
                    private final Row row;
                    String <caret>render() { return "r"; }
                }
                @AllArgsConstructor
                @NoArgsConstructor
                class Row {
                    private String name;
                    private final int size;
                    private static String constant;
                    private final String fixed = "x";
                }
                """;
        PsiFile file = myFixture.configureByText("RowService.java", source);
        MethodModel model = new JavaSourceAnalyzer().analyze(source.replace("<caret>", ""), "render");

        ProjectSymbolSnapshot snapshot = ReadAction.compute(() ->
                new ProjectSymbolSnapshotBuilder().build(getProject(), file, myFixture.getEditor(), model));

        TypeSymbol row = typeEndingWith(snapshot, "Row");
        assertEquals(2, row.getConstructors().size());
        // AllArgs 跳过 static 与已初始化 final；NoArgs 为空参。
        assertTrue(row.getConstructors().stream().anyMatch(constructor ->
                constructor.getParameterTypes().equals(List.of("java.lang.String", "int"))));
        assertTrue(row.getConstructors().stream().anyMatch(constructor ->
                constructor.getParameterTypes().isEmpty()));
    }

    private TypeSymbol typeEndingWith(ProjectSymbolSnapshot snapshot, String name) {
        return snapshot.getTypes().stream()
                .filter(type -> type.getQualifiedName().endsWith(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing " + name + " in "
                        + snapshot.getTypes().stream().map(TypeSymbol::getQualifiedName).collect(Collectors.toList())
                        + ", unresolved=" + snapshot.getUnresolvedSymbols()));
    }
}
