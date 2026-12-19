package com.casc.unittestagent.coverage;

import com.casc.unittestagent.parser.JavaSourceAnalyzer;
import com.casc.unittestagent.generator.TestScenarioPlanner;
import junit.framework.TestCase;

public class BehaviorObservationAnalyzerTest extends TestCase {
    public void testIgnoredSaveResultIsDistinguishedFromReturnedSavedObject() {
        var analyzer=new JavaSourceAnalyzer();
        var ignored=analyzer.analyze("class S { Long create(){ E e=new E(); repository.save(e); return e.getId(); } }","create");
        var used=analyzer.analyze("class S { E create(){ E e=new E(); return repository.save(e); } }","create");
        assertTrue(BehaviorObservationAnalyzer.describe(ignored).stream().anyMatch(s->s.contains("SAVE_RETURN_IGNORED")&&s.contains("快照")));
        assertTrue(BehaviorObservationAnalyzer.describe(used).isEmpty());
    }
    public void testDeferredSpecificationRequiresActualCallbackExecutionAndGetsAScenario() {
        var method=new JavaSourceAnalyzer().analyze("""
                class S { Page page(Query input) {
                    Specification<Entity> spec=(root, query, cb)->cb.equal(root.get("deleted"),0);
                    return repository.findAll(spec, input.pageable());
                } }
                ""","page");
        assertTrue(BehaviorObservationAnalyzer.hasDeferredQuery(method));
        assertTrue(BehaviorObservationAnalyzer.describe(method).toString().contains("deleted"));
        assertTrue(new TestScenarioPlanner().plan(method).stream().anyMatch(s->s.getMethodNameEn().contains("QueryPredicate")));
        assertTrue(new TestScenarioPlanner().plan(method,com.casc.unittestagent.model.TestStrategySelection.defaults()).stream()
                .anyMatch(s->s.getMethodNameEn().contains("QueryPredicate")));
    }
    public void testStateEffectsAndUnsupportedSyntaxRemainConservative() {
        var method=new JavaSourceAnalyzer().analyze("class S{void touch(){ updateTime=clock.now(); }}","touch");
        assertTrue(BehaviorObservationAnalyzer.describe(method).toString().contains("STATE_EFFECT"));
        method.setMethodBodyText("invalid input"); assertTrue(BehaviorObservationAnalyzer.describe(method).isEmpty());
    }
    public void testFileBranchesHaveDeterministicSetupFactsAndActualFilesystemPreconditions() throws Exception {
        var method=new JavaSourceAnalyzer().analyze("class S{void upload(MultipartFile file){if(old.exists()&&!old.delete())throw new RuntimeException();if(!dir.exists()&&!dir.mkdirs())throw new RuntimeException();}}","upload");
        String facts=BehaviorObservationAnalyzer.describe(method).toString();
        assertTrue(facts.contains("FILE_DELETE_FAILURE"));assertTrue(facts.contains("DIRECTORY_CREATE_FAILURE"));assertTrue(facts.contains("MULTIPART_PATH_FIXTURE"));
        var root=java.nio.file.Files.createTempDirectory("filesystem-preconditions-");
        try {
            var old=java.nio.file.Files.createDirectory(root.resolve("old.png"));java.nio.file.Files.writeString(old.resolve("child"),"content");
            assertTrue(old.toFile().exists());assertFalse(old.toFile().delete());
            var parent=java.nio.file.Files.writeString(root.resolve("parent-file"),"content");var target=parent.resolve("new-dir");
            assertFalse(target.toFile().exists());assertFalse(target.toFile().mkdirs());
        } finally {try(var paths=java.nio.file.Files.walk(root)){for(var p:paths.sorted(java.util.Comparator.reverseOrder()).toList())java.nio.file.Files.deleteIfExists(p);}}
    }
    public void testArchiveAndNestedStateFactsFollowOnlyReachableOwnerHelpers() {
        String source="""
                class S {
                    void delete(Long id){for(Stage stage:stages){children(stage.getId());stage.setDeleted(1);}}
                    void children(Long id){repo.find(id).forEach(p->p.setDeleted(1));}
                    Object export(){ZipOutputStream zip=new ZipOutputStream(out);return dependencies();}
                    Object dependencies(){Path path=Path.of(config.getPrefix(),image.getUrl());return FileUtils.removeBeginSeparator(FileUtils.normalizePath(path.toString()));}
                    void unrelated(){throw new RuntimeException("unrelatedMustStayOut");}
                    void imports(){ZipInputStream zip=new ZipInputStream(in);String entryName="/"+entry.getName();if(entryName.contains(config.getPrefix()))save();}
                }
                """;
        var analyzer=new JavaSourceAnalyzer();
        String state=BehaviorObservationAnalyzer.describe(analyzer.analyze(source,"delete"),java.util.List.of(source)).toString();
        assertTrue(state.contains("STATE_EFFECT"));assertTrue(state.contains("COLLECTION_PATH"));
        String archive=BehaviorObservationAnalyzer.describe(analyzer.analyze(source,"export"),java.util.List.of(source)).toString();
        assertTrue(archive.contains("DERIVED_ARCHIVE_PATH"));assertTrue(archive.contains("config.getPrefix()"));assertFalse(archive.contains("unrelatedMustStayOut"));
        String inputs=BehaviorObservationAnalyzer.describe(analyzer.analyze(source,"imports"),java.util.List.of(source)).toString();
        assertTrue(inputs.contains("ZIP_ENTRY_SELECTION"));assertTrue(inputs.contains("entryName.contains(config.getPrefix())"));
    }
    public void testWrappedInnerThrowIsNotDescribedAsTheObservableOuterException() {
        var method=new JavaSourceAnalyzer().analyze("class S{void load(){try{throw new IllegalArgumentException(\"inner\");}catch(RuntimeException e){throw new IllegalStateException(\"outer: \"+e.getMessage());}}}","load");
        String facts=BehaviorObservationAnalyzer.describe(method).toString();
        assertTrue(facts.contains("OBSERVABLE_EXCEPTION_WRAPPER"));assertTrue(facts.contains("outer: "));assertTrue(facts.contains("最终逸出"));
    }
}
