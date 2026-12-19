package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import junit.framework.TestCase;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Predicate;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/** Real workers/latches verify bounds, checkpoints, cancellation and ownership without timing sleeps. */
public class BatchSessionTest extends TestCase {
    private static final TestStrategySelection DEFAULTS = TestStrategySelection.defaults();
    public void testPassingCandidateCanBeReviewedWhileWorkerRunsAndSurvivesLaterFailure() throws Exception {
        var published=new CountDownLatch(1); var finish=new CountDownLatch(1);
        var candidate=compiled("first passing revision"); String hash=CodeFingerprint.sha256(candidate.getGeneratedTestFile().getContent());
        var proof=new CandidateEvidence(new CandidateIdentity("source",hash,"environment"),0,Map.of());
        candidate.getValidationResult().setCandidateEvidence(proof);
        var execution=new TestExecutionSummary();execution.setExitCode(0);execution.setFound(1);execution.setSucceeded(1);
        execution.setTestCases(List.of(new TestCaseExecution("FixtureTest#first()",true,false)));
        var runtime=ClassJUnitRepairReport.status(ClassJUnitStatus.PASSED);runtime.setSourceHash("source");runtime.setCodeHash(hash);runtime.setFinalExecution(execution);runtime.setCandidateEvidence(proof);candidate.setRuntimeValidationReport(runtime);
        var processor=new BatchProcessor(){
            public GenerationResult process(BatchTarget t,String g,TestStrategySelection s,BooleanSupplier c){throw new AssertionError();}
            public GenerationResult process(BatchTarget t,String g,TestStrategySelection s,BooleanSupplier c,Consumer<BatchTaskProgress> progress) throws Exception {
                progress.accept(new BatchTaskProgress(BatchTaskPhase.GENERATING,CoverageStatus.NOT_RUN,null,null,0,0,"ready",candidate));
                published.countDown();finish.await();throw new IllegalStateException("later extension failed");
            }
        };
        try(var session=new BatchSession(targets(1),1,DEFAULTS,"",processor,ignored->{})) {
            session.start();assertTrue(published.await(5,TimeUnit.SECONDS));
            var live=session.snapshot().items().get(0);assertEquals(BatchItemStatus.RUNNING,live.status());assertTrue(live.hasResult());assertEquals(hash,live.candidateCodeHash());
            candidate.getGeneratedTestFile().setContent("mutated worker buffer");
            assertEquals(hash,CodeFingerprint.sha256(session.result("job-0").getGeneratedTestFile().getContent()));
            finish.countDown();var terminal=await(session,s->s.status()==BatchStatus.COMPLETED).items().get(0);
            assertEquals(BatchItemStatus.FAILED,terminal.status());assertTrue(terminal.hasResult());assertEquals(ClassJUnitStatus.PASSED,terminal.junitStatus());
            assertEquals(hash,terminal.candidateCodeHash());
        } finally {finish.countDown();}
    }

    public void testRetryCompletedMethodWhileUnrelatedWorkerRunsDoesNotDuplicateIt() throws Exception {
        var release = new java.util.concurrent.Semaphore(0);
        var calls = new java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>();
        var a = new BatchTarget("a", "/Subject.java", "Subject#a()", "source", "a");
        var b = new BatchTarget("b", "/Subject.java", "Subject#b()", "source", "b");
        try (var batch = new BatchSession(java.util.List.of(a,b), 2, TestStrategySelection.defaults(), "initial",
                (target, guide, strategies, cancelled) -> {
                    calls.computeIfAbsent(target.id(), id -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                    if (target.id().equals("b")) release.acquire();
                    var result = compiled(guide); result.setGenerationGuidance(guide); return result;
                }, snapshot -> {})) {
            batch.start();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (batch.snapshot().completedCount() != 1 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(1, batch.snapshot().completedCount());
            batch.retry("retry only a", TestStrategySelection.defaults(), java.util.Set.of("a"));
            try { batch.retry("", TestStrategySelection.defaults(), java.util.Set.of("b")); fail(); }
            catch (IllegalArgumentException expected) { }
            while (calls.get("a").get() != 2 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(2, calls.get("a").get()); assertEquals(1, calls.get("b").get());
            release.release();
            while (batch.snapshot().status() != BatchStatus.COMPLETED && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(BatchStatus.COMPLETED, batch.snapshot().status());
            assertEquals("retry only a", batch.result("a").getGenerationGuidance());
            assertEquals("initial", batch.result("b").getGenerationGuidance());
        } finally { release.release(); }
    }

    public void testDefaultRunsWholeBatchDespiteFailuresThenReviewsAndRerunsSelectedTargets() throws Exception {
        var calls = new ConcurrentHashMap<String, AtomicInteger>();
        var observedStates = new CopyOnWriteArrayList<BatchStatus>();
        var retriedIds = java.util.stream.IntStream.range(0, 13).mapToObj(i -> "job-" + i)
                .collect(java.util.stream.Collectors.toSet());
        try (var session = new BatchSession(targets(25), 3, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            int attempt = calls.computeIfAbsent(target.id(), ignored -> new AtomicInteger()).incrementAndGet();
            if (attempt == 1 && Set.of("job-1", "job-12").contains(target.id()))
                throw new IllegalStateException("review after the whole batch");
            return compiled(guidance);
        }, snapshot -> observedStates.add(snapshot.status()))) {
            session.start();
            var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(25, done.completedCount()); assertEquals(0, done.queuedCount()); assertEquals(0, done.activeCount());
            assertEquals(25, calls.size()); assertTrue(calls.values().stream().allMatch(count -> count.get() == 1));
            assertEquals(BatchItemStatus.FAILED, item(done, "job-1").status());
            assertEquals(BatchItemStatus.FAILED, item(done, "job-12").status());
            assertEquals(23, done.items().stream().filter(i -> i.status() == BatchItemStatus.COMPILED).count());
            assertFalse("A failure or the tenth completion must not request human input", observedStates.contains(BatchStatus.AWAITING_REVIEW));

            session.resume("human guidance after completion", DEFAULTS, retriedIds);
            var retried = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(2, retried.wave()); assertEquals(0, retried.queuedCount()); assertEquals(25, retried.completedCount());
            assertTrue(retried.items().stream().allMatch(i -> i.status() == BatchItemStatus.COMPILED));
            for (var target : retried.items()) {
                boolean selected = retriedIds.contains(target.target().id());
                assertEquals(selected ? 2 : 1, target.attempt());
                assertEquals(selected ? "human guidance after completion" : "", target.guidance());
                assertEquals(selected ? "// human guidance after completion" : "// ",
                        session.result(target.target().id()).getGeneratedTestFile().getContent());
            }
            assertFalse("Thirteen requested retries must run without an intermediate review", observedStates.contains(BatchStatus.AWAITING_REVIEW));
        }
    }

    public void testDefaultRunCanBeManuallyPausedThenFinishesAllRemainingTargets() throws Exception {
        var gate = new Semaphore(0); var firstTwoStarted = new CountDownLatch(2); var calls = new AtomicInteger();
        try (var session = new BatchSession(targets(15), 2, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            calls.incrementAndGet(); firstTwoStarted.countDown(); gate.acquire(); return compiled(guidance);
        }, snapshot -> {})) {
            session.start(); assertTrue(firstTwoStarted.await(5, TimeUnit.SECONDS)); session.pause();
            assertEquals(BatchStatus.PAUSING, session.snapshot().status()); assertEquals(2, calls.get());
            gate.release(2); var paused = await(session, s -> s.status() == BatchStatus.AWAITING_REVIEW);
            assertEquals(13, paused.queuedCount()); assertEquals(0, paused.activeCount()); assertEquals(2, calls.get());
            session.resume("continue remaining batch", DEFAULTS, Set.of()); gate.release(13);
            var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(15, calls.get()); assertEquals(15, done.completedCount()); assertEquals(0, done.queuedCount());
            assertEquals("", item(done, "job-0").guidance());
            assertEquals("continue remaining batch", item(done, "job-14").guidance());
        }
    }

    public void testParallelBoundAndWaveCheckpointRequireExplicitResume() throws Exception {
        var permits = new Semaphore(0); var started = new CountDownLatch(2);
        var active = new AtomicInteger(); var peak = new AtomicInteger(); var calls = new AtomicInteger();
        try (var session = new BatchSession(targets(5), 2, 3, DEFAULTS, "first", (target, guidance, strategies, cancelled) -> {
            int count = active.incrementAndGet(); peak.accumulateAndGet(count, Math::max); calls.incrementAndGet(); started.countDown();
            try { permits.acquire(); return compiled(guidance); } finally { active.decrementAndGet(); }
        }, snapshot -> {})) {
            session.start(); assertTrue(started.await(5, TimeUnit.SECONDS)); assertEquals(2, calls.get());
            try { session.start(); fail("duplicate start"); } catch (IllegalStateException expected) { }
            permits.release(3); var checkpoint = await(session, s -> s.status() == BatchStatus.AWAITING_REVIEW);
            assertEquals(3, calls.get()); assertEquals(2, peak.get()); assertEquals(2, checkpoint.queuedCount());
            assertEquals(3, checkpoint.completedCount()); assertEquals(0, checkpoint.activeCount());
            session.resume("second", DEFAULTS, Set.of()); permits.release(2);
            var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(5, calls.get()); assertEquals(2, done.wave());
            assertTrue(done.items().stream().allMatch(item -> item.status() == BatchItemStatus.COMPILED));
            assertTrue(done.items().stream().allMatch(item -> item.junitStatus() == ClassJUnitStatus.NOT_RUN));
        }
    }

    public void testManualPauseDrainsCurrentTasksThenAppliesGuidanceOnlyToPendingAndRetried() throws Exception {
        var gate = new Semaphore(0); var started = new CountDownLatch(2); var calls = new CopyOnWriteArrayList<String>();
        var selected = new TestStrategySelection(Set.of(TestStrategy.BRANCH_COVERAGE));
        try (var session = new BatchSession(targets(4), 2, 10, DEFAULTS, "old", (target, guidance, strategies, cancelled) -> {
            calls.add(target.id() + ":" + guidance); started.countDown(); gate.acquire(); return compiled(guidance);
        }, snapshot -> {})) {
            session.start(); assertTrue(started.await(5, TimeUnit.SECONDS)); session.pause();
            assertEquals(BatchStatus.PAUSING, session.snapshot().status()); assertEquals(2, calls.size());
            try { session.resume("too early", selected, Set.of()); fail("resume in-flight"); } catch (IllegalStateException expected) { }
            gate.release(2); await(session, s -> s.status() == BatchStatus.AWAITING_REVIEW);
            var frozen = session.snapshot(); session.resume("new", selected, Set.of("job-0")); gate.release(3);
            var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(5, calls.size()); assertEquals("old", item(frozen, "job-0").guidance());
            assertEquals("old", item(done, "job-1").guidance()); assertEquals(1, item(done, "job-1").attempt());
            assertEquals("new", item(done, "job-0").guidance()); assertEquals(2, item(done, "job-0").attempt());
            assertEquals(selected, item(done, "job-2").strategies());
            assertEquals(List.of("old", "new"), item(done, "job-0").attempts().stream().map(BatchAttemptSnapshot::guidance).toList());
            assertEquals("// old", session.result("job-1").getGeneratedTestFile().getContent());
            assertEquals("// new", session.result("job-0").getGeneratedTestFile().getContent());
        }
    }

    public void testDeadlinePausesDispatchWhileCurrentJobDrainsAndRequiresHumanResume() throws Exception {
        var gate = new Semaphore(0); var began = new CountDownLatch(1); var calls = new AtomicInteger();
        try (var session = new BatchSession(targets(2), 1, 10, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            calls.incrementAndGet(); began.countDown(); gate.acquire(); return compiled("");
        }, snapshot -> {}, Duration.ofMillis(30))) {
            session.start(); assertTrue(began.await(5, TimeUnit.SECONDS));
            var pausing = await(session, s -> s.status() == BatchStatus.PAUSING);
            assertTrue(pausing.pauseReason().contains("时间")); assertEquals(1, calls.get());
            gate.release(); await(session, s -> s.status() == BatchStatus.AWAITING_REVIEW);
            assertEquals(1, calls.get()); session.resume("reviewed", DEFAULTS, Set.of()); gate.release();
            await(session, s -> s.status() == BatchStatus.COMPLETED); assertEquals(2, calls.get());
        }
    }

    public void testCancellationAndLateUncooperativeResultCannotReviveOrStartQueuedJobs() throws Exception {
        var began = new CountDownLatch(1); var release = new CountDownLatch(1); var observed = new CountDownLatch(1); var calls = new AtomicInteger();
        try (var session = new BatchSession(targets(3), 1, 10, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            calls.incrementAndGet(); began.countDown();
            while (release.getCount() > 0) {
                try { release.await(); } catch (InterruptedException ignored) { if (cancelled.getAsBoolean()) observed.countDown(); }
            }
            return compiled("late");
        }, snapshot -> {})) {
            session.start(); assertTrue(began.await(5, TimeUnit.SECONDS)); session.cancel();
            assertTrue(observed.await(5, TimeUnit.SECONDS)); assertEquals(BatchStatus.CANCELLED, session.snapshot().status());
            assertEquals(1, calls.get()); release.countDown();
            var drained = await(session, s -> s.activeCount() == 0);
            assertEquals(BatchStatus.CANCELLED, drained.status()); assertNull(session.result("job-0"));
            assertTrue(drained.items().stream().allMatch(item -> item.status() == BatchItemStatus.CANCELLED));
            try { session.resume("", DEFAULTS, Set.of("job-0")); fail("cancelled batch cannot revive"); } catch (IllegalStateException expected) { }
        } finally { release.countDown(); }
    }

    public void testSourceInvalidationRejectsLateCandidateAndAllowsOtherJobsToFinish() throws Exception {
        var began = new CountDownLatch(1); var gate = new Semaphore(0);
        try (var session = new BatchSession(targets(2), 1, 10, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            if (target.id().equals("job-0")) {
                began.countDown(); try { gate.acquire(); } catch (InterruptedException ignored) { }
            }
            return compiled("late");
        }, snapshot -> {})) {
            session.start(); assertTrue(began.await(5, TimeUnit.SECONDS)); session.markStale("job-0", "document changed");
            var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(BatchItemStatus.STALE, item(done, "job-0").status());
            assertEquals(ValidationStatus.STALE, item(done, "job-0").validationStatus()); assertNull(session.result("job-0"));
            assertEquals(BatchItemStatus.COMPILED, item(done, "job-1").status());
        } finally { gate.release(); }
    }

    public void testEditedFileInvalidatesItsWholeQueueAndCannotBeRetriedAtCheckpoint() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var started = new CountDownLatch(1);
        try (var session = new BatchSession(targets(3), 1, DEFAULTS, "", (target, guide, strategies, cancelled) -> {
            calls.add(target.id());
            if (target.id().equals("job-0")) {
                started.countDown();
                new CountDownLatch(1).await();
            }
            return compiled("available");
        }, snapshot -> {})) {
            session.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            session.markStale(List.of("job-0", "job-1"), "source edited");
            var done = await(session, snapshot -> snapshot.status() == BatchStatus.COMPLETED);
            assertEquals(List.of("job-0", "job-2"), calls);
            assertEquals(BatchItemStatus.STALE, item(done, "job-0").status());
            assertEquals(BatchItemStatus.STALE, item(done, "job-1").status());
            assertEquals(0, item(done, "job-1").attempt());

            session.markStale("job-2", "another edit");
            long revision = session.snapshot().revision();
            try { session.resume("again", DEFAULTS, Set.of("job-2")); fail("stale target was requeued"); }
            catch (IllegalArgumentException expected) { }
            assertEquals(revision, session.snapshot().revision());
            assertEquals("// available", session.result("job-2").getGeneratedTestFile().getContent());
            assertEquals(ValidationStatus.STALE, session.result("job-2").getValidationResult().getStatus());
        }
    }

    public void testPerItemFailureIsolationAndCompilationEvidenceClassification() throws Exception {
        try (var session = new BatchSession(targets(8), 4, 10, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            return switch (target.id()) {
                case "job-0" -> throw new IllegalStateException("one item failed");
                case "job-1" -> null;
                case "job-2" -> { var result = compiled("failed"); result.getValidationResult().setStatus(ValidationStatus.FAILED); yield result; }
                case "job-3" -> { var result = compiled("wrong hash"); result.getValidationResult().setCodeHash("different"); yield result; }
                case "job-4" -> throw new BatchStaleSourceException("source changed");
                case "job-6" -> { var result = new GenerationResult(); result.setValidationResult(ValidationResult.status(ValidationStatus.ENVIRONMENT_ERROR)); yield result; }
                case "job-7" -> throw new AssertionError("specific worker failure");
                default -> compiled("valid");
            };
        }, snapshot -> { throw new IllegalStateException("listener failed"); })) {
            session.start(); var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(BatchItemStatus.FAILED, item(done, "job-0").status());
            assertEquals(BatchItemStatus.FAILED, item(done, "job-1").status());
            assertEquals(BatchItemStatus.NEEDS_REVIEW, item(done, "job-2").status()); assertTrue(item(done, "job-2").hasResult());
            assertEquals(BatchItemStatus.NEEDS_REVIEW, item(done, "job-3").status());
            assertEquals(BatchItemStatus.STALE, item(done, "job-4").status());
            assertEquals(BatchItemStatus.COMPILED, item(done, "job-5").status());
            assertEquals(BatchItemStatus.FAILED, item(done, "job-6").status());
            assertEquals(ValidationStatus.ENVIRONMENT_ERROR, item(done, "job-6").validationStatus());
            assertEquals(BatchItemStatus.FAILED, item(done, "job-7").status());
            assertEquals("specific worker failure", item(done, "job-7").message());
            var previousRevision = done.revision();
            session.resume("retry", DEFAULTS, Set.of("job-5"));
            var retried = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertTrue(retried.revision() > previousRevision); assertEquals(2, item(retried, "job-5").attempt());
            assertEquals(1, item(retried, "job-0").attempt());
        }
    }

    public void testResultAssessmentFailureCannotStrandQueuedJobsAndCanBeRetried() throws Exception {
        var calls = new AtomicInteger();
        try (var session = new BatchSession(targets(2), 1, DEFAULTS, "first", (target, guidance, strategies, cancelled) -> {
            calls.incrementAndGet();
            var result = compiled(guidance);
            // This model setter accepts null. Copying succeeds, but evidence assessment cannot
            // consume the malformed report; that failure must remain local to this attempt.
            if (target.id().equals("job-0") && guidance.equals("first")) result.setWarnings(null);
            return result;
        }, snapshot -> {})) {
            session.start();
            var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(2, calls.get()); assertEquals(0, done.activeCount()); assertEquals(0, done.queuedCount());
            assertEquals(BatchItemStatus.FAILED, item(done, "job-0").status());
            assertEquals(BatchTaskPhase.FINISHED, item(done, "job-0").phase());
            assertEquals(ValidationStatus.NOT_RUN, item(done, "job-0").validationStatus());
            assertFalse(item(done, "job-0").hasResult()); assertNull(session.result("job-0"));
            assertEquals(BatchItemStatus.COMPILED, item(done, "job-1").status());
            assertEquals(1, item(done, "job-0").attempts().size());
            assertEquals(BatchItemStatus.FAILED, item(done, "job-0").attempts().get(0).status());

            session.resume("retry", DEFAULTS, Set.of("job-0"));
            var retried = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(3, calls.get());
            assertEquals(BatchItemStatus.COMPILED, item(retried, "job-0").status());
            assertEquals(2, item(retried, "job-0").attempts().size());
            assertEquals(BatchItemStatus.FAILED, item(retried, "job-0").attempts().get(0).status());
            assertEquals(BatchItemStatus.COMPILED, item(retried, "job-0").attempts().get(1).status());
            assertEquals(1, item(retried, "job-1").attempt());
        }
    }

    public void testCompleteWorkflowsBelowTargetAndFailuresAllFinishWithoutHumanBlocking() throws Exception {
        var observed = new CopyOnWriteArrayList<BatchStatus>();
        try (var session = new BatchSession(targets(6), 3, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            return switch (target.id()) {
                case "job-0" -> BatchExecutionEvidenceTest.complete(CoverageStatus.PASSED);
                case "job-1" -> {
                    var result = BatchExecutionEvidenceTest.complete(CoverageStatus.BELOW_THRESHOLD);
                    result.getCoverageReport().getGenerated().setLine(new CoverageMetric(7, 3)); yield result;
                }
                case "job-2" -> compiled("only compiled");
                case "job-3" -> {
                    var result = BatchExecutionEvidenceTest.complete(CoverageStatus.ENVIRONMENT_ERROR);
                    result.getRuntimeValidationReport().setStatus(ClassJUnitStatus.ENVIRONMENT_ERROR); yield result;
                }
                case "job-4" -> BatchExecutionEvidenceTest.complete(CoverageStatus.NEEDS_REVIEW);
                default -> {
                    var result = BatchExecutionEvidenceTest.complete(CoverageStatus.PASSED);
                    result.getRuntimeValidationReport().setCodeHash("stale"); yield result;
                }
            };
        }, snapshot -> observed.add(snapshot.status()))) {
            session.start(); var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(BatchItemStatus.VERIFIED, item(done, "job-0").status());
            assertEquals(BatchItemStatus.BELOW_TARGET, item(done, "job-1").status());
            assertEquals(BatchItemStatus.COMPILED, item(done, "job-2").status());
            for (String id : List.of("job-3", "job-4", "job-5")) assertEquals(BatchItemStatus.NEEDS_REVIEW, item(done, id).status());
            assertEquals(6, done.completedCount()); assertFalse(observed.contains(BatchStatus.AWAITING_REVIEW));
            assertEquals(BatchTaskPhase.FINISHED, item(done, "job-0").phase());
            assertEquals(CoverageStatus.PASSED, item(done, "job-0").coverageStatus());
        }
    }

    public void testProgressCannotReplaceFinalEvidenceOrPolluteAnotherAttempt() throws Exception {
        var callbacks = new CopyOnWriteArrayList<Consumer<BatchTaskProgress>>(); var gates = new Semaphore(0);
        var calls = new AtomicInteger();
        BatchProcessor worker = new BatchProcessor() {
            @Override public GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies, BooleanSupplier cancelled) {
                throw new AssertionError("The queue must call the progress overload");
            }
            @Override public GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies,
                    BooleanSupplier cancelled, Consumer<BatchTaskProgress> progress) throws Exception {
                int attempt = calls.incrementAndGet(); callbacks.add(progress);
                progress.accept(BatchTaskProgress.stage(BatchTaskPhase.EXECUTING, "running actual tests"));
                gates.acquire();
                return attempt == 1 ? compiled("not executed") : BatchExecutionEvidenceTest.complete(CoverageStatus.PASSED);
            }
        };
        try (var session = new BatchSession(targets(1), 1, DEFAULTS, "", worker, snapshot -> {})) {
            session.start(); await(session, s -> !callbacks.isEmpty() && item(s, "job-0").phase() == BatchTaskPhase.EXECUTING);
            var old = callbacks.get(0);
            old.accept(new BatchTaskProgress(BatchTaskPhase.MEASURING, CoverageStatus.PASSED, 1d, 1d, 20, 30, "optimistic progress"));
            assertEquals(Double.valueOf(1d), item(session.snapshot(), "job-0").lineCoverage());
            gates.release(); var first = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(BatchItemStatus.COMPILED, item(first, "job-0").status()); assertNull(item(first, "job-0").lineCoverage());
            assertEquals(CoverageStatus.NOT_RUN, item(first, "job-0").coverageStatus()); assertEquals(0, item(first, "job-0").repairRounds());
            long revision = first.revision(); old.accept(BatchTaskProgress.stage(BatchTaskPhase.REPAIRING, "late callback"));
            assertEquals(revision, session.snapshot().revision());
            session.resume("retry", DEFAULTS, Set.of("job-0"));
            await(session, s -> callbacks.size() == 2 && item(s, "job-0").phase() == BatchTaskPhase.EXECUTING);
            old.accept(new BatchTaskProgress(BatchTaskPhase.REPAIRING, CoverageStatus.PASSED, 1d, 1d, 99, 99, "wrong attempt"));
            assertEquals(BatchTaskPhase.EXECUTING, item(session.snapshot(), "job-0").phase()); assertEquals(0, item(session.snapshot(), "job-0").repairRounds());
            gates.release(); var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            assertEquals(BatchItemStatus.VERIFIED, item(done, "job-0").status()); assertEquals(0, item(done, "job-0").repairRounds());
            assertEquals(2, item(done, "job-0").attempts().size());
            assertEquals(CoverageStatus.NOT_RUN, item(done, "job-0").attempts().get(0).coverageStatus());
            assertEquals(CoverageStatus.PASSED, item(done, "job-0").attempts().get(1).coverageStatus());
        } finally { gates.release(2); }
    }

    public void testLateProgressAfterCancellationOrSourceInvalidationIsIgnored() throws Exception {
        for (boolean cancel : List.of(true, false)) {
            var callback = new AtomicReference<Consumer<BatchTaskProgress>>();
            var release = new CountDownLatch(1);
            BatchProcessor worker = new BatchProcessor() {
                @Override public GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies, BooleanSupplier cancelled) {
                    throw new AssertionError("progress overload");
                }
                @Override public GenerationResult process(BatchTarget target, String guidance, TestStrategySelection strategies,
                        BooleanSupplier cancelled, Consumer<BatchTaskProgress> progress) {
                    callback.set(progress);
                    while (release.getCount() > 0) try { release.await(); } catch (InterruptedException ignored) { }
                    return BatchExecutionEvidenceTest.complete(CoverageStatus.PASSED);
                }
            };
            try (var session = new BatchSession(targets(1), 1, DEFAULTS, "", worker, snapshot -> {})) {
                session.start(); await(session, s -> callback.get() != null);
                if (cancel) session.cancel(); else session.markStale("job-0", "changed");
                var frozen = session.snapshot();
                callback.get().accept(new BatchTaskProgress(BatchTaskPhase.FINISHED, CoverageStatus.PASSED, 1d, 1d, 3, 4, "cannot revive"));
                assertEquals(frozen.revision(), session.snapshot().revision());
                assertNull(item(session.snapshot(), "job-0").lineCoverage());
                assertEquals(cancel ? CoverageStatus.CANCELLED : CoverageStatus.STALE, item(session.snapshot(), "job-0").coverageStatus());
                release.countDown(); await(session, s -> s.activeCount() == 0);
                assertEquals(cancel ? BatchItemStatus.CANCELLED : BatchItemStatus.STALE, item(session.snapshot(), "job-0").status());
            } finally { release.countDown(); }
        }
    }

    public void testCloseInterruptsOwnedWorkerAndLateCompletionCannotChangeClosedState() throws Exception {
        var began = new CountDownLatch(1); var interrupted = new CountDownLatch(1);
        var session = new BatchSession(targets(2), 1, 10, DEFAULTS, "", (target, guidance, strategies, cancelled) -> {
            began.countDown();
            try { new CountDownLatch(1).await(); } catch (InterruptedException expected) {
                if (cancelled.getAsBoolean()) interrupted.countDown(); throw expected;
            }
            return compiled("");
        }, snapshot -> {});
        try {
            session.start(); assertTrue(began.await(5, TimeUnit.SECONDS)); session.close();
            assertTrue(interrupted.await(5, TimeUnit.SECONDS)); assertEquals(BatchStatus.CLOSED, session.snapshot().status());
            assertEquals(0, session.snapshot().activeCount()); assertNull(session.result("job-0"));
        } finally { session.close(); }
    }

    public void testInvalidRetryIsAtomicAndImmutableSnapshotsRejectMutation() throws Exception {
        try (var session = new BatchSession(targets(1), 1, 1, DEFAULTS, "old", (target, guidance, strategies, cancelled) -> compiled(guidance), snapshot -> {})) {
            session.start(); var done = await(session, s -> s.status() == BatchStatus.COMPLETED);
            try { session.resume("new", DEFAULTS, Set.of("job-0", "unknown")); fail("unknown id"); } catch (IllegalArgumentException expected) { }
            assertEquals(BatchStatus.COMPLETED, session.snapshot().status()); assertEquals("old", session.snapshot().guidance());
            assertEquals(1, item(session.snapshot(), "job-0").attempt());
            try { done.items().clear(); fail("mutable snapshot"); } catch (UnsupportedOperationException expected) { }
            try { done.items().get(0).attempts().clear(); fail("mutable history"); } catch (UnsupportedOperationException expected) { }
        }
    }

    static GenerationResult compiled(String label) {
        var result = new GenerationResult(); var file = new GeneratedTestFile(); file.setContent("// " + label);
        file.setClassName("FixtureTest"); file.setFileName("FixtureTest.java"); result.setGeneratedTestFile(file);
        var validation = ValidationResult.status(ValidationStatus.PASSED); validation.setCodeHash(CodeFingerprint.sha256(file.getContent()));
        result.setValidationResult(validation); return result;
    }
    private static List<BatchTarget> targets(int count) {
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> new BatchTarget("job-" + i, "/src/C.java", "C#f" + i + "()", "source", "f" + i)).toList();
    }
    private static BatchItemSnapshot item(BatchSnapshot snapshot, String id) { return snapshot.items().stream().filter(item -> item.target().id().equals(id)).findFirst().orElseThrow(); }
    private static BatchSnapshot await(BatchSession session, Predicate<BatchSnapshot> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8); BatchSnapshot snapshot;
        while (!condition.test(snapshot = session.snapshot())) {
            if (System.nanoTime() >= deadline) fail("Timed out: " + snapshot);
            Thread.sleep(5);
        }
        return snapshot;
    }
}
