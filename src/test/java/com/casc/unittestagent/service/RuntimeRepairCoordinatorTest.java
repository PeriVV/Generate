package com.casc.unittestagent.service;

import com.casc.unittestagent.model.*;
import junit.framework.TestCase;
import java.util.List;

public class RuntimeRepairCoordinatorTest extends TestCase {
    public void testCleanupMustPreserveEachPassingInvocationEvenWhenAggregateCountsMatch() {
        var before=new TestExecutionSummary();before.setTestCases(List.of(new TestCaseExecution("X#t(int)[1]",true,false),new TestCaseExecution("X#t(int)[2]",false,false)));
        var swapped=new TestExecutionSummary();swapped.setTestCases(List.of(new TestCaseExecution("X#t(int)[1]",false,false),new TestCaseExecution("X#t(int)[2]",true,false)));
        assertFalse(RuntimeRepairCoordinator.preservesPassedInvocations(before,swapped));
        var after=new TestExecutionSummary();after.setTestCases(List.of(new TestCaseExecution("X#t(int)[1]",true,false),new TestCaseExecution("X#t(int)[2]",true,false)));
        assertTrue(RuntimeRepairCoordinator.preservesPassedInvocations(before,after));
        before.setTestCases(List.of(new TestCaseExecution("X#t()",true,false),new TestCaseExecution("X#t()",true,false)));
        after.setTestCases(List.of(new TestCaseExecution("X#t()",true,false)));
        assertFalse(RuntimeRepairCoordinator.preservesPassedInvocations(before,after));
    }
}
