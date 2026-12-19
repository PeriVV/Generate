package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.util.JavaSourceParsing;
import junit.framework.TestCase;
import java.util.Set;

public class FreshCandidateImportQualifierTest extends TestCase {
    public void testOnlyExplicitConflictingTypesAndStaticClassReceiversAreQualified() {
        var unit=JavaSourceParsing.parse("import java.sql.Date; import java.util.List; class X{ Date value=Date.valueOf(\"2020-01-01\"); List<Date> dates; String text=\"Date\"; }");
        FreshCandidateImportQualifier.qualify(unit,Set.of("Date"));String code=unit.toString();
        assertTrue(code.contains("java.sql.Date value = java.sql.Date.valueOf"));assertTrue(code.contains("List<java.sql.Date>"));
        assertTrue(code.contains("import java.util.List;"));assertFalse(code.contains("import java.sql.Date;"));assertTrue(code.contains("\"Date\""));
    }
    public void testShadowsRemainExplicitlyBlockedAndUnrelatedImportsAreUnchanged() {
        var unit=JavaSourceParsing.parse("import java.util.Date; class X{void t(Object Date){System.out.println(Date);}}");
        try{FreshCandidateImportQualifier.qualify(unit,Set.of("Date"));fail();}catch(IllegalStateException expected){assertTrue(expected.getMessage().contains("遮蔽"));}
        var original=JavaSourceParsing.parse("import java.util.Date; class X{Date value;}");String code=original.toString();
        FreshCandidateImportQualifier.qualify(original,Set.of("Path"));assertEquals(code,original.toString());
    }
}
