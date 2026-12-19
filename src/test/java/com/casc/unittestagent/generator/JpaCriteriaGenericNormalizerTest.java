package com.casc.unittestagent.generator;

import junit.framework.TestCase;

public class JpaCriteriaGenericNormalizerTest extends TestCase {
    private static final String CODE="""
            import jakarta.persistence.criteria.*;
            import static org.mockito.Mockito.*;
            class QueryTest {
                void query(){
                    Root<Entity> root=mock(Root.class);Path<String> namePath=mock(Path.class);
                    when(root.get("name")).thenReturn(namePath);
                    verify(cb).like(namePath,"%term%");
                }
            }
            """;
    public void testJPAStringGetGetsOnlyACompileTimeWitnessAndKeepsTheOriginalOracle() {
        var result=JpaCriteriaGenericNormalizer.normalize(CODE);assertEquals(1,result.edits());
        assertTrue(result.code().contains("root.<String>get(\"name\")"));
        assertTrue(result.code().contains("verify(cb).like(namePath, \"%term%\")"));assertFalse(result.code().contains(".as("));
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(result.code()).edits());
    }
    public void testUnknownTypesWildcardPathsAndNonMockitoMethodsRemainUntouched() {
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(CODE.replace("import jakarta.persistence.criteria.*;","import custom.*;")).edits());
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(CODE.replace("Path<String>","Path<?>" )).edits());
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(CODE.replace("import static org.mockito.Mockito.*;","")).edits());
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(CODE.replace("Root<Entity>","java.util.Map<String,Object>")).edits());
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(CODE.replace("class QueryTest {","class QueryTest { static class Root<T>{}")).edits());
    }
    public void testSiblingTestLocalNamesDoNotConfuseTheBindingAndExplicitForeignPathWins() {
        String sibling=CODE.replace("class QueryTest {","class QueryTest { void other(){ Path<Integer> namePath=null; }");
        assertEquals(1,JpaCriteriaGenericNormalizer.normalize(sibling).edits());
        assertEquals(0,JpaCriteriaGenericNormalizer.normalize(CODE.replace("import jakarta.persistence.criteria.*;","import jakarta.persistence.criteria.*; import java.nio.file.Path;")).edits());
    }
}
