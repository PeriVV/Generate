package com.casc.unittestagent.service.batch;

import com.casc.unittestagent.batch.*;
import com.casc.unittestagent.coverage.*;
import com.casc.unittestagent.evaluation.EvalLlmTelemetry;
import com.casc.unittestagent.evaluation.EvalSecretRedactor;
import com.casc.unittestagent.llm.DefaultLlmClientFactory;
import com.casc.unittestagent.llm.LlmConfig;
import com.casc.unittestagent.model.GenerationResult;
import com.casc.unittestagent.model.GeneratedTestFile;
import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.model.TestStrategy;
import com.casc.unittestagent.model.TestStrategySelection;
import com.casc.unittestagent.parser.ProjectSymbolSnapshotBuilder;
import com.casc.unittestagent.service.UnitTestGenerationService;
import com.casc.unittestagent.service.TestExecutionServices;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.validation.ProjectCompileVerifier;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.compiler.CompilerConfiguration;
import com.intellij.compiler.CompilerConfigurationImpl;
import org.jetbrains.jps.model.java.impl.compiler.ProcessorConfigProfileImpl;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.roots.DependencyScope;
import com.intellij.openapi.roots.LibraryOrderEntry;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.projectRoots.JavaSdk;
import com.intellij.openapi.projectRoots.Sdk;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.pom.java.LanguageLevel;
import com.intellij.psi.JavaPsiFacade;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiFile;
import com.intellij.openapi.project.Project;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.testFramework.IdeaTestUtil;
import com.intellij.testFramework.LightProjectDescriptor;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.util.PathUtil;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Explicitly paid, opt-in evaluation of the production unattended batch processor.
 * All generated artifacts stay in temporary compiler sandboxes or this runner's report directory.
 * A manifest with preflightOnly=true resolves the same real project without any model request.
 */
public class BatchRealProjectEvaluationTest extends LightJavaCodeInsightFixtureTestCase {
    private static final LightProjectDescriptor REAL_JDK = new LightProjectDescriptor() {
        @Override public Sdk getSdk() {
            return JavaSdk.getInstance().createJdk("RealBatchFixtureJdk", System.getProperty("java.home"), false);
        }
    };
    private final List<String> externalContentUrls = new ArrayList<>();
    private final Map<String, EvalLlmTelemetry> telemetry = new ConcurrentHashMap<>();
    private final Map<String, ReplayInput> replayInputs = new ConcurrentHashMap<>();
    private final ThreadLocal<EvalLlmTelemetry> currentTelemetry = new ThreadLocal<>();
    private final ThreadLocal<String> currentTarget = new ThreadLocal<>();
    private final Map<String, AtomicInteger> executionSequences = new ConcurrentHashMap<>();
    private final Queue<String> evidenceFailures = new ConcurrentLinkedQueue<>();
    private final ExecutorService archiveWriter = Executors.newSingleThreadExecutor();
    private final List<Future<?>> archiveWrites = new CopyOnWriteArrayList<>();
    private BatchSession session;
    private Sdk originalModuleSdk;
    private Sdk evaluatedProjectSdk;
    private Path runDirectory;
    private EvalSecretRedactor redactor;
    private int lastCompleted = -1;
    private long lastArchivedRevision = -1;
    private boolean requireFreshGeneration;

    @Override protected LightProjectDescriptor getProjectDescriptor() { return REAL_JDK; }

    public void testRealProjectUnattendedBatch() throws Exception {
        assertTrue("Use the explicit batchRealProjectEval task; this test may make paid model requests.",
                Boolean.getBoolean("unitmind.realBatch.enabled"));
        JSONObject manifest = readJson(requiredProperty("unitmind.realBatch.manifest"));
        requireFreshGeneration = manifest.optBoolean("requireFreshGeneration", false);
        boolean preflight = manifest.optBoolean("preflightOnly", false);
        LlmConfig llm = loadLlmConfig(preflight);
        redactor = new EvalSecretRedactor(llm.getApiKey());
        Path projectRoot = Path.of(manifest.getString("projectRoot")).toRealPath();
        if (requireFreshGeneration) {
            if (!manifest.optJSONArray("testSourceRoots").isEmpty())
                throw new IllegalArgumentException("Cold generation cannot attach existing test source roots.");
            for (Object target : manifest.getJSONArray("targets"))
                if (!((JSONObject) target).optString("replayCandidatePath", "").isBlank())
                    throw new IllegalArgumentException("Cold generation cannot replay historical candidates.");
            try (var files = Files.walk(projectRoot)) {
                if (files.anyMatch(path -> path.toString().replace('\\', '/').contains("/src/test/")
                        || path.toString().replace('\\', '/').contains("/target/test-classes/")))
                    throw new IllegalArgumentException("Cold workspace still contains existing test inputs or outputs.");
            }
        }
        Path reportRoot = Path.of(requiredProperty("unitmind.realBatch.reports")).toAbsolutePath().normalize();
        if (reportRoot.startsWith(projectRoot)) throw new IllegalArgumentException("Reports must be outside the evaluated project.");
        runDirectory = Files.createDirectories(reportRoot.resolve(Instant.now().toString().replace(':', '-')
                + "-" + UUID.randomUUID().toString().substring(0, 8)));
        long started = System.nanoTime();
        JSONObject metadata = new JSONObject().put("schemaVersion", 1).put("startedAt", Instant.now().toString())
                .put("mode", preflight ? "PREFLIGHT_ONLY" : requestedInputMode(manifest))
                .put("projectRoot", projectRoot.toString()).put("manifest", manifest)
                .put("model", Objects.requireNonNullElse(llm.getModel(), ""))
                .put("apiHost", apiHost(llm.getApiUrl())).put("modelSettings", safeModelSettings(llm))
                .put("fixturePlatform", "IntelliJ IDEA 2022.2.5")
                .put("fixtureJavaVersion", Runtime.version().toString())
                .put("fixtureJavaHome", System.getProperty("java.home"))
                .put("requestedFixtureJavaHome", System.getProperty("unitmind.realBatch.requestedJavaHome", ""))
                .put("rawEvidenceNotes", "Execution directories preserve the artifact tree after each execution and may include earlier runs from that same artifact. Match identity hashes and final batch evidence; do not sum XML files across execution directories.")
                .put("limitations", "Only selected methods are evaluated. Target source and generated tests are compiled in temporary sandboxes with the configured source/target level; existing project dependencies are reused. This does not establish support for newer Java syntax in the fixture IDE. No project test file is written.");
        writeJson(runDirectory.resolve("evaluation.json"), metadata);
        Throwable infrastructureFailure = null;
        Map<Path, String> originalSources = new LinkedHashMap<>();
        try {
            verifyRequestedFixtureRuntime();
            // Build metadata beside source roots belongs to this explicitly selected project too.
            com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(), projectRoot.toString());
            JSONArray requestedTargets = manifest.getJSONArray("targets");
            for (int i = 0; i < requestedTargets.length(); i++) {
                Path path = resolve(projectRoot, requestedTargets.getJSONObject(i).getString("path"));
                if (!path.startsWith(projectRoot)) throw new IllegalArgumentException("Target is outside the evaluated project.");
                originalSources.put(path, CodeFingerprint.sha256(Files.readString(path, StandardCharsets.UTF_8)));
            }
            attachProject(manifest, projectRoot, metadata);
            List<BatchTarget> targets = selectTargets(manifest, projectRoot, preflight, metadata);
            prepareReplayInputs(manifest, projectRoot, targets, metadata);
            metadata.put("targets", preflightTargets(targets));
            writeJson(runDirectory.resolve("evaluation.json"), metadata);
            if (preflight) {
                metadata.put("outcome", metadata.getJSONArray("blockedTargets").isEmpty()
                        ? "PREFLIGHT_PASSED" : "PREFLIGHT_WITH_BLOCKERS").put("modelRequests", 0);
            } else {
            CoverageConfig coverage = coverageConfig(manifest.optJSONObject("coverage"));
            BatchGenerationProcessor actual = new BatchGenerationProcessor(getProject(), llm, coverage,
                    this::generationService);
            boolean automaticCoverage = manifest.optBoolean("automaticCoverage", false);
            actual.withMeasurement(manifest.optBoolean("measureCoverage",true));
            if (automaticCoverage) actual.withAutomaticCoverage();
            metadata.put("automaticCoverage", automaticCoverage).put("measureCoverage",manifest.optBoolean("measureCoverage",true));
            BatchProcessor monitored = new BatchProcessor() {
                @Override public GenerationResult process(BatchTarget target, String guidance,
                        TestStrategySelection strategies, BooleanSupplier cancelled) throws Exception {
                    return process(target, guidance, strategies, cancelled, ignored -> {});
                }
                @Override public GenerationResult process(BatchTarget target, String guidance,
                        TestStrategySelection strategies, BooleanSupplier cancelled,
                        Consumer<BatchTaskProgress> progress) throws Exception {
                    EvalLlmTelemetry calls = new EvalLlmTelemetry(auditedClientFactory());
                    telemetry.put(target.id(), calls);
                    currentTelemetry.set(calls);
                    currentTarget.set(target.id());
                    try {
                        return actual.process(target, guidance, strategies, cancelled, event -> {
                            recordProgress(target, event);
                            progress.accept(event);
                        });
                    } finally {
                        currentTelemetry.remove();
                        currentTarget.remove();
                        saveTelemetry(target.id(), calls);
                    }
                }
            };
            session = new BatchSession(targets, manifest.optInt("concurrency", 2), strategies(manifest),
                    manifest.optString("guidance", ""), monitored, this::checkpoint);
            checkpoint(session.snapshot());
            session.start();
            PlatformTestUtil.waitWithEventsDispatching(() -> "Real batch deadline reached; inspect archived partial results.",
                    () -> session.snapshot().status() == BatchStatus.COMPLETED,
                    manifest.optInt("timeoutSeconds", 3600));
            checkpoint(session.snapshot());
            metadata.put("outcome", "BATCH_COMPLETED").put("sessionId", session.snapshot().id());
            }
        } catch (Throwable failure) {
            infrastructureFailure = failure;
            metadata.put("outcome", "INFRASTRUCTURE_FAILURE").put("failure", redactor.safe(failure.toString()));
            if (session != null) { session.cancel(); checkpoint(session.snapshot()); }
        } finally {
            JSONArray sourceChecks = new JSONArray();
            for (var entry : originalSources.entrySet()) {
                boolean unchanged = Files.isRegularFile(entry.getKey()) && entry.getValue().equals(
                        CodeFingerprint.sha256(Files.readString(entry.getKey(), StandardCharsets.UTF_8)));
                sourceChecks.put(new JSONObject().put("path", entry.getKey().toString()).put("sha256Before", entry.getValue())
                        .put("unchanged", unchanged));
                if (!unchanged && infrastructureFailure == null) infrastructureFailure = new AssertionError("Evaluated source changed during the run.");
            }
            metadata.put("sourceChecks", sourceChecks).put("finishedAt", Instant.now().toString())
                    .put("wallTimeMillis", (System.nanoTime() - started) / 1_000_000L)
                    .put("modelRequests", telemetry.values().stream().mapToInt(EvalLlmTelemetry::getRequests).sum())
                    .put("modelErrors", telemetry.values().stream().mapToInt(EvalLlmTelemetry::getErrors).sum());
            for (Future<?> write : archiveWrites) {
                try { write.get(60, TimeUnit.SECONDS); }
                catch (Exception failure) { if (infrastructureFailure == null) infrastructureFailure = failure; }
            }
            if (!evidenceFailures.isEmpty()) {
                metadata.put("evidenceArchiveErrors", new JSONArray(evidenceFailures));
                if (infrastructureFailure == null) infrastructureFailure = new AssertionError("Raw execution evidence could not be fully archived.");
            }
            List<String> sanitized = sanitizeCredentialLeaks(llm.getApiKey());
            if (!sanitized.isEmpty()) {
                metadata.put("credentialSanitization", new JSONObject().put("artifacts", sanitized).put("evidenceValid", false));
                if (infrastructureFailure == null) infrastructureFailure = new AssertionError("Credential sanitization changed evidence; affected evidence is invalid.");
            }
            if (infrastructureFailure != null) metadata.put("outcome", "INFRASTRUCTURE_FAILURE")
                    .put("infrastructureFailure", redactor.safe(infrastructureFailure.toString()));
            writeJson(runDirectory.resolve("evaluation.json"), metadata);
        }
        if (infrastructureFailure != null) throw new AssertionError(redactor.safe(infrastructureFailure.toString()));
        // Quality failures and coverage below target are retained as measured batch outcomes, never hidden by test filtering.
        System.out.println((preflight ? "REAL_BATCH_PREFLIGHT_PASSED" : "REAL_BATCH_COMPLETED")
                + " requests=" + metadata.getInt("modelRequests") + " report=" + runDirectory);
    }

    private UnitTestGenerationService generationService(BooleanSupplier cancelled) {
        var symbols = new ProjectSymbolSnapshotBuilder();
        var verifier = new ProjectCompileVerifier();
        var calls = Objects.requireNonNull(currentTelemetry.get());
        var execution = new TestExecutionServices(new ProjectTestEnvironmentResolver(), new TestSandboxCompiler(), evidenceExecutor());
        ReplayInput input = replayInputs.get(currentTarget.get());
        if (input == null) return new UnitTestGenerationService(symbols, verifier, calls, cancelled, execution);
        // Only the input is replayed. Production compilation, repair model, JUnit and JaCoCo are unchanged.
        return new UnitTestGenerationService(symbols, verifier, calls, cancelled, execution) {
            @Override public GenerationResult generateArtifacts(Project project, PsiFile source, GenerationResult result) {
                result = planScenarios(result);
                result = planMockStrategy(result);
                var file = new GeneratedTestFile();
                file.setPackageName(input.packageName()); file.setClassName(input.className());
                file.setFileName(input.className() + ".java"); file.setContent(input.code());
                result.setGeneratedTestFile(file);
                // Provenance is a historical real model output, not a new generation request.
                result.setGeneratedByLlm(true); result.setRuleBasedFallback(false);
                result.setLlmMessage("Historical real-model candidate replay; generation requests=0. Repair uses the configured real model.");
                // Normal generation already compiles its output. A replay must establish the
                // same proof before the shared workflow can enter JUnit/repair/coverage.
                result.setValidationResult(new ProjectCompileVerifier().validate(project, source, file, input.code()));
                return result;
            }
        };
    }

    private com.casc.unittestagent.llm.LlmClientFactory auditedClientFactory() {
        var factory = new DefaultLlmClientFactory();
        if (!requireFreshGeneration) return factory;
        return config -> {
            var client = factory.create(config);
            return (com.casc.unittestagent.llm.LlmClient) java.lang.reflect.Proxy.newProxyInstance(
                    com.casc.unittestagent.llm.LlmClient.class.getClassLoader(),
                    new Class<?>[]{com.casc.unittestagent.llm.LlmClient.class}, (proxy, method, args) -> {
                        if (args != null && args.length > 0
                                && args[0] instanceof com.casc.unittestagent.llm.LlmGenerationRequest request)
                            auditColdRequest(method.getName(), request);
                        try { return method.invoke(client, args); }
                        catch (java.lang.reflect.InvocationTargetException wrapped) { throw wrapped.getCause(); }
                    });
        };
    }

    private synchronized void auditColdRequest(String phase, com.casc.unittestagent.llm.LlmGenerationRequest request)
            throws Exception {
        var symbols = request.getSymbolSnapshot();
        int tests = symbols == null ? 0 : symbols.getTestExamples().size();
        int fixtures = symbols == null ? 0 : symbols.getFixtureExamples().size();
        String code = Objects.requireNonNullElse(request.getExistingTestCodeSummary(), "");
        boolean initial = phase.equals("generateUnitTest");
        boolean valid = tests == 0 && fixtures == 0 && (!initial || code.isBlank());
        JSONObject audit = new JSONObject().put("phase", phase).put("targetId", currentTarget.get())
                .put("class", request.getClassName()).put("method", request.getMethodName())
                .put("existingTestExamples", tests).put("fixtureExamples", fixtures)
                .put("initialGeneration", initial).put("existingTestCodeChars", code.length())
                .put("compiledApiMembers", symbols == null ? 0 : symbols.getTypes().stream()
                        .flatMap(t -> java.util.stream.Stream.concat(t.getMethods().stream(), t.getConstructors().stream()))
                        .filter(m -> m.getEvidenceSource().equals("COMPILED_CLASS")).count())
                .put("truncatedApiTypes", symbols == null ? 0 : symbols.getTypes().stream().filter(t -> t.isApiTruncated()).count())
                .put("fixturePreparationFacts", request.getFixturePreparationFacts().size())
                .put("behaviorObservationFacts", request.getBehaviorObservationFacts().size())
                .put("sharedFixtureRepairEvidence", request.getSharedFixtureRepairEvidence().size())
                .put("valid", valid);
        Files.writeString(runDirectory.resolve("cold-request-audit.jsonl"), audit + "\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        if (!valid) throw new IllegalStateException("Cold generation contains existing test context; request refused.");
    }

    private static String requestedInputMode(JSONObject manifest) {
        JSONArray targets = manifest.getJSONArray("targets");
        int replayed = 0;
        for (int i = 0; i < targets.length(); i++)
            if (!targets.getJSONObject(i).optString("replayCandidatePath", "").isBlank()) replayed++;
        return replayed == 0 ? "REAL_MODEL_BATCH" : replayed == targets.length()
                ? "REAL_MODEL_REPAIR_REPLAY" : "REAL_MODEL_MIXED_INPUT_BATCH";
    }

    private void prepareReplayInputs(JSONObject manifest, Path projectRoot, List<BatchTarget> targets,
                                     JSONObject metadata) throws Exception {
        var provenance = new JSONArray();
        JSONArray requested = manifest.getJSONArray("targets");
        for (int i = 0; i < requested.length(); i++) {
            JSONObject item = requested.getJSONObject(i);
            String candidatePath = item.optString("replayCandidatePath", "");
            if (candidatePath.isBlank()) continue;
            BatchTarget target = targets.stream().filter(t -> t.methodSignature().equals(item.getString("methodId")))
                    .findFirst().orElseThrow();
            Path path = Path.of(candidatePath).toRealPath();
            if (path.startsWith(projectRoot)) throw new IllegalArgumentException("Replay candidates must be archived outside the business project.");
            String code = Files.readString(path, StandardCharsets.UTF_8);
            String hash = CodeFingerprint.sha256(code);
            if (!hash.equals(item.getString("replayCodeHash"))
                    || !target.sourceHash().equals(item.getString("replaySourceHash")))
                throw new IllegalArgumentException("Historical candidate or original production source hash changed.");
            var inspected = JavaTestSourceInspector.inspect(code);
            if (!inspected.isParsed() || inspected.getTopLevelTypes().size() != 1)
                throw new IllegalArgumentException("Historical candidate must be one complete Java test class.");
            Path copy = runDirectory.resolve("replay-inputs").resolve(target.id()).resolve("input.java");
            Files.createDirectories(copy.getParent()); Files.writeString(copy, code, StandardCharsets.UTF_8);
            replayInputs.put(target.id(), new ReplayInput(code, inspected.getPackageName(), inspected.getTopLevelTypes().get(0)));
            provenance.put(new JSONObject().put("targetId", target.id()).put("methodId", target.methodSignature())
                    .put("origin", "HISTORICAL_REAL_MODEL_CANDIDATE").put("originalPath", path.toString())
                    .put("codeHash", hash).put("sourceHash", target.sourceHash())
                    .put("inputCopy", runDirectory.relativize(copy).toString()).put("newGenerationRequests", 0));
        }
        metadata.put("replayedCandidates", provenance);
    }

    private record ReplayInput(String code, String packageName, String className) { }

    private void attachProject(JSONObject manifest, Path projectRoot, JSONObject metadata) throws Exception {
        Path javaHome = Path.of(manifest.getString("javaHome")).toRealPath();
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(), javaHome.toString());
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (!Files.isRegularFile(javaHome.resolve(windows ? "bin/javac.exe" : "bin/javac")))
            throw new IllegalArgumentException("A real compiler JDK is required.");
        int release = manifest.getInt("sourceRelease");
        LanguageLevel level = Arrays.stream(LanguageLevel.values()).filter(candidate -> !candidate.isPreview()
                && candidate.toJavaVersion().feature == release).findFirst().orElseThrow(() ->
                new IllegalArgumentException("The fixture IDE cannot represent requested sourceRelease=" + release
                        + "; select an explicitly documented compatible subset or a newer fixture platform."));
        Sdk sdk = JavaSdk.getInstance().createJdk("RealBatchProjectJdk", javaHome.toString(), false);
        originalModuleSdk = com.intellij.openapi.roots.ModuleRootManager.getInstance(getModule()).getSdk();
        evaluatedProjectSdk = sdk;
        ModuleRootModificationUtil.setModuleSdk(getModule(), sdk);
        IdeaTestUtil.setModuleLanguageLevel(getModule(), level, getTestRootDisposable());
        JSONArray roots = manifest.getJSONArray("sourceRoots");
        for (int i = 0; i < roots.length(); i++) {
            Path rootPath = resolve(projectRoot, roots.getString(i));
            if (!rootPath.startsWith(projectRoot) || !Files.isDirectory(rootPath))
                throw new IllegalArgumentException("A source root must be a directory inside the evaluated project.");
            VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
            if (root == null) throw new IllegalArgumentException("Source root is unavailable to the IDE.");
            PsiTestUtil.addSourceContentToRoots(getModule(), root);
            externalContentUrls.add(root.getUrl());
        }
        JSONArray testRoots = manifest.optJSONArray("testSourceRoots");
        if (testRoots != null) for (int i = 0; i < testRoots.length(); i++) {
            Path testPath = resolve(projectRoot, testRoots.getString(i));
            if (!testPath.startsWith(projectRoot) || !Files.isDirectory(testPath))
                throw new IllegalArgumentException("A test source root must be inside the evaluated project.");
            VirtualFile testRoot = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(testPath);
            if (testRoot == null) throw new IllegalArgumentException("Test source root is unavailable.");
            ModuleRootModificationUtil.updateModel(getModule(), model ->
                    model.addContentEntry(testRoot).addSourceFolder(testRoot, true));
            externalContentUrls.add(testRoot.getUrl());
        }
        metadata.put("testSourceRoots", testRoots == null ? new JSONArray() : testRoots);
        if (requireFreshGeneration) {
            var actualTestRoots = Arrays.stream(com.intellij.openapi.roots.ModuleRootManager.getInstance(getModule())
                    .getSourceRoots(true)).filter(root -> ProjectFileIndex.getInstance(getProject()).isInTestSourceContent(root))
                    .map(VirtualFile::getPath).toList();
            metadata.put("actualTestSourceRoots", actualTestRoots).put("requireFreshGeneration", true);
            if (!actualTestRoots.isEmpty()) throw new IllegalArgumentException("IDE module still has test source roots.");
        }
        Set<Path> attached = new LinkedHashSet<>();
        JSONArray classpath = manifest.getJSONArray("classpathEntries");
        for (int i = 0; i < classpath.length(); i++) {
            Path entry = resolve(projectRoot, classpath.getString(i));
            if (entry.toString().replace('\\', '/').matches(".*(?:^|/)(?:test-classes|testClasses)(?:/.*)?"))
                throw new IllegalArgumentException("Existing project test outputs must not enter this evaluation classpath.");
            if (attached.add(entry)) ModuleRootModificationUtil.addModuleLibrary(getModule(), VfsUtil.getUrlForLibraryRoot(entry.toFile()));
        }
        // Real plugin-distributed JUnit/Mockito dependencies; no handwritten API stubs.
        for (String name : List.of("org.junit.jupiter.api.Test", "org.junit.jupiter.api.Assertions",
                "org.junit.jupiter.api.extension.ExtendWith", "org.mockito.Mockito", "org.mockito.junit.jupiter.MockitoExtension",
                "org.junit.platform.console.ConsoleLauncher", "org.opentest4j.AssertionFailedError",
                "net.bytebuddy.ByteBuddy", "net.bytebuddy.agent.ByteBuddyAgent", "org.objenesis.Objenesis")) {
            Path jar = Path.of(PathUtil.getJarPathForClass(Class.forName(name))).toRealPath();
            if (attached.add(jar)) ModuleRootModificationUtil.addModuleLibrary(getModule(), VfsUtil.getUrlForLibraryRoot(jar.toFile()));
        }
        // This is the same explicit offline marker as the plugin's IDEA_OFFLINE setup mode.
        // Its project model is fixture-local; the evaluated project's build files are never edited.
        ModuleRootModificationUtil.updateModel(getModule(), model -> {
            model.getModuleLibraryTable().createLibrary("UnitMind offline test runtime");
            for (var entry : model.getOrderEntries()) if (entry instanceof LibraryOrderEntry library
                    && "UnitMind offline test runtime".equals(library.getLibraryName())) {
                library.setScope(DependencyScope.TEST); library.setExported(false);
            }
        });
        var processors = attached.stream().filter(path -> path.getFileName().toString().startsWith("lombok-")
                && path.getFileName().toString().endsWith(".jar")).toList();
        if (!processors.isEmpty()) {
            ProcessorConfigProfileImpl profile = new ProcessorConfigProfileImpl("real-batch-lombok");
            profile.setEnabled(true); profile.setObtainProcessorsFromClasspath(false);
            profile.setProcessorPath(String.join(File.pathSeparator, processors.stream().map(Path::toString).toList()));
            profile.addModuleName(getModule().getName());
            ((CompilerConfigurationImpl) CompilerConfiguration.getInstance(getProject())).addModuleProcessorProfile(profile);
        }
        var facade = JavaPsiFacade.getInstance(getProject());
        for (String type : List.of("java.lang.String", "org.junit.jupiter.api.Test", "org.mockito.Mockito"))
            if (facade.findClass(type, GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(getModule())) == null)
                throw new IllegalArgumentException("Required runtime type cannot be resolved: " + type);
        Properties sdkRelease = new Properties();
        try (var input = Files.newInputStream(javaHome.resolve("release"))) { sdkRelease.load(input); }
        metadata.put("sdkJavaVersion", sdkRelease.getProperty("JAVA_VERSION", "unknown")).put("javaHome", javaHome.toString())
                .put("requestedCompileLanguage", release).put("effectiveCompileLanguage", level.toJavaVersion().feature)
                .put("projectDeclaredRelease", manifest.optInt("projectDeclaredRelease", release))
                .put("sandboxCompilation", "Original target source plus generated tests; -source " + release + " -target " + release)
                .put("runtimeMode", "Production IDEA offline marker; module SDK and classpath, without Maven/Gradle Surefire/JVM configuration export")
                .put("annotationProcessorPath", processors.stream().map(Path::toString).toList())
                .put("classpathEntries", attached.stream().map(Path::toString).toList());
    }

    private List<BatchTarget> selectTargets(JSONObject manifest, Path projectRoot, boolean preflight,
                                          JSONObject metadata) throws Exception {
        var selected = new ArrayList<BatchTarget>();
        var seen = new HashSet<String>();
        var collections = new HashMap<Path, BatchTargetCollector.CollectionResult>();
        var baselines = new HashMap<String, JSONObject>();
        var blocked = new JSONArray();
        metadata.put("blockedTargets", blocked);
        boolean continueOnFailure = preflight && manifest.optBoolean("continueOnPreflightFailure", false);
        JSONArray requested = manifest.getJSONArray("targets");
        if (requested.isEmpty()) throw new IllegalArgumentException("Select at least one exact method.");
        for (int i = 0; i < requested.length(); i++) {
            JSONObject item = requested.getJSONObject(i);
            try {
            Path path = resolve(projectRoot, item.getString("path"));
            if (!path.startsWith(projectRoot)) throw new IllegalArgumentException("Target is outside the evaluated project.");
            VirtualFile source = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            if (source == null) throw new IllegalArgumentException("Target source is not available.");
            var collection = collections.computeIfAbsent(path, ignored ->
                    new BatchTargetCollector().collectDetailed(getProject(), List.of(source), () -> false));
            String methodId = item.optString("methodId", "");
            String methodName = item.optString("methodName", "");
            if (methodId.isBlank() && (!preflight || methodName.isBlank()))
                throw new IllegalArgumentException("Paid runs require an exact methodId; preflight can resolve a unique methodName.");
            var matches = collection.targets().stream().filter(target -> methodId.isBlank()
                    ? target.methodSignature().contains("#" + methodName + "(") : target.methodSignature().equals(methodId)).toList();
            if (matches.size() != 1) throw new IllegalArgumentException("Exact target did not resolve uniquely. Available methodIds: "
                    + collection.targets().stream().map(BatchTarget::methodSignature).toList() + "; skipped=" + collection.skipped());
            BatchTarget target = matches.get(0);
            if (!seen.add(target.id())) throw new IllegalArgumentException("Duplicate method target.");
            var psi = PsiManager.getInstance(getProject()).findFile(source);
            var environment = new ProjectTestEnvironmentResolver().resolve(getProject(), psi);
            if (!environment.isUsable()) throw new IllegalArgumentException("Project execution environment unavailable: "
                    + environment.getDiagnostics().stream().map(diagnostic -> diagnostic.getCode() + ": " + diagnostic.getMessage()).toList());
            String owner = target.methodSignature().substring(0, target.methodSignature().indexOf('#'));
            if (JavaPsiFacade.getInstance(getProject()).findClass(owner,
                    GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(getModule())) == null)
                throw new IllegalArgumentException("Business class cannot be resolved: " + owner);
            // Compile the unchanged production class with a neutral empty test container before any paid request.
            // This checks genuine JDK/classpath/Lombok viability without asserting business behavior.
            JSONObject compileResult = baselines.get(owner);
            if (compileResult == null) {
            Path baseline = Files.createDirectories(runDirectory.resolve("preflight").resolve(target.id()));
            GeneratedTestFile probe = new GeneratedTestFile();
            probe.setPackageName(environment.getSourcePackage()); probe.setClassName("UnitMindPreflightProbe");
            probe.setFileName("UnitMindPreflightProbe.java");
            String code = (environment.getSourcePackage().isBlank() ? "" : "package " + environment.getSourcePackage() + ";\n")
                    + "class UnitMindPreflightProbe {}\n";
            Future<JSONObject> compiled = ApplicationManager.getApplication().executeOnPooledThread(() ->
                    ProgressManager.getInstance().runProcess(() -> {
                        try (var artifact = new TestSandboxCompiler().compile(environment, probe, code, owner)) {
                            JSONArray diagnostics = new JSONArray();
                            for (var diagnostic : artifact.getDiagnostics()) diagnostics.put(new JSONObject()
                                    .put("code", diagnostic.getCode()).put("message", redactor.safe(diagnostic.getMessage()))
                                    .put("sourceOrigin", diagnostic.getSourceOrigin()).put("sourcePath", diagnostic.getSourcePath())
                                    .put("line", diagnostic.getLine()).put("column", diagnostic.getColumn()));
                            return new JSONObject().put("methodId", target.methodSignature()).put("successful", artifact.isSuccessful())
                                    .put("javaExecutable", environment.getJavaExecutable()).put("languageFeature", environment.getLanguageFeature())
                                    .put("annotationProcessorPath", environment.getAnnotationProcessorPath().stream().map(File::toString).toList())
                                    .put("diagnostics", diagnostics);
                        }
                    }, new EmptyProgressIndicator()));
            PlatformTestUtil.waitWithEventsDispatching(() -> "Project baseline compilation timed out.", compiled::isDone, 180);
            compileResult = compiled.get();
            writeJson(baseline.resolve("compile.json"), compileResult);
            baselines.put(owner, compileResult);
            }
            if (!compileResult.getBoolean("successful"))
                throw new IllegalArgumentException("Unchanged production source did not compile in the real plugin sandbox; inspect preflight diagnostics.");
            if (preflight && manifest.optBoolean("analyzeSymbolsDuringPreflight", false)) {
                Future<JSONObject> analyzed = ApplicationManager.getApplication().executeOnPooledThread(() ->
                        ProgressManager.getInstance().runProcess(() -> {
                            var analysis = new UnitTestGenerationService().analyzeTargetMethod(getProject(), psi,
                                    target.methodSignature());
                            var symbols = analysis.getSymbolSnapshot();
                            return new JSONObject().put("methodId", target.methodSignature())
                                    .put("usable", symbols != null && symbols.isUsable())
                                    .put("types", symbols == null ? 0 : symbols.getTypes().size())
                                    .put("unresolved", symbols == null ? new JSONArray() : new JSONArray(symbols.getUnresolvedSymbols()));
                        }, new EmptyProgressIndicator()));
                PlatformTestUtil.waitWithEventsDispatching(() -> "Symbol analysis timed out.", analyzed::isDone, 180);
                JSONObject symbolResult = analyzed.get();
                Path symbols = Files.createDirectories(runDirectory.resolve("symbol-preflight"));
                writeJson(symbols.resolve(target.id() + ".json"), symbolResult);
                if (!symbolResult.getBoolean("usable"))
                    throw new IllegalArgumentException("Production symbol analysis is incomplete; inspect symbol-preflight diagnostics.");
            }
            selected.add(target);
            System.out.println("REAL_BATCH_TARGET " + target.methodSignature());
            } catch (Exception failure) {
                if (!continueOnFailure) throw failure;
                blocked.put(new JSONObject().put("requested", item)
                        .put("failure", redactor.safe(failure.toString())));
                writeJson(runDirectory.resolve("blocked-targets.json"), new JSONObject().put("targets", blocked));
            }
        }
        metadata.put("baselineClassesChecked", baselines.size());
        return List.copyOf(selected);
    }

    private JacocoCoverageExecutor evidenceExecutor() {
        return new JacocoCoverageExecutor() {
            @Override public CoverageRunResult executeTestsOnly(CompiledTestArtifact artifact, CoverageConfig config, BooleanSupplier cancelled) {
                try { return super.executeTestsOnly(artifact, config, cancelled); }
                finally { preserveExecution(artifact, "junit"); }
            }
            @Override public CoverageRunResult execute(CompiledTestArtifact artifact, MethodModel method, String sourceText,
                    CoverageConfig config, BooleanSupplier cancelled) {
                try { return super.execute(artifact, method, sourceText, config, cancelled); }
                finally { preserveExecution(artifact, "coverage"); }
            }
        };
    }

    private void preserveExecution(CompiledTestArtifact artifact, String phase) {
        if (artifact == null || artifact.getRoot() == null || currentTarget.get() == null) return;
        try {
            String id = currentTarget.get();
            int sequence = executionSequences.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
            Path directory = Files.createDirectories(runDirectory.resolve("evidence").resolve(id)
                    .resolve(String.format(Locale.ROOT, "%03d-%s", sequence, phase)));
            try (var paths = Files.walk(artifact.getRoot())) {
                for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                    String name = path.getFileName().toString();
                    if (!(name.endsWith(".xml") || name.endsWith(".log") || name.endsWith(".exec")
                            || name.endsWith(".class") || name.endsWith(".java"))) continue;
                    Path destination = directory.resolve(artifact.getRoot().relativize(path));
                    Files.createDirectories(destination.getParent());
                    if (name.endsWith(".class") || name.endsWith(".exec")) Files.copy(path, destination);
                    else Files.writeString(destination, redactor.safe(Files.readString(path, StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
                }
            }
            JSONObject identity = new JSONObject().put("phase", phase).put("javaExecutable", artifact.getJavaExecutable())
                    .put("targetClass", artifact.getTargetClassName()).put("testClass", artifact.getTestClassName());
            if (artifact.getCandidateEvidence() != null) {
                var evidence = artifact.getCandidateEvidence().identity();
                identity.put("codeHash", evidence.codeHash()).put("sourceHash", evidence.sourceHash())
                        .put("environmentHash", evidence.environmentHash());
            }
            writeJson(directory.resolve("identity.json"), identity);
        } catch (Exception failure) { evidenceFailures.add(redactor.safe(failure.toString())); }
    }

    private synchronized void checkpoint(BatchSnapshot snapshot) {
        if (snapshot.revision() <= lastArchivedRevision) return;
        if (snapshot.completedCount() == lastCompleted && snapshot.status() != BatchStatus.COMPLETED
                && snapshot.status() != BatchStatus.CANCELLED) return;
        lastArchivedRevision = snapshot.revision(); lastCompleted = snapshot.completedCount();
        var captured = new HashMap<String, GenerationResult>();
        for (var item : snapshot.items()) if (item.hasResult()) captured.put(item.target().id(), session.result(item.target().id()));
        archiveWrites.add(archiveWriter.submit(() -> {
            try { BatchReportArchive.write(runDirectory.resolve("batch"), snapshot, captured::get); }
            catch (Exception failure) { throw new CompletionException(redactor.safe(failure.toString()), null); }
        }));
    }

    private synchronized void recordProgress(BatchTarget target, BatchTaskProgress progress) {
        try {
            JSONObject event = new JSONObject().put("at", Instant.now().toString()).put("targetId", target.id())
                    .put("methodId", target.methodSignature()).put("phase", progress.phase().name())
                    .put("message", redactor.safe(progress.message())).put("repairRounds", progress.repairRounds())
                    .put("explorationRounds", progress.explorationRounds());
            var candidate=progress.candidate();
            if(candidate!=null)event.put("readyCodeHash",CodeFingerprint.sha256(candidate.getGeneratedTestFile().getContent()))
                    .put("firstReadyMillis",candidate.getWorkflowReport().getFirstReadyMillis())
                    .put("completedScenarios",candidate.getIncrementalReport().getCompleted().size())
                    .put("requestedScenarios",candidate.getIncrementalReport().getRequested().size());
            Files.writeString(runDirectory.resolve("progress.jsonl"), event + "\n", StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            System.out.println("REAL_BATCH_PROGRESS " + target.methodSignature() + " " + progress.phase());
        } catch (Exception failure) { evidenceFailures.add("Progress archive: " + redactor.safe(failure.toString())); }
    }

    private void saveTelemetry(String targetId, EvalLlmTelemetry calls) {
        try {
            Path directory = Files.createDirectories(runDirectory.resolve("model-calls").resolve(targetId));
            if (!calls.getInitialTestCode().isBlank()) Files.writeString(directory.resolve("initial-generated-test.java"),
                    redactor.safe(calls.getInitialTestCode()), StandardCharsets.UTF_8);
            var responses=new JSONArray();int sequence=0;
            for(String code:calls.getGeneratedCandidates()) {
                String name=String.format(java.util.Locale.ROOT,"generation-response-%03d.java",++sequence);
                Files.writeString(directory.resolve(name),redactor.safe(code),StandardCharsets.UTF_8);
                responses.put(new JSONObject().put("sequence",sequence).put("codeHash",CodeFingerprint.sha256(code)).put("path",name).put("executionProof",false));
            }
            writeJson(directory.resolve("generation-responses.json"),new JSONObject().put("candidates",responses));
            JSONObject counts = new JSONObject().put("targetId", targetId).put("requests", calls.getRequests())
                    .put("errors", calls.getErrors()).put("durationMillis", calls.getDurationMillis())
                    .put("generation", calls.getGenerationRequests()).put("compileRepair", calls.getCompileRepairRequests())
                    .put("runtimeRepair", calls.getRuntimeRepairRequests()).put("classRuntimeRepair", calls.getClassRuntimeRepairRequests())
                    .put("coverageExploration", calls.getCoverageExplorationRequests())
                    .put("coverageCompileRepair", calls.getCoverageCompileRepairRequests()).put("mockPlanning", calls.getMockPlanningRequests());
            writeJson(directory.resolve("telemetry.json"), counts);
        } catch (Exception failure) { evidenceFailures.add("Model telemetry archive: " + redactor.safe(failure.toString())); }
    }

    private static JSONArray preflightTargets(List<BatchTarget> targets) {
        JSONArray rows = new JSONArray();
        for (BatchTarget target : targets) rows.put(new JSONObject().put("id", target.id()).put("path", target.sourcePath())
                .put("methodId", target.methodSignature()).put("sourceHash", target.sourceHash()));
        return rows;
    }

    private static LlmConfig loadLlmConfig(boolean preflight) throws Exception {
        String file = System.getProperty("unitmind.realBatch.config", "").trim();
        JSONObject value = file.isBlank() ? new JSONObject() : readJson(file);
        LlmConfig config = new LlmConfig();
        config.setEnabled(value.optBoolean("enabled", true));
        config.setApiUrl(setting("apiUrl", "UNITMIND_API_URL", value));
        config.setModel(setting("model", "UNITMIND_MODEL", value));
        config.setApiKey(setting("apiKey", "UNITMIND_API_KEY", value));
        config.setTimeoutSeconds(value.optInt("timeoutSeconds", config.getTimeoutSeconds()));
        config.setMaxTokens(value.optInt("maxTokens", config.getMaxTokens()));
        config.setMaxCompileRepairRounds(value.optInt("maxCompileRepairRounds", config.getMaxCompileRepairRounds()));
        config.setTemperature(value.optDouble("temperature", config.getTemperature()));
        config.setFallbackToRuleBased(value.optBoolean("fallbackToRuleBased", config.isFallbackToRuleBased()));
        config.setThinkingMode(value.optBoolean("thinkingMode", config.isThinkingMode()));
        config.setStreaming(value.optBoolean("streaming", config.isStreaming()));
        config.setIncrementalGeneration(value.optBoolean("incrementalGeneration", false));
        if (!preflight && (!config.isEnabled() || config.getApiUrl().isBlank() || config.getModel().isBlank() || config.getApiKey().isBlank()))
            throw new IllegalArgumentException("A fully configured enabled real model is required; no model is selected by this runner.");
        return config;
    }

    private static JSONObject safeModelSettings(LlmConfig value) {
        return new JSONObject().put("enabled", value.isEnabled()).put("timeoutSeconds", value.getTimeoutSeconds())
                .put("maxTokens", value.getMaxTokens()).put("maxCompileRepairRounds", value.getMaxCompileRepairRounds())
                .put("temperature", value.getTemperature()).put("fallbackToRuleBased", value.isFallbackToRuleBased())
                .put("thinkingMode", value.isThinkingMode()).put("streaming", value.isStreaming())
                .put("incrementalGeneration",value.isIncrementalGeneration());
    }

    private static CoverageConfig coverageConfig(JSONObject value) {
        CoverageConfig config = new CoverageConfig();
        if (value == null) return config;
        config.setLineThreshold(value.optDouble("lineThreshold", config.getLineThreshold()));
        config.setBranchThreshold(value.optDouble("branchThreshold", config.getBranchThreshold()));
        config.setMaxRounds(value.optInt("maxRounds", config.getMaxRounds()));
        config.setMaxRepairRounds(value.optInt("maxRepairRounds", config.getMaxRepairRounds()));
        config.setExecutionTimeoutSeconds(value.optInt("executionTimeoutSeconds", config.getExecutionTimeoutSeconds()));
        config.setStrictOracleGate(value.optBoolean("strictOracleGate", config.isStrictOracleGate()));
        config.setMaxEvidenceResumes(value.optInt("maxEvidenceResumes", config.getMaxEvidenceResumes()));
        return config;
    }

    private static TestStrategySelection strategies(JSONObject manifest) {
        JSONArray values = manifest.optJSONArray("strategies");
        if (values == null) return TestStrategySelection.defaults();
        Set<TestStrategy> selected = EnumSet.noneOf(TestStrategy.class);
        for (int i = 0; i < values.length(); i++) selected.add(TestStrategy.valueOf(values.getString(i)));
        return new TestStrategySelection(selected);
    }

    private static String setting(String name, String environment, JSONObject file) {
        String value = System.getProperty("unitmind.realBatch." + name, "").trim();
        if (value.isBlank()) value = Objects.requireNonNullElse(System.getenv(environment), "").trim();
        return value.isBlank() ? file.optString(name, "").trim() : value;
    }
    private static String apiHost(String url) {
        try { return Objects.requireNonNullElse(URI.create(url).getHost(), ""); } catch (RuntimeException ignored) { return ""; }
    }
    private static void verifyRequestedFixtureRuntime() throws Exception {
        String requested = System.getProperty("unitmind.realBatch.requestedJavaHome", "").trim();
        if (requested.isBlank()) return;
        Path requestedHome = Path.of(requested).toRealPath();
        Path actualHome = Path.of(System.getProperty("java.home")).toRealPath();
        if (!requestedHome.equals(actualHome)) throw new IllegalStateException(
                "The evaluation worker is running on a different JVM than explicitly requested: actual feature="
                        + Runtime.version().feature() + ". No model request was made.");
        Properties release = new Properties();
        try (var input = Files.newInputStream(requestedHome.resolve("release"))) { release.load(input); }
        String version = release.getProperty("JAVA_VERSION", "").replace("\"", "");
        String[] components = version.split("\\.");
        int expectedFeature = Integer.parseInt(components[0].equals("1") ? components[1] : components[0]);
        if (Runtime.version().feature() != expectedFeature) throw new IllegalStateException(
                "The evaluation worker JVM feature does not match the requested JDK. No model request was made.");
    }
    private static Path resolve(Path root, String value) throws Exception {
        Path path = Path.of(value); return (path.isAbsolute() ? path : root.resolve(path)).toRealPath();
    }
    private static String requiredProperty(String name) {
        String value = System.getProperty(name, "").trim();
        if (value.isBlank()) throw new IllegalArgumentException("Required explicit property: " + name);
        return value;
    }
    private static JSONObject readJson(String path) throws Exception {
        return new JSONObject(Files.readString(Path.of(path), StandardCharsets.UTF_8));
    }
    private void writeJson(Path path, JSONObject value) throws Exception {
        Files.writeString(path, redactor.safe(value.toString(2)) + "\n", StandardCharsets.UTF_8);
    }

    /** A leak invalidates evidence rather than silently preserving claims about altered bytes. */
    private List<String> sanitizeCredentialLeaks(String key) throws Exception {
        if (key == null || key.isBlank()) return List.of();
        byte[] needle = key.getBytes(StandardCharsets.UTF_8);
        var changed = new ArrayList<String>();
        try (var paths = Files.walk(runDirectory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                byte[] bytes = Files.readAllBytes(path);
                boolean found = false;
                for (int offset = 0; !found && offset <= bytes.length - needle.length; offset++) {
                    int index = 0;
                    while (index < needle.length && bytes[offset + index] == needle[index]) index++;
                    found = index == needle.length;
                }
                if (!found) continue;
                String name = path.getFileName().toString();
                if (name.endsWith(".class") || name.endsWith(".exec")) Files.delete(path);
                else Files.writeString(path, redactor.safe(new String(bytes, StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
                changed.add(runDirectory.relativize(path).toString());
            }
        }
        return List.copyOf(changed);
    }

    @Override protected void tearDown() throws Exception {
        try {
            if (session != null) session.close();
            archiveWriter.shutdown();
            if (!archiveWriter.awaitTermination(60, TimeUnit.SECONDS)) archiveWriter.shutdownNow();
            ApplicationManager.getApplication().runWriteAction(() -> ModuleRootModificationUtil.updateModel(getModule(), model -> {
                for (var entry : model.getContentEntries())
                    if (externalContentUrls.contains(entry.getUrl())) model.removeContentEntry(entry);
            }));
            if (evaluatedProjectSdk != null) {
                ModuleRootModificationUtil.setModuleSdk(getModule(), originalModuleSdk);
                ApplicationManager.getApplication().runWriteAction(() ->
                        com.intellij.openapi.projectRoots.ProjectJdkTable.getInstance().removeJdk(evaluatedProjectSdk));
                if (evaluatedProjectSdk instanceof com.intellij.openapi.Disposable disposable)
                    com.intellij.openapi.util.Disposer.dispose(disposable);
            }
        } finally { super.tearDown(); }
    }
}
