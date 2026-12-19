package com.casc.unittestagent.generator;

import junit.framework.TestCase;
import java.util.*;

public class GeneratedMockitoStrictnessTest extends TestCase {
    public void testFreshModelLeniencyIsRemovedWithoutChangingStubValuesOrAssertions() {
        String code="""
                import static org.mockito.Mockito.*;
                import org.mockito.junit.jupiter.MockitoSettings;
                import org.mockito.quality.Strictness;
                @MockitoSettings(strictness=Strictness.LENIENT)
                class T {
                    @org.mockito.Mock(lenient=true) Repo repo;
                    @org.junit.jupiter.api.Test void t(){lenient().when(repo.name()).thenReturn("kept");
                        org.junit.jupiter.api.Assertions.assertEquals("ok",subject.act());}
                }
                """;
        var warnings=new ArrayList<String>();String fixed=GeneratedMockitoStrictness.fresh(code,warnings);
        assertFalse(fixed.contains("LENIENT"));assertFalse(fixed.contains("lenient()"));assertTrue(fixed.contains("lenient = false"));
        assertTrue(fixed.contains("thenReturn(\"kept\")"));assertTrue(fixed.contains("assertEquals(\"ok\", subject.act())"));assertFalse(warnings.isEmpty());
        GeneratedMockitoStrictness.validateRepair(code,code);
        try{GeneratedMockitoStrictness.validateRepair(fixed,code);fail();}catch(RepairCandidateRejectedException expected){}
    }
    public void testUnrelatedUserSymbolsAndExistingBaselineSettingsArePreservedOnRepair() {
        String custom="class T{void t(){Custom.lenient().when(input);}}";assertEquals(custom,GeneratedMockitoStrictness.fresh(custom,new ArrayList<>()));
        String old="import static org.mockito.Mockito.*;class T{void t(){lenient().when(repo.name()).thenReturn(\"x\");}}";
        String repaired=new GeneratedTestCodePostProcessor().processRepair(old,null,old).getCode();
        assertTrue(repaired.contains("lenient()"));
        String settings="import static org.mockito.Mockito.*;class T{void t(){mock(Repo.class,withSettings().lenient());}}";
        assertFalse(GeneratedMockitoStrictness.fresh(settings,new ArrayList<>()).contains(".lenient()"));
    }
}
